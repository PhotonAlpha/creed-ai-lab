package com.creed.simple.testsupport;

import com.creed.simple.config.OriginalRequestRoutePolicyFactory;
import org.apache.camel.Endpoint;
import org.apache.camel.Exchange;
import org.apache.camel.support.DefaultExchange;

import java.util.HashMap;
import java.util.Map;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Gives a test exchange the original REST request that {@link OriginalRequestRoutePolicyFactory#originalRequest} /
 * {@code originalMessage} read - {@code null} otherwise in a {@code CamelTestSupport} test, because the policy only
 * stores it for an exchange that entered through a {@code servlet:} consumer with a JSON body, and tests send through
 * {@code direct:}.
 *
 * <p>Uses the production code end to end, no test-only hook in it: the REAL policy runs on a scratch exchange that
 * looks like a {@code servlet:} JSON request, and the public {@code carryOver} moves the result onto the test exchange
 * (whose own from-endpoint is left alone). Being a safe-copy property, it then reaches every multicast branch and
 * wireTap copy on whatever thread - unlike a Mockito {@code mockStatic} of {@code originalRequest(..)}, whose stub is
 * thread-local and invisible to {@code aggregatePoolA} / {@code notificationPoolB}.
 *
 * <p>Call it in the processor that prepares the send, before the exchange enters the route:
 * <pre>
 * template.send("direct:fulfillment", e -> {
 *     OriginalRequests.seed(e, "{\"failOrder\":true}");
 *     e.getMessage().setBody(Map.of("failOrder", true));   // what the json binding would have made of it
 * });
 * </pre>
 */
public final class OriginalRequests {

    private OriginalRequests() {
    }

    /** {@code json} as the original body, {@code Content-Type: application/json} as its only header. */
    public static void seed(Exchange target, String json) {
        seed(target, json, Map.of());
    }

    /** {@code json} as the original body; {@code headers} as the servlet consumer would have bound them. */
    public static void seed(Exchange target, String json, Map<String, Object> headers) {
        Endpoint servlet = mock(Endpoint.class);
        when(servlet.getEndpointUri()).thenReturn("servlet:/test");

        Exchange inbound = new DefaultExchange(target.getContext());
        inbound.getExchangeExtension().setFromEndpoint(servlet);
        inbound.getIn().setHeaders(new HashMap<>(headers));
        inbound.getIn().setHeader(Exchange.CONTENT_TYPE, "application/json");
        inbound.getIn().setBody(json);

        new OriginalRequestRoutePolicyFactory()
                .createRoutePolicy(target.getContext(), "test", null)
                .onExchangeBegin(null, inbound);
        OriginalRequestRoutePolicyFactory.carryOver(inbound, target);
    }
}
