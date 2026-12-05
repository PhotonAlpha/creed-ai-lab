package com.creed.resource.migrationrisk.service;

import com.creed.resource.migrationrisk.config.MigrationRiskProperties;
import com.creed.resource.migrationrisk.git.ChangedFile;
import com.creed.resource.migrationrisk.service.MigrationRiskService.Inputs;
import com.creed.resource.migrationrisk.service.MigrationRiskService.Trees;
import com.creed.resource.migrationrisk.source.SourceTree;
import gui.webdiff.dir.DirComparator;
import gui.webdiff.viewers.monaco.MonacoCore;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.jgit.diff.Edit;
import org.eclipse.jgit.diff.HistogramDiff;
import org.eclipse.jgit.diff.RawText;
import org.eclipse.jgit.diff.RawTextComparator;
import org.refactoringminer.astDiff.models.ProjectASTDiff;
import org.refactoringminer.rm1.GitHistoryRefactoringMinerImpl;
import org.springframework.stereotype.Service;
import org.springframework.util.FileSystemUtils;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.UnaryOperator;

/**
 * The diff page: repo1 on the left, repo2 (both repo2s) on the right, one file pair at a time in RefactoringMiner's
 * own Monaco viewer.
 *
 * <p><b>Per file, not per project</b> (since 2026-12-05). The page used to run RefactoringMiner's
 * {@code diffAtDirectories} over every differing file before showing any one of them — on ruoyi-vue-pro that is the
 * same many-minute run as the analysis. Now the file list comes from the tree diff alone, and RefactoringMiner runs
 * on the one pair being opened (milliseconds to seconds). The price: "moved to / from another file" marks only see
 * the other side of the same pair, not the rest of the project.
 *
 * <p>The viewer config of a Java pair comes from RefactoringMiner's {@link MonacoCore#makeDiffConfig()} unchanged;
 * non-Java and one-sided files get a JGit histogram line diff in the same shape.
 */
@Service
@Slf4j
public class DiffViewService {

    /**
     * One file in the diff, for navigation. {@code status}: MODIFIED (both sides), ADDED (only on the right — only
     * repo2 has it) or DELETED (only on the left — only repo1 has it). {@code text}: a non-Java file, shown as a
     * plain line diff — RefactoringMiner reads Java only.
     */
    public record FileDiff(int index, String left, String right, boolean moved, String status, boolean text) {
    }

    /** A pair read while the trees were open; null text = that side has no such file. */
    record TextPair(String left, String right, String leftText, String rightText) {
    }

    /** One rendered file: the viewer config, and RefactoringMiner's refactorings in it (null for a line diff). */
    public record Rendered(String config, Integer refactorings) {
    }

    /** The files of one comparison. Paths only — nothing is read or parsed until a file is shown. */
    public static final class DiffSet {
        private final List<FileDiff> files;
        /** One of repo2's own paths as the set names it: different when repo2 is read under repo1's names. */
        private final UnaryOperator<String> repo2Path;

        DiffSet(List<FileDiff> files, UnaryOperator<String> repo2Path) {
            this.files = List.copyOf(files);
            this.repo2Path = repo2Path;
        }

        public List<FileDiff> files() {
            return files;
        }

        /**
         * The file pair whose left or right path is {@code path} — a repo1 path, or repo2's own path for a file only
         * repo2 has (the page links its real path); the first without a path; -1 when none matches.
         */
        public int indexOf(String path) {
            if (path == null) {
                return 0;
            }
            String mapped = repo2Path.apply(path);
            for (FileDiff f : files) {
                if (path.equals(f.right()) || path.equals(f.left()) || mapped.equals(f.right())) {
                    return f.index();
                }
            }
            return -1;
        }
    }

    /** Never shown as text: the list skips them rather than open each file to find out. */
    private static final Set<String> BINARY = Set.of("png", "jpg", "jpeg", "gif", "ico", "bmp", "webp", "jar", "class",
            "zip", "gz", "tgz", "pdf", "woff", "woff2", "ttf", "eot", "otf", "xls", "xlsx", "doc", "docx", "ppt", "pptx",
            "so", "dll", "dylib", "exe", "keystore", "jks", "p12");
    private static final int SET_CACHE = 8;
    private static final int FILE_CACHE = 64;

