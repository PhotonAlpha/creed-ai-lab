package com.creed.resource.migrationrisk.source;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The package and directory renames repo2 made wholesale ({@code cn.iocoder.yudao -> com.acme.lab},
 * {@code yudao-module-pay -> acme-module-pay}), inferred from the two trees, so repo2 can be read under repo1's names.
 *
 * <p>Why: everything downstream pairs files by path and classes by qualified name. After a global rename nothing
 * pairs — the tree diff sees every file as added / deleted, the cosmetic filter drops nothing, RefactoringMiner gets
 * the whole project and has to rediscover every class as MOVE_CLASS (ruoyi-vue-pro, 832 files: 29 min instead of
 * 4.5, and still 25 classes unmatched), and chunking by module puts a class and its new home in different chunks.
 * Read through the mapping, repo2 looks like a repo that did not rename, and all of that works again.
 *
 * <p>Inferred from files whose name is unique in both trees (the same class, wherever it went):
 * <ul>
 *     <li>a <b>package rule</b> must account for at least {@link #MIN_PACKAGE_SHARE} of those pairs (and three
 *     classes), and be a rename: repo1's package gone from repo2, repo2's absent from repo1. Smaller ones are real
 *     moves ({@code socail -> social}, a package moved into a framework module) that RefactoringMiner has to report,
 *     not have flattened away; a class moved into a sub-package ({@code order -> order.processing}) leaves its old
 *     package behind, so it is a move too — in a small project one such class is already 10% of the pairs;</li>
 *     <li>a <b>directory rule</b> (once packages are mapped) must be a rename: repo1's directory gone from repo2 and
 *     repo2's absent from repo1, with at least two files behind it. A file moved to another module that still exists
 *     is a move, not a rename.</li>
 * </ul>
 */
public final class RenameMapping {

    /** A package rule below this share of the uniquely named pairs is taken as a real move. */
    static final double MIN_PACKAGE_SHARE = 0.10;
    private static final int MIN_PACKAGE_VOTES = 3;
    private static final int MIN_DIRECTORY_VOTES = 2;
    private static final Pattern PACKAGE = Pattern.compile("^\\s*package\\s+([\\w.]+)\\s*;", Pattern.MULTILINE);

    /** {@code repo1} is the name in repo1, {@code repo2} the name repo2 uses instead. */
    public record Rule(String repo1, String repo2, int votes) {
    }

    public static final RenameMapping NONE = new RenameMapping(List.of(), List.of(), 0);

    private final List<Rule> packages;
    private final List<Rule> directories;
    private final int pairs;
    private final List<Pattern> dotted;
    private final List<Pattern> slashed;

    RenameMapping(List<Rule> packages, List<Rule> directories, int pairs) {
        // longest repo2 name first: a nested rename must win over its parent's
        Comparator<Rule> longestFirst = Comparator.comparingInt((Rule r) -> -r.repo2().length());
        this.packages = packages.stream().sorted(longestFirst).toList();
        this.directories = directories.stream().sorted(longestFirst).toList();
        this.pairs = pairs;
        // not inside a longer name: "x.com.acme.lab" or "com.acme.labs" are something else
        this.dotted = this.packages.stream()
                .map(r -> Pattern.compile("(?<![\\w.$])" + Pattern.quote(r.repo2()) + "(?![\\w$])")).toList();
        this.slashed = this.packages.stream()
                .map(r -> Pattern.compile("(?<![\\w/])" + Pattern.quote(r.repo2().replace('.', '/')) + "(?![\\w])")).toList();
    }

    public boolean isEmpty() {
        return packages.isEmpty() && directories.isEmpty();
    }

    public List<Rule> packages() {
        return packages;
    }

    public List<Rule> directories() {
        return directories;
    }

