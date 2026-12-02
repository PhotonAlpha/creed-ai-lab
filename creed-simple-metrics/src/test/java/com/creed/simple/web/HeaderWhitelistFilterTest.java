package com.creed.simple.web;

import com.creed.simple.web.filter.HeaderWhitelist;
import com.creed.simple.web.filter.HeaderWhitelistFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link HeaderWhitelistFilter}: what business code sees of the request, what of its response leaves. */
class HeaderWhitelistFilterTest {

    private static final HeaderWhitelistFilter FILTER = new HeaderWhitelistFilter(new HeaderWhitelist(true,
            List.of("Accept", "X-Request-Id", "X-B3-*", "If-Modified-Since", "Max-Forwards"),
            List.of("Cache-Control", "ETag", "Last-Modified", "Retry-After")));

    private static MockHttpServletRequest request() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/simple/camel/api/orders");
        request.addHeader("Accept", "application/json");
        request.addHeader("X-Request-Id", "r-1");
        request.addHeader("X-B3-TraceId", "t-1");
        request.addHeader("Authorization", "Bearer secret");
        request.addHeader("X-Internal-Debug", "true");
        request.addHeader("Content-Type", "application/json");
        request.addHeader("Cookie", "stickyId=pay-1");
        request.addHeader("If-Modified-Since", "Thu, 01 Jan 2026 00:00:00 GMT");
        request.addHeader("Max-Forwards", "5");
        request.addHeader("X-Retry-Count", "3");
        return request;
    }

    // ---------------------------------------------------------------- request

    @Test
    void nonWhitelistedRequestHeadersDoNotExistForBusinessCode() throws Exception {
        HttpServletRequest[] seen = new HttpServletRequest[1];
        FILTER.doFilter(request(), new MockHttpServletResponse(), (req, res) -> seen[0] = (HttpServletRequest) req);
        HttpServletRequest r = seen[0];

        assertThat(Collections.list(r.getHeaderNames())).containsExactlyInAnyOrder("Accept", "X-Request-Id",
                "X-B3-TraceId", "Content-Type", "Cookie", "If-Modified-Since", "Max-Forwards");
        assertThat(r.getHeader("Authorization")).isNull();
        assertThat(r.getHeader("authorization")).as("any case").isNull();
        assertThat(r.getHeaders("X-Internal-Debug").hasMoreElements()).isFalse();
        assertThat(r.getIntHeader("X-Retry-Count")).isEqualTo(-1);
        assertThat(r.getHeader("accept")).isEqualTo("application/json");
        assertThat(r.getIntHeader("Max-Forwards")).isEqualTo(5);
        assertThat(r.getDateHeader("If-Modified-Since")).isPositive();
    }

    @Test
    void contentTypeAndCookiesStayWhateverTheList() throws Exception {
        HttpServletRequest[] seen = new HttpServletRequest[1];
        new HeaderWhitelistFilter(new HeaderWhitelist(true, List.of(), List.of()))
                .doFilter(request(), new MockHttpServletResponse(), (req, res) -> seen[0] = (HttpServletRequest) req);

        assertThat(Collections.list(seen[0].getHeaderNames())).containsExactlyInAnyOrder("Content-Type", "Cookie");
        assertThat(seen[0].getContentType()).isEqualTo("application/json");
    }

    // ---------------------------------------------------------------- response

    @Test
    void nonWhitelistedResponseHeadersNeverLeave() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        FILTER.doFilter(request(), response, (req, res) -> {
            HttpServletResponse r = (HttpServletResponse) res;
            r.setHeader("Cache-Control", "no-store");
            r.addHeader("etag", "\"v1\"");
            r.setDateHeader("Last-Modified", 0L);
            r.setIntHeader("Retry-After", 30);
            r.setHeader("X-Powered-By", "Camel");
            r.addHeader("X-Internal-Route", "fetch-order");
            r.setIntHeader("X-Retry-Count", 2);
            r.addDateHeader("X-Generated-At", 0L);
            r.setContentType("application/json");
            r.addHeader("Set-Cookie", "stickyId=pay-2; Path=/");
        });

        assertThat(response.getHeaderNames()).containsExactlyInAnyOrder("Cache-Control", "etag", "Last-Modified",
                "Retry-After", "Content-Type", "Set-Cookie");
    }

    @Test
    void removingAHeaderAlwaysWorks() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.addHeader("X-Powered-By", "Tomcat"); // set by something before this filter
        FILTER.doFilter(request(), response, (req, res) -> ((HttpServletResponse) res).setHeader("X-Powered-By", null));

        assertThat(response.containsHeader("X-Powered-By")).isFalse();
    }

    @Test
    void headersSetBeforeTheFilterAreOutOfItsReach() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.addHeader("X-Outer", "1");
        FILTER.doFilter(request(), response, (req, res) -> { });

        assertThat(response.getHeader("X-Outer")).isEqualTo("1");
    }

    // ---------------------------------------------------------------- off

    @Test
    void disabledChangesNothing() throws Exception {
        HttpServletRequest[] seen = new HttpServletRequest[1];
        MockHttpServletRequest request = request();
        MockHttpServletResponse response = new MockHttpServletResponse();
        new HeaderWhitelistFilter(HeaderWhitelist.disabled()).doFilter(request, response, (req, res) -> {
            seen[0] = (HttpServletRequest) req;
            ((HttpServletResponse) res).setHeader("X-Powered-By", "Camel");
        });

        assertThat(seen[0]).isSameAs(request);
        assertThat(response.getHeader("X-Powered-By")).isEqualTo("Camel");
    }
}
