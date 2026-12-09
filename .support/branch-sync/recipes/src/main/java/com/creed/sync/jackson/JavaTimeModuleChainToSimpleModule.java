package com.creed.sync.jackson;

import org.openrewrite.ExecutionContext;
import org.openrewrite.Preconditions;
import org.openrewrite.Recipe;
import org.openrewrite.TreeVisitor;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.JavaParser;
import org.openrewrite.java.JavaTemplate;
import org.openrewrite.java.search.UsesType;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.TypeUtils;

/**
 * {@code new JavaTimeModule().addSerializer(..).addDeserializer(..)} → {@code new SimpleModule().addSerializer(..)...},
 * on the Jackson 2 code, BEFORE {@code UpgradeJackson_2_3}.
 *
 * <p>rewrite-jackson 1.29.0 deletes {@code new JavaTimeModule()} (java.time is built into Jackson 3) and, when the module
 * is the receiver of a call chain, takes the chain with it: ruoyi-vue-pro's {@code JsonUtils} came out as
 * {@code SimpleModule m = addDeserializer(LocalDateTime.class, ..);} - the serializer registration and the receiver gone
 * (2026-12-09). Used as a receiver, JavaTimeModule is just a SimpleModule to hang (de)serializers on; Jackson 3 does
 * java.time itself, so a plain SimpleModule keeps every registration and means the same. A bare
 * {@code registerModule(new JavaTimeModule())} is left to the upstream recipe, which drops it correctly.
 */
public class JavaTimeModuleChainToSimpleModule extends Recipe {

    static final String JAVA_TIME_MODULE = "com.fasterxml.jackson.datatype.jsr310.JavaTimeModule";
    static final String SIMPLE_MODULE = "com.fasterxml.jackson.databind.module.SimpleModule";

    @Override
    public String getDisplayName() {
        return "`new JavaTimeModule().addSerializer(..)` chains → `new SimpleModule()`";
    }

    @Override
    public String getDescription() {
        return "Keeps the (de)serializers registered on a JavaTimeModule receiver, which rewrite-jackson 1.29.0 drops "
                + "together with the module.";
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return Preconditions.check(new UsesType<>(JAVA_TIME_MODULE, false), new JavaIsoVisitor<>() {
            // a stub is enough: the chain's methods are declared on SimpleModule already, only the constructor moves
            private final JavaTemplate simpleModule = JavaTemplate.builder("new SimpleModule()")
                    .imports(SIMPLE_MODULE)
                    .javaParser(JavaParser.fromJavaVersion().dependsOn(
                            "package com.fasterxml.jackson.databind.module; public class SimpleModule { public SimpleModule() {} }"))
                    .build();

            @Override
            public J.NewClass visitNewClass(J.NewClass newClass, ExecutionContext ctx) {
                J.NewClass nc = super.visitNewClass(newClass, ctx);
                if (nc.getBody() != null || !TypeUtils.isOfClassType(nc.getType(), JAVA_TIME_MODULE)
                        || !nc.getArguments().stream().allMatch(a -> a instanceof J.Empty)
                        || !(getCursor().getParentTreeCursor().getValue() instanceof J.MethodInvocation call)
                        || call.getSelect() != newClass) {
                    return nc;
                }
                maybeAddImport(SIMPLE_MODULE);
                maybeRemoveImport(JAVA_TIME_MODULE);
                return simpleModule.apply(getCursor(), nc.getCoordinates().replace());
            }
        });
    }
}
