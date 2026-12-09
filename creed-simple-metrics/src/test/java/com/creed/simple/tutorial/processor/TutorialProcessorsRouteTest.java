package com.creed.simple.tutorial.processor;

import com.creed.simple.tutorial.strategy.ItemCollectAggregationStrategy;
import org.apache.camel.CamelExecutionException;
import org.apache.camel.Exchange;
import org.apache.camel.RoutesBuilder;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.component.mock.MockEndpoint;
import org.apache.camel.test.junit5.CamelContextConfiguration;
import org.apache.camel.test.junit5.CamelTestSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

/**
 * The tutorial processors, each run by a small Java-DSL route from {@link #createRouteBuilder()}. What a processor
 * hands on goes to a {@code direct:next-*} endpoint, mocked and skipped; the split items go through
 * {@code direct:item-*} routes that are mocked WITHOUT skipping, so the mock records where {@code toD} sent each item
 * and {@link ItemHandleProcessor} still runs behind it.
 *
 * <p>The processors inside the real tutorial routes: {@code TutorialBasicAndDispatchRouteTest},
 * {@code TutorialSplitAndFulfilRouteTest}. {@code ScoreProcessor} / {@code RiskDecisionProcessor} scoring:
 * {@link RiskScoringTest}. {@code AuditProcessor} only sleeps and logs.
 */
class TutorialProcessorsRouteTest extends CamelTestSupport {

    @Override
    public void configureContext(CamelContextConfiguration configuration) {
        super.configureContext(configuration);
        configuration
                .withMockEndpointsAndSkip("direct:next-*")
                .withMockEndpoints("direct:item-*");
    }

    @Override
    protected RoutesBuilder createRouteBuilder() {
        return new RouteBuilder() {
            @Override
            public void configure() {
                from("direct:validate").routeId("validate")
                        .process(new OrderValidateProcessor())
                        .to("direct:next-enrich");

                from("direct:enrich").routeId("enrich")
                        .process(new OrderEnrichProcessor())
                        .to("direct:next-reply");

                from("direct:dispatch-response").routeId("dispatch-response")
                        .process(new DispatchResponseProcessor())
                        .to("direct:next-reply");

                from("direct:risk-decision").routeId("risk-decision")
                        .process(new RiskDecisionProcessor())
                        .to("direct:next-fulfil");

                from("direct:complex-response").routeId("complex-response")
                        .process(new ComplexResponseProcessor())
                        .to("direct:next-reply");

                // API-5's shape: normalize picks the channel, toD routes on it, the item routes allocate
                from("direct:items").routeId("items")
                        .split(body(), new ItemCollectAggregationStrategy())
                            .process(new ItemNormalizeProcessor())
                            .toD("direct:item-${header.itemChannel}")
                        .end()
                        .to("direct:next-reply");
                for (String channel : List.of("BOOK", "FOOD", "OTHER")) {
                    from("direct:item-" + channel).routeId("item-" + channel)
                            .process(new ItemHandleProcessor());
                }
            }
        };
    }

    // ------------------------------------------------------------ OrderValidateProcessor

