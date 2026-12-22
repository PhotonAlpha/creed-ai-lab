package com.creed.simple.web;

import com.creed.simple.web.filter.CookieBlacklist;
import com.creed.simple.web.filter.CookieSanitizingFilter;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseCookie;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.Writer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link CookieSanitizingFilter} with a {@link CookieBlacklist}: what business code sees, what the browser is told to
 * delete (and how much of it per response), and what leaves in the response.
 */
class CookieBlacklistFilterTest {

    /** as ResponseCookie renders it (RFC 1123, one-digit day - RFC 6265 date parsing takes 1-2 digits) */
    private static final String EPOCH = "Expires=Thu, 1 Jan 1970 00:00:00 GMT";

    private static CookieSanitizingFilter filter(String... names) {
        return filter(10, names);
    }

    private static CookieSanitizingFilter filter(int maxExpiries, String... names) {
        return new CookieSanitizingFilter(
                new CookieBlacklist(true, List.of(names), true, true, List.of("/"), List.of(), maxExpiries));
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

    // ---------------------------------------------------------------- request: business never sees blacklisted cookies

    @Test
    void blacklistedCookiesNeverReachBusinessCode() throws Exception {
        MockHttpServletRequest request = request(new Cookie("JSESSIONID", "s1"), new Cookie("stickyId", "pay-2"),
                new Cookie("_ga_X1", "abc"), new Cookie("tracking", "t9"), new Cookie("lang", "zh"));

        List<String> names = new ArrayList<>();
        String[] header = new String[1];
        filter("_ga*", "tracking").doFilter(request, new MockHttpServletResponse(), (req, res) -> {
            for (Cookie c : ((HttpServletRequest) req).getCookies()) {
                names.add(c.getName());
            }
            header[0] = ((HttpServletRequest) req).getHeader("Cookie");
        });

        assertThat(names).containsExactly("JSESSIONID", "stickyId", "lang");
        assertThat(header[0]).isEqualTo("JSESSIONID=s1; stickyId=pay-2; lang=zh");
    }

    @Test
    void noCookieLeftMeansNoCookiesAtAll() throws Exception {
        HttpServletRequest[] seen = new HttpServletRequest[1];
        filter("tracking").doFilter(request(new Cookie("tracking", "t9")), new MockHttpServletResponse(),
                (req, res) -> seen[0] = (HttpServletRequest) req);

        assertThat(seen[0].getCookies()).isNull();
        assertThat(seen[0].getHeader("Cookie")).isNull();
        assertThat(seen[0].getHeaders("Cookie").hasMoreElements()).isFalse();
    }

    @Test
    void nothingBlacklistedLeavesTheRequestAlone() throws Exception {
        MockHttpServletRequest request = request(new Cookie("stickyId", "pay-2"));
        MockHttpServletResponse response = new MockHttpServletResponse();
        HttpServletRequest[] seen = new HttpServletRequest[1];
        filter("tracking").doFilter(request, response, (req, res) -> seen[0] = (HttpServletRequest) req);

        assertThat(seen[0]).isSameAs(request);
        assertThat(response.getHeaders("Set-Cookie")).isEmpty();
    }

    // ---------------------------------------------------------------- browser: blacklisted cookies are expired

    @Test
    void everyBlacklistedCookieIsExpiredOnEachPathHostOnly() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter("tracking").doFilter(request(new Cookie("JSESSIONID", "s1"), new Cookie("tracking", "t9")), response,
                (req, res) -> { });

        assertThat(response.getHeaders("Set-Cookie")).containsExactly(
                "tracking=; Path=/; Max-Age=0; " + EPOCH,
                "tracking=; Path=/simple; Max-Age=0; " + EPOCH);
    }

