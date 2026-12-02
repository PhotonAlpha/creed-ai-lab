package com.creed.simple.web.filter;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Matching of {@link HeaderWhitelist}: globs, always case-insensitive, the always-kept headers. */
class HeaderWhitelistTest {

    private final HeaderWhitelist whitelist = new HeaderWhitelist(true,
            List.of("Accept", "X-B3-*", "x-request-id"), List.of("Cache-Control", "X-Rate-Limit-?"));

    @Test
    void namesAreCaseInsensitiveLikeHttp() {
        assertThat(whitelist.allowsRequest("accept")).isTrue();
        assertThat(whitelist.allowsRequest("ACCEPT")).isTrue();
        assertThat(whitelist.allowsRequest("X-Request-ID")).isTrue();
        assertThat(whitelist.allowsResponse("cache-control")).isTrue();
    }

    @Test
    void globs() {
        assertThat(whitelist.allowsRequest("X-B3-TraceId")).isTrue();
        assertThat(whitelist.allowsRequest("x-b3-spanid")).isTrue();
        assertThat(whitelist.allowsRequest("X-B3")).as("the '-' is literal").isFalse();
        assertThat(whitelist.allowsResponse("X-Rate-Limit-1")).isTrue();
        assertThat(whitelist.allowsResponse("X-Rate-Limit-10")).isFalse();
    }

    @Test
    void notListedIsNotAllowed() {
        assertThat(whitelist.allowsRequest("Authorization")).isFalse();
        assertThat(whitelist.allowsRequest("X-Internal-Debug")).isFalse();
        assertThat(whitelist.allowsResponse("X-Powered-By")).isFalse();
        assertThat(whitelist.allowsResponse("Accept")).as("the lists are separate").isFalse();
    }

    @Test
    void framingHostAndCookiesAreAlwaysKept() {
        HeaderWhitelist empty = new HeaderWhitelist(true, List.of(), List.of());
        for (String h : List.of("Host", "Content-Type", "content-length", "Transfer-Encoding", "Content-Encoding", "Cookie")) {
            assertThat(empty.allowsRequest(h)).as(h).isTrue();
        }
        for (String h : List.of("Content-Type", "Content-Length", "Transfer-Encoding", "Content-Encoding", "Set-Cookie")) {
            assertThat(empty.allowsResponse(h)).as(h).isTrue();
        }
        assertThat(empty.allowsResponse("Host")).isFalse();
        assertThat(empty.allowsRequest("Accept")).isFalse();
    }

    @Test
    void disabledAllowsEverything() {
        assertThat(HeaderWhitelist.disabled().allowsRequest("Authorization")).isTrue();
        assertThat(HeaderWhitelist.disabled().allowsResponse("X-Powered-By")).isTrue();
    }

    @Test
    void nullNameIsNeverAllowedWhenEnabled() {
        assertThat(whitelist.allowsRequest(null)).isFalse();
        assertThat(whitelist.allowsResponse(null)).isFalse();
    }
}
