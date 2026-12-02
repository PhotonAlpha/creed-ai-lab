package com.creed.simple.web;

import com.creed.simple.web.filter.CookieSanitizingFilter;
import com.creed.simple.web.filter.CookieWhitelist;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseCookie;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link CookieSanitizingFilter} with a {@link CookieWhitelist}: what business code sees, what the browser is told to
 * delete, and what leaves in the response.
 */
class CookieWhitelistFilterTest {

    /** as ResponseCookie renders it (RFC 1123, one-digit day - RFC 6265 date parsing takes 1-2 digits) */
    private static final String EPOCH = "Expires=Thu, 1 Jan 1970 00:00:00 GMT";

    private static CookieSanitizingFilter filter(String... names) {
        return new CookieSanitizingFilter(new CookieWhitelist(true, List.of(names), true, true, List.of("/"), List.of()));
    }

    private static MockHttpServletRequest request(Cookie... cookies) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/simple/camel/api/orders");
        request.setContextPath("/simple");
        request.setServletPath("/camel");
        request.setCookies(cookies);
        StringBuilder header = new StringBuilder();
        for (Cookie c : cookies) {
            header.append(header.isEmpty() ? "" : "; ").append(c.getName()).append('=').append(c.getValue());
        }
        if (!header.isEmpty()) {
            request.addHeader("Cookie", header.toString());
        }
        return request;
    }

    // ---------------------------------------------------------------- request: business only sees whitelisted cookies

    @Test
    void nonWhitelistedCookiesNeverReachBusinessCode() throws Exception {
        MockHttpServletRequest request = request(new Cookie("JSESSIONID", "s1"), new Cookie("stickyId", "pay-2"),
                new Cookie("_splunk_rum_sid", "abc"), new Cookie("tracking", "t9"), new Cookie("ab_test", "B"));

        List<String> names = new ArrayList<>();
        String[] header = new String[1];
        filter("JSESSIONID", "stickyId", "_splunk_rum_*").doFilter(request, new MockHttpServletResponse(), (req, res) -> {
            for (Cookie c : ((HttpServletRequest) req).getCookies()) {
                names.add(c.getName());
            }
            header[0] = ((HttpServletRequest) req).getHeader("Cookie");
        });

        assertThat(names).containsExactly("JSESSIONID", "stickyId", "_splunk_rum_sid");
        assertThat(header[0]).isEqualTo("JSESSIONID=s1; stickyId=pay-2; _splunk_rum_sid=abc");
    }

    @Test
    void noWhitelistedCookieLeftMeansNoCookiesAtAll() throws Exception {
        HttpServletRequest[] seen = new HttpServletRequest[1];
        filter("JSESSIONID").doFilter(request(new Cookie("tracking", "t9")), new MockHttpServletResponse(),
                (req, res) -> seen[0] = (HttpServletRequest) req);

        assertThat(seen[0].getCookies()).isNull();
        assertThat(seen[0].getHeader("Cookie")).isNull();
        assertThat(seen[0].getHeaders("Cookie").hasMoreElements()).isFalse();
    }

    // ---------------------------------------------------------------- browser: non-whitelisted cookies are expired

    @Test
    void everyNonWhitelistedCookieIsExpiredOnEachPathHostOnly() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter("JSESSIONID").doFilter(request(new Cookie("JSESSIONID", "s1"), new Cookie("tracking", "t9")), response,
                (req, res) -> { });

        assertThat(response.getHeaders("Set-Cookie")).containsExactly(
                "tracking=; Path=/; Max-Age=0; " + EPOCH,
                "tracking=; Path=/simple; Max-Age=0; " + EPOCH);
    }

    @Test
    void configuredDomainsAndPathsAreExpiredToo() throws Exception {
        CookieSanitizingFilter filter = new CookieSanitizingFilter(new CookieWhitelist(true, List.of("JSESSIONID"),
                true, true, List.of("/", "/camel"), List.of(".example.com")));
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request(new Cookie("tracking", "t9")), response, (req, res) -> { });

        assertThat(response.getHeaders("Set-Cookie")).containsExactly(
                "tracking=; Path=/; Max-Age=0; " + EPOCH,
                "tracking=; Path=/; Domain=.example.com; Max-Age=0; " + EPOCH,
                "tracking=; Path=/camel; Max-Age=0; " + EPOCH,
                "tracking=; Path=/camel; Domain=.example.com; Max-Age=0; " + EPOCH,
                "tracking=; Path=/simple; Max-Age=0; " + EPOCH,
                "tracking=; Path=/simple; Domain=.example.com; Max-Age=0; " + EPOCH);
    }

    @Test
    void prefixedCookiesAreExpiredTheOnlyWayTheBrowserAccepts() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter("JSESSIONID").doFilter(request(new Cookie("__Host-id", "1"), new Cookie("__Secure-id", "2")), response,
                (req, res) -> { });

        assertThat(response.getHeaders("Set-Cookie")).containsExactly(
                "__Host-id=; Path=/; Max-Age=0; " + EPOCH + "; Secure",
                "__Secure-id=; Path=/; Max-Age=0; " + EPOCH + "; Secure",
                "__Secure-id=; Path=/simple; Max-Age=0; " + EPOCH + "; Secure");
    }

    @Test
    void anHttpsRequestGetsSecureExpiries() throws Exception {
        MockHttpServletRequest request = request(new Cookie("tracking", "t9"));
        request.setSecure(true);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter("JSESSIONID").doFilter(request, response, (req, res) -> { });

        assertThat(response.getHeaders("Set-Cookie")).allMatch(h -> h.endsWith("; Secure"));
    }

    @Test
    void expiryCanBeSwitchedOff() throws Exception {
        CookieSanitizingFilter filter = new CookieSanitizingFilter(
                new CookieWhitelist(true, List.of("JSESSIONID"), true, false, List.of("/"), List.of()));
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request(new Cookie("tracking", "t9")), response, (req, res) -> { });

        assertThat(response.getHeaders("Set-Cookie")).isEmpty();
    }

    // ---------------------------------------------------------------- response: only whitelisted Set-Cookies leave

    @Test
    void businessCanOnlySetWhitelistedCookies() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter("JSESSIONID", "stickyId").doFilter(request(), response, (req, res) -> {
            HttpServletResponse r = (HttpServletResponse) res;
            r.addCookie(new Cookie("stickyId", "pay-1"));
            r.addCookie(new Cookie("tracking", "t9"));
            r.addHeader("Set-Cookie", ResponseCookie.from("ad_id", "x").path("/").build().toString());
            r.addHeader("Set-Cookie", "JSESSIONID=s2; Path=/simple; HttpOnly");
        });

        assertThat(response.getCookie("stickyId")).isNotNull();
        assertThat(response.getCookie("tracking")).isNull();
        assertThat(response.getHeaders("Set-Cookie")).noneMatch(h -> h.startsWith("ad_id="))
                .anyMatch(h -> h.startsWith("JSESSIONID=s2"));
    }

    @Test
    void setHeaderReplacingAllSetCookiesKeepsTheExpiries() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter("JSESSIONID").doFilter(request(new Cookie("tracking", "t9")), response,
                (req, res) -> ((HttpServletResponse) res).setHeader("Set-Cookie", "JSESSIONID=s3; Path=/simple"));

        assertThat(response.getHeaders("Set-Cookie")).containsExactly(
                "JSESSIONID=s3; Path=/simple",
                "tracking=; Path=/; Max-Age=0; " + EPOCH,
                "tracking=; Path=/simple; Max-Age=0; " + EPOCH);
    }

    @Test
    void theSessionCookieIsLeftAloneEvenWhenNotListed() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        List<String> names = new ArrayList<>();
        filter("stickyId").doFilter(request(new Cookie("JSESSIONID", "s1"), new Cookie("tracking", "t9")), response,
                (req, res) -> {
                    for (Cookie c : ((HttpServletRequest) req).getCookies()) {
                        names.add(c.getName());
                    }
                    ((HttpServletResponse) res).addHeader("Set-Cookie", "JSESSIONID=s2; Path=/simple; HttpOnly");
                });

        assertThat(names).as("request: not stripped").containsExactly("JSESSIONID");
        assertThat(response.getHeaders("Set-Cookie"))
                .as("browser: not expired").noneMatch(h -> h.startsWith("JSESSIONID=;"))
                .as("response: not dropped").anyMatch(h -> h.startsWith("JSESSIONID=s2"))
                .as("others still are").anyMatch(h -> h.startsWith("tracking=;"));
    }

    @Test
    void theWhitelistDoesNotReplaceTheRfc6265Check() throws Exception {
        List<String> names = new ArrayList<>();
        filter("JSESSIONID", "evil*").doFilter(request(new Cookie("JSESSIONID", "s1"), new Cookie("evilSpace", "a b")),
                new MockHttpServletResponse(), (req, res) -> {
                    for (Cookie c : ((HttpServletRequest) req).getCookies()) {
                        names.add(c.getName());
                    }
                });

        assertThat(names).containsExactly("JSESSIONID");
    }
}