    /**
     * repo2's path under repo1's names: its renamed package directories, then its renamed directory (directory rules
     * are inferred on package-mapped paths, and only ever cover what is above the source root).
     */
    public String toRepo1Path(String repo2Path) {
        String path = repo2Path;
        for (Rule r : packages) {
            // segment-bounded: "/com/acme/lab/" anywhere in the path (java, resources, a package-info)
            String padded = "/" + path;
            String from = "/" + r.repo2().replace('.', '/') + "/";
            int at = padded.indexOf(from);
            if (at >= 0) {
                String to = "/" + r.repo1().replace('.', '/') + "/";
                path = (padded.substring(0, at) + to + padded.substring(at + from.length())).substring(1);
                break;
            }
        }
        for (Rule r : directories) {
            if (path.startsWith(r.repo2() + "/")) {
                path = r.repo1() + path.substring(r.repo2().length());
                break;
            }
        }
        return path;
    }

    /** repo2's text with its package names (dotted, and as resource paths) written back to repo1's. */
    public String rewrite(String text) {
        String out = text;
        for (int i = 0; i < packages.size(); i++) {
            out = replace(out, dotted.get(i), packages.get(i).repo1());
            out = replace(out, slashed.get(i), packages.get(i).repo1().replace('.', '/'));
        }
        return out;
    }

    public boolean rewritesText() {
        return !packages.isEmpty();
    }

    private static String replace(String text, Pattern pattern, String with) {
        Matcher m = pattern.matcher(text);
        return m.find() ? m.replaceAll(Matcher.quoteReplacement(with)) : text;
    }

    /** One line for the warnings: what repo2 is read under. */
    public String describe() {
        List<String> parts = new ArrayList<>();
        packages.forEach(r -> parts.add("package " + r.repo2() + " -> " + r.repo1() + " (" + r.votes() + " of " + pairs + " classes)"));
        if (!directories.isEmpty()) {
            parts.add(directories.size() + " director" + (directories.size() == 1 ? "y" : "ies") + " ("
                    + directories.stream().sorted(Comparator.comparingInt((Rule r) -> -r.votes())).limit(3)
                    .map(r -> r.repo2() + " -> " + r.repo1())
                    .collect(Collectors.joining(", ")) + (directories.size() > 3 ? ", ..." : "") + ")");
        }
        return "repo2 renamed " + String.join("; ", parts) + ": compared under repo1's names (targets still show"
                + " repo2's real paths)";
    }

