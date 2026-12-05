package com.creed.resource.migrationrisk.source;

import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectInserter;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * repo2 read under repo1's names ({@link RenameMapping}): paths with the renamed directories and package directories
 * written back, text with the renamed package names written back. The tree diff, the cosmetic filter,
 * RefactoringMiner's export and every analyzer then work as if repo2 had not renamed anything.
 *
 * <p>Content ids follow the rewritten text — a file that differs only by the rename is identical, like a file that
 * did not change. {@link #realPath} goes back to repo2's own path for what is shown (targets, the diff view).
 * A mapped path that repo2 already has (both {@code cn/...} and {@code com/...} copies) is not mapped: the file
 * really at that path wins, the other stays under its own name.
 */
public final class MappedTree implements SourceTree {

    private final SourceTree real;
    private final RenameMapping mapping;
    private final Map<String, String> toReal = new TreeMap<>();
    private final Map<String, String> toMapped = new HashMap<>();
    private final Map<String, Optional<String>> ids = new ConcurrentHashMap<>();
    private Map<String, List<String>> byName;

    public MappedTree(SourceTree real, RenameMapping mapping) {
        this.real = real;
        this.mapping = mapping;
        Set<String> paths = real.paths();
        for (String p : paths) {
            String mapped = mapping.toRepo1Path(p);
            if (!mapped.equals(p) && (paths.contains(mapped) || toReal.containsKey(mapped))) {
                mapped = p;
            }
            toReal.put(mapped, p);
            toMapped.put(p, mapped);
        }
    }

    public SourceTree real() {
        return real;
    }

    public RenameMapping mapping() {
        return mapping;
    }

    /** repo2's own path for a mapped one; unchanged when it was not mapped (or is not a repo2 path). */
    public String realPath(String mapped) {
        return mapped == null ? null : toReal.getOrDefault(mapped, mapped);
    }

    /** The mapped path of one of repo2's own paths; unchanged for a path repo2 does not have. */
    public String mappedPath(String realPath) {
        return realPath == null ? null : toMapped.getOrDefault(realPath, realPath);
    }

    @Override
    public Optional<String> read(String path) {
        String p = path == null ? null : toReal.get(path);
        if (p == null) {
            return Optional.empty();
        }
        Optional<String> text = real.read(p);
        return mapping.rewritesText() ? text.map(mapping::rewrite) : text;
    }

    @Override
    public Optional<String> contentId(String path) {
        String p = path == null ? null : toReal.get(path);
        if (p == null) {
            return Optional.empty();
        }
        if (!mapping.rewritesText()) {
            return real.contentId(p);
        }
        // the tree diff asks every path once or twice; a rewrite means reading the blob, so remember it
        return ids.computeIfAbsent(path, k -> {
            Optional<String> original = real.read(p);
            if (original.isEmpty()) {
                return real.contentId(p); // binary: never rewritten
            }
            String rewritten = mapping.rewrite(original.get());
            if (rewritten.equals(original.get())) {
                return real.contentId(p);
            }
            try (ObjectInserter.Formatter f = new ObjectInserter.Formatter()) {
                return Optional.of(f.idFor(Constants.OBJ_BLOB, rewritten.getBytes(StandardCharsets.UTF_8)).name());
            }
        });
    }

    /** Computes every content id up front, in parallel: the tree diff asks them one by one. */
    public MappedTree prefetch() {
        if (mapping.rewritesText()) {
            toReal.keySet().parallelStream().forEach(this::contentId);
        }
        return this;
    }

    @Override
    public Set<String> paths() {
        return Collections.unmodifiableSet(toReal.keySet());
    }

    @Override
    public Map<String, List<String>> pathsByFileName() {
        if (byName == null) {
            Map<String, List<String>> map = new TreeMap<>();
            toReal.keySet().forEach(p -> map.computeIfAbsent(p.substring(p.lastIndexOf('/') + 1), n -> new ArrayList<>()).add(p));
            byName = map;
        }
        return byName;
    }
}
