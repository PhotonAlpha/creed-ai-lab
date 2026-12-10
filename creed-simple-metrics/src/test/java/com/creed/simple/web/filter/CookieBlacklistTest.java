package com.creed.simple.web.filter;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The glob matching of {@link CookieBlacklist}. */
class CookieBlacklistTest {

    /** case-sensitive: the exact-match cases below rely on it */
    private static CookieBlacklist of(String... names) {
        return new CookieBlacklist(true, List.of(names), false, true, List.of("/"), List.of(), 10);
    }

    private static CookieBlacklist ignoringCase(String... names) {
        return new CookieBlacklist(true, List.of(names), true, true, List.of("/"), List.of(), 10);
    }

    @Test
    void onlyListedNamesAreBlocked() {
        CookieBlacklist b = of("ab_test");
        assertThat(b.blocks("ab_test")).isTrue();
        assertThat(b.allows("stickyId")).as("everything else passes").isTrue();
    }

    @Test
    void exactNamesAreCaseSensitiveLikeRfc6265() {
        CookieBlacklist b = of("ab_test");
        assertThat(b.blocks("ab_test")).isTrue();
        assertThat(b.blocks("AB_TEST")).isFalse();
        assertThat(b.blocks("ab_test2")).isFalse();
    }

    @Test
    void ignoreCaseMatchesAnyCase() {
        CookieBlacklist b = ignoringCase("ab_test", "_ga*");
        assertThat(b.blocks("AB_TEST")).isTrue();
        assertThat(b.blocks("_GA_XYZ")).isTrue();
        assertThat(b.blocks("ab_test2")).as("still a whole-name match").isFalse();
    }

    @Test
    void theSessionCookieIsNeverBlockedButOnlyByItsExactName() {
        assertThat(of("JSESSIONID").blocks("JSESSIONID")).as("even when listed").isFalse();
        assertThat(of("*").blocks("JSESSIONID")).as("even when a glob matches").isFalse();
        assertThat(of("*").blocks("jsessionid")).as("another cookie").isTrue();
    }

    @Test
    void starMatchesAnyRunIncludingNone() {
        CookieBlacklist b = of("_ga*", "*_csrf", "app.*.token");
        assertThat(b.blocks("_ga_ABC")).isTrue();
        assertThat(b.blocks("_ga")).isTrue();
        assertThat(b.blocks("x_csrf")).isTrue();
        assertThat(b.blocks("app.web.token")).isTrue();
        assertThat(b.blocks("app..token")).isTrue();
        assertThat(b.blocks("_gid")).isFalse();
    }

    @Test
    void questionMarkMatchesExactlyOne() {
        CookieBlacklist b = of("lang?");
        assertThat(b.blocks("lang1")).isTrue();
        assertThat(b.blocks("lang")).isFalse();
        assertThat(b.blocks("lang12")).isFalse();
    }

    @Test
    void everythingElseIsLiteral() {
        CookieBlacklist b = of("a.b", "x[1]", "p+q");
        assertThat(b.blocks("a.b")).isTrue();
        assertThat(b.blocks("axb")).as("'.' is no regex wildcard").isFalse();
        assertThat(b.blocks("x[1]")).isTrue();
        assertThat(b.blocks("x1")).isFalse();
        assertThat(b.blocks("p+q")).isTrue();
        assertThat(b.blocks("ppq")).isFalse();
    }

    @Test
    void disabledBlocksNothingAndExpiresNothing() {
        CookieBlacklist b = CookieBlacklist.disabled();
        assertThat(b.blocks("anything")).isFalse();
        assertThat(b.expireInBrowser()).isFalse();
        assertThat(new CookieBlacklist(false, List.of("*"), true, true, List.of("/"), List.of(), 10).blocks("x"))
                .as("names ignored while disabled").isFalse();
    }

    @Test
    void enabledWithoutNamesBlocksNothing() {
        assertThat(of().blocks("ab_test")).isFalse();
    }

    @Test
    void blanksAndDuplicatesAreIgnored() {
        assertThat(new CookieBlacklist(true, List.of(" a ", "", "a", "b"), false, true, List.of(" / ", "/"), List.of(), 10)
                .names()).containsExactly("a", "b");
    }

    @Test
    void theBudgetIsWhatTheResponseLeavesFreeCappedPerResponse() {
        CookieBlacklist b = new CookieBlacklist(true, List.of("a"), true, true, List.of("/"), List.of(),
                new CookieBlacklist.Limits(10, 30, 5));
        assertThat(b.expiryBudget(0)).as("capped").isEqualTo(10);
        assertThat(b.expiryBudget(22)).as("30 - 5 reserved - 22").isEqualTo(3);
        assertThat(b.expiryBudget(25)).isZero();
        assertThat(b.expiryBudget(40)).as("already over: none, never negative").isZero();
    }

    @Test
    void theExpiryBudgetIsAtLeastOne() {
        assertThat(new CookieBlacklist(true, List.of("a"), true, true, List.of("/"), List.of(), 0)
                .maxExpiriesPerResponse()).isEqualTo(1);
    }
}
