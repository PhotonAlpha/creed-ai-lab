package com.creed.simple.web.logbook;

import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.zalando.logbook.Correlation;
import org.zalando.logbook.HttpLogWriter;
import org.zalando.logbook.Logbook;
import org.zalando.logbook.Precorrelation;
import org.zalando.logbook.core.DefaultHttpLogFormatter;
import org.zalando.logbook.core.DefaultSink;
import org.zalando.logbook.servlet.LogbookFilter;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code creed.logbook.skip-paths} through the real servlet integration ({@link LogbookFilter}, the
 * module's {@link ContentAwareBodyStrategy}, Logbook's HTTP formatter): a matching path still logs the request (with its
 * body) and the response's status and headers, only the response body is missing - and the client still gets it.
 */
class SkipResponseBodyLogbookFilterTest {

    private final List<String> requests = new ArrayList<>();
    private final List<String> responses = new ArrayList<>();

    private final LogbookFilter filter = new LogbookFilter(Logbook.builder()
            .strategy(new ContentAwareBodyStrategy(List.of("application/json"), false, 500,
                    List.of("/simple/camel/api/bulk/**")))
            .sink(new DefaultSink(new DefaultHttpLogFormatter(), new HttpLogWriter() {
                @Override
                public void write(Precorrelation precorrelation, String request) {
                    requests.add(request);
                }

                @Override
                public void write(Correlation correlation, String response) {
                    responses.add(response);
                }
            }))
            .build());

    private MockHttpServletResponse call(String uri) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", uri);
        request.setContextPath("/simple");
        request.setContentType("application/json");
        request.setContent("{\"q\":1}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> {
            HttpServletResponse r = (HttpServletResponse) res;
            r.setStatus(200);
            r.setContentType("application/json");
            r.setHeader("X-Total-Count", "42");
            r.getOutputStream().write("{\"items\":[1,2,3]}".getBytes(StandardCharsets.UTF_8));
        });
        return response;
    }

    @Test
    void aMatchingPathLogsTheResponseHeadersButNotItsBody() throws Exception {
        MockHttpServletResponse response = call("/simple/camel/api/bulk/feed");

        assertThat(requests).singleElement().asString().contains("POST").contains("{\"q\":1}");
        assertThat(responses).singleElement().asString()
                .contains("200 OK").contains("X-Total-Count: 42").contains("Content-Type: application/json")
                .doesNotContain("items");
        assertThat(response.getContentAsString()).as("the client still gets the body").isEqualTo("{\"items\":[1,2,3]}");
    }

    @Test
    void otherPathsStillLogTheBody() throws Exception {
        call("/simple/camel/api/orders");

        assertThat(responses).singleElement().asString().contains("X-Total-Count: 42").contains("{\"items\":[1,2,3]}");
    }
}
