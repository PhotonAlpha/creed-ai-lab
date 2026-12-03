package com.creed.simple.config;

import org.apache.camel.CamelContext;
import org.apache.camel.Endpoint;
import org.apache.camel.Exchange;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.impl.DefaultCamelContext;
import org.apache.camel.spi.RoutePolicy;
import org.apache.camel.support.DefaultExchange;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.io.InputStream;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static com.creed.simple.config.OriginalRequestRoutePolicyFactory.carryOver;
import static com.creed.simple.config.OriginalRequestRoutePolicyFactory.originalRequest;
import static com.creed.simple.config.OriginalRequestRoutePolicyFactory.originalRequestInfo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The original request (request line, configured headers, JSON body) is read-only to route code: no ordinary property write or removal reaches it, while
 * multicast branches and wireTap copies still see it. The policy is driven directly - a {@code servlet:}
 * consumer needs a servlet container - on an exchange whose from-endpoint is a {@code servlet:} one.
 */
class OriginalRequestRoutePolicyFactoryTest {

    private static final String JSON = "{\"orderId\":\"o-1\",\"items\":[1,2]}";

    private final CamelContext camel = new DefaultCamelContext();
    private final RoutePolicy policy = new OriginalRequestRoutePolicyFactory(List.of("Content-Type", "X-Request-Id", " Accept ", ""))
            .createRoutePolicy(camel, "rest", null);

    @BeforeEach
    void start() {
        camel.start();
    }

    @AfterEach
    void stop() {
        camel.stop();
    }

    /** A request as the servlet consumer hands it over: a one-shot stream from a {@code servlet:} endpoint. */
    private Exchange restRequest(String uri, String contentType) {
        Endpoint from = mock(Endpoint.class);
        when(from.getEndpointUri()).thenReturn(uri);
        Exchange exchange = new DefaultExchange(camel);
        exchange.getExchangeExtension().setFromEndpoint(from);
        exchange.getIn().setHeader(Exchange.CONTENT_TYPE, contentType);
        exchange.getIn().setHeader(Exchange.HTTP_METHOD, "POST");
        exchange.getIn().setHeader(Exchange.HTTP_URI, "/simple/camel/api/fulfillment");
        exchange.getIn().setHeader(Exchange.HTTP_QUERY, "fail=catalog");
        exchange.getIn().setHeader("x-request-id", "r-1");
        exchange.getIn().setHeader("Accept", List.of("application/json", "text/plain"));
        exchange.getIn().setHeader("User-Agent", "curl/8"); // not configured
        exchange.getIn().setBody(new ByteArrayInputStream(JSON.getBytes(StandardCharsets.UTF_8)));
        policy.onExchangeBegin(null, exchange);
        return exchange;
    }

    @Test
    void keepsTheJsonBodyAndPutsItBackForTheBinding() {
        Exchange exchange = restRequest("servlet:/api/fulfillment", "application/json; charset=UTF-8");

        assertThat(originalRequest(exchange)).isEqualTo(JSON);
        assertThat(exchange.getIn().getBody()).isEqualTo(JSON);
        // not an ordinary property: nothing under the old key for route code to overwrite
        assertThat(exchange.getProperties()).doesNotContainKey("originalRequest");
    }

    @Test
    void ordinaryPropertyWritesDoNotReachIt() {
        Exchange exchange = restRequest("servlet:/api/fulfillment", "application/json");

        exchange.setProperty("originalRequest", "tampered");
        assertThat(originalRequest(exchange)).isEqualTo(JSON);
        exchange.removeProperty("originalRequest");
        exchange.removeProperties("*");
        assertThat(originalRequest(exchange)).isEqualTo(JSON);
    }

    @Test
    void setOnceTheNestedRoutesDoNotReplaceIt() {
        Exchange exchange = restRequest("servlet:/api/fulfillment", "application/json");
        // a direct: route entered later sees the same exchange begin again, with the body already a Map
        exchange.getIn().setBody("{\"rebound\":true}");
        policy.onExchangeBegin(null, exchange);

        assertThat(originalRequest(exchange)).isEqualTo(JSON);
    }

