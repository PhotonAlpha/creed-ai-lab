package com.creed.sync.powermock;

import org.openrewrite.Cursor;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Recipe;
import org.openrewrite.TreeVisitor;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.JavaParser;
import org.openrewrite.java.JavaTemplate;
import org.openrewrite.java.MethodMatcher;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.Space;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.Statement;
import org.openrewrite.java.tree.TypeUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * The common PowerMock constructor mock - a mock built first, stubbed, then handed to {@code whenNew}:
 *
 * <pre>
 * Clock clock = mock(Clock.class);
 * when(clock.now()).thenReturn("t");
 * PowerMockito.whenNew(Clock.class).withNoArguments().thenReturn(clock);
 * ...act / assert...
 * </pre>
 * becomes
 * <pre>
 * try (var clockConstruction = Mockito.mockConstruction(Clock.class, (clock, context) -&gt; when(clock.now()).thenReturn("t"))) {
 *                                                                        (several stubs: a block lambda)
 *     ...act / assert...        (later uses of clock -&gt; clockConstruction.constructed().get(0))
 * }
 * </pre>
 *
 * <p>Runs BEFORE ReplacePowerMockito: rewrite-testing-frameworks 3.44.0's PowerMockitoWhenNewToMockito wraps the test in
 * {@code mockConstruction(Clock.class)} but deletes {@code Clock clock = mock(..)} and leaves the stubbing on the now
 * undeclared {@code clock} (2026-12-01, tmp/powermock-poc) - a compile error. Only the shape above, with the mock a
 * local of the same block; anything else is left for the upstream recipe. {@code withArguments(..)} loses its argument
 * filter: {@code mockConstruction} intercepts every construction of the class inside the try.
 */
public class WhenNewWithPrebuiltMock extends Recipe {

    private static final MethodMatcher WHEN_NEW = new MethodMatcher(MockedStatics.POWER_MOCKITO + " whenNew(java.lang.Class)");
    private static final Set<String> ARGUMENT_STEPS = Set.of("withNoArguments", "withAnyArguments", "withArguments");

    @Override
    public String getDisplayName() {
        return "PowerMock `whenNew(..).thenReturn(prebuiltMock)` to `Mockito.mockConstruction` with an initializer";
    }

    @Override
    public String getDescription() {
        return "Moves the stubbing of the prebuilt mock into the `mockConstruction` initializer and wraps the rest of "
                + "the block in try-with-resources.";
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return new JavaIsoVisitor<>() {
            @Override
            public J.Block visitBlock(J.Block block, ExecutionContext ctx) {
                J.Block b = super.visitBlock(block, ctx);
                List<Statement> s = b.getStatements();
                for (int k = 0; k < s.size(); k++) {
                    Optional<WhenNew> wn = whenNew(s.get(k));
                    if (wn.isEmpty()) {
                        continue;
                    }
                    int d = declarationOf(s, k, wn.get());
                    if (d < 0) {
                        continue;
                    }
                    return rewrite(b, d, k, wn.get(), ctx);
                }
                return b;
            }

            /*
             * Structural, not re-parsed: the template only builds the skeleton; the stubbing and the rest of the block go
             * in as the original LST. Printing them and parsing them in a template loses every type the template's own
             * classpath (Mockito only) does not know - the project's classes, like Clock.
             */
            private J.Block rewrite(J.Block b, int d, int k, WhenNew wn, ExecutionContext ctx) {
                List<Statement> s = b.getStatements();
                Cursor blockCursor = new Cursor(getCursor().getParentOrThrow(), b);
                String mock = wn.mock();
                String construction = mock + "Construction";
                List<Statement> stays = new ArrayList<>(s.subList(0, d));
                List<Statement> stubs = new ArrayList<>();
                for (Statement between : s.subList(d + 1, k)) {
                    if (references(between, mock)) {
                        stubs.add(between);
                    } else {
                        stays.add(between);
                    }
                }
                List<Statement> rest = s.subList(k + 1, s.size()).stream()
                        .map(st -> renamed(st, mock, construction + ".constructed().get(0)"))
                        .collect(Collectors.toList());
                // blank lines between the moved statements stay; none right after the try's "{"
                if (!rest.isEmpty()) {
                    rest.set(0, rest.get(0).withPrefix(Space.format("\n")));
                }

                Statement whenNewStatement = s.get(k);
                J.Try skeleton = JavaTemplate.builder(
                                "try (var #{} = Mockito.mockConstruction(#{any(java.lang.Class)}, (#{}, context) -> {})) {}")
                        .contextSensitive()   // a context-free template cannot replace a statement with a try (generates 0)
                        .imports("org.mockito.Mockito", "org.mockito.MockedConstruction")
                        .javaParser(JavaParser.fromJavaVersion().classpath("mockito-core"))
                        .build()
                        .apply(new Cursor(blockCursor, whenNewStatement), whenNewStatement.getCoordinates().replace(),
                                construction, wn.literal().withPrefix(Space.EMPTY), mock);

                J.Try.Resource resource = skeleton.getResources().get(0);
                J.VariableDeclarations declaration = (J.VariableDeclarations) resource.getVariableDeclarations();
                J.VariableDeclarations.NamedVariable variable = declaration.getVariables().get(0);
                J.MethodInvocation mockConstruction = (J.MethodInvocation) variable.getInitializer();
                J.Lambda initializer = (J.Lambda) mockConstruction.getArguments().get(1);
                // one stubbing call -> an expression lambda; else a block lambda with the stubbing as it was
                J.Lambda filled = stubs.size() == 1 && stubs.get(0) instanceof J.MethodInvocation single
                        ? initializer.withBody(single.withPrefix(Space.SINGLE_SPACE))
                        : initializer.withBody(((J.Block) initializer.getBody()).withStatements(stubs));
                List<org.openrewrite.java.tree.Expression> args = stubs.isEmpty()
                        ? List.of(mockConstruction.getArguments().get(0))
                        : List.of(mockConstruction.getArguments().get(0), filled);
                J.Try built = skeleton
                        .withResources(List.of(resource.withVariableDeclarations(declaration.withVariables(List.of(
                                variable.withInitializer(mockConstruction.withArguments(args)))))))
                        .withBody(skeleton.getBody().withStatements(rest));
                stays.add(built);
                maybeAddImport("org.mockito.Mockito");
                maybeRemoveImport(MockedStatics.POWER_MOCKITO);
                J.Block out = b.withStatements(stays);
                return autoFormat(out, ctx, getCursor().getParentOrThrow());
            }
        };
    }

