package com.creed.resource.migrationrisk.service;

import com.creed.resource.migrationrisk.domain.DetectedRefactoring;
import com.creed.resource.migrationrisk.service.MigrationRiskService.Exported;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * RefactoringMiner's repo1 -> repo2 run split by top-level module and run in parallel.
 *
 * <p>One run is single-threaded and its cost is dominated by cross-file move detection, which grows much faster
 * than the file count: measured on ruoyi-vue-pro (832 repo1 / 3505 repo2 files), one run did not finish in 22 min,
 * two chunks took 4.5 min with the same structural refactorings. What a chunk cannot see: a method moved to a class
 * in another module. A class moved to another module is still found — the repo2 files named like a chunk's repo1
 * files go into that chunk.
 *
 * <p>Modules are only meaningful when repo2 kept repo1's directory names; after a rename, the analysis reads repo2
 * through {@link com.creed.resource.migrationrisk.source.MappedTree} first (without it, chunking lost 92 of 103 moved
 * methods on the same project).
 */
@Slf4j
final class RefactoringChunks {

    /** One RefactoringMiner run: whole modules of repo1 and what of repo2 they are compared with. */
    record Chunk(List<String> modules, Set<String> repo1, Set<String> repo2) {

        String label() {
            return modules.size() <= 3 ? String.join(", ", modules)
                    : String.join(", ", modules.subList(0, 3)) + " +" + (modules.size() - 3);
        }
    }

    private RefactoringChunks() {
    }

    /** The first path segment; a file at the top level is its own "(root)" module. */
    static String module(String path) {
        int slash = path.indexOf('/');
        return slash < 0 ? "(root)" : path.substring(0, slash);
    }

    /**
     * Whole modules packed biggest first into chunks of about {@code chunkFiles} repo1 files (a module bigger than
     * that is a chunk of its own). Each chunk's repo2 side: the selected repo2 files in its modules, plus the repo2
     * files named like its repo1 files. With everything fitting into one chunk, it is the whole selection unchanged.
     */
    static List<Chunk> split(Set<String> repo1, Set<String> repo2, Map<String, List<String>> repo2ByName,
                             int maxCandidates, int chunkFiles) {
        if (repo1.size() <= chunkFiles) {
            return List.of(new Chunk(List.of("(all)"), repo1, repo2));
        }
        Map<String, List<String>> byModule1 = new TreeMap<>();
        repo1.forEach(p -> byModule1.computeIfAbsent(module(p), m -> new ArrayList<>()).add(p));
        Map<String, List<String>> byModule2 = new TreeMap<>();
        repo2.forEach(p -> byModule2.computeIfAbsent(module(p), m -> new ArrayList<>()).add(p));

        List<List<String>> groups = new ArrayList<>();
        List<String> current = new ArrayList<>();
        int size = 0;
        List<String> modules = byModule1.keySet().stream()
                .sorted(Comparator.comparingInt((String m) -> -byModule1.get(m).size()).thenComparing(m -> m)).toList();
        for (String m : modules) {
            int n = byModule1.get(m).size();
            if (!current.isEmpty() && size + n > chunkFiles) {
                groups.add(current);
                current = new ArrayList<>();
                size = 0;
            }
            current.add(m);
            size += n;
        }
        if (!current.isEmpty()) {
            groups.add(current);
        }

        List<Chunk> chunks = new ArrayList<>();
        for (List<String> group : groups) {
            Set<String> left = new LinkedHashSet<>();
            Set<String> right = new LinkedHashSet<>();
            for (String m : group) {
                left.addAll(byModule1.get(m));
                right.addAll(byModule2.getOrDefault(m, List.of()));
            }
            for (String p : left) {
                repo2ByName.getOrDefault(p.substring(p.lastIndexOf('/') + 1), List.of()).stream()
                        .limit(maxCandidates).forEach(right::add);
            }
            chunks.add(new Chunk(List.copyOf(group), left, right));
        }
        long orphans = repo2.stream().filter(p -> !byModule1.containsKey(module(p)))
                .filter(p -> chunks.stream().noneMatch(c -> c.repo2().contains(p))).count();
        log.info("RefactoringMiner input split into {} module chunks ({} repo1 files); {} repo2 files in modules repo1"
                + " does not have are left out (same-named ones are kept as candidates)", chunks.size(), repo1.size(), orphans);
        return chunks;
    }

    /**
     * Runs the chunks on {@code threads} threads and merges what they found, reporting each finished chunk. A chunk
     * that fails is a warning, not a failed analysis: its classes and methods are then compared without move
     * detection. A cancel stops chunks that have not started; one already inside RefactoringMiner runs to its end
     * (RefactoringMiner does not check interrupts).
     */
    static List<DetectedRefactoring> run(RefactoringDetector detector, List<Chunk> chunks, List<Exported> dirs,
                                         int threads, Progress progress, List<String> warnings) {
        AtomicInteger seq = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(threads, chunks.size()), r -> {
            Thread t = new Thread(r, "refactoring-chunk-" + seq.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        ExecutorCompletionService<List<DetectedRefactoring>> done = new ExecutorCompletionService<>(pool);
        Map<Future<List<DetectedRefactoring>>, Chunk> futures = new LinkedHashMap<>();
        try {
            for (int i = 0; i < chunks.size(); i++) {
                Chunk c = chunks.get(i);
                Exported d = dirs.get(i);
                String label = "chunk " + (i + 1) + "/" + chunks.size() + " [" + c.label() + "] " + c.repo1().size()
                        + " / " + c.repo2().size() + " files";
                futures.put(done.submit(() -> detector.detect(label, d.repo1(), d.repo2())), c);
            }
            List<DetectedRefactoring> found = new ArrayList<>();
            for (int n = 1; n <= chunks.size(); n++) {
                Future<List<DetectedRefactoring>> f = done.take();
                Chunk c = futures.get(f);
                try {
                    found.addAll(f.get());
                } catch (ExecutionException e) {
                    log.warn("RefactoringMiner failed on module chunk [{}]", c.label(), e.getCause());
                    warnings.add("RefactoringMiner failed on modules " + c.label() + " (" + e.getCause().getMessage()
                            + "): moved / extracted code there is not recognised and may read as missing in repo2");
                }
                progress.step(Progress.Stage.REFACTORINGS, n, chunks.size(),
                        "RefactoringMiner: " + n + "/" + chunks.size() + " module chunks done (" + c.label() + ")");
            }
            return found;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while RefactoringMiner was running", e);
        } finally {
            pool.shutdownNow();
        }
    }
}