    @Test
    void bodyOnlyForJsonRequestsFromAServletConsumer() {
        Exchange upload = restRequest("servlet:/api/upload", "multipart/form-data; boundary=x");
        assertThat(originalRequest(upload)).isNull();
        // the multipart stream stays untouched, the request line and headers are still kept
        assertThat(upload.getIn().getBody()).isInstanceOf(InputStream.class);
        assertThat(originalRequestInfo(upload).method()).isEqualTo("POST");

        Exchange timer = restRequest("timer:tick", "application/json");
        assertThat(originalRequestInfo(timer)).isNull();
        assertThat(originalRequest(timer)).isNull();
    }

    @Test
    void keepsTheRequestLineAndOnlyTheConfiguredHeaders() {
        var request = originalRequestInfo(restRequest("servlet:/api/fulfillment", "application/json"));

        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.uri()).isEqualTo("/simple/camel/api/fulfillment");
        assertThat(request.query()).isEqualTo("fail=catalog");
        assertThat(request.body()).isEqualTo(JSON);
        assertThat(request.headers()).containsOnlyKeys("Content-Type", "X-Request-Id", "Accept");
        // case-insensitive both ways, a repeated header flattened to one value
        assertThat(request.header("X-REQUEST-ID")).isEqualTo("r-1");
        assertThat(request.header("accept")).isEqualTo("application/json, text/plain");
        assertThat(request.header("User-Agent")).isNull();
    }

    @Test
    void laterHeaderChangesDoNotReachItAndItCannotBeChanged() {
        Exchange exchange = restRequest("servlet:/api/fulfillment", "application/json");
        var request = originalRequestInfo(exchange);

        exchange.getIn().setHeader("X-Request-Id", "tampered");
        exchange.getIn().removeHeaders("Camel*");
        assertThat(originalRequestInfo(exchange).header("X-Request-Id")).isEqualTo("r-1");
        assertThat(originalRequestInfo(exchange).method()).isEqualTo("POST");
        assertThatThrownBy(() -> request.headers().put("X-Request-Id", "tampered"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void multicastBranchesAndWireTapCopiesSeeItButCannotRemoveIt() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        CountDownLatch tapped = new CountDownLatch(1);
        camel.addRoutes(new RouteBuilder() {
            @Override
            public void configure() {
                from("direct:in")
                        .multicast().parallelProcessing().to("direct:a", "direct:b").end()
                        .wireTap("direct:tap")
                        .process(e -> seen.add("main:" + originalRequest(e)));
                // each branch tries both ways of losing it first
                from("direct:a").removeProperties("*").process(e -> seen.add("a:" + originalRequest(e)));
                from("direct:b").setProperty("originalRequest", constant("tampered"))
                        .process(e -> seen.add("b:" + originalRequest(e)));
                from("direct:tap").process(e -> {
                    seen.add("tap:" + originalRequest(e));
                    seen.add("tap-header:" + originalRequestInfo(e).header("X-Request-Id"));
                    tapped.countDown();
                });
            }
        });
        Exchange exchange = restRequest("servlet:/api/fulfillment", "application/json");

        camel.createProducerTemplate().send("direct:in", exchange);

        assertThat(tapped.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(exchange.getException()).isNull();
        assertThat(seen).containsExactlyInAnyOrder("a:" + JSON, "b:" + JSON, "main:" + JSON, "tap:" + JSON,
                "tap-header:r-1");
    }

    @Test
    void carriedOverOntoANewExchangeOnlyWhenItHasNone() {
        Exchange exchange = restRequest("servlet:/api/fulfillment", "application/json");
        Exchange fresh = new DefaultExchange(camel);

        carryOver(exchange, fresh);
        assertThat(originalRequest(fresh)).isEqualTo(JSON);
        assertThat(originalRequestInfo(fresh)).isSameAs(originalRequestInfo(exchange));

        Exchange other = restRequest("servlet:/api/other", "application/json");
        other.getIn().setBody("x");
        carryOver(new DefaultExchange(camel), other);
        assertThat(originalRequest(other)).isEqualTo(JSON);
    }
}
