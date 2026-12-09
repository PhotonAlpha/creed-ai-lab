package com.creed.simple.route;

import org.apache.camel.Exchange;
import org.apache.camel.RoutesBuilder;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.component.mock.MockEndpoint;
import org.apache.camel.http.base.HttpOperationFailedException;
import org.apache.camel.test.junit5.CamelContextConfiguration;
import org.apache.camel.test.junit5.CamelTestSupport;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.net.ConnectException;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link CheckoutProcessor}'s five bean methods driven through a Java-DSL route shaped like the {@code checkout}
 * route of {@code camel-context.xml}: {@code doTry} prepare -> hop -> prepare -> hop -> prepare -> hop -> assemble,
 * {@code doCatch} -> failure. The three downstream hops are {@code direct:} endpoints mocked and skipped; each mock
 * answers with the JSON string camel-http would leave as the body, or throws what camel-http would throw.
 */
class CheckoutProcessorRouteTest extends CamelTestSupport {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final CheckoutProcessor checkout = new CheckoutProcessor(JSON);

    @Override
    public void configureContext(CamelContextConfiguration configuration) {
        super.configureContext(configuration);
        configuration.withMockEndpointsAndSkip("direct:hop-*");
    }

    @Override
    protected RoutesBuilder createRouteBuilder() {
        return new RouteBuilder() {
            @Override
            public void configure() {
                from("direct:checkout").routeId("checkout")
                        .doTry()
                            .bean(checkout, "prepareReserve")
                            .to("direct:hop-catalog-reserve")
                            .bean(checkout, "prepareOrder")
                            .to("direct:hop-order-checkout")
                            .bean(checkout, "preparePayment")
                            .to("direct:hop-payment-checkout")
                            .bean(checkout, "assemble")
                        .doCatch(Exception.class)
                            .bean(checkout, "failure")
                        .end();
            }
        };
    }

    @Test
    @SuppressWarnings("unchecked")
    void eachHopGetsAPayloadBuiltFromThePreviousReply() throws Exception {
        MockEndpoint reserve = hop("catalog-reserve", "{\"sku\":\"SKU-1\",\"name\":\"book\",\"total\":42.5}");
        MockEndpoint order = hop("order-checkout", "{\"id\":\"ORD-7\",\"total\":42.5}");
        MockEndpoint payment = hop("payment-checkout", "{\"id\":\"PAY-9\",\"status\":\"AUTHORIZED\"}");

        Exchange result = template.send("direct:checkout",
                e -> e.getMessage().setBody(Map.of("sku", "SKU-1", "quantity", 2, "customer", "ann")));

        MockEndpoint.assertIsSatisfied(context);
        assertThat(json(reserve)).isEqualTo(Map.of("sku", "SKU-1", "quantity", 2));
        // the item name and total come from the reservation, not from the request
        assertThat(json(order)).isEqualTo(Map.of("customer", "ann", "item", "book", "quantity", 2, "total", 42.5));
        // defaults fill what the request left out
        assertThat(json(payment)).isEqualTo(Map.of(
                "orderId", "ORD-7", "customer", "ann", "amount", 42.5, "currency", "SGD", "method", "CARD"));

        Map<String, Object> body = result.getMessage().getBody(Map.class);
        assertThat(body).containsEntry("status", "COMPLETED");
        assertThat((Map<String, Object>) body.get("order")).containsEntry("id", "ORD-7");
        assertThat((Map<String, Object>) body.get("payment")).containsEntry("status", "AUTHORIZED");
        assertThat(result.getMessage().getHeader(Exchange.HTTP_RESPONSE_CODE)).isNull();
    }

