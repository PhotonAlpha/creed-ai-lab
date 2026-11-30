package com.creed.sync.lang3;

import org.openrewrite.ExecutionContext;
import org.openrewrite.Preconditions;
import org.openrewrite.Recipe;
import org.openrewrite.TreeVisitor;
import org.openrewrite.java.JavaParser;
import org.openrewrite.java.JavaTemplate;
import org.openrewrite.java.JavaVisitor;
import org.openrewrite.java.MethodMatcher;
import org.openrewrite.java.search.UsesMethod;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * commons-lang3 3.18 deprecated the case-(in)sensitive {@code StringUtils} methods in favour of {@code Strings.CS} /
 * {@code Strings.CI}: {@code StringUtils.equalsIgnoreCase(a, b)} is now {@code Strings.CI.equals(a, b)}. Boot 3.5
 * manages lang3 3.17.0, Boot 4.1 3.20.0, so the JDK21 branch would compile every such call with a deprecation warning.
 *
 * <p>Not declarative because a static call becomes an instance call on a constant - no ChangeMethodTargetToStatic /
 * ChangeMethodName combination writes {@code Strings.CS.x(..)}. rewrite-apache 2.30.0 has no recipe for it.
 *
 * <p>Matched by exact signature: the overloads that stay (e.g. {@code contains(CharSequence, int)},
 * {@code indexOf(CharSequence, int)}, {@code remove(String, char)}, {@code compare(String, String, boolean)}) are not
 * deprecated and are left alone. The list is the diff of the deprecated members of 3.17.0 vs 3.20.0 (by reflection,
 * 2026-12-01), restricted to the ones with a {@code Strings} replacement.
 *
 * <p>Each signature is also matched with every {@code CharSequence} written as {@code String}: code coming from
 * commons-lang 2 ({@code org.apache.commons.lang}, String parameters) keeps its old parameter types after
 * ChangePackage moved it to lang3 in the same run. Exact, never {@code (..)}: lang 2's
 * {@code containsAny(String, String)} means "any of these CHARACTERS" and must stay as it is.
 */
public class StringUtilsToStrings extends Recipe {

    private static final String STRING_UTILS = "org.apache.commons.lang3.StringUtils";
    private static final String STRINGS = "org.apache.commons.lang3.Strings";
    private static final String CS = "java.lang.CharSequence";
    private static final String S = "java.lang.String";

    /** One deprecated signature and where it moved: {@code Strings.<constant>.<method>}. */
    record Move(MethodMatcher matcher, String constant, String method) {
    }

    private static List<Move> move(String name, String params, String constant, String method) {
        Move lang3 = new Move(new MethodMatcher(STRING_UTILS + " " + name + "(" + params + ")"), constant, method);
        if (!params.contains(CS)) {
            return List.of(lang3);
        }
        Move fromLang2 = new Move(new MethodMatcher(STRING_UTILS + " " + name + "(" + params.replace(CS, S) + ")"),
                constant, method);
        return List.of(lang3, fromLang2);
    }

