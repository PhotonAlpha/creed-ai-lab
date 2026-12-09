package com.creed.simple.route;

import org.apache.camel.RoutesBuilder;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.component.mock.MockEndpoint;
import org.apache.camel.test.junit5.CamelContextConfiguration;
import org.apache.camel.test.junit5.CamelTestSupport;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The {@code /api/fulfillment} processors one at a time, each in a Java-DSL route of its own built by
 * {@link #createRouteBuilder()}: {@code direct:<processor> -> process(..) -> direct:next-<step>}. The
 * {@code direct:next-*} endpoints have no consumer - they are mocked and skipped, so each mock is where the
 * test reads what the processor handed to the next step.
 *
 * <p>The processors in their real pipeline: {@link FulfillmentRouteTest}.
 */
class FulfillmentProcessorsRouteTest extends CamelTestSupport {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Override
    public void configureContext(CamelContextConfiguration configuration) {
        super.configureContext(configuration);
        configuration.withMockEndpointsAndSkip("direct:next-*");
    }

    @Override
    protected RoutesBuilder createRouteBuilder() {
        return new RouteBuilder() {
            @Override
            public void configure() {
                from("direct:fulfillment-request").routeId("fulfillment-request")
                        .process(new FulfillmentRequestProcessor())
                        .to("direct:next-fetch");

                from("direct:fulfillment-filter").routeId("fulfillment-filter")
                        .process(new FulfillmentFilterProcessor())
                        .to("direct:next-enrich");

                from("direct:failure-response").routeId("failure-response")
                        .process(new FailureResponseProcessor())
                        .to("direct:next-respond");

                from("direct:plain").routeId("plain")
                        .process(new PlainProcessor())
                        .to("direct:next-notify");
            }
        };
    }

    // ------------------------------------------------------------ FulfillmentRequestProcessor

    @Test
    void requestLiftsTheFaultFlagsIntoHeadersAndClearsTheBody() throws Exception {
        MockEndpoint fetch = getMockEndpoint("mock:direct:next-fetch");
        fetch.expectedMessageCount(1);
        fetch.expectedHeaderReceived("failCatalog", true);
        fetch.expectedHeaderReceived("failOrder", false);
        fetch.message(0).body().isNull();

        template.sendBody("direct:fulfillment-request", Map.of("failCatalog", true));

        fetch.assertIsSatisfied();
    }

    @Test
    void requestWithoutABodyOrWithNonBooleanFlagsMeansNoFaults() throws Exception {
        MockEndpoint fetch = getMockEndpoint("mock:direct:next-fetch");
        fetch.expectedMessageCount(2);

        template.sendBody("direct:fulfillment-request", null);
        // only a JSON boolean true counts: the binding hands "true" over as a String
        template.sendBody("direct:fulfillment-request", Map.of("failCatalog", "true", "failOrder", 1));

        fetch.assertIsSatisfied();
        assertThat(fetch.getExchanges()).allSatisfy(e -> assertThat(e.getMessage().getHeaders())
                .containsEntry("failCatalog", false)
                .containsEntry("failOrder", false));
    }

    // ------------------------------------------------------------ FulfillmentFilterProcessor

    @Test
    @SuppressWarnings("unchecked")
    void filterKeepsActionableOrdersWhoseItemHasEnoughStock() throws Exception {
        MockEndpoint enrich = getMockEndpoint("mock:direct:next-enrich");
        enrich.expectedMessageCount(1);

        template.sendBody("direct:fulfillment-filter", Map.of(
                "catalog", JSON.readTree("[{\"name\":\"book\",\"stock\":3},{\"name\":\"pen\",\"stock\":0}]"),
                "order", JSON.readTree("""
                        [{"id":"o1","customer":"ann","item":"book","quantity":3,"total":30.0,"status":"PAID"},
                         {"id":"o2","customer":"bob","item":"book","quantity":4,"total":40.0,"status":"NEW"},
                         {"id":"o3","customer":"cid","item":"pen","quantity":1,"total":2.0,"status":"NEW"},
                         {"id":"o4","customer":"dee","item":"book","quantity":1,"total":10.0,"status":"CANCELLED"}]""")));

        enrich.assertIsSatisfied();
        Map<String, Object> body = enrich.getExchanges().getFirst().getMessage().getBody(Map.class);
        assertThat(body.get("summary")).isEqualTo(Map.of(
                "totalOrders", 4, "fulfillable", 1, "filteredOut", 3, "catalogItems", 2));
        // stock == quantity is enough; the order is reshaped into a plain map
        assertThat((List<Map<String, Object>>) body.get("fulfillable")).containsExactly(Map.of(
                "id", "o1", "customer", "ann", "item", "book", "quantity", 3, "total", 30.0, "status", "PAID"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void filterWithoutACatalogFulfilsNothing() throws Exception {
        MockEndpoint enrich = getMockEndpoint("mock:direct:next-enrich");
        enrich.expectedMessageCount(1);
        Map<String, Object> aggregate = new HashMap<>();
        aggregate.put("order", JSON.readTree("[{\"id\":\"o1\",\"item\":\"book\",\"quantity\":1,\"status\":\"NEW\"}]"));

        template.sendBody("direct:fulfillment-filter", aggregate);

        enrich.assertIsSatisfied();
        Map<String, Object> body = enrich.getExchanges().getFirst().getMessage().getBody(Map.class);
        assertThat((Map<String, Object>) body.get("summary"))
                .containsEntry("totalOrders", 1).containsEntry("fulfillable", 0).containsEntry("catalogItems", 0);
    }

    // ------------------------------------------------------------ FailureResponseProcessor

    @Test
    void failureMapsADownstream5xxTo502() throws Exception {
        MockEndpoint respond = getMockEndpoint("mock:direct:next-respond");
        respond.expectedMessageCount(1);
        respond.expectedHeaderReceived("CamelHttpResponseCode", 502);
        List<Map<String, Object>> errors = List.of(Map.of("source", "order", "status", 503));

        template.sendBodyAndHeader("direct:failure-response", Map.of("errors", errors), "downstreamStatus", 503);

        respond.assertIsSatisfied();
        assertThat(respond.getExchanges().getFirst().getMessage().getBody(Map.class))
                .containsEntry("status", "FAILED")
                .containsEntry("downstreamStatus", 503)
                .containsEntry("errors", errors);
    }

    @Test
    void failurePassesADownstream4xxThrough() throws Exception {
        MockEndpoint respond = getMockEndpoint("mock:direct:next-respond");
        respond.expectedHeaderReceived("CamelHttpResponseCode", 404);

        template.sendBodyAndHeader("direct:failure-response", Map.of("errors", List.of()), "downstreamStatus", 404);

        respond.assertIsSatisfied();
    }

    @Test
    void failureWithoutStatusOrAggregateIsA502WithNoErrors() throws Exception {
        MockEndpoint respond = getMockEndpoint("mock:direct:next-respond");
        respond.expectedHeaderReceived("CamelHttpResponseCode", 502);

        template.sendBody("direct:failure-response", null);

        respond.assertIsSatisfied();
        assertThat(respond.getExchanges().getFirst().getMessage().getBody(Map.class))
                .containsEntry("downstreamStatus", 502)
                .containsEntry("errors", List.of());
    }

    // ------------------------------------------------------------ PlainProcessor

    @Test
    void plainOnlyLogsAndLeavesTheMessageAlone() throws Exception {
        MockEndpoint notify = getMockEndpoint("mock:direct:next-notify");
        notify.expectedBodiesReceived(Map.of("summary", Map.of("fulfillable", 1)));
        notify.expectedHeaderReceived("x", "y");

        template.sendBodyAndHeader("direct:plain", Map.of("summary", Map.of("fulfillable", 1)), "x", "y");

        notify.assertIsSatisfied();
    }
}
