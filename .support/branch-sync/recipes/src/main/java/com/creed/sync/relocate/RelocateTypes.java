package com.creed.sync.relocate;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Option;
import org.openrewrite.Recipe;
import org.openrewrite.Tree;
import org.openrewrite.TreeVisitor;
import org.openrewrite.java.ChangePackage;
import org.openrewrite.java.ChangeType;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.JavaVisitor;
import org.openrewrite.java.tree.TypeTree;
import org.openrewrite.java.tree.TypeUtils;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.java.tree.JavaType;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Applies a generated relocation table (recipes/gen-relocations.sh) - hundreds of moved types / packages - in ONE pass.
 *
 * <p>The same table as declarative {@code ChangeType} / {@code ChangePackage} steps (609 of them for Boot 3.5 -> 4.1)
 * ran each step over every source file: on ruoyi-vue-pro the rewrite went from 4 min to more than 20 and was stopped
 * (2026-12-09). Here each Java file is looked at once: the types it uses are matched against the table, and only the
 * hits run the stock {@link ChangeType} / {@link ChangePackage} visitors - which do the real work, imports included.
 *
 * <p>Table format, one per line, tab-separated: {@code type <old FQN> <new FQN>} or {@code package <old> <new>}
 * (not recursive). {@code #} starts a comment.
 */
public class RelocateTypes extends Recipe {

    @Option(displayName = "Table", description = "Classpath resource holding the relocation table.",
            example = "META-INF/creed-sync/boot4-relocations.tsv")
    private final String table;

    @JsonCreator
    public RelocateTypes(@JsonProperty("table") String table) {
        this.table = table;
    }

    public String getTable() {
        return table;
    }

    @Override
    public String getDisplayName() {
        return "Relocate types from a generated table";
    }

    @Override
    public String getDescription() {
        return "One pass per file: only the table entries a file actually uses run ChangeType / ChangePackage.";
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        Map<String, String> types = new LinkedHashMap<>();
        Map<String, String> packages = new LinkedHashMap<>();
        load(table, types, packages);
        return new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public boolean isAcceptable(org.openrewrite.SourceFile sourceFile, ExecutionContext ctx) {
                return sourceFile instanceof JavaSourceFile;
            }

            @Override
            public Tree visit(Tree tree, ExecutionContext ctx) {
                if (!(tree instanceof JavaSourceFile source)) {
                    return tree;
                }
                // sorted: the same file always gets its changes in the same order (deterministic output)
                TreeSet<String> used = new TreeSet<>();
                for (JavaType t : source.getTypesInUse().getTypesInUse()) {
                    if (t instanceof JavaType.FullyQualified fq) {
                        used.add(topLevel(fq.getFullyQualifiedName()));
                    }
                }
                for (J.Import i : source.getImports()) {
                    used.add(topLevel(i.getTypeName())); // also unresolved imports (types missing on the classpath)
                }
                Tree result = source;
                TreeSet<String> movedPackages = new TreeSet<>();
                for (String name : used) {
                    String to = types.get(name);
                    if (to != null) {
                        result = new ChangeType(name, to, true).getVisitor().visit(result, ctx);
                        if (declares((JavaSourceFile) result, simpleName(to))) {
                            result = new QualifyClashingType(to).visitNonNull(result, ctx);
                        }
                        continue;
                    }
                    int dot = name.lastIndexOf('.');
                    if (dot > 0 && packages.containsKey(name.substring(0, dot))) {
                        movedPackages.add(name.substring(0, dot));
                    }
                }
                for (String p : movedPackages) {
                    result = new ChangePackage(p, packages.get(p), false).getVisitor().visit(result, ctx);
                }
                return result;
            }
        };
    }

    private static String simpleName(String fqn) {
        return fqn.substring(fqn.lastIndexOf('.') + 1);
    }

    /** a class of that simple name declared in the file, at any depth */
    private static boolean declares(JavaSourceFile source, String simpleName) {
        return new JavaIsoVisitor<AtomicBoolean>() {
            @Override
            public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration c, AtomicBoolean found) {
                if (c.getSimpleName().equals(simpleName)) {
                    found.set(true);
                }
                return super.visitClassDeclaration(c, found);
            }
        }.reduce(source, new AtomicBoolean()).get();
    }

    /**
     * ChangeType (rewrite-java 8.90.2) imports the new type even when the file declares a class of the same simple
     * name: ruoyi's {@code class NumberSerializer extends com.fasterxml...ser.std.NumberSerializer} became
     * {@code import tools.jackson.databind.ser.jdk.NumberSerializer; class NumberSerializer extends NumberSerializer} -
     * "already defined in this compilation unit", and javac then stops before Lombok runs (a page of missing getters).
     * Drop that import and spell the type out where it is used, as the original did.
     */
    private static final class QualifyClashingType extends JavaVisitor<ExecutionContext> {
        private final String fqn;

        QualifyClashingType(String fqn) {
            this.fqn = fqn;
        }

        @Override
        public J visitImport(J.Import i, ExecutionContext ctx) {
            return !i.isStatic() && fqn.equals(i.getTypeName()) ? null : i;
        }

        @Override
        public J visitIdentifier(J.Identifier id, ExecutionContext ctx) {
            Object parent = getCursor().getParentTreeCursor().getValue();
            boolean declarationName = parent instanceof J.ClassDeclaration c && c.getName() == id;
            if (declarationName || parent instanceof J.FieldAccess || parent instanceof J.Import
                    || !id.getSimpleName().equals(simpleName(fqn)) || !TypeUtils.isOfClassType(id.getType(), fqn)) {
                return id;
            }
            return TypeTree.build(fqn).withType(id.getType()).withPrefix(id.getPrefix());
        }
    }

    private static String topLevel(String fqn) {
        int dollar = fqn.indexOf('$');
        return dollar < 0 ? fqn : fqn.substring(0, dollar);
    }

    private static void load(String resource, Map<String, String> types, Map<String, String> packages) {
        InputStream in = RelocateTypes.class.getClassLoader().getResourceAsStream(resource);
        if (in == null) {
            throw new IllegalArgumentException("relocation table not on the recipe classpath: " + resource);
        }
        try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                String[] f = line.split("\t");
                if (f.length != 3) {
                    throw new IllegalArgumentException(resource + ": bad line: " + line);
                }
                ("package".equals(f[0]) ? packages : types).put(f[1], f[2]);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