    @Test
    void configuredDomainsAndPathsAreExpiredToo() throws Exception {
        CookieSanitizingFilter filter = new CookieSanitizingFilter(new CookieBlacklist(true, List.of("tracking"),
                true, true, List.of("/", "/camel"), List.of(".example.com"), 10));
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
        filter("__*").doFilter(request(new Cookie("__Host-id", "1"), new Cookie("__Secure-id", "2")), response,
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
        filter("tracking").doFilter(request, response, (req, res) -> { });

        assertThat(response.getHeaders("Set-Cookie")).isNotEmpty().allMatch(h -> h.endsWith("; Secure"));
    }

    @Test
    void expiryCanBeSwitchedOff() throws Exception {
        CookieSanitizingFilter filter = new CookieSanitizingFilter(
                new CookieBlacklist(true, List.of("tracking"), true, false, List.of("/"), List.of(), 10));
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request(new Cookie("tracking", "t9")), response, (req, res) -> { });

        assertThat(response.getHeaders("Set-Cookie")).isEmpty();
    }

    // ---------------------------------------------------------------- response: blacklisted Set-Cookies never leave

    @Test
    void businessCannotSetBlacklistedCookies() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter("tracking", "ad_*").doFilter(request(), response, (req, res) -> {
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
        filter("tracking").doFilter(request(new Cookie("tracking", "t9")), response,
                (req, res) -> ((HttpServletResponse) res).setHeader("Set-Cookie", "JSESSIONID=s3; Path=/simple"));

        assertThat(response.getHeaders("Set-Cookie")).containsExactly(
                "JSESSIONID=s3; Path=/simple",
                "tracking=; Path=/; Max-Age=0; " + EPOCH,
                "tracking=; Path=/simple; Max-Age=0; " + EPOCH);
    }

    @Test
    void theSessionCookieIsLeftAloneEvenWhenAGlobMatchesIt() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        List<String> names = new ArrayList<>();
        filter("JSESSIONID", "*").doFilter(request(new Cookie("JSESSIONID", "s1"), new Cookie("tracking", "t9")), response,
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
    void theBlacklistDoesNotReplaceTheRfc6265Check() throws Exception {
        List<String> names = new ArrayList<>();
        filter("tracking").doFilter(request(new Cookie("JSESSIONID", "s1"), new Cookie("evilSpace", "a b")),
                new MockHttpServletResponse(), (req, res) -> {
                    for (Cookie c : ((HttpServletRequest) req).getCookies()) {
                        names.add(c.getName());
                    }
                });

        assertThat(names).containsExactly("JSESSIONID");
    }

    // ---------------------------------------------------------------- expiry budget: gradual deletion

    @Test
    void oneResponseCarriesAtMostTheBudgetAndOnlyWholeCookies() throws Exception {
        // 2 headers per cookie (/ and /simple); a budget of 5 fits two whole cookies, not two and a half
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter(5, "t*").doFilter(request(new Cookie("t1", "1"), new Cookie("t2", "2"), new Cookie("t3", "3")), response,
                (req, res) -> { });

        assertThat(response.getHeaders("Set-Cookie")).containsExactly(
                "t1=; Path=/; Max-Age=0; " + EPOCH,
                "t1=; Path=/simple; Max-Age=0; " + EPOCH,
                "t2=; Path=/; Max-Age=0; " + EPOCH,
                "t2=; Path=/simple; Max-Age=0; " + EPOCH);
    }

    @Test
    void aCheaperCookieFillsWhatIsLeftOfTheBudget() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter(3, "t*", "__Host-*").doFilter(request(new Cookie("t1", "1"), new Cookie("t2", "2"),
                new Cookie("__Host-id", "h")), response, (req, res) -> { });

        assertThat(response.getHeaders("Set-Cookie")).extracting(CookieBlacklistFilterTest::name)
                .containsExactly("t1", "t1", "__Host-id");
    }

    @Test
    void aCookieNeedingMoreThanTheWholeBudgetGetsWhatFits() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter(1, "tracking").doFilter(request(new Cookie("tracking", "t9")), response, (req, res) -> { });

        assertThat(response.getHeaders("Set-Cookie")).containsExactly("tracking=; Path=/; Max-Age=0; " + EPOCH);
    }

