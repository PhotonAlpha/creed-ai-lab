package com.creed.sync.lang3;

import org.junit.jupiter.api.Test;
import org.openrewrite.java.ChangePackage;
import org.openrewrite.java.JavaParser;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.java.Assertions.java;

class StringUtilsToStringsTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(new StringUtilsToStrings())
                .parser(JavaParser.fromJavaVersion().classpath("commons-lang3"));
    }

    @Test
    void caseSensitiveAndInsensitiveCallsMoveToStrings() {
        rewriteRun(java(
                """
                        import org.apache.commons.lang3.StringUtils;

                        class A {
                            boolean same(String a, String b) {
                                return StringUtils.equals(a, b) || StringUtils.equalsIgnoreCase(a, b);
                            }
                            boolean vip(String name) {
                                return StringUtils.startsWithIgnoreCase(name, "vip-") && !StringUtils.endsWith(name, "-old");
                            }
                            String clean(String s) {
                                return StringUtils.removeEnd(StringUtils.replace(s, "a", "b", 2), ".tmp");
                            }
                        }
                        """,
                """
                        import org.apache.commons.lang3.Strings;

                        class A {
                            boolean same(String a, String b) {
                                return Strings.CS.equals(a, b) || Strings.CI.equals(a, b);
                            }
                            boolean vip(String name) {
                                return Strings.CI.startsWith(name, "vip-") && !Strings.CS.endsWith(name, "-old");
                            }
                            String clean(String s) {
                                return Strings.CS.removeEnd(Strings.CS.replace(s, "a", "b", 2), ".tmp");
                            }
                        }
                        """));
    }

    @Test
    void varargsKeepEveryArgument() {
        rewriteRun(java(
                """
                        import org.apache.commons.lang3.StringUtils;

                        class A {
                            boolean known(String s) {
                                return StringUtils.equalsAnyIgnoreCase(s, "gold", "silver", "bronze");
                            }
                        }
                        """,
                """
                        import org.apache.commons.lang3.Strings;

                        class A {
                            boolean known(String s) {
                                return Strings.CI.equalsAny(s, "gold", "silver", "bronze");
                            }
                        }
                        """));
    }

    @Test
    void overloadsThatAreNotDeprecatedStayAndKeepTheImport() {
        rewriteRun(java(
                """
                        import org.apache.commons.lang3.StringUtils;

                        class A {
                            int at(String s) {
                                return StringUtils.indexOf(s, 'x') + StringUtils.indexOf(s, "yz", 1);
                            }
                            boolean blank(String s) {
                                return StringUtils.isBlank(s) || StringUtils.contains(s, ' ');
                            }
                        }
                        """,
                """
                        import org.apache.commons.lang3.StringUtils;
                        import org.apache.commons.lang3.Strings;

                        class A {
                            int at(String s) {
                                return StringUtils.indexOf(s, 'x') + Strings.CS.indexOf(s, "yz", 1);
                            }
                            boolean blank(String s) {
                                return StringUtils.isBlank(s) || StringUtils.contains(s, ' ');
                            }
                        }
                        """));
    }

    @Test
    void nothingToDoWithoutDeprecatedCalls() {
        rewriteRun(java(
                """
                        import org.apache.commons.lang3.StringUtils;

                        class A {
                            String tidy(String s) {
                                return StringUtils.trimToEmpty(s);
                            }
                        }
                        """));
    }

    /** What CommonsLang2To3 + this recipe do to lang 2 code in one run: String-typed signatures, and the
     * character-set containsAny(String, String) that has no Strings equivalent. */
    @Test
    void lang2CodeAfterChangePackageToo() {
        rewriteRun(spec -> spec.recipes(new ChangePackage("org.apache.commons.lang", "org.apache.commons.lang3", true),
                                new StringUtilsToStrings())
                        .parser(JavaParser.fromJavaVersion().classpath("commons-lang", "commons-lang3")),
                java(
                        """
                                import org.apache.commons.lang.StringUtils;

                                class A {
                                    boolean vip(String a, String b) {
                                        return StringUtils.equalsIgnoreCase(a, b) && StringUtils.containsAny(a, "xyz");
                                    }
                                }
                                """,
                        """
                                import org.apache.commons.lang3.StringUtils;
                                import org.apache.commons.lang3.Strings;

                                class A {
                                    boolean vip(String a, String b) {
                                        return Strings.CI.equals(a, b) && StringUtils.containsAny(a, "xyz");
                                    }
                                }
                                """));
    }
}