    static final List<Move> MOVES = Stream.of(
            move("equals", CS + ", " + CS, "CS", "equals"),
            move("equalsIgnoreCase", CS + ", " + CS, "CI", "equals"),
            move("equalsAny", CS + ", " + CS + "[]", "CS", "equalsAny"),
            move("equalsAnyIgnoreCase", CS + ", " + CS + "[]", "CI", "equalsAny"),
            move("compare", S + ", " + S, "CS", "compare"),
            move("compareIgnoreCase", S + ", " + S, "CI", "compare"),
            move("startsWith", CS + ", " + CS, "CS", "startsWith"),
            move("startsWithIgnoreCase", CS + ", " + CS, "CI", "startsWith"),
            move("startsWithAny", CS + ", " + CS + "[]", "CS", "startsWithAny"),
            move("endsWith", CS + ", " + CS, "CS", "endsWith"),
            move("endsWithIgnoreCase", CS + ", " + CS, "CI", "endsWith"),
            move("endsWithAny", CS + ", " + CS + "[]", "CS", "endsWithAny"),
            move("contains", CS + ", " + CS, "CS", "contains"),
            move("containsIgnoreCase", CS + ", " + CS, "CI", "contains"),
            move("containsAny", CS + ", " + CS + "[]", "CS", "containsAny"),
            move("containsAnyIgnoreCase", CS + ", " + CS + "[]", "CI", "containsAny"),
            move("indexOf", CS + ", " + CS, "CS", "indexOf"),
            move("indexOf", CS + ", " + CS + ", int", "CS", "indexOf"),
            move("indexOfIgnoreCase", CS + ", " + CS, "CI", "indexOf"),
            move("indexOfIgnoreCase", CS + ", " + CS + ", int", "CI", "indexOf"),
            move("lastIndexOf", CS + ", " + CS, "CS", "lastIndexOf"),
            move("lastIndexOf", CS + ", " + CS + ", int", "CS", "lastIndexOf"),
            move("lastIndexOfIgnoreCase", CS + ", " + CS, "CI", "lastIndexOf"),
            move("lastIndexOfIgnoreCase", CS + ", " + CS + ", int", "CI", "lastIndexOf"),
            move("remove", S + ", " + S, "CS", "remove"),
            move("removeIgnoreCase", S + ", " + S, "CI", "remove"),
            move("removeStart", S + ", " + S, "CS", "removeStart"),
            move("removeStartIgnoreCase", S + ", " + S, "CI", "removeStart"),
            move("removeEnd", S + ", " + S, "CS", "removeEnd"),
            move("removeEndIgnoreCase", S + ", " + S, "CI", "removeEnd"),
            move("replace", S + ", " + S + ", " + S, "CS", "replace"),
            move("replace", S + ", " + S + ", " + S + ", int", "CS", "replace"),
            move("replaceIgnoreCase", S + ", " + S + ", " + S, "CI", "replace"),
            move("replaceIgnoreCase", S + ", " + S + ", " + S + ", int", "CI", "replace"),
            move("replaceOnce", S + ", " + S + ", " + S, "CS", "replaceOnce"),
            move("replaceOnceIgnoreCase", S + ", " + S + ", " + S, "CI", "replaceOnce"),
            move("appendIfMissing", S + ", " + CS + ", " + CS + "[]", "CS", "appendIfMissing"),
            move("appendIfMissingIgnoreCase", S + ", " + CS + ", " + CS + "[]", "CI", "appendIfMissing"),
            move("prependIfMissing", S + ", " + CS + ", " + CS + "[]", "CS", "prependIfMissing"),
            move("prependIfMissingIgnoreCase", S + ", " + CS + ", " + CS + "[]", "CI", "prependIfMissing"))
            .flatMap(List::stream)
            .toList();

    @Override
    public String getDisplayName() {
        return "Deprecated `StringUtils` case methods to `Strings.CS` / `Strings.CI`";
    }

    @Override
    public String getDescription() {
        return "commons-lang3 3.18+ deprecates e.g. `StringUtils.equalsIgnoreCase(a, b)`; "
                + "the replacement is `Strings.CI.equals(a, b)`.";
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return Preconditions.check(new UsesMethod<>(STRING_UTILS + " *(..)"), new JavaVisitor<>() {
            @Override
            public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                J.MethodInvocation m = (J.MethodInvocation) super.visitMethodInvocation(method, ctx);
                for (Move move : MOVES) {
                    if (move.matcher().matches(m)) {
                        return replace(m, move, ctx);
                    }
                }
                return m;
            }

            private J replace(J.MethodInvocation m, Move move, ExecutionContext ctx) {
                List<Expression> args = m.getArguments();
                String code = "Strings." + move.constant() + "." + move.method() + "("
                        + args.stream().map(a -> "#{any()}").collect(Collectors.joining(", ")) + ")";
                maybeAddImport(STRINGS);
                maybeRemoveImport(STRING_UTILS);
                return JavaTemplate.builder(code)
                        .imports(STRINGS)
                        .javaParser(JavaParser.fromJavaVersion().classpath("commons-lang3"))
                        .build()
                        .apply(getCursor(), m.getCoordinates().replace(), args.toArray());
            }
        });
    }
}