    @Test
    void anInvalidRequestIsA400BeforeAnyHop() throws Exception {
        MockEndpoint reserve = getMockEndpoint("mock:direct:hop-catalog-reserve");
        reserve.expectedMessageCount(0);

        Exchange result = template.send("direct:checkout", e -> e.getMessage().setBody(Map.of("sku", " ")));

        reserve.assertIsSatisfied();
        assertThat(result.getMessage().getHeader(Exchange.HTTP_RESPONSE_CODE)).isEqualTo(400);
        assertThat(result.getMessage().getBody(Map.class))
                .containsEntry("step", "request-validation")
                .containsEntry("message", "checkout requires a non-blank 'sku'");
    }

    @Test
    void aDownstream4xxIsPassedThroughWithItsJsonBody() throws Exception {
        hop("catalog-reserve", "{\"name\":\"book\",\"total\":10}");
        failingHop("order-checkout", httpFailure(409, "{\"error\":\"duplicate order\"}"));
        getMockEndpoint("mock:direct:hop-payment-checkout").expectedMessageCount(0);

        Exchange result = template.send("direct:checkout", e -> e.getMessage().setBody(Map.of("sku", "SKU-1")));

        MockEndpoint.assertIsSatisfied(context);
        assertThat(result.getMessage().getHeader(Exchange.HTTP_RESPONSE_CODE)).isEqualTo(409);
        assertThat(result.getMessage().getBody(Map.class))
                .containsEntry("status", "FAILED")
                .containsEntry("step", "order-checkout")
                .containsEntry("downstreamStatus", 409)
                .containsEntry("downstreamBody", Map.of("error", "duplicate order"));
    }

    @Test
    void aDownstream5xxIs502AndANonJsonBodyStaysRaw() throws Exception {
        hop("catalog-reserve", "{\"name\":\"book\",\"total\":10}");
        hop("order-checkout", "{\"id\":\"ORD-1\",\"total\":10}");
        failingHop("payment-checkout", httpFailure(503, "<html>maintenance</html>"));

        Exchange result = template.send("direct:checkout", e -> e.getMessage().setBody(Map.of("sku", "SKU-1")));

        assertThat(result.getMessage().getHeader(Exchange.HTTP_RESPONSE_CODE)).isEqualTo(502);
        assertThat(result.getMessage().getBody(Map.class))
                .containsEntry("step", "payment-checkout")
                .containsEntry("downstreamStatus", 503)
                .containsEntry("downstreamBody", "<html>maintenance</html>");
    }

    @Test
    void aTransportFailureIs502NamingTheStep() throws Exception {
        failingHop("catalog-reserve", new ConnectException("Connection refused"));

        Exchange result = template.send("direct:checkout", e -> e.getMessage().setBody(Map.of("sku", "SKU-1")));

        assertThat(result.getMessage().getHeader(Exchange.HTTP_RESPONSE_CODE)).isEqualTo(502);
        assertThat(result.getMessage().getBody(Map.class))
                .containsEntry("step", "catalog-reserve")
                .hasEntrySatisfying("message", m -> assertThat((String) m).contains("Connection refused"))
                .doesNotContainKey("downstreamStatus");
    }

    /** A hop that answers 2xx with {@code json}, as camel-http leaves it: a String body. */
    private MockEndpoint hop(String name, String json) {
        MockEndpoint hop = getMockEndpoint("mock:direct:hop-" + name);
        hop.expectedMessageCount(1);
        hop.whenAnyExchangeReceived(e -> e.getMessage().setBody(json));
        return hop;
    }

    private void failingHop(String name, Exception failure) {
        MockEndpoint hop = getMockEndpoint("mock:direct:hop-" + name);
        hop.expectedMessageCount(1);
        hop.whenAnyExchangeReceived(e -> {
            throw failure;
        });
    }

    private static HttpOperationFailedException httpFailure(int status, String body) {
        return new HttpOperationFailedException("https://downstream/x", status, "status " + status, null, Map.of(), body);
    }

    /** The JSON request body the processor prepared for a hop. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> json(MockEndpoint hop) {
        return JSON.readValue(hop.getExchanges().getFirst().getMessage().getBody(String.class), Map.class);
    }
}
