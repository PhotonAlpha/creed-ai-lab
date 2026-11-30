package com.creed.sync.powermock;

import org.openrewrite.Cursor;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.Statement;
import org.openrewrite.java.tree.TypeUtils;

import java.util.Iterator;
import java.util.Set;
import java.util.Optional;

/** Shared lookups for the PowerMock follow-up recipes. */
final class MockedStatics {

    static final String MOCKED_STATIC = "org.mockito.MockedStatic";
    static final String POWER_MOCKITO = "org.powermock.api.mockito.PowerMockito";

    private MockedStatics() {
    }

    /** Statement kinds whose source ends in a block / nested statement, i.e. that are not followed by ';'. */
    private static final Set<Class<?>> NO_SEMICOLON = Set.of(J.Block.class, J.If.class, J.Try.class, J.ForLoop.class,
            J.ForEachLoop.class, J.WhileLoop.class, J.Switch.class, J.ClassDeclaration.class, J.MethodDeclaration.class,
            J.Synchronized.class, J.Label.class);

    /** A statement printed on its own, with the ';' that J.Block keeps outside of it. */
    static String source(Statement s, Cursor parent) {
        String text = s.printTrimmed(new Cursor(parent, s)).strip();
        return NO_SEMICOLON.contains(s.getClass()) ? text : text + ";";
    }

    /** {@code X.class} -> X's fully qualified name; anything else -> empty. */
    static Optional<String> classLiteral(Expression e) {
        if (e instanceof J.FieldAccess fa && "class".equals(fa.getSimpleName())) {
            JavaType.FullyQualified t = TypeUtils.asFullyQualified(fa.getTarget().getType());
            return Optional.ofNullable(t).map(JavaType.FullyQualified::getFullyQualifiedName);
        }
        return Optional.empty();
    }

    /**
     * The name of a {@code MockedStatic<X>} visible from the cursor: a local declared earlier in an enclosing block,
     * or a field of an enclosing class - what ReplacePowerMockito generates ({@code mockedIdGen}). Empty when there
     * is none: then X is not static-mocked here and nothing may be rewritten. Returned as the typed identifier: a
     * contextSensitive template that names the field in its source text leaves it without type information.
     */
    static Optional<J.Identifier> mockedStaticFor(Cursor cursor, String fqn) {
        for (Iterator<Cursor> it = cursor.getPathAsCursors(); it.hasNext(); ) {
            Object v = it.next().getValue();
            Iterable<Statement> statements = v instanceof J.Block b ? b.getStatements()
                    : v instanceof J.ClassDeclaration c ? c.getBody().getStatements() : null;
            if (statements == null) {
                continue;
            }
            for (Statement s : statements) {
                if (s instanceof J.VariableDeclarations vd && (isMockedStaticOf(vd.getType(), fqn) || declaredAs(vd, fqn))) {
                    // the declaration's own name: carries the type a template parameter needs
                    return Optional.of(vd.getVariables().get(0).getName());
                }
            }
        }
        return Optional.empty();
    }

    /**
     * The declaration reads {@code MockedStatic<X>} with X's simple name. Needed because the field ReplacePowerMockito
     * generates is typed by a template that does not know the project's classes: its type argument lacks X's package
     * (verified 2026-12-01 - the typed check alone found nothing in a real run, only in unit tests).
     */
    private static boolean declaredAs(J.VariableDeclarations vd, String fqn) {
        if (!(vd.getTypeExpression() instanceof J.ParameterizedType pt) || pt.getTypeParameters() == null
                || pt.getTypeParameters().size() != 1 || !(pt.getClazz() instanceof J.Identifier clazz)
                || !"MockedStatic".equals(clazz.getSimpleName())) {
            return false;
        }
        String simple = fqn.substring(fqn.lastIndexOf('.') + 1);
        return pt.getTypeParameters().get(0) instanceof J.Identifier arg && simple.equals(arg.getSimpleName());
    }

    private static boolean isMockedStaticOf(JavaType type, String fqn) {
        if (type instanceof JavaType.Parameterized p && TypeUtils.isOfClassType(p, MOCKED_STATIC)
                && p.getTypeParameters().size() == 1) {
            JavaType.FullyQualified arg = TypeUtils.asFullyQualified(p.getTypeParameters().get(0));
            return arg != null && fqn.equals(arg.getFullyQualifiedName());
        }
        return false;
    }
}
