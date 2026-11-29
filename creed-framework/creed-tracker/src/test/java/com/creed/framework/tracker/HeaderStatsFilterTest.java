package com.creed.framework.tracker;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class HeaderStatsFilterTest {

    @Test
    void theRequestIsMeasuredOnEntryAndTheResponseWhenAsked() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/cookies");
        request.addHeader("Accept", "application/json");
        request.addHeader("X-Tag", "a");
        request.addHeader("X-Tag", "b");
        request.setCookies(new Cookie("sid", "s1"), new Cookie("theme", "dark"));
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<HeaderStats> inside = new AtomicReference<>();

        new HeaderStatsFilter().doFilter(request, response, (req, res) -> {
            // a header added later does not change what the client sent
            ((MockHttpServletRequest) req).addHeader("X-Added", "later");
            inside.set(RawExchange.of((MockHttpServletRequest) req).requestHeaders());
        });
        response.addHeader("Set-Cookie", "a=1");
        response.addHeader("Set-Cookie", "b=2");

        RawExchange exchange = RawExchange.of(request);
        assertThat(exchange).isNotNull();
        // Accept, X-Tag twice, Cookie
        assertThat(exchange.requestHeaders().count()).isEqualTo(4);
        assertThat(exchange.requestHeaders().cookies()).isEqualTo(2);
        assertThat(exchange.requestHeaders()).isSameAs(inside.get());
        assertThat(exchange.responseHeaders().count()).isEqualTo(2);
        assertThat(exchange.responseHeaders().cookies()).isEqualTo(2);
    }

    @Test
    void noFilterNoExchange() {
        assertThat(RawExchange.of(new MockHttpServletRequest())).isNull();
    }
}