    private final MigrationRiskService analysis;
    private final MigrationRiskProperties properties;
    private final JsonMapper json;
    /** Paging through files re-requests the same set: the tree diff is not repeated. */
    private final Map<String, DiffSet> sets = lru(SET_CACHE);
    private final Map<String, Rendered> rendered = lru(FILE_CACHE);

    public DiffViewService(MigrationRiskService analysis, MigrationRiskProperties properties, JsonMapper json) {
        this.analysis = analysis;
        this.properties = properties;
        this.json = json;
    }

    private static <V> Map<String, V> lru(int size) {
        return Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, V> eldest) {
                return size() > size;
            }
        });
    }

    /**
     * The file list, keyed by the inputs as given. Use commit ids (the analysis response has them) rather than
     * branch names for anything that should not change under the reader; folders are re-read only on a cache miss.
     */
    public DiffSet diff(Inputs in) {
        String key = in.toString();
        DiffSet cached = sets.get(key);
        if (cached != null) {
            return cached;
        }
        long started = System.nanoTime();
        DiffSet computed = analysis.withTrees(in, trees -> new DiffSet(files(trees), trees::repo2Path));
        log.info("diff view: {} files listed in {} ms", computed.files().size(), (System.nanoTime() - started) / 1_000_000);
        sets.put(key, computed);
        return computed;
    }

    /**
     * Every differing file once: repo1's file next to repo2's — the same path, else the converted one ({@code x.vm}
     * -> {@code x.ftl}) or the most alike same-named file (a moved class); then repo2's Java files nobody was paired
     * with; then the non-Java files. Files only moved, content identical, are not listed.
     */
    private List<FileDiff> files(Trees trees) {
        List<FileDiff> list = new ArrayList<>();
        Set<String> paired = new HashSet<>();
        List<ChangedFile> changes = trees.changes().stream()
                .filter(f -> f.change() != ChangedFile.Change.RENAMED && !binary(f.path())).toList();
        for (ChangedFile f : changes) {
            if (f.isJava() && f.newPath() != null) {
                String right = f.oldPath() != null ? f.oldPath() : counterpart(trees.repo2(), f.newPath());
                if (right != null) {
                    paired.add(right);
                }
                list.add(new FileDiff(list.size(), f.newPath(), right, right != null && !right.equals(f.newPath()),
                        right == null ? "DELETED" : "MODIFIED", false));
            }
        }
        for (ChangedFile f : changes) {
            if (f.isJava() && f.newPath() == null && !paired.contains(f.oldPath())) {
                list.add(new FileDiff(list.size(), null, f.oldPath(), false, "ADDED", false));
            }
        }
        for (ChangedFile f : changes) {
            if (f.isJava()) {
                continue;
            }
            if (f.newPath() == null) {
                list.add(new FileDiff(list.size(), null, f.oldPath(), false, "ADDED", true));
                continue;
            }
            String right = f.oldPath() != null ? f.oldPath() : counterpart(trees.repo2(), f.newPath());
            list.add(new FileDiff(list.size(), f.newPath(), right, false, right == null ? "DELETED" : "MODIFIED", true));
        }
        return list;
    }

    private static boolean binary(String path) {
        int dot = path.lastIndexOf('.');
        return dot > path.lastIndexOf('/') && BINARY.contains(path.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    /**
     * repo2's file for a repo1 path it does not have: the converted name, else the same-named file sharing the
     * longest path tail with it. Among several same-named files sharing nothing but the name
     * ({@code ErrorCodeConstants.java} in 16 modules) there is no telling which one, so none.
     */
    private String counterpart(SourceTree target, String path) {
        if (target.contentId(path).isPresent()) {
            return path;
        }
        int dot = path.lastIndexOf('.');
        String to = dot < 0 || dot < path.lastIndexOf('/') ? null
                : properties.extensionMappings().get(path.substring(dot + 1).toLowerCase(Locale.ROOT));
        String name = to == null ? path : path.substring(0, dot + 1) + to;
        if (target.contentId(name).isPresent()) {
            return name;
        }
        List<String> named = target.pathsByFileName().getOrDefault(name.substring(name.lastIndexOf('/') + 1), List.of());
        if (named.size() == 1) {
            return named.getFirst();
        }
        String best = null;
        int bestTail = 1;
        boolean tie = false;
        for (String candidate : named) {
            int tail = commonTail(name, candidate);
            if (tail > bestTail) {
                best = candidate;
                bestTail = tail;
                tie = false;
            } else if (tail == bestTail && best != null) {
                tie = true;
            }
        }
        return tie ? null : best;
    }

    /** Path segments two paths share at their end ({@code a/x/Y.java}, {@code b/x/Y.java} -> 2). */
    private static int commonTail(String a, String b) {
        String[] x = a.split("/");
        String[] y = b.split("/");
        int n = 0;
        while (n < x.length && n < y.length && x[x.length - 1 - n].equals(y[y.length - 1 - n])) {
            n++;
        }
        return n;
    }

    /** One file of the set, rendered: RefactoringMiner on that Java pair alone, else a line diff. Cached. */
    public Rendered render(Inputs in, DiffSet set, int index) {
        FileDiff file = set.files().get(index);
        String key = in + "#" + index + ":" + file.left() + ":" + file.right();
        Rendered cached = rendered.get(key);
        if (cached != null) {
            return cached;
        }
        Rendered computed = analysis.withSources(in, trees -> {
            String left = file.left() == null ? null : trees.repo1().read(file.left()).orElse(null);
            String right = file.right() == null ? null : trees.repo2().read(file.right()).orElse(null);
            if (!file.text() && left != null && right != null) {
                Rendered java = javaPair(file, left, right);
                if (java != null) {
                    return java;
                }
            }
            return new Rendered(textConfig(file, new TextPair(file.left(), file.right(), left, right), json), null);
        });
        rendered.put(key, computed);
        return computed;
    }

    /**
     * RefactoringMiner's AST diff of one pair. A moved file is written at its own path first, so RefactoringMiner
     * reports the move; when it does not pair the two (too different to be "the same class"), the right side is
     * written at the left's path, which makes it compare them anyway. Null when it still yields no pair.
     */
    private Rendered javaPair(FileDiff file, String left, String right) {
        long started = System.nanoTime();
        List<String> rightPaths = file.left().equals(file.right()) ? List.of(file.left()) : List.of(file.right(), file.left());
        for (String rightPath : rightPaths) {
            Path workspace = properties.workDir().resolve("view-" + UUID.randomUUID());
            try {
                Path l = write(workspace.resolve("repo1"), file.left(), left);
                Path r = write(workspace.resolve("repo2"), rightPath, right);
                ProjectASTDiff project = new GitHistoryRefactoringMinerImpl().diffAtDirectories(l.toRealPath(), r.toRealPath());
                DirComparator comparator = new DirComparator(project, diffs -> diffs);
                if (comparator.getNumOfDiffs() == 0) {
                    continue;
                }
                var contents = comparator.getFileContentsPair(0);
                // the id only names the page's containers: the page's own file index
                String config = new MonacoCore(comparator, comparator.getASTDiff(0), file.index(),
                        comparator.isMoveDiff(0), contents.first, contents.second, project.getRefactorings(),
                        Map.of()).makeDiffConfig();
                log.info("diff view: {} -> {} ({} refactorings) in {} ms", file.left(), file.right(),
                        project.getRefactorings().size(), (System.nanoTime() - started) / 1_000_000);
                return new Rendered(config, project.getRefactorings().size());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } finally {
                // ProjectASTDiff holds the file contents itself; the written copies are not needed any more
                FileSystemUtils.deleteRecursively(workspace.toFile());
            }
        }
        return null;
    }

    /** Writes {@code text} at {@code path} under {@code root}; returns {@code root}. */
    private static Path write(Path root, String path, String text) throws IOException {
        Path f = root.resolve(path);
        Files.createDirectories(f.getParent());
        Files.writeString(f, text);
        return root;
    }

    /** A file pair rendered on its own, outside the set's numbering. */
    public record TextView(FileDiff file, String config) {
    }

    /**
     * A non-Java file against an explicit repo2 file — a config key repo2 keeps in
     * {@code config/application.yml} of repo2B, say, where the same-path lookup finds nothing. Two file reads, no
     * RefactoringMiner, so it is not cached.
     */
    public TextView text(Inputs in, String headPath, String targetPath, int index) {
        return analysis.withSources(in, trees -> {
            // targetPath is repo2's own path (an item's target); repo2 may be read under repo1's names
            String mapped = trees.repo2Path(targetPath);
            TextPair pair = new TextPair(headPath, mapped, trees.repo1().read(headPath).orElse(null),
                    trees.repo2().read(mapped).orElse(null));
            String status = pair.leftText() == null ? "ADDED" : pair.rightText() == null ? "DELETED" : "MODIFIED";
            FileDiff file = new FileDiff(index, pair.leftText() == null ? null : headPath,
                    pair.rightText() == null ? null : mapped, false, status, true);
            return new TextView(file, textConfig(file, pair, json));
        });
    }

    /**
     * MonacoCore's config shape for a line diff: histogram diff, removed lines marked {@code deleted} on the left,
     * added lines {@code inserted} on the right — a one-sided file is one whole range. No mappings: there is no AST
     * to link.
     */
    static String textConfig(FileDiff file, TextPair pair, JsonMapper json) {
        String left = pair.leftText() == null ? "" : pair.leftText();
        String right = pair.rightText() == null ? "" : pair.rightText();
        RawText a = new RawText(left.getBytes(StandardCharsets.UTF_8));
        RawText b = new RawText(right.getBytes(StandardCharsets.UTF_8));
        int[] aStarts = lineStarts(left);
        int[] bStarts = lineStarts(right);
        List<Map<String, Object>> leftRanges = new ArrayList<>();
        List<Map<String, Object>> rightRanges = new ArrayList<>();
        int n = 0;
        for (Edit e : new HistogramDiff().diff(RawTextComparator.DEFAULT, a, b)) {
            if (e.getEndA() > e.getBeginA()) {
                leftRanges.add(range(aStarts, e.getBeginA(), e.getEndA(), n, "deleted", left.length()));
            }
            if (e.getEndB() > e.getBeginB()) {
                rightRanges.add(range(bStarts, e.getBeginB(), e.getEndB(), n, "inserted", right.length()));
            }
            n++;
        }
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("moved", false);
        config.put("id", file.index());
        config.put("spv", false);
        config.put("file", file.right() != null ? file.right() : file.left());
        config.put("left", Map.of("content", left, "ranges", leftRanges));
        config.put("lcid", "left-container-" + file.index());
        config.put("right", Map.of("content", right, "ranges", rightRanges));
        config.put("rcid", "right-container-" + file.index());
        config.put("mappings", List.of());
        // "</" would end the inline <script>; MonacoCore escapes it the same way
        return json.writeValueAsString(config).replace("</", "<\\/");
    }

    /** Character offset of each line start (plus one past the end), in Java chars like Monaco counts. */
    private static int[] lineStarts(String text) {
        List<Integer> starts = new ArrayList<>();
        starts.add(0);
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                starts.add(i + 1);
            }
        }
        starts.add(text.length());
        return starts.stream().mapToInt(Integer::intValue).toArray();
    }

    private static Map<String, Object> range(int[] starts, int fromLine, int toLine, int index, String kind, int length) {
        int from = starts[Math.min(fromLine, starts.length - 1)];
        int to = Math.min(starts[Math.min(toLine, starts.length - 1)], length);
        return Map.of("from", from, "to", Math.max(from, to), "index", index, "kind", kind, "tooltip", kind + " lines");
    }
}
