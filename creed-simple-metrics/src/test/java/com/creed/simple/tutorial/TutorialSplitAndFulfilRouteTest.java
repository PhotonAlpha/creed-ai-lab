package com.creed.simple.tutorial;

import com.creed.simple.testsupport.CamelXmlRoutes;
import com.creed.simple.tutorial.processor.ComplexResponseProcessor;
import com.creed.simple.tutorial.processor.ItemHandleProcessor;
import com.creed.simple.tutorial.processor.ItemNormalizeProcessor;
import com.creed.simple.tutorial.processor.OrderValidateProcessor;
import com.creed.simple.tutorial.processor.RiskDecisionProcessor;
import com.creed.simple.tutorial.strategy.ItemCollectAggregationStrategy;
import com.creed.simple.tutorial.strategy.ScoreAggregationStrategy;
import org.apache.camel.Processor;
import org.apache.camel.RoutesBuilder;
import org.apache.camel.component.mock.MockEndpoint;
import org.apache.camel.spi.Registry;
import org.apache.camel.test.junit5.CamelContextConfiguration;
import org.apache.camel.test.junit5.CamelTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/**
 * Tutorial API-5 ({@code <split>} + {@code <toD>} + {@code <wireTap>}) and API-6 (the combined orchestration), the
 * real routes of {@code camel/tutorial/route-api5-split.xml}, {@code route-api6-complex.xml} and the shared
 * {@code item-*} routes of {@code route-shared.xml}.
 *
 * <p>Mocked {@code direct:} endpoints:
 * <ul>
 *   <li>{@code direct:item-*} - recorded, not skipped: the per-channel mock counts prove where {@code <toD>} sent
 *       each split item, while the real {@code item-*} routes still allocate it;</li>
 *   <li>{@code direct:audit-log} - skipped: the real tap sleeps 300 ms ({@code AuditProcessor}); only that the tap
 *       fired matters;</li>
 *   <li>{@code direct:api4-*} - skipped, each mock answering a fixed score. Not the real scoring (pinned by
 *       {@code RiskScoringTest}): fixed scores let API-6 be driven exactly onto its 240 pass line.</li>
 * </ul>
 */
class TutorialSplitAndFulfilRouteTest extends CamelTestSupport {

    private static final List<Map<String, Object>> ITEMS = List.of(
            Map.of("sku", "B-1", "type", "book", "qty", 2),
            Map.of("sku", "F-1", "type", "FOOD"),
            Map.of("sku", "T-1", "type", "toy", "qty", 3));

    private final ExecutorService tutorialTaskPool = Executors.newFixedThreadPool(4);

    @Override
    public void configureContext(CamelContextConfiguration configuration) {
        super.configureContext(configuration);
        configuration
                .withMockEndpoints("direct:item-*")
                .withMockEndpointsAndSkip("direct:(audit-log|api4-.*)");
    }

    @Override
    protected void bindToRegistry(Registry registry) {
        registry.bind("orderValidateProcessor", new OrderValidateProcessor());
        registry.bind("riskDecisionProcessor", new RiskDecisionProcessor());
        registry.bind("itemNormalizeProcessor", new ItemNormalizeProcessor());
        registry.bind("itemHandleProcessor", new ItemHandleProcessor());
        registry.bind("complexResponseProcessor", new ComplexResponseProcessor());
        registry.bind("scoreAggregationStrategy", new ScoreAggregationStrategy());
        registry.bind("itemCollectAggregationStrategy", new ItemCollectAggregationStrategy());
        registry.bind("tutorialTaskPool", tutorialTaskPool);
    }

    @Override
    protected RoutesBuilder[] createRouteBuilders() throws Exception {
        return Stream.of(
                        CamelXmlRoutes.load(context, "camel/tutorial/route-api5-split.xml", "api5-split-items"),
                        CamelXmlRoutes.load(context, "camel/tutorial/route-api6-complex.xml", "api6-complex-fulfilment"),
                        CamelXmlRoutes.load(context, "camel/tutorial/route-shared.xml", "item-BOOK", "item-FOOD", "item-OTHER"))
                .flatMap(Stream::of).toArray(RoutesBuilder[]::new);
    }

    @AfterEach
    void shutdownPool() {
        tutorialTaskPool.shutdownNow();
    }

    // ---------------------------------------------------------------- API-5