    @Test
    void theRestIsDeletedByTheNextRequests() throws Exception {
        CookieSanitizingFilter filter = filter(4, "t*");
        Browser browser = new Browser(Set.of());
        for (int i = 1; i <= 7; i++) {
            browser.set("t" + i, "v");
        }
        browser.set("stickyId", "pay-1");

        List<Integer> perResponse = new ArrayList<>();
        while (browser.has("t") && perResponse.size() < 10) {
            perResponse.add(browser.call(filter));
        }

        assertThat(perResponse).as("2 cookies x 2 paths per response, 7 cookies").containsExactly(4, 4, 4, 2);
        assertThat(browser.jar.keySet()).containsExactly("stickyId");
    }

    @Test
    void aCookieThatNeverGoesAwayDoesNotHoldTheOthersBack() throws Exception {
        CookieSanitizingFilter filter = filter(2, "t*"); // one cookie per response
        Browser browser = new Browser(Set.of("t1")); // set on a path we do not expire: stays forever
        for (int i = 1; i <= 4; i++) {
            browser.set("t" + i, "v");
        }

        for (int i = 0; i < 10 && browser.jar.size() > 1; i++) {
            browser.call(filter);
        }

        assertThat(browser.jar.keySet()).containsExactly("t1");
    }

    // ---------------------------------------------------------------- expiry budget: the headers the response already has

    /** Business code that sets {@code n} headers of its own (default limits: 30 in all, 5 reserved). */
    private static void headers(jakarta.servlet.ServletResponse res, int n) {
        for (int i = 0; i < n; i++) {
            ((HttpServletResponse) res).addHeader("X-Biz-" + i, "v");
        }
    }

    @Test
    void aResponseWith22HeadersOfItsOwnOnlyTakesWhatIsLeft() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter("t*").doFilter(request(new Cookie("t1", "1"), new Cookie("t2", "2")), response,
                (req, res) -> headers(res, 22));