    /**
     * Votes over the files whose name is unique in each tree. Only pairs at different paths are read (for their
     * package line), so two trees that did not rename cost a file-name index and nothing else.
     */
    public static RenameMapping infer(SourceTree repo1, SourceTree repo2) {
        Map<String, List<String>> names1 = repo1.pathsByFileName();
        Map<String, List<String>> names2 = repo2.pathsByFileName();
        List<String[]> pairs = new ArrayList<>();
        names1.forEach((name, paths) -> {
            List<String> there = names2.get(name);
            if (name.endsWith(".java") && paths.size() == 1 && there != null && there.size() == 1) {
                pairs.add(new String[]{paths.getFirst(), there.getFirst()});
            }
        });
        List<String[]> moved = pairs.stream().filter(p -> !p[0].equals(p[1])).toList();
        if (moved.isEmpty()) {
            return NONE;
        }
        // trees are thread-safe for reads; a renamed project is thousands of these
        Map<String[], String[]> packagesOf = moved.parallelStream().collect(Collectors.toConcurrentMap(p -> p,
                p -> new String[]{packageOf(repo1, p[0]).orElse(""), packageOf(repo2, p[1]).orElse("")}));

        Map<List<String>, Integer> packageVotes = new HashMap<>();
        for (String[] p : moved) {
            String[] pk = packagesOf.get(p);
            if (!pk[0].isEmpty() && !pk[1].isEmpty() && !pk[0].equals(pk[1])) {
                packageVotes.merge(splitPrefix(pk[0], pk[1], "\\."), 1, Integer::sum);
            }
        }
        Set<String> dirs1 = directories(repo1.paths());
        Set<String> dirs2 = directories(repo2.paths());
        List<Rule> packageRules = packageVotes.entrySet().stream()
                .filter(e -> !e.getKey().get(0).isEmpty() && !e.getKey().get(1).isEmpty())
                .filter(e -> e.getValue() >= MIN_PACKAGE_VOTES && e.getValue() >= MIN_PACKAGE_SHARE * pairs.size())
                .filter(e -> !hasPackage(dirs2, e.getKey().get(0)) && !hasPackage(dirs1, e.getKey().get(1)))
                .map(e -> new Rule(e.getKey().get(0), e.getKey().get(1), e.getValue())).toList();
        RenameMapping packagesOnly = new RenameMapping(packageRules, List.of(), pairs.size());

        Map<List<String>, Integer> dirVotes = new HashMap<>();
        for (String[] p : moved) {
            String[] pk = packagesOf.get(p);
            // a class that changed package (beyond the package rules) is a move: its directories must not become a
            // rule, or a module rename plus one moved package would flatten the move away
            if (!pk[0].equals(packagesOnly.rewrite(pk[1]))) {
                continue;
            }
            String mapped = packagesOnly.toRepo1Path(p[1]);
            if (mapped.equals(p[0])) {
                continue;
            }
            List<String> rule = splitPrefix(p[0], mapped, "/");
            String[] a = rule.get(0).split("/");
            String[] b = rule.get(1).split("/");
            if (rule.get(0).isEmpty() || rule.get(1).isEmpty()) {
                continue;
            }
            dirVotes.merge(rule, 1, Integer::sum);
            // module/submodule renamed level by level: each level is a rule too, so the module's pom.xml and
            // resources (outside the Java directories the pair came from) follow the rename
            if (a.length == b.length) {
                for (int k = 1; k < a.length; k++) {
                    String da = String.join("/", Arrays.copyOf(a, k));
                    String db = String.join("/", Arrays.copyOf(b, k));
                    if (!da.equals(db)) {
                        dirVotes.merge(List.of(da, db), 1, Integer::sum);
                    }
                }
            }
        }
        Map<String, Rule> byRepo2 = new HashMap<>();
        dirVotes.forEach((rule, votes) -> {
            String da = rule.get(0);
            String db = rule.get(1);
            if (votes >= MIN_DIRECTORY_VOTES && !dirs2.contains(da) && !dirs1.contains(db)) {
                byRepo2.merge(db, new Rule(da, db, votes), (x, y) -> x.votes() >= y.votes() ? x : y);
            }
        });
        List<Rule> dirRules = new ArrayList<>(byRepo2.values());
        dirRules.removeIf(r -> dirRules.stream().anyMatch(o -> o != r && covers(o, r)));
        RenameMapping mapping = new RenameMapping(packageRules, dirRules, pairs.size());
        return mapping.isEmpty() ? NONE : mapping;
    }

    /** A deeper rule that says nothing its parent rule does not already say. */
    private static boolean covers(Rule parent, Rule child) {
        return child.repo2().startsWith(parent.repo2() + "/") && child.repo1().startsWith(parent.repo1() + "/")
                && child.repo2().substring(parent.repo2().length()).equals(child.repo1().substring(parent.repo1().length()));
    }

    /** A directory of the tree ends in the package's path ({@code .../cn/iocoder/yudao}). */
    private static boolean hasPackage(Set<String> dirs, String pkg) {
        String path = pkg.replace('.', '/');
        return dirs.stream().anyMatch(d -> d.equals(path) || d.endsWith("/" + path));
    }

    private static Optional<String> packageOf(SourceTree tree, String path) {
        return tree.read(path).map(PACKAGE::matcher).filter(Matcher::find).map(m -> m.group(1));
    }

    /** {@code ("x/y/common", "p/q/common")} -> {@code [x/y, p/q]}: the longest common suffix taken off. */
    static List<String> splitPrefix(String a, String b, String separatorRegex) {
        String sep = separatorRegex.equals("\\.") ? "." : separatorRegex;
        List<String> sa = new ArrayList<>(List.of(a.split(separatorRegex)));
        List<String> sb = new ArrayList<>(List.of(b.split(separatorRegex)));
        while (!sa.isEmpty() && !sb.isEmpty() && sa.getLast().equals(sb.getLast())) {
            sa.removeLast();
            sb.removeLast();
        }
        return List.of(String.join(sep, sa), String.join(sep, sb));
    }

    private static Set<String> directories(Set<String> paths) {
        Set<String> dirs = new HashSet<>();
        for (String p : paths) {
            for (int i = p.indexOf('/'); i >= 0; i = p.indexOf('/', i + 1)) {
                dirs.add(p.substring(0, i));
            }
        }
        return dirs;
    }
}
