package com.creed.simple.route;

import com.creed.simple.testsupport.CamelXmlRoutes;
import com.creed.simple.testsupport.OriginalRequests;
import org.apache.camel.Exchange;
import org.apache.camel.Processor;
import org.apache.camel.RoutesBuilder;
import org.apache.camel.component.mock.MockEndpoint;
import org.apache.camel.spi.Registry;
import org.apache.camel.test.junit5.CamelContextConfiguration;
import org.apache.camel.test.junit5.CamelTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static com.creed.simple.config.OriginalRequestRoutePolicyFactory.originalMessage;
import static com.creed.simple.config.OriginalRequestRoutePolicyFactory.originalRequest;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code POST /api/fulfillment} end to end through the real {@code fulfillment} route of {@code camel-context.xml}
 * (plus its two {@code enrich-*} routers), with the real processors and aggregation strategies.
 *
 * <p>The {@code direct:} endpoints that leave the unit are mocked and skipped: the two bulk fetches (the only HTTP,
 * via {@link RemoteClusterProcessor} - covered by {@link FetchBulkRouteTest}) and the wireTap'd notification. A
 * skipped mock stands in for the WHOLE route behind it, so its {@code whenAnyExchangeReceived} must produce what that
 * route would: the {@code source} / {@code branchStatus} / {@code branchError} headers and the branch body. The
 * enrichment routers are mocked without skipping - recorded, and still run.
 */
class FulfillmentRouteTest extends CamelTestSupport {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final String CATALOG = """
            [{"name":"book","stock":10},{"name":"pen","stock":1}]""";
    private static final String ORDERS = """
            [{"id":"o1","customer":"ann","item":"book","quantity":2,"total":50.0,"status":"NEW"},
             {"id":"o2","customer":"bob","item":"pen","quantity":5,"total":20.0,"status":"PAID"},
             {"id":"o3","customer":"cid","item":"book","quantity":1,"total":25.0,"status":"SHIPPED"},
             {"id":"o4","customer":"dee","item":"book","quantity":6,"total":600.0,"status":"PAID"},
             {"id":"o5","customer":"eve","item":"lamp","quantity":1,"total":30.0,"status":"NEW"}]""";

    // the route's executorService refs; Camel does not shut down an executor it was handed
    private final ExecutorService aggregatePoolA = Executors.newFixedThreadPool(4);
    private final ExecutorService notificationPoolB = Executors.newSingleThreadExecutor();

    @Override
    public void configureContext(CamelContextConfiguration configuration) {
        super.configureContext(configuration);
        configuration
                .withMockEndpointsAndSkip("direct:(fetch-.*-bulk|fulfillment-notification)")
                .withMockEndpoints("direct:enrich-*");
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
        return CamelXmlRoutes.load(context, "camel-context.xml", "fulfillment", "enrich-shipping", "enrich-risk");
    }

    @AfterEach
    void shutdownPools() {
        aggregatePoolA.shutdownNow();
        notificationPoolB.shutdownNow();
    }

    @Test
    @SuppressWarnings("unchecked")
    void keepsOnlyFulfillableOrdersThenEnrichesAndNotifies() throws Exception {
        MockEndpoint catalog = branch("catalog", ok("catalog", CATALOG));
        MockEndpoint order = branch("order", ok("order", ORDERS));
        // an absent JSON body means "no faults": both branches see false, and no body (cleared for the multicast)
        catalog.expectedHeaderReceived("failCatalog", false);
        order.expectedHeaderReceived("failOrder", false);
        catalog.message(0).body().isNull();
        mock("direct:enrich-shipping").expectedMessageCount(1);
        mock("direct:enrich-risk").expectedMessageCount(1);
        MockEndpoint notification = mock("direct:fulfillment-notification");
        notification.expectedMessageCount(1);

        Exchange result = template.send("direct:fulfillment", e -> e.getMessage().setBody(null));

        assertThat(result.getException()).isNull();
        MockEndpoint.assertIsSatisfied(context);
        Map<String, Object> body = result.getMessage().getBody(Map.class);
        // o2: not enough pen stock; o3: SHIPPED; o5: lamp not in the catalog
        assertThat(body.get("summary")).isEqualTo(Map.of(
                "totalOrders", 5, "fulfillable", 2, "filteredOut", 3, "catalogItems", 2));
        assertThat((List<Map<String, Object>>) body.get("fulfillable"))
                .extracting(o -> o.get("id")).containsExactly("o1", "o4");
        assertThat(body.get("enrichment")).isEqualTo(Map.of(
                "shipping", Map.of("estimatedShippingDays", Map.of("o1", 1, "o4", 2), "carrier", "creed-logistics"),
                "risk", Map.of("riskLevel", Map.of("o1", "LOW", "o4", "HIGH"), "model", "v1")));
        assertThat(result.getMessage().getHeader(Exchange.HTTP_RESPONSE_CODE)).isNull();
        // the tap gets a copy of the finished body
        assertThat(notification.getExchanges().getFirst().getMessage().getBody(Map.class))
                .containsEntry("summary", body.get("summary"));
    }

