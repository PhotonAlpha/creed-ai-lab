package com.creed.sync.relocate;

import org.junit.jupiter.api.Test;
import org.openrewrite.Recipe;
import org.openrewrite.config.Environment;
import org.openrewrite.java.JavaParser;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.java.Assertions.java;

class RelocateTypesTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(new RelocateTypes("relocate/test.tsv"))
                .parser(JavaParser.fromJavaVersion().dependsOn(
                        "package old.api; public interface Customizer { void customize(); }",
                        "package old.props; public class RedisProps { }",
                        "package old.props; public class CacheProps { }",
                        "package old.ser; public class NumberSerializer { }"));
    }

    @Test
    void movesATypeAndAWholePackage() {
        rewriteRun(java(
                """
                import old.api.Customizer;
                import old.props.CacheProps;
                import old.props.RedisProps;

                class Config {
                    Customizer customizer(RedisProps redis, CacheProps cache) {
                        return () -> { };
                    }
                }
                """,
                """
                import moved.api.Customizer;
                import moved.props.CacheProps;
                import moved.props.RedisProps;

                class Config {
                    Customizer customizer(RedisProps redis, CacheProps cache) {
                        return () -> { };
                    }
                }
                """));
    }

    /** ruoyi's NumberSerializer: a class named like the type it extends keeps that type fully qualified */
    @Test
    void aClassNamedLikeTheMovedTypeKeepsItQualified() {
        rewriteRun(java(
                """
                package app;

                public class NumberSerializer extends old.ser.NumberSerializer {
                }
                """,
                """
                package app;

                public class NumberSerializer extends moved.ser.NumberSerializer {
                }
                """));
    }

    /** the way the rewrite plugin gets it: a YAML step in META-INF/rewrite, options bound by parameter name */
    @Test
    void theGeneratedRecipesLoadFromYamlWithTheirTable() {
        Recipe boot = Environment.builder().scanRuntimeClasspath().build()
                .activateRecipes("com.creed.sync.generated.Boot4Relocations", "com.creed.sync.generated.Jackson3Relocations");
        assertThat(boot.validateAll()).allMatch(v -> v.isValid(), "every option bound");
    }

    @Test
    void aFileUsingNoneOfThemIsUntouched() {
        rewriteRun(java(
                """
                import java.util.List;

                class Other {
                    List<String> names;
                }
                """));
    }
}
