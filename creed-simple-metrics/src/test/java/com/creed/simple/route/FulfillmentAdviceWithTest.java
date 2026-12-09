package com.creed.simple.route;

import com.creed.simple.testsupport.CamelXmlRoutes;
import org.apache.camel.EndpointInject;
import org.apache.camel.Exchange;
import org.apache.camel.Processor;
import org.apache.camel.RoutesBuilder;
import org.apache.camel.builder.AdviceWith;
import org.apache.camel.builder.AdviceWithRouteBuilder;
import org.apache.camel.component.mock.MockEndpoint;
import org.apache.camel.spi.Registry;
import org.apache.camel.test.junit5.CamelTestSupport;
import org.apache.camel.test.junit5.TestExecutionConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The real {@code fulfillment} route of {@code camel-context.xml}, rewritten per test with {@link AdviceWith} so its
 * edges and its middle go to {@code mock:} endpoints - instead of the context-wide {@code withMockEndpoints*} patterns of
 * {@link FulfillmentRouteTest}. Advice targets ONE route by id and can change it anywhere:
 * <ul>
 *   <li>{@code weaveByToUri(..).replace()} - swap a {@code <to>} (here inside the multicast) for a mock;</li>
 *   <li>{@code interceptSendToEndpoint(..).skipSendToOriginalEndpoint()} - catch a send at the endpoint, wireTap
 *       included (the tap stays asynchronous);</li>
 *   <li>{@code weaveByToString(..).after()} - add a mock in the MIDDLE of the route, to read an intermediate body;</li>
 *   <li>{@code weaveAddLast()} - add a mock at the end;</li>
 *   <li>{@code replaceFromWith(..)} - give the route another entry point.</li>
 * </ul>
 * {@code withUseAdviceWith(true)}: the context is NOT started before the test method - advise, then
 * {@code context.start()}. Forgetting the start leaves every route stopped.
 */
class FulfillmentAdviceWithTest extends CamelTestSupport {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @EndpointInject("mock:catalog")
    MockEndpoint catalog;
    @EndpointInject("mock:order")
    MockEndpoint order;
    @EndpointInject("mock:filtered")
    MockEndpoint filtered;
    @EndpointInject("mock:notify")
    MockEndpoint notify;
    @EndpointInject("mock:result")
    MockEndpoint result;

    private final ExecutorService aggregatePoolA = Executors.newFixedThreadPool(4);
    private final ExecutorService notificationPoolB = Executors.newSingleThreadExecutor();

    @Override
    public void configureTest(TestExecutionConfiguration configuration) {
        super.configureTest(configuration);
        configuration.withUseAdviceWith(true);
    }

    @Override
    protected void bindToRegistry(Registry registry) {
        registry.bind("fulfillmentRequestProcessor", new FulfillmentRequestProcessor());
        registry.bind("fulfillmentAggregateStrategy", new FulfillmentAggregateStrategy());
        registry.bind("failureResponseProcessor", new FailureResponseProcessor());
        registry.bind("fulfillmentFilterProcessor", new FulfillmentFilterProcessor());
        registry.bind("enrichmentAggregateStrategy", new EnrichmentAggregateStrategy());
        registry.bind("fulfillmentEnricher", new FulfillmentEnricher());
        registry.bind("aggregatePoolA", aggregatePoolA);
        registry.bind("notificationPoolB", notificationPoolB);
    }

    @Override
    protected RoutesBuilder[] createRouteBuilders() throws Exception {
        // the enrichment routers stay real; fetch-*-bulk and fulfillment-notification are not loaded at all -
        // the advice below makes sure nothing is sent to them
        return CamelXmlRoutes.load(context, "camel-context.xml", "fulfillment", "enrich-shipping", "enrich-risk");
    }

    @AfterEach
    void shutdownPools() {
        aggregatePoolA.shutdownNow();
        notificationPoolB.shutdownNow();
    }

