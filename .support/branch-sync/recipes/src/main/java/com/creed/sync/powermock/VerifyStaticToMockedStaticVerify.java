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
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.Space;
import org.openrewrite.java.tree.Statement;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * {@code PowerMockito.verifyStatic(X.class[, mode]); X.m(args);} -> {@code mockedX.verify(() -> X.m(args)[, mode]);}
 *
 * <p>rewrite-testing-frameworks 3.44.0's ReplacePowerMockito turns {@code mockStatic(X.class)} into a
 * {@code MockedStatic<X> mockedX} but leaves every {@code verifyStatic} as it was - and removes the PowerMock
 * dependency, so the test no longer compiles (2026-12-01, tmp/powermock-poc). Runs AFTER ReplacePowerMockito: the
 * {@code MockedStatic<X>} it created is what {@code verify} is called on. A pair with no such variable in scope, or
 * whose second statement is not a static call on X, is left alone (it still fails to compile, visibly).
 */
public class VerifyStaticToMockedStaticVerify extends Recipe {

    private static final MethodMatcher VERIFY_STATIC =
            new MethodMatcher(MockedStatics.POWER_MOCKITO + " verifyStatic(java.lang.Class, ..)");

    @Override
    public String getDisplayName() {
        return "PowerMock `verifyStatic` + call to `MockedStatic.verify(() -> call)`";
    }

    @Override
    public String getDescription() {
        return "Rewrites the two-statement PowerMock static verification into Mockito's `MockedStatic.verify`, "
                + "keeping a verification mode such as `times(2)`.";
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return new JavaIsoVisitor<>() {
            @Override
            public J.Block visitBlock(J.Block block, ExecutionContext ctx) {
                J.Block b = super.visitBlock(block, ctx);
                List<Statement> in = b.getStatements();
                List<Statement> out = new ArrayList<>(in.size());
                boolean changed = false;
                for (int i = 0; i < in.size(); i++) {
                    Statement s = in.get(i);
                    if (i + 1 < in.size() && s instanceof J.MethodInvocation verify && VERIFY_STATIC.matches(verify)
                            && in.get(i + 1) instanceof J.MethodInvocation call) {
                        Optional<Statement> replaced = rewrite(verify, call, b);
                        if (replaced.isPresent()) {
                            out.add(replaced.get());
                            i++;
                            changed = true;
                            continue;
                        }
                    }
                    out.add(s);
                }
                if (!changed) {
                    return b;
                }
                maybeRemoveImport(MockedStatics.POWER_MOCKITO);
                return b.withStatements(out);
            }

            private Optional<Statement> rewrite(J.MethodInvocation verify, J.MethodInvocation call, J.Block block) {
                Optional<String> clazz = MockedStatics.classLiteral(verify.getArguments().get(0));
                JavaType.Method type = call.getMethodType();
                if (clazz.isEmpty() || type == null || !type.hasFlags(org.openrewrite.java.tree.Flag.Static)
                        || !clazz.get().equals(type.getDeclaringType().getFullyQualifiedName())) {
                    return Optional.empty();
                }
                Cursor at = new Cursor(new Cursor(getCursor().getParentOrThrow(), block), call);
                Optional<J.Identifier> mocked = MockedStatics.mockedStaticFor(at, clazz.get());
                if (mocked.isEmpty()) {
                    return Optional.empty();
                }
                List<Expression> args = verify.getArguments();
                boolean withMode = args.size() == 2;
                J.Identifier target = mocked.get().withPrefix(Space.EMPTY);
                String code = "#{any(org.mockito.MockedStatic)}.verify(() -> #{any()}"
                        + (withMode ? ", #{any(org.mockito.verification.VerificationMode)}" : "") + ")";
                Object[] params = withMode ? new Object[]{target, call.withPrefix(Space.EMPTY), args.get(1)}
                        : new Object[]{target, call.withPrefix(Space.EMPTY)};
                J.MethodInvocation v = JavaTemplate.builder(code)
                        .javaParser(JavaParser.fromJavaVersion().classpath("mockito-core"))
                        .build()
                        .apply(at, call.getCoordinates().replace(), params);
                return Optional.of(v.withPrefix(verify.getPrefix()));
            }
        };
    }
}