    @Test
    void validateSetsTheOrderHeadersAndKeepsTheBody() throws Exception {
        MockEndpoint next = getMockEndpoint("mock:direct:next-enrich");
        next.expectedMessageCount(1);
        next.expectedHeaderReceived("orderId", "o-1");
        next.expectedHeaderReceived("validated", true);
        next.expectedBodiesReceived(Map.of("orderId", "o-1", "amount", 0.01));

        template.sendBody("direct:validate", Map.of("orderId", "o-1", "amount", 0.01));

        next.assertIsSatisfied();
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "no orderId        | {\"amount\":5}                 | orderId must not be null",
            "no amount         | {\"orderId\":\"o\"}            | amount must be greater than 0",
            "a negative amount | {\"orderId\":\"o\",\"amount\":-1} | amount must be greater than 0",
    })
    @SuppressWarnings("unchecked")
    void validateStopsTheRouteOnABadOrder(String name, String json, String message) throws Exception {
        MockEndpoint next = getMockEndpoint("mock:direct:next-enrich");
        next.expectedMessageCount(0);
        Map<String, Object> order = JsonMapper.builder().build().readValue(json, Map.class);

        assertThatThrownBy(() -> template.sendBody("direct:validate", order))
                .isInstanceOf(CamelExecutionException.class)
                .cause().isInstanceOf(IllegalArgumentException.class).hasMessage(message);
        next.assertIsSatisfied();
    }

    // ------------------------------------------------------------ OrderEnrichProcessor

    @Test
    @SuppressWarnings("unchecked")
    void enrichBuildsTheReplyAndDefaultsTheChannel() throws Exception {
        MockEndpoint reply = getMockEndpoint("mock:direct:next-reply");
        reply.expectedMessageCount(1);

        Exchange sent = template.send("direct:enrich", e -> e.getMessage().setBody(Map.of("orderId", "o-2", "amount", 9)));

        reply.assertIsSatisfied();
        assertThat(reply.getExchanges().getFirst().getMessage().getBody(Map.class))
                .containsEntry("code", "OK")
                .containsEntry("orderId", "o-2")
                .containsEntry("amount", 9)
                .containsEntry("channel", "UNKNOWN")
                .containsEntry("exchangeId", sent.getExchangeId())
                .hasEntrySatisfying("processedAt",
                        t -> assertThat((String) t).matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}"));
    }

    // ------------------------------------------------------------ DispatchResponseProcessor

    @Test
    @SuppressWarnings("unchecked")
    void dispatchResponseReportsLaneAndPlacement() throws Exception {
        MockEndpoint reply = getMockEndpoint("mock:direct:next-reply");
        reply.expectedMessageCount(2);
        Map<String, Object> order = Map.of("orderId", "o-3", "amount", 50, "channel", "APP");

        template.sendBodyAndHeaders("direct:dispatch-response", order, Map.of("lane", "VIP", "placed", true));
        // neither header set: the route never went through <choice> / <filter>
        template.sendBody("direct:dispatch-response", order);

        reply.assertIsSatisfied();
        Map<String, Object> placed = reply.getExchanges().get(0).getMessage().getBody(Map.class);
        Map<String, Object> skipped = reply.getExchanges().get(1).getMessage().getBody(Map.class);
        assertThat(placed).containsEntry("lane", "VIP").containsEntry("placed", true)
                .hasEntrySatisfying("hint", h -> assertThat((String) h).contains("the order was placed"));
        assertThat(skipped).containsEntry("lane", "STANDARD").containsEntry("placed", false)
                .hasEntrySatisfying("hint", h -> assertThat((String) h).contains("filter did not pass"));
    }

    // ------------------------------------------------------------ RiskDecisionProcessor

    @ParameterizedTest(name = "total {0} -> {1}")
    @CsvSource({"240, APPROVED", "239, REJECTED", "0, REJECTED"})
    void riskDecisionPutsTheVerdictInAHeaderAndTheDetailInProperties(int total, String decision) throws Exception {
        MockEndpoint next = getMockEndpoint("mock:direct:next-fulfil");
        next.expectedHeaderReceived("decision", decision);
        next.expectedPropertyReceived("totalScore", total);
        List<Map<String, Object>> checks = List.of(Map.of("check", "RISK", "score", total));
        next.expectedPropertyReceived("checkDetail", checks);

        template.sendBody("direct:risk-decision", Map.of("totalScore", total, "checks", checks));

        next.assertIsSatisfied();
    }

    // ------------------------------------------------------------ ComplexResponseProcessor

    @Test
    @SuppressWarnings("unchecked")
    void complexResponseAssemblesAnApprovedOrder() throws Exception {
        MockEndpoint reply = getMockEndpoint("mock:direct:next-reply");
        reply.expectedMessageCount(1);
        List<Object> allocated = List.of(Map.of("sku", "B-1", "status", "ALLOCATED"));

        template.send("direct:complex-response", e -> {
            e.getMessage().setHeader("decision", "APPROVED");
            e.getMessage().setHeader("orderLevel", "VIP");
            e.setProperty("originalOrder", Map.of("orderId", "o-6"));
            e.setProperty("fulfilResult", allocated);
            e.setProperty("totalScore", 270);
        });

        reply.assertIsSatisfied();
        assertThat(reply.getExchanges().getFirst().getMessage().getBody(Map.class))
                .containsEntry("code", "OK")
                .containsEntry("orderId", "o-6")
                .containsEntry("orderLevel", "VIP")
                .containsEntry("totalScore", 270)
                .containsEntry("fulfilment", allocated);
    }

    @Test
    @SuppressWarnings("unchecked")
    void complexResponseWithNothingSetIsARejectionWithDefaults() throws Exception {
        MockEndpoint reply = getMockEndpoint("mock:direct:next-reply");
        reply.expectedMessageCount(1);

        template.sendBody("direct:complex-response", null);

        reply.assertIsSatisfied();
        assertThat(reply.getExchanges().getFirst().getMessage().getBody(Map.class))
                .containsEntry("code", "REJECTED")
                .containsEntry("decision", "UNKNOWN")
                .containsEntry("orderLevel", "NORMAL")
                .containsEntry("orderId", null)
                .containsEntry("fulfilment", List.of());
    }

    // ------------------------------------------------------------ ItemNormalizeProcessor + ItemHandleProcessor

    @Test
    @SuppressWarnings("unchecked")
    void itemsAreRoutedByNormalizedTypeAndAllocatedPerChannel() throws Exception {
        getMockEndpoint("mock:direct:item-BOOK").expectedMessageCount(2);
        getMockEndpoint("mock:direct:item-FOOD").expectedMessageCount(1);
        MockEndpoint other = getMockEndpoint("mock:direct:item-OTHER");
        other.expectedMessageCount(2);
        other.expectedHeaderReceived("itemChannel", "OTHER");
        MockEndpoint reply = getMockEndpoint("mock:direct:next-reply");
        reply.expectedMessageCount(1);

        template.sendBody("direct:items", List.of(
                Map.of("sku", "B-1", "type", "Book", "qty", 2),   // case does not matter
                Map.of("sku", "F-1", "type", "food"),
                Map.of("sku", "T-1", "type", "toy", "qty", 4),    // unknown type
                Map.of("sku", "X-1"),                             // no type at all
                Map.of("sku", "B-2", "type", "BOOK")));

        MockEndpoint.assertIsSatisfied(context);
        List<Map<String, Object>> allocated = reply.getExchanges().getFirst().getMessage().getBody(List.class);
        assertThat(allocated)
                .extracting(i -> i.get("sku"), i -> i.get("channel"), i -> i.get("warehouse"), i -> i.get("qty"))
                .containsExactly(
                        tuple("B-1", "BOOK", "WH-BOOK-SH", 2),
                        tuple("F-1", "FOOD", "WH-COLD-HZ", 1),
                        tuple("T-1", "OTHER", "WH-GENERAL-BJ", 4),
                        tuple("X-1", "OTHER", "WH-GENERAL-BJ", 1),
                        tuple("B-2", "BOOK", "WH-BOOK-SH", 1));
        assertThat(allocated).allSatisfy(i -> assertThat(i).containsEntry("status", "ALLOCATED"));
    }
}
