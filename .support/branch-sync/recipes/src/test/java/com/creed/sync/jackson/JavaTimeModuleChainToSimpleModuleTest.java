package com.creed.sync.jackson;

import org.junit.jupiter.api.Test;
import org.openrewrite.java.JavaParser;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.java.Assertions.java;

class JavaTimeModuleChainToSimpleModuleTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(new JavaTimeModuleChainToSimpleModule())
                .parser(JavaParser.fromJavaVersion().classpath("jackson-databind", "jackson-core", "jackson-datatype-jsr310"));
    }

    /** ruoyi-vue-pro JsonUtils, the shape rewrite-jackson 1.29.0 breaks */
    @Test
    void aReceiverBecomesASimpleModule() {
        rewriteRun(java(
                """
                import com.fasterxml.jackson.databind.module.SimpleModule;
                import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
                import com.fasterxml.jackson.datatype.jsr310.ser.LocalDateTimeSerializer;
                import com.fasterxml.jackson.datatype.jsr310.deser.LocalDateTimeDeserializer;
                import java.time.LocalDateTime;

                class JsonUtils {
                    SimpleModule module() {
                        SimpleModule simpleModule = new JavaTimeModule()
                                .addSerializer(LocalDateTime.class, LocalDateTimeSerializer.INSTANCE)
                                .addDeserializer(LocalDateTime.class, LocalDateTimeDeserializer.INSTANCE);
                        return simpleModule;
                    }
                }
                """,
                """
                import com.fasterxml.jackson.databind.module.SimpleModule;
                import com.fasterxml.jackson.datatype.jsr310.ser.LocalDateTimeSerializer;
                import com.fasterxml.jackson.datatype.jsr310.deser.LocalDateTimeDeserializer;
                import java.time.LocalDateTime;

                class JsonUtils {
                    SimpleModule module() {
                        SimpleModule simpleModule = new SimpleModule()
                                .addSerializer(LocalDateTime.class, LocalDateTimeSerializer.INSTANCE)
                                .addDeserializer(LocalDateTime.class, LocalDateTimeDeserializer.INSTANCE);
                        return simpleModule;
                    }
                }
                """));
    }

    /** a module only registered is the upstream recipe's case: it removes it, correctly */
    @Test
    void aRegisteredModuleIsLeftAlone() {
        rewriteRun(java(
                """
                import com.fasterxml.jackson.databind.ObjectMapper;
                import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

                class Config {
                    ObjectMapper mapper() {
                        ObjectMapper m = new ObjectMapper();
                        m.registerModule(new JavaTimeModule());
                        JavaTimeModule held = new JavaTimeModule();
                        return m;
                    }
                }
                """));
    }
}
