package com.creed.simple.tutorial;

import com.creed.simple.testsupport.CamelXmlRoutes;
import com.creed.simple.tutorial.processor.DispatchResponseProcessor;
import com.creed.simple.tutorial.processor.OrderEnrichProcessor;
import com.creed.simple.tutorial.processor.OrderValidateProcessor;
import org.apache.camel.CamelExecutionException;
import org.apache.camel.RoutesBuilder;
import org.apache.camel.component.mock.MockEndpoint;
import org.apache.camel.spi.Registry;
import org.apache.camel.test.junit5.CamelContextConfiguration;
import org.apache.camel.test.junit5.CamelTestSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tutorial API-1 and API-2, the real routes of {@code camel/tutorial/route-api1-basic.xml} and
 * {@code route-api2-dispatch.xml}, with their real processors. The two {@code direct:} sub-routes are mocked the two
 * ways {@code CamelTestSupport} offers:
 * <ul>
 *   <li>{@code direct:api1-enrich} - {@code withMockEndpoints}: the mock records what the parent route handed over
 *       AND the real sub-route still runs, so the reply is the enriched one;</li>
 *   <li>{@code direct:api2-place-order} - {@code withMockEndpointsAndSkip}: the mock is the only receiver, the
 *       sub-route is not even loaded. What the test checks is whether the {@code <filter>} let the order through.</li>
 * </ul>
 */
class TutorialBasicAndDispatchRouteTest extends CamelTestSupport {

    @Override
    public void configureContext(CamelContextConfiguration configuration) {
        super.configureContext(configuration);
        configuration
                .withMockEndpoints("direct:api1-enrich")
                .withMockEndpointsAndSkip("direct:api2-place-order");
    }

    @Override
    protected void bindToRegistry(Registry registry) {
        registry.bind("orderValidateProcessor", new OrderValidateProcessor());
        registry.bind("orderEnrichProcessor", new OrderEnrichProcessor());
        registry.bind("dispatchResponseProcessor", new DispatchResponseProcessor());
    }

    @Override
    protected RoutesBuilder[] createRouteBuilders() throws Exception {
        return Stream.of(
                CamelXmlRoutes.load(context, "camel/tutorial/route-api1-basic.xml", "api1-basic-order", "api1-enrich-order"),
                CamelXmlRoutes.load(context, "camel/tutorial/route-api2-dispatch.xml", "api2-dispatch-order"))
                .flatMap(Stream::of).toArray(RoutesBuilder[]::new);
    }

    // ---------------------------------------------------------------- API-1

    @Test
    @SuppressWarnings("unchecked")
    void api1ValidatesThenHandsOverToTheEnrichSubRoute() throws Exception {
        MockEndpoint enrich = getMockEndpoint("mock:direct:api1-enrich");
        enrich.expectedMessageCount(1);
        // set by orderValidateProcessor before the <to>
        enrich.expectedHeaderReceived("orderId", "o-1");
        enrich.expectedHeaderReceived("validated", true);

        Map<String, Object> reply = template.requestBody("direct:api1-basic",
                Map.of("orderId", "o-1", "amount", 120.5, "channel", "WEB"), Map.class);

        enrich.assertIsSatisfied();
        // not skipped: the reply is what the real api1-enrich-order route built
        assertThat(reply)
                .containsEntry("code", "OK")
                .containsEntry("orderId", "o-1")
                .containsEntry("amount", 120.5)
                .containsEntry("channel", "WEB")
                .containsEntry("handledBy", "route:api1-basic-order")
                .containsKeys("exchangeId", "processedAt");
    }

    @Test
    void api1AnInvalidOrderNeverReachesTheSubRoute() throws Exception {
        MockEndpoint enrich = getMockEndpoint("mock:direct:api1-enrich");
        enrich.expectedMessageCount(0);

        assertThatThrownBy(() -> template.requestBody("direct:api1-basic", Map.of("amount", 10)))
                .isInstanceOf(CamelExecutionException.class)
                .cause().isInstanceOf(IllegalArgumentException.class).hasMessage("orderId must not be null");
        assertThatThrownBy(() -> template.requestBody("direct:api1-basic", Map.of("orderId", "o-2", "amount", 0)))
                .cause().hasMessage("amount must be greater than 0");

        enrich.assertIsSatisfied();
    }

    // ---------------------------------------------------------------- API-2

    @ParameterizedTest(name = "amount={0} channel={1} -> lane {2}, placed={3}")
    @CsvSource({
            // the first matching <when> wins: an APP order over 10000 is still VIP
            "20000, APP, VIP,      true",
            "500,   APP, APP_FAST, true",
            "500,   WEB, STANDARD, true",
            // <filter> amount >= 100 is a guard, not a stop: the reply is still assembled
            "100,   WEB, STANDARD, true",
            "99,    APP, APP_FAST, false",
    })
    @SuppressWarnings("unchecked")
    void api2PicksALaneAndPlacesOnlyOrdersPastTheFilter(int amount, String channel, String lane, boolean placed)
            throws Exception {
        MockEndpoint placeOrder = getMockEndpoint("mock:direct:api2-place-order");
        placeOrder.expectedMessageCount(placed ? 1 : 0);
        if (placed) {
            // the lane header is already set by <choice> when the filter hands the order over
            placeOrder.expectedHeaderReceived("lane", lane);
        }

        Map<String, Object> reply = template.requestBody("direct:api2-dispatch",
                Map.of("orderId", "o-9", "amount", amount, "channel", channel), Map.class);

        placeOrder.assertIsSatisfied();
        assertThat(reply)
                .containsEntry("code", "OK")
                .containsEntry("orderId", "o-9")
                .containsEntry("lane", lane)
                .containsEntry("placed", placed);
    }
}
