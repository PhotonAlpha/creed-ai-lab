package com.creed.sync.powermock;

import org.junit.jupiter.api.Test;
import org.openrewrite.java.JavaParser;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.SourceSpecs;

import static org.openrewrite.java.Assertions.java;

/** The three gaps ReplacePowerMockito (rewrite-testing-frameworks 3.44.0) leaves, each with its leave-alone case. */
class PowerMockFollowUpTest implements RewriteTest {

    private static final SourceSpecs ID_GEN = java("""
            package demo;
            public final class IdGen {
                public static String next(String p) { return p; }
                public static void reset() { }
            }
            """);
    private static final SourceSpecs CLOCK = java("""
            package demo;
            public class Clock {
                public String now() { return "real"; }
            }
            """);

    @Override
    public void defaults(RecipeSpec spec) {
        spec.parser(JavaParser.fromJavaVersion().classpath("mockito-core", "powermock-api-mockito2", "powermock-core",
                "powermock-api-support", "junit"));
    }

    // ------------------------------------------------------------------ verifyStatic

    @Test
    void verifyStaticBecomesMockedStaticVerify() {
        rewriteRun(spec -> spec.recipe(new VerifyStaticToMockedStaticVerify()), ID_GEN, java(
                """
                        package demo;

                        import org.mockito.MockedStatic;
                        import org.mockito.Mockito;
                        import org.powermock.api.mockito.PowerMockito;

                        class T {
                            private MockedStatic<IdGen> mockedIdGen;

                            void once() {
                                IdGen.next("a");
                                PowerMockito.verifyStatic(IdGen.class);
                                IdGen.next("ord");
                            }

                            void twice() {
                                PowerMockito.verifyStatic(IdGen.class, Mockito.times(2));
                                IdGen.next("ord");
                            }
                        }
                        """,
                """
                        package demo;

                        import org.mockito.MockedStatic;
                        import org.mockito.Mockito;

                        class T {
                            private MockedStatic<IdGen> mockedIdGen;

                            void once() {
                                IdGen.next("a");
                                mockedIdGen.verify(() -> IdGen.next("ord"));
                            }

                            void twice() {
                                mockedIdGen.verify(() -> IdGen.next("ord"), Mockito.times(2));
                            }
                        }
                        """));
    }

    @Test
    void verifyStaticWithoutAMockedStaticIsLeftAlone() {
        rewriteRun(spec -> spec.recipe(new VerifyStaticToMockedStaticVerify()), ID_GEN, java(
                """
                        package demo;

                        import org.powermock.api.mockito.PowerMockito;

                        class T {
                            void once() {
                                PowerMockito.verifyStatic(IdGen.class);
                                IdGen.next("ord");
                            }
                        }
                        """));
    }

    // ------------------------------------------------------------------ doNothing on a static void

    @Test
    void doNothingOnAMockedStaticVoidIsRemoved() {
        rewriteRun(spec -> spec.recipe(new RemoveStaticDoNothing()), ID_GEN, java(
                """
                        package demo;

                        import org.mockito.MockedStatic;
                        import org.powermock.api.mockito.PowerMockito;

                        class T {
                            private MockedStatic<IdGen> mockedIdGen;

                            void test() throws Exception {
                                PowerMockito.doNothing().when(IdGen.class, "reset");
                                IdGen.next("a");
                            }
                        }
                        """,
                """
                        package demo;

                        import org.mockito.MockedStatic;

                        class T {
                            private MockedStatic<IdGen> mockedIdGen;

                            void test() throws Exception {
                                IdGen.next("a");
                            }
                        }
                        """));
    }

    @Test
    void doReturnByNameAndUnmockedClassesAreLeftAlone() {
        rewriteRun(spec -> spec.recipe(new RemoveStaticDoNothing()), ID_GEN, java(
                """
                        package demo;

                        import org.powermock.api.mockito.PowerMockito;

                        class T {
                            void test() throws Exception {
                                PowerMockito.doNothing().when(IdGen.class, "reset");
                                PowerMockito.doReturn("x").when(IdGen.class, "next", "a");
                            }
                        }
                        """));
    }

    // ------------------------------------------------------------------ whenNew with a prebuilt mock

    @Test
    void whenNewWithAPrebuiltMockBecomesMockConstruction() {
        rewriteRun(spec -> spec.recipe(new WhenNewWithPrebuiltMock()), CLOCK, java(
                """
                        package demo;

                        import org.mockito.Mockito;
                        import org.powermock.api.mockito.PowerMockito;

                        class T {
                            void test() throws Exception {
                                String expected = "2026";
                                Clock clock = Mockito.mock(Clock.class);
                                Mockito.when(clock.now()).thenReturn(expected);
                                PowerMockito.whenNew(Clock.class).withNoArguments().thenReturn(clock);

                                String now = new Clock().now();

                                Mockito.verify(clock).now();
                            }
                        }
                        """,
                """
                        package demo;

                        import org.mockito.Mockito;

                        class T {
                            void test() throws Exception {
                                String expected = "2026";
                                try (var clockConstruction = Mockito.mockConstruction(Clock.class, (clock, context) -> Mockito.when(clock.now()).thenReturn(expected))) {
                                    String now = new Clock().now();

                                    Mockito.verify(clockConstruction.constructed().get(0)).now();
                                }
                            }
                        }
                        """));
    }

    @Test
    void whenNewReturningSomethingElseIsLeftAlone() {
        rewriteRun(spec -> spec.recipe(new WhenNewWithPrebuiltMock()), CLOCK, java(
                """
                        package demo;

                        import org.powermock.api.mockito.PowerMockito;

                        class T {
                            private Clock shared;

                            void test() throws Exception {
                                PowerMockito.whenNew(Clock.class).withNoArguments().thenReturn(shared);
                            }
                        }
                        """));
    }
}
