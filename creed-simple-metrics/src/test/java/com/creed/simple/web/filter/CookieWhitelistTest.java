package com.creed.simple.web.filter;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The glob matching of {@link CookieWhitelist}. */
class CookieWhitelistTest {

    /** case-sensitive: the exact-match cases below rely on it */
    private static CookieWhitelist of(String... names) {
        return new CookieWhitelist(true, List.of(names), false, true, List.of("/"), List.of());
    }

    private static CookieWhitelist ignoringCase(String... names) {
        return new CookieWhitelist(true, List.of(names), true, true, List.of("/"), List.of());
    }

    @Test
    void exactNamesAreCaseSensitiveLikeRfc6265() {
        CookieWhitelist w = of("stickyId");
        assertThat(w.allows("stickyId")).isTrue();
        assertThat(w.allows("stickyid")).isFalse();
        assertThat(w.allows("stickyId2")).isFalse();
    }

    @Test
    void ignoreCaseMatchesAnyCase() {
        CookieWhitelist w = ignoringCase("stickyId", "_splunk_rum_*");
        assertThat(w.allows("STICKYID")).isTrue();
        assertThat(w.allows("stickyid")).isTrue();
        assertThat(w.allows("_SPLUNK_RUM_SID")).isTrue();
        assertThat(w.allows("stickyId2")).as("still a whole-name match").isFalse();
    }

    @Test
    void theSessionCookieIsAlwaysAllowedButOnlyByItsExactName() {
        CookieWhitelist w = of("stickyId");
        assertThat(w.allows("JSESSIONID")).isTrue();
        assertThat(w.allows("jsessionid")).as("another cookie").isFalse();
        assertThat(of().allows("JSESSIONID")).as("even with no names").isTrue();
    }

    @Test
    void starMatchesAnyRunIncludingNone() {
        CookieWhitelist w = of("_splunk_rum_*", "*_csrf", "app.*.token");
        assertThat(w.allows("_splunk_rum_sid")).isTrue();
        assertThat(w.allows("_splunk_rum_")).isTrue();
        assertThat(w.allows("x_csrf")).isTrue();
        assertThat(w.allows("app.web.token")).isTrue();
        assertThat(w.allows("app..token")).isTrue();
        assertThat(w.allows("_splunk_other")).isFalse();
    }

    @Test
    void questionMarkMatchesExactlyOne() {
        CookieWhitelist w = of("lang?");
        assertThat(w.allows("lang1")).isTrue();
        assertThat(w.allows("lang")).isFalse();
        assertThat(w.allows("lang12")).isFalse();
    }

    @Test
    void everythingElseIsLiteral() {
        CookieWhitelist w = of("a.b", "x[1]", "p+q");
        assertThat(w.allows("a.b")).isTrue();
        assertThat(w.allows("axb")).as("'.' is no regex wildcard").isFalse();
        assertThat(w.allows("x[1]")).isTrue();
        assertThat(w.allows("x1")).isFalse();
        assertThat(w.allows("p+q")).isTrue();
        assertThat(w.allows("ppq")).isFalse();
    }

    @Test
    void aLoneStarAllowsEverything() {
        assertThat(of("*").allows("whatever")).isTrue();
    }

    @Test
    void disabledAllowsEverythingAndExpiresNothing() {
        CookieWhitelist w = CookieWhitelist.disabled();
        assertThat(w.allows("anything")).isTrue();
        assertThat(w.expireInBrowser()).isFalse();
    }

    @Test
    void enabledWithoutNamesAllowsNothingButTheSessionCookie() {
        assertThat(of().allows("stickyId")).isFalse();
    }

    @Test
    void blanksAndDuplicatesAreIgnored() {
        assertThat(new CookieWhitelist(true, List.of(" a ", "", "a", "b"), false, true, List.of(" / ", "/"), List.of())
                .names()).containsExactly("a", "b");
    }
}