    /** {@code PowerMockito.whenNew(C.class).withXxx(..).thenReturn(localVariable)} */
    private static Optional<WhenNew> whenNew(Statement s) {
        if (!(s instanceof J.MethodInvocation thenReturn) || !"thenReturn".equals(thenReturn.getSimpleName())
                || thenReturn.getArguments().size() != 1
                || !(thenReturn.getArguments().get(0) instanceof J.Identifier mock)
                || !(thenReturn.getSelect() instanceof J.MethodInvocation args)
                || !ARGUMENT_STEPS.contains(args.getSimpleName())
                || !(args.getSelect() instanceof J.MethodInvocation whenNew) || !WHEN_NEW.matches(whenNew)) {
            return Optional.empty();
        }
        Expression literal = whenNew.getArguments().get(0);
        Optional<String> fqn = MockedStatics.classLiteral(literal);
        JavaType.FullyQualified t = literal instanceof J.FieldAccess fa ? TypeUtils.asFullyQualified(fa.getTarget().getType()) : null;
        return fqn.filter(x -> t != null)
                .map(x -> new WhenNew(mock.getSimpleName(), x, (J.FieldAccess) literal));
    }

    /** index of {@code C mock = mock(C.class)} / {@code PowerMockito.mock(C.class)} before k, or -1 */
    private static int declarationOf(List<Statement> s, int k, WhenNew wn) {
        for (int d = k - 1; d >= 0; d--) {
            if (s.get(d) instanceof J.VariableDeclarations vd && vd.getVariables().size() == 1
                    && wn.mock().equals(vd.getVariables().get(0).getSimpleName())) {
                Expression init = vd.getVariables().get(0).getInitializer();
                return init instanceof J.MethodInvocation m && "mock".equals(m.getSimpleName())
                        && !m.getArguments().isEmpty()
                        && MockedStatics.classLiteral(m.getArguments().get(0)).filter(wn.fqn()::equals).isPresent()
                        ? d : -1;
            }
        }
        return -1;
    }

    private static boolean references(Statement s, String name) {
        AtomicBoolean found = new AtomicBoolean();
        new JavaIsoVisitor<AtomicBoolean>() {
            @Override
            public J.Identifier visitIdentifier(J.Identifier id, AtomicBoolean f) {
                if (name.equals(id.getSimpleName()) && id.getFieldType() != null) {
                    f.set(true);
                }
                return id;
            }
        }.visit(s, found);
        return found.get();
    }

    /** every use of the local {@code name} replaced by {@code replacement} (printed verbatim, re-parsed by the template) */
    private static Statement renamed(Statement s, String name, String replacement) {
        return (Statement) new JavaIsoVisitor<Integer>() {
            @Override
            public J.Identifier visitIdentifier(J.Identifier id, Integer p) {
                // keeps the mock's type (later recipes see a Clock), drops the variable it no longer names
                return name.equals(id.getSimpleName()) && id.getFieldType() != null
                        ? id.withSimpleName(replacement).withFieldType(null) : id;
            }
        }.visitNonNull(s, 0);
    }

    record WhenNew(String mock, String fqn, J.FieldAccess literal) {
    }
}