        // 30 - 5 reserved - 22 = 3: one whole cookie (2 headers), not two
        assertThat(response.getHeaders("Set-Cookie")).extracting(CookieBlacklistFilterTest::name)
                .containsExactly("t1", "t1");
        assertThat(CookieSanitizingFilter.headerCount(response)).isEqualTo(24).isLessThanOrEqualTo(30 - 5);
    }

    @Test
    void repeatedValuesOfOneNameCountOneEach() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter("t*").doFilter(request(new Cookie("t1", "1"), new Cookie("t2", "2")), response, (req, res) -> {
            for (int i = 0; i < 22; i++) {
                ((HttpServletResponse) res).addHeader("X-Multi", "v" + i);
            }
        });

        assertThat(response.getHeaders("Set-Cookie")).hasSize(2);
    }

    @Test
    void aFullResponseGetsNoExpiryButTheCookieIsStillKeptFromBusinessCode() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        List<String> seen = new ArrayList<>();
        filter("tracking").doFilter(request(new Cookie("tracking", "t9"), new Cookie("lang", "zh")), response,
                (req, res) -> {
                    for (Cookie c : ((HttpServletRequest) req).getCookies()) {
                        seen.add(c.getName());
                    }
                    headers(res, 25);
                });

        assertThat(response.getHeaders("Set-Cookie")).isEmpty();
        assertThat(seen).containsExactly("lang");
    }

    @Test
    void theCountIsTakenWhenTheBodyStartsNotWhenTheChainEnds() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter("t*").doFilter(request(new Cookie("t1", "1"), new Cookie("t2", "2")), response, (req, res) -> {
            headers(res, 22);
            res.getOutputStream().write('x');
            assertThat(((HttpServletResponse) res).getHeaders("Set-Cookie")).as("in before the first byte").hasSize(2);
        });

        assertThat(response.getContentAsString()).isEqualTo("x");
        assertThat(response.getHeaders("Set-Cookie")).hasSize(2);
    }

    @Test
    void theWriterTriggersItToo() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter("tracking").doFilter(request(new Cookie("tracking", "t9")), response, (req, res) -> {
            res.getWriter().print("ok");
            assertThat(((HttpServletResponse) res).getHeaders("Set-Cookie")).hasSize(2);
        });

        assertThat(response.getContentAsString()).isEqualTo("ok");
    }

    @Test
    void aBarePrintlnTriggersItToo() throws Exception {
        // PrintWriter.println() writes the separator straight to its `out`, past write(...)
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter("tracking").doFilter(request(new Cookie("tracking", "t9")), response, (req, res) -> {
            res.getWriter().println();
            assertThat(((HttpServletResponse) res).getHeaders("Set-Cookie")).hasSize(2);
        });

        assertThat(response.getContentAsString()).isEqualTo(System.lineSeparator());
    }

    @Test
    void aWriteErrorReachesCheckError() throws Exception {
        // the container's writer swallows the IOException (client gone) into its error flag; the caller must see it
        PrintWriter broken = new PrintWriter(new Writer() {
            @Override
            public void write(char[] cbuf, int off, int len) throws IOException {
                throw new IOException("Broken pipe");
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
        HttpServletResponse container = new HttpServletResponseWrapper(new MockHttpServletResponse()) {
            @Override
            public PrintWriter getWriter() {
                return broken;
            }
        };

        boolean[] error = new boolean[1];
        filter("tracking").doFilter(request(new Cookie("tracking", "t9")), container, (req, res) -> {
            PrintWriter writer = res.getWriter();
            writer.print("ok");
            error[0] = writer.checkError();
        });

        assertThat(error[0]).isTrue();
    }

    @Test
    void sendErrorAndFlushBufferAreCommitPointsToo() throws Exception {
        MockHttpServletResponse error = new MockHttpServletResponse();
        filter("tracking").doFilter(request(new Cookie("tracking", "t9")), error,
                (req, res) -> ((HttpServletResponse) res).sendError(400));
        assertThat(error.getHeaders("Set-Cookie")).hasSize(2);

        MockHttpServletResponse flushed = new MockHttpServletResponse();
        filter("tracking").doFilter(request(new Cookie("tracking", "t9")), flushed, (req, res) -> {
            res.flushBuffer();
            assertThat(((HttpServletResponse) res).getHeaders("Set-Cookie")).hasSize(2);
        });
    }

    @Test
    void busyResponsesStillDeleteEverythingOverTime() throws Exception {
        CookieSanitizingFilter filter = filter("t*");
        Browser browser = new Browser(Set.of());
        for (int i = 1; i <= 6; i++) {
            browser.set("t" + i, "v");
        }

        List<Integer> totals = new ArrayList<>();
        while (browser.has("t") && totals.size() < 10) {
            totals.add(browser.call(filter, 21) + 21); // 21 headers of its own: room for 4 = 2 cookies
        }

        assertThat(totals).as("never over 30 - 5 reserved").allMatch(n -> n <= 25).hasSize(3);
    }

    /** A cookie jar that applies the filter's expiries, except for the names it was told never to delete. */
    private static final class Browser {
        final Map<String, String> jar = new LinkedHashMap<>();
        final Set<String> stuck;

        Browser(Set<String> stuck) {
            this.stuck = stuck;
        }

        void set(String name, String value) {
            jar.put(name, value);
        }

        boolean has(String prefix) {
            return jar.keySet().stream().anyMatch(n -> n.startsWith(prefix));
        }

        /** One request; returns how many Set-Cookie headers came back. */
        int call(CookieSanitizingFilter filter) throws Exception {
            return call(filter, 0);
        }

        /** One request whose business code sets {@code ownHeaders} headers; returns the Set-Cookie count. */
        int call(CookieSanitizingFilter filter, int ownHeaders) throws Exception {
            MockHttpServletResponse response = new MockHttpServletResponse();
            filter.doFilter(request(jar.entrySet().stream().map(e -> new Cookie(e.getKey(), e.getValue()))
                    .toArray(Cookie[]::new)), response, (req, res) -> headers(res, ownHeaders));
            List<String> setCookies = response.getHeaders("Set-Cookie");
            setCookies.stream().filter(h -> h.contains("Max-Age=0")).map(CookieBlacklistFilterTest::name)
                    .filter(n -> !stuck.contains(n)).forEach(jar::remove);
            return setCookies.size();
        }
    }

    private static String name(String setCookie) {
        return setCookie.substring(0, setCookie.indexOf('='));
    }
}
