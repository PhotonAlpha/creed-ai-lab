package com.creed.simple.route;

import com.creed.simple.testsupport.CamelXmlRoutes;
import org.apache.camel.Exchange;
import org.apache.camel.Processor;
import org.apache.camel.RoutesBuilder;
import org.apache.camel.spi.Registry;
import org.apache.camel.test.junit5.CamelTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Answers;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The whole {@code /api/fulfillment} pipeline - the real XML routes, the bulk fetches included - with the
 * collaborators replaced by <b>Mockito</b> instead of {@code MockEndpoint}s (compare {@link FulfillmentRouteTest}).
 *
 * <p>Where each piece goes:
 * <ol>
 *   <li><b>{@code @Mock} / {@code @Spy} fields</b>: {@link MockitoExtension} creates them before
 *       {@code CamelTestSupport} builds the context, so {@link #bindToRegistry} already sees them;</li>
 *   <li><b>{@link #bindToRegistry}</b>: bind the mocks (or real objects built on them) - references only, no
 *       stubbing;</li>
 *   <li><b>{@code when(..)} in the test method</b>, before {@code template.send(..)}: a stub is only looked up
 *       when an exchange calls the mock, and stubs written here are the ones the strict
 *       {@code MockitoExtension} expects this test to use;</li>
 *   <li><b>{@code verify(..)} after the send</b>, with {@code timeout(..)} for calls on another thread
 *       (wireTap on {@code notificationPoolB}).</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
class FulfillmentMockitoRouteTest extends CamelTestSupport {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String CATALOG_URL = "https://catalog-resource/api/catalog/bulk?fail=false";
    private static final String ORDER_URL = "https://order-resource/api/order/bulk?fail=false";

    /**
     * RestClient is a fluent API ({@code get().uri(..).retrieve().body(..)}): deep stubs let one {@code when} stub
     * the whole chain. Each distinct {@code uri(..)} argument gets its own chain, so the two clusters answer
     * independently.
     */
    @Mock(answer = Answers.RETURNS_DEEP_STUBS)
    RestClient restClient;

    /** A spy is the real processor, recorded: the business logic still runs, verify() can count the calls. */
    @Spy
    FulfillmentFilterProcessor filter;

    @Spy
    FulfillmentEnricher enricher;

    /** {@code plainProcessor} of the wireTap'd notification route: a pure mock, it only has to be called. */
    @Mock
    Processor notification;

    private final ExecutorService aggregatePoolA = Executors.newFixedThreadPool(4);
    private final ExecutorService notificationPoolB = Executors.newSingleThreadExecutor();

    @Override
    protected void bindToRegistry(Registry registry) {
        // real processor, mocked HTTP client underneath
        registry.bind("remoteClusterProcessor", new RemoteClusterProcessor(restClient));
        registry.bind("fulfillmentFilterProcessor", filter);
        registry.bind("fulfillmentEnricher", enricher);
        registry.bind("plainProcessor", notification);

        registry.bind("fulfillmentRequestProcessor", new FulfillmentRequestProcessor());
        registry.bind("fulfillmentAggregateStrategy", new FulfillmentAggregateStrategy());
        registry.bind("failureResponseProcessor", new FailureResponseProcessor());
        registry.bind("enrichmentAggregateStrategy", new EnrichmentAggregateStrategy());
        registry.bind("aggregatePoolA", aggregatePoolA);
        registry.bind("notificationPoolB", notificationPoolB);
    }

    @Override
    protected RoutesBuilder[] createRouteBuilders() throws Exception {
        return CamelXmlRoutes.load(context, "camel-context.xml", "fulfillment", "fetch-catalog-bulk",
                "fetch-order-bulk", "enrich-shipping", "enrich-risk", "fulfillment-notification");
    }

    @AfterEach
    void shutdownPools() {
        aggregatePoolA.shutdownNow();
        notificationPoolB.shutdownNow();
    }

    @Test
    @SuppressWarnings("unchecked")
    void bothClustersAnswerSoTheOrdersAreFilteredEnrichedAndNotified() throws Exception {
        // when: stub first ...
        when(restClient.get().uri(CATALOG_URL).retrieve().body(JsonNode.class))
                .thenReturn(JSON.readTree("[{\"name\":\"book\",\"stock\":5}]"));
        when(restClient.get().uri(ORDER_URL).retrieve().body(JsonNode.class))
                .thenReturn(JSON.readTree("""
                        [{"id":"o1","item":"book","quantity":2,"total":80.0,"status":"NEW"},
                         {"id":"o2","item":"book","quantity":9,"total":90.0,"status":"NEW"}]"""));

        // ... then send
        Exchange result = template.send("direct:fulfillment", e -> e.getMessage().setBody(null));

        assertThat(result.getException()).isNull();
        Map<String, Object> body = result.getMessage().getBody(Map.class);
        assertThat((List<Map<String, Object>>) body.get("fulfillable")).extracting(o -> o.get("id")).containsExactly("o1");
        assertThat((Map<String, Object>) body.get("enrichment")).containsOnlyKeys("shipping", "risk");

        // verify: after the send
        verify(filter).process(any());
        verify(enricher).shipping(any(), anyMap());
        verify(enricher).risk(any(), anyMap());
        // the wireTap runs on notificationPoolB: wait for it instead of racing it
        verify(notification, timeout(2_000)).process(any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void aClusterErrorStatusEndsInTheFailureEnvelopeAndSkipsTheRest() throws Exception {
        when(restClient.get().uri(CATALOG_URL).retrieve().body(JsonNode.class))
                .thenReturn(JSON.readTree("[]"));
        // thenThrow: RemoteClusterProcessor's resilient path turns it into branchError / branchStatus
        when(restClient.get().uri(ORDER_URL).retrieve().body(JsonNode.class))
                .thenThrow(HttpServerErrorException.create(HttpStatus.SERVICE_UNAVAILABLE, "Service Unavailable",
                        HttpHeaders.EMPTY, null, null));

        Exchange result = template.send("direct:fulfillment", e -> e.getMessage().setBody(null));

        assertThat(result.getMessage().getHeader(Exchange.HTTP_RESPONSE_CODE)).isEqualTo(502);
        assertThat(result.getMessage().getBody(Map.class))
                .containsEntry("downstreamStatus", 503)
                .hasEntrySatisfying("errors", errors -> assertThat((List<Map<String, Object>>) errors)
                        .singleElement().satisfies(e -> assertThat(e).containsEntry("source", "order")));
        verify(filter, never()).process(any());
        verify(enricher, never()).shipping(any(), anyMap());
        // never() on another thread: after(..) keeps watching for a while before it passes
        verify(notification, after(300).never()).process(any());
    }

    @Test
    void aTransportFailureCountsAs503() throws Exception {
        when(restClient.get().uri(CATALOG_URL).retrieve().body(JsonNode.class))
                .thenThrow(new ResourceAccessException("I/O error: Connection refused"));
        when(restClient.get().uri(ORDER_URL).retrieve().body(JsonNode.class))
                .thenReturn(JSON.readTree("[]"));

        Exchange result = template.send("direct:fulfillment", e -> e.getMessage().setBody(null));

        assertThat(result.getMessage().getHeader(Exchange.HTTP_RESPONSE_CODE)).isEqualTo(502);
        assertThat(result.getMessage().getBody(Map.class)).containsEntry("downstreamStatus", 503);
        // deep stubs: verify the LAST link of the chain. Mockito drops only the final call of a when(..) chain from
        // verification - the get() / uri() / retrieve() made while stubbing count, so times(2) on get() sees 4.
        verify(restClient.get().uri(CATALOG_URL).retrieve()).body(JsonNode.class);
        verify(restClient.get().uri(ORDER_URL).retrieve()).body(JsonNode.class);
    }

    @Test
    void aProcessorThatThrowsFailsTheExchangeAndNothingIsNotified() throws Exception {
        when(restClient.get().uri(CATALOG_URL).retrieve().body(JsonNode.class))
                .thenReturn(JSON.readTree("[{\"name\":\"book\",\"stock\":5}]"));
        when(restClient.get().uri(ORDER_URL).retrieve().body(JsonNode.class))
                .thenReturn(JSON.readTree("[]"));
        // on a SPY use doXxx().when(spy).method(): when(spy.process(..)) would run the real process() while stubbing
        // (and process() is void, which when(..) cannot take anyway)
        doThrow(new IllegalStateException("filter broke")).when(filter).process(any());

        Exchange result = template.send("direct:fulfillment", e -> e.getMessage().setBody(null));

        assertThat(result.getException()).isInstanceOf(IllegalStateException.class).hasMessage("filter broke");
        verify(enricher, never()).shipping(any(), anyMap());
        verify(notification, after(300).never()).process(any());
    }
}
