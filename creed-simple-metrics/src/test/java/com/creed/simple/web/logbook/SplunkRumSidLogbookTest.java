package com.creed.simple.web.logbook;

import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.zalando.logbook.Correlation;
import org.zalando.logbook.HttpLogWriter;
import org.zalando.logbook.Logbook;
import org.zalando.logbook.Precorrelation;
import org.zalando.logbook.attributes.AttributeExtractor;
import org.zalando.logbook.attributes.NoOpAttributeExtractor;
import org.zalando.logbook.core.DefaultSink;
import org.zalando.logbook.servlet.LogbookFilter;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link SplunkRumSidExtractor} + {@link CreedSplunkHttpLogFormatter} through the real servlet {@link LogbookFilter}.
 */
class SplunkRumSidLogbookTest {

    private final List<String> lines = new ArrayList<>();

    private LogbookFilter logbook(AttributeExtractor extractor) {
        return new LogbookFilter(Logbook.builder()
                .attributeExtractor(extractor)
                .sink(new DefaultSink(new CreedSplunkHttpLogFormatter(), new HttpLogWriter() {
                    @Override
                    public void write(Precorrelation precorrelation, String request) {
                        lines.add(request);
                    }

                    @Override
                    public void write(Correlation correlation, String response) {
                        lines.add(response);
                    }
                }))
                .build());
    }

    private MockHttpServletResponse call(String cookieHeader) throws Exception {
        return call(logbook(new SplunkRumSidExtractor("_splunk_rum_sid")), cookieHeader);
    }

    private MockHttpServletResponse call(LogbookFilter filter, String cookieHeader) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/simple/camel/api/orders");
        if (cookieHeader != null) {
            request.addHeader("Cookie", cookieHeader);
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, (rq, rs) -> {
            HttpServletResponse r = (HttpServletResponse) rs;
            r.setStatus(200);
            r.setContentType("application/json");
            r.getOutputStream().write("{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
        });
        return response;
    }

    @Test
    void theRumSessionGoesRightAfterCorrelationOnBothLines() throws Exception {
        call("lang=zh; _splunk_rum_sid=8a1f0c2e9b7d4e6fa3c5b1d2e4f60718; other=1");

        assertThat(lines).hasSize(2).allSatisfy(line -> assertThat(line)
                .containsPattern("correlation=\\S+ splunk_rum_sid=8a1f0c2e9b7d4e6fa3c5b1d2e4f60718 ")
                .as("not a second time inside attributes={...}").doesNotContain("attributes="));
    }

    @Test
    void withoutTheCookieItIsNA() throws Exception {
        MockHttpServletResponse response = call("lang=zh");
        call(null);

        assertThat(lines).hasSize(4).allSatisfy(line -> assertThat(line).contains(" splunk_rum_sid=NA "));
        assertThat(response.getHeaders("Set-Cookie")).as("nothing handed out").isEmpty();
    }

    @Test
    void aValueThatCouldForgeFieldsIsNA() throws Exception {
        call("_splunk_rum_sid=x status=500");

        // the Cookie header itself is printed as it came; the field is what must not take it over
        assertThat(lines).allSatisfy(line -> assertThat(line).contains(" splunk_rum_sid=NA ")
                .doesNotContain(" splunk_rum_sid=x"));
    }

    @Test
    void theResponseDurationCarriesItsUnit() throws Exception {
        call(null);

        assertThat(lines.get(1)).contains("type=response").containsPattern("duration=\\d+ ms ");
        assertThat(lines.get(0)).doesNotContain("duration=");
    }

    @Test
    void withoutTheExtractorTheLinesHaveNoSidField() throws Exception {
        call(logbook(new NoOpAttributeExtractor()), "_splunk_rum_sid=abc");

        assertThat(lines).hasSize(2).noneMatch(line -> line.contains(" splunk_rum_sid=")); // the field, not the cookie
        assertThat(lines.get(1)).containsPattern("duration=\\d+ ms");
    }
}