    @Test
    @SuppressWarnings("unchecked")
    void api5RoutesEachItemByTypeAndCollectsTheAllocations() throws Exception {
        expectItems(1, 1, 1);
        MockEndpoint audit = getMockEndpoint("mock:direct:audit-log");
        audit.expectedMessageCount(1);

        List<Map<String, Object>> allocated = template.requestBody("direct:api5-split", Map.of("items", ITEMS), List.class);

        MockEndpoint.assertIsSatisfied(context);
        // the tap got the whole order, before the split
        assertThat(audit.getExchanges().getFirst().getMessage().getBody(Map.class)).containsEntry("items", ITEMS);
        // <split> is sequential here, so the aggregate keeps the item order
        assertThat(allocated).extracting(i -> i.get("sku"), i -> i.get("channel"), i -> i.get("warehouse"), i -> i.get("qty"))
                .containsExactly(
                        tuple("B-1", "BOOK", "WH-BOOK-SH", 2),
                        tuple("F-1", "FOOD", "WH-COLD-HZ", 1),
                        tuple("T-1", "OTHER", "WH-GENERAL-BJ", 3));
        assertThat(getMockEndpoint("mock:direct:item-OTHER").getExchanges().getFirst().getMessage().getHeader("itemChannel"))
                .isEqualTo("OTHER");
    }

    // ---------------------------------------------------------------- API-6

    @ParameterizedTest(name = "scores {0}+{1}+{2} -> {3}")
    @CsvSource({
            "80, 80, 80, APPROVED",   // exactly the 240 pass line
            "80, 80, 79, REJECTED",
            "90, 85, 95, APPROVED",
    })
    @SuppressWarnings("unchecked")
    void api6DecidesOnTheSummedBranchScores(int risk, int credit, int inventory, String decision) throws Exception {
        boolean approved = "APPROVED".equals(decision);
        scores(risk, credit, inventory);
        expectItems(approved ? 1 : 0, approved ? 1 : 0, approved ? 1 : 0);
        getMockEndpoint("mock:direct:audit-log").expectedMessageCount(approved ? 1 : 0);

        Map<String, Object> reply = template.requestBody("direct:api6-fulfil",
                Map.of("orderId", "o-6", "amount", 500, "channel", "WEB", "items", ITEMS), Map.class);

        MockEndpoint.assertIsSatisfied(context);
        assertThat(reply)
                .containsEntry("code", approved ? "OK" : "REJECTED")
                .containsEntry("orderId", "o-6")
                .containsEntry("orderLevel", "STANDARD")
                .containsEntry("decision", decision)
                .containsEntry("totalScore", risk + credit + inventory);
        assertThat((List<Object>) reply.get("checks")).hasSize(3);
        assertThat((List<Map<String, Object>>) reply.get("fulfilment"))
                .extracting(i -> i.get("sku")).containsExactly(approved ? new Object[] {"B-1", "F-1", "T-1"} : new Object[0]);
    }

    @ParameterizedTest(name = "amount={0} channel={1} -> {2}")
    @CsvSource({
            "20000, APP, VIP",
            "500,   APP, APP_FAST",
            "500,   WEB, STANDARD",
    })
    @SuppressWarnings("unchecked")
    void api6GradesTheOrderBeforeTheRiskChecks(int amount, String channel, String level) throws Exception {
        scores(90, 85, 95);
        // the branches get the validated order: the original body is what each risk check scores
        getMockEndpoint("mock:direct:api4-risk").message(0).body().isInstanceOf(Map.class);
        getMockEndpoint("mock:direct:api4-risk").expectedHeaderReceived("orderLevel", level);

        Map<String, Object> reply = template.requestBody("direct:api6-fulfil",
                Map.of("orderId", "o-7", "amount", amount, "channel", channel, "items", ITEMS), Map.class);

        MockEndpoint.assertIsSatisfied(context);
        assertThat(reply).containsEntry("orderLevel", level).containsEntry("decision", "APPROVED");
    }

    private void expectItems(int books, int food, int other) {
        getMockEndpoint("mock:direct:item-BOOK").expectedMessageCount(books);
        getMockEndpoint("mock:direct:item-FOOD").expectedMessageCount(food);
        getMockEndpoint("mock:direct:item-OTHER").expectedMessageCount(other);
    }

    /** Each skipped {@code direct:api4-*} mock replies like {@code ScoreProcessor} does, with a fixed score. */
    private void scores(int risk, int credit, int inventory) {
        score("risk", "RISK", risk);
        score("credit", "CREDIT", credit);
        score("inventory", "INVENTORY", inventory);
    }

    private void score(String route, String check, int score) {
        MockEndpoint branch = getMockEndpoint("mock:direct:api4-" + route);
        branch.expectedMessageCount(1);
        Processor reply = e -> e.getMessage().setBody(Map.of("check", check, "score", score, "costMs", 0L));
        branch.whenAnyExchangeReceived(reply);
    }
}