    @Test
    void aFailedBranchShortCircuitsToA502FailureEnvelope() throws Exception {
        MockEndpoint catalog = branch("catalog", ok("catalog", CATALOG));
        MockEndpoint order = branch("order", failed("order", 500));
        // the fault-injection flags travel from the JSON body to the fetch branches as headers
        catalog.expectedHeaderReceived("failCatalog", false);
        order.expectedHeaderReceived("failOrder", true);
        mock("direct:enrich-shipping").expectedMessageCount(0);
        mock("direct:enrich-risk").expectedMessageCount(0);
        mock("direct:fulfillment-notification").expectedMessageCount(0);

        Exchange result = template.send("direct:fulfillment", e -> e.getMessage().setBody(Map.of("failOrder", true)));

        MockEndpoint.assertIsSatisfied(context);
        assertThat(result.getException()).isNull();
        assertThat(result.getMessage().getHeader(Exchange.HTTP_RESPONSE_CODE)).isEqualTo(502);
        assertThat(result.getMessage().getBody(Map.class))
                .containsEntry("status", "FAILED")
                .containsEntry("downstreamStatus", 500)
                .containsEntry("errors", List.of(error("order", 500)));
    }

    @Test
    void aDownstream4xxIsPassedThroughUnchanged() throws Exception {
        branch("catalog", failed("catalog", 404));
        branch("order", ok("order", ORDERS));

        Exchange result = template.send("direct:fulfillment", e -> e.getMessage().setBody(Map.of("failCatalog", true)));

        assertThat(result.getMessage().getHeader(Exchange.HTTP_RESPONSE_CODE)).isEqualTo(404);
        assertThat(result.getMessage().getBody(Map.class)).containsEntry("downstreamStatus", 404);
    }

    @Test
    @SuppressWarnings("unchecked")
    void twoFailedBranchesReportTheWorstStatusAndBothErrors() throws Exception {
        branch("catalog", failed("catalog", 404));
        branch("order", failed("order", 503));

        Exchange result = template.send("direct:fulfillment",
                e -> e.getMessage().setBody(Map.of("failCatalog", true, "failOrder", true)));

        assertThat(result.getMessage().getHeader(Exchange.HTTP_RESPONSE_CODE)).isEqualTo(502);
        Map<String, Object> body = result.getMessage().getBody(Map.class);
        assertThat(body).containsEntry("downstreamStatus", 503);
        // parallel branches: aggregation order is completion order
        assertThat((List<Object>) body.get("errors"))
                .containsExactlyInAnyOrder(error("catalog", 404), error("order", 503));
    }

    /**
     * Without {@link OriginalRequests#seed} every {@code originalRequest(exchange)} in the pipeline is {@code null}:
     * the policy only stores it for a {@code servlet:} JSON request. Seeded, it reaches the parallel fetch branches
     * ({@code aggregatePoolA}), the enrichment routers and the wireTap copy ({@code notificationPoolB}).
     */
    @Test
    void theOriginalRequestIsSeenOnEveryThreadOfThePipeline() throws Exception {
        String json = "{\"failCatalog\":false,\"traceNote\":\"from-test\"}";
        MockEndpoint catalog = branch("catalog", ok("catalog", CATALOG));
        MockEndpoint order = branch("order", ok("order", ORDERS));
        MockEndpoint notification = mock("direct:fulfillment-notification");
        notification.expectedMessageCount(1);

        Exchange result = template.send("direct:fulfillment", e -> {
            OriginalRequests.seed(e, json, Map.of("X-Request-Id", "r-42"));
            // what the json binding would have made of that body
            e.getMessage().setBody(Map.of("failCatalog", false, "traceNote", "from-test"));
        });

        MockEndpoint.assertIsSatisfied(context);
        assertThat(result.getException()).isNull();
        assertThat(originalRequest(result)).isEqualTo(json);
        for (MockEndpoint seen : List.of(catalog, order, mock("direct:enrich-shipping"), mock("direct:enrich-risk"), notification)) {
            Exchange copy = seen.getExchanges().getFirst();
            assertThat(originalRequest(copy)).as(seen.getEndpointUri()).isEqualTo(json);
            assertThat(originalMessage(copy).getHeader("x-request-id")).isEqualTo("r-42");
        }
    }

    private MockEndpoint mock(String directUri) {
        return getMockEndpoint("mock:" + directUri);
    }

    /** The mock standing in for {@code direct:fetch-<source>-bulk}, answering with {@code reply}. */
    private MockEndpoint branch(String source, Processor reply) {
        MockEndpoint endpoint = mock("direct:fetch-" + source + "-bulk");
        endpoint.expectedMessageCount(1);
        endpoint.whenAnyExchangeReceived(reply);
        return endpoint;
    }

    /** What {@code fetch-*-bulk} leaves on a branch when the cluster answered: the JSON as a {@code JsonNode}. */
    private static Processor ok(String source, String json) {
        return e -> {
            e.getMessage().setHeader("source", source);
            e.getMessage().setHeader("branchStatus", 200);
            e.getMessage().setBody(JSON.readTree(json));
        };
    }

    /** What {@link RemoteClusterProcessor}'s resilient path leaves on a branch when the cluster failed. */
    private static Processor failed(String source, int status) {
        return e -> {
            e.getMessage().setHeader("source", source);
            e.getMessage().setHeader("branchError", true);
            e.getMessage().setHeader("branchStatus", status);
            e.getMessage().setBody(error(source, status));
        };
    }

    private static Map<String, Object> error(String source, int status) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("source", source);
        error.put("status", status);
        error.put("message", "HTTP " + status);
        return error;
    }
}
