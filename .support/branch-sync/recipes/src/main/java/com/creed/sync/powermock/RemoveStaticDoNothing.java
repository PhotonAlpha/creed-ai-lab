package com.creed.sync.powermock;

import org.openrewrite.Cursor;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Recipe;
import org.openrewrite.TreeVisitor;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.Statement;

import java.util.List;
import java.util.Optional;

/**
 * Deletes {@code doNothing().when(X.class, "voidMethod")} where X has a {@code MockedStatic<X>} in scope.
 *
 * <p>PowerMock needed it to silence a static void method; under {@code Mockito.mockStatic(X.class)} every static void
 * method of X already does nothing. ReplacePowerMockito (rewrite-testing-frameworks 3.44.0) rewrites it to
 * {@code Mockito.doNothing().when(X.class, "reset")}, which does not exist in Mockito - a compile error. Matched by
 * shape (a {@code when(X.class, "name", ..)} on a {@code doNothing()}), so it works before or after that rewrite.
 * {@code doReturn(..)/doThrow(..).when(X.class, "m")} are NOT touched: without the method's arguments there is no
 * faithful {@code mockedX.when(() -> X.m(..))}; they stay as compile errors for a person.
 */
public class RemoveStaticDoNothing extends Recipe {

    @Override
    public String getDisplayName() {
        return "Remove PowerMock `doNothing().when(X.class, \"m\")` under `mockStatic(X)`";
    }

    @Override
    public String getDescription() {
        return "A static void method of a class mocked with `Mockito.mockStatic` already does nothing.";
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return new JavaIsoVisitor<>() {
            @Override
            public J.Block visitBlock(J.Block block, ExecutionContext ctx) {
                J.Block b = super.visitBlock(block, ctx);
                List<Statement> kept = b.getStatements().stream().filter(s -> !silencesStaticVoid(s, b)).toList();
                if (kept.size() == b.getStatements().size()) {
                    return b;
                }
                maybeRemoveImport(MockedStatics.POWER_MOCKITO);
                return b.withStatements(kept);
            }

            private boolean silencesStaticVoid(Statement s, J.Block block) {
                if (!(s instanceof J.MethodInvocation when) || !"when".equals(when.getSimpleName())
                        || when.getArguments().size() < 2
                        || !(when.getArguments().get(1) instanceof J.Literal l) || !(l.getValue() instanceof String)
                        || !(when.getSelect() instanceof J.MethodInvocation stub)
                        || !"doNothing".equals(stub.getSimpleName())) {
                    return false;
                }
                Optional<String> clazz = MockedStatics.classLiteral(when.getArguments().get(0));
                return clazz.isPresent() && MockedStatics.mockedStaticFor(
                        new Cursor(new Cursor(getCursor().getParentOrThrow(), block), s), clazz.get()).isPresent();
            }
        };
    }
}