    /** The advice every test shares: both edges and the middle of the route onto mocks. */
    private void adviseFulfillment(AdviceWithRouteBuilder a) throws Exception {
        // 1. the two bulk fetches inside the multicast -> mocks that answer for the whole fetch route
        a.weaveByToUri("direct:fetch-catalog-bulk").replace().to("mock:catalog");
        a.weaveByToUri("direct:fetch-order-bulk").replace().to("mock:order");
        // 2. the wireTap'd notification: intercepted at the endpoint, still fired asynchronously by the tap
        a.interceptSendToEndpoint("direct:fulfillment-notification").skipSendToOriginalEndpoint().to("mock:notify");
        // 3. a mock right after the filter processor: the body between filter and enrichment.
        //    The regex must match the node itself: ".*fulfillmentFilterProcessor.*" also matches the enclosing
        //    <choice> (its toString() lists its children), weaving the mock in twice.
        a.weaveByToString("process\\[ref:fulfillmentFilterProcessor\\]").after().to("mock:filtered");
        // 4. a mock at the very end: what the REST binding would serialise
        a.weaveAddLast().to("mock:result");
    }

    @Test
    @SuppressWarnings("unchecked")
    void advisedEdgesAndMiddleSeeTheWholeSuccessfulRun() throws Exception {
        AdviceWith.adviceWith(context, "fulfillment", this::adviseFulfillment);
        context.start();

        catalog.whenAnyExchangeReceived(reply("catalog", "[{\"name\":\"book\",\"stock\":5}]"));
        order.whenAnyExchangeReceived(reply("order", """
                [{"id":"o1","item":"book","quantity":2,"total":80.0,"status":"NEW"},
                 {"id":"o2","item":"book","quantity":1,"total":10.0,"status":"SHIPPED"}]"""));
        catalog.expectedHeaderReceived("failCatalog", false);
        filtered.expectedMessageCount(1);
        notify.expectedMessageCount(1);
        result.expectedMessageCount(1);

        template.sendBody("direct:fulfillment", null);

        MockEndpoint.assertIsSatisfied(context);
        // middle: filtered, not yet enriched
        Map<String, Object> afterFilter = filtered.getExchanges().getFirst().getMessage().getBody(Map.class);
        assertThat(afterFilter).containsOnlyKeys("summary", "fulfillable");
        assertThat((Map<String, Object>) afterFilter.get("summary")).containsEntry("fulfillable", 1);
        // end: enriched
        Map<String, Object> end = result.getExchanges().getFirst().getMessage().getBody(Map.class);
        assertThat((Map<String, Object>) end.get("enrichment")).containsOnlyKeys("shipping", "risk");
    }

    @Test
    void aFailedBranchNeverReachesTheMiddleOrTheTap() throws Exception {
        AdviceWith.adviceWith(context, "fulfillment", this::adviseFulfillment);
        context.start();

        catalog.whenAnyExchangeReceived(reply("catalog", "[]"));
        order.whenAnyExchangeReceived(e -> {
            e.getMessage().setHeader("source", "order");
            e.getMessage().setHeader("branchError", true);
            e.getMessage().setHeader("branchStatus", 503);
            e.getMessage().setBody(Map.of("source", "order", "status", 503));
        });
        order.expectedHeaderReceived("failOrder", true);
        filtered.expectedMessageCount(0);
        notify.expectedMessageCount(0);
        result.expectedMessageCount(1);
        result.expectedHeaderReceived(Exchange.HTTP_RESPONSE_CODE, 502);

        template.sendBody("direct:fulfillment", Map.of("failOrder", true));

        MockEndpoint.assertIsSatisfied(context);
        assertThat(result.getExchanges().getFirst().getMessage().getBody(Map.class))
                .containsEntry("status", "FAILED")
                .containsEntry("errors", List.of(Map.of("source", "order", "status", 503)));
    }

    @Test
    void replaceFromWithGivesTheRouteAnotherEntryPoint() throws Exception {
        AdviceWith.adviceWith(context, "fulfillment", a -> {
            adviseFulfillment(a);
            // e.g. drive a route whose real consumer is servlet:/timer:/jms: from a plain direct: in the test
            a.replaceFromWith("direct:test-fulfillment");
        });
        context.start();

        catalog.whenAnyExchangeReceived(reply("catalog", "[]"));
        order.whenAnyExchangeReceived(reply("order", "[]"));
        result.expectedMessageCount(1);

        template.sendBody("direct:test-fulfillment", null);

        result.assertIsSatisfied();
        // the original consumer is gone
        assertThat(context.getRoute("fulfillment").getEndpoint().getEndpointUri()).isEqualTo("direct://test-fulfillment");
    }

    /** What a {@code fetch-*-bulk} route leaves on a branch when its cluster answered. */
    private static Processor reply(String source, String json) {
        return e -> {
            e.getMessage().setHeader("source", source);
            e.getMessage().setHeader("branchStatus", 200);
            e.getMessage().setBody(JSON.readTree(json));
        };
    }
}
