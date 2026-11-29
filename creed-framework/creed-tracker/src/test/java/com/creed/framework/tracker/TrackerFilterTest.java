package com.creed.framework.tracker;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.util.unit.DataSize;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TrackerFilterTest {

    private static final String SID = "0b8f3c1e-6a43-4d6f-9b38-6f1f0c3e2a11";

    private final TrackerProperties properties = new TrackerProperties();

    TrackerFilterTest() {
        properties.setStartPaths(List.of("/api/veracode/jira/connection"));
    }

    private TrackerFilter filter() {
        return new TrackerFilter(properties, DataSize.ofKilobytes(8));
    }

    @Test
    void aStartPathIssuesANewLaxSidAndLogsUnderIt() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/veracode/jira/connection");
        request.setCookies(new Cookie("sid", SID));
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> seen = new AtomicReference<>();

        filter().doFilter(request, response, (req, res) -> seen.set(TrackerContext.current()));

        String setCookie = response.getHeader("Set-Cookie");
        assertThat(setCookie).startsWith("sid=").contains("Path=/", "HttpOnly", "SameSite=Lax").doesNotContain("Secure");
        String issued = setCookie.substring(4, setCookie.indexOf(';'));
        assertThat(issued).isNotEqualTo(SID).hasSize(36);
        assertThat(seen.get()).isEqualTo(issued);
        assertThat(response.getHeader("X-Session-Id")).isEqualTo(issued);
        assertThat(TrackerContext.current()).isNull();
    }

    @Test
    void laterRequestsKeepTheCookiesSidAndSetNoCookie() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/veracode/analysis");
        request.setCookies(new Cookie("sid", SID));
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> seen = new AtomicReference<>();

        filter().doFilter(request, response, (req, res) -> seen.set(TrackerContext.current()));

        assertThat(seen.get()).isEqualTo(SID);
        assertThat(response.getHeader("Set-Cookie")).isNull();
        assertThat(response.getHeader("X-Session-Id")).isEqualTo(SID);
    }

    @Test
    void aCookieThatIsNoSidNeverReachesTheLog() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/veracode/settings");
        request.setCookies(new Cookie("sid", "x\nFAKE LOG LINE"));
        AtomicReference<String> seen = new AtomicReference<>("unset");

        filter().doFilter(request, new MockHttpServletResponse(), (req, res) -> seen.set(TrackerContext.current()));

        assertThat(seen.get()).isNull();
    }

    @Test
    void theStartPathIsMatchedWithoutTheContextPath() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/ctx/api/veracode/jira/connection");
        request.setContextPath("/ctx");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request, response, new MockFilterChain());

        assertThat(response.getHeader("Set-Cookie")).startsWith("sid=");
    }

    @Test
    void secureFollowsTheRequestUnlessConfigured() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/veracode/jira/connection");
        request.setSecure(true);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter().doFilter(request, response, new MockFilterChain());
        assertThat(response.getHeader("Set-Cookie")).contains("Secure");

        properties.getCookie().setSecure(false);
        MockHttpServletResponse plain = new MockHttpServletResponse();
        filter().doFilter(request, plain, new MockFilterChain());
        assertThat(plain.getHeader("Set-Cookie")).doesNotContain("Secure");
    }

    @Test
    void theSidIsRestoredEvenWhenTheHeaderCheckThrows() {
        TrackerFilter failing = new TrackerFilter(properties, DataSize.ofKilobytes(8)) {
            @Override
            void checkHeaderSize(jakarta.servlet.http.HttpServletRequest request,
                                 jakarta.servlet.http.HttpServletResponse response, String sid) {
                throw new IllegalStateException("response recycled");
            }
        };
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/veracode/findings");
        request.setCookies(new Cookie("sid", SID));

        assertThatThrownBy(() -> failing.doFilter(request, new MockHttpServletResponse(), new MockFilterChain()))
                .hasMessage("response recycled");
        // otherwise the pooled thread stamps this sid on the next request it serves
        assertThat(TrackerContext.current()).isNull();
    }

    /** As @splunk/otel-web writes it: encodeURIComponent(JSON.stringify(session)). */
    public static String rumCookie(String id, long expiresAt) {
        String json = "{\"expiresAt\":" + expiresAt + ",\"id\":\"" + id + "\",\"source\":\"web\",\"startTime\":"
                + (expiresAt - 900_000) + ",\"state\":\"active\"}";
        return java.net.URLEncoder.encode(json, java.nio.charset.StandardCharsets.UTF_8).replace("+", "%20");
    }

    private String startWith(Cookie... cookies) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/veracode/jira/connection");
        request.setCookies(cookies);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter().doFilter(request, response, new MockFilterChain());
        String setCookie = response.getHeader("Set-Cookie");
        assertThat(response.getHeader("X-Session-Id")).isEqualTo(setCookie.substring(4, setCookie.indexOf(';')));
        return setCookie.substring(4, setCookie.indexOf(';'));
    }

    @Test
    void aJourneyStartedUnderSplunkRumTakesTheRumSessionId() throws Exception {
        String rumId = "4f2a9c3e8b1d4e6fa0c2b7d9e1f3a5c7";
        long later = System.currentTimeMillis() + 600_000;

        assertThat(startWith(new Cookie("sid", SID), new Cookie("_splunk_rum_sid", rumCookie(rumId, later))))
                .isEqualTo(rumId);
    }

    @Test
    void withoutAUsableRumSessionTheSidIsRandomAsBefore() throws Exception {
        long later = System.currentTimeMillis() + 600_000;
        long earlier = System.currentTimeMillis() - 1_000;

        // expired: the SDK starts a new session on the next activity
        assertThat(startWith(new Cookie("_splunk_rum_sid", rumCookie("4f2a9c3e8b1d4e6fa0c2b7d9e1f3a5c7", earlier))))
                .hasSize(36).isNotEqualTo("4f2a9c3e8b1d4e6fa0c2b7d9e1f3a5c7");
        // client text that is no sid never reaches the log
        assertThat(startWith(new Cookie("_splunk_rum_sid", rumCookie("x\nFAKE LOG LINE", later)))).hasSize(36);
        // not the SDK's shape
        assertThat(startWith(new Cookie("_splunk_rum_sid", "%E0%A4%A"))).hasSize(36);
        assertThat(startWith(new Cookie("_splunk_rum_sid", "plain"))).hasSize(36);
    }

    @Test
    void aBlankRumCookieNameTurnsItOff() throws Exception {
        properties.setRumCookie("");
        long later = System.currentTimeMillis() + 600_000;

        assertThat(startWith(new Cookie("_splunk_rum_sid", rumCookie("4f2a9c3e8b1d4e6fa0c2b7d9e1f3a5c7", later))))
                .hasSize(36);
    }

    @Test
    void onlyAStartPathReadsTheRumCookie() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/veracode/analysis");
        request.setCookies(new Cookie("sid", SID), new Cookie("_splunk_rum_sid",
                rumCookie("4f2a9c3e8b1d4e6fa0c2b7d9e1f3a5c7", System.currentTimeMillis() + 600_000)));
        AtomicReference<String> seen = new AtomicReference<>();

        filter().doFilter(request, new MockHttpServletResponse(), (req, res) -> seen.set(TrackerContext.current()));

        // the journey keeps the sid it started with
        assertThat(seen.get()).isEqualTo(SID);
    }
}
