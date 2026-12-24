package com.creed.simple.audit;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.camel.CamelContext;
import org.apache.camel.Exchange;
import org.apache.camel.NamedNode;
import org.apache.camel.Route;
import org.apache.camel.http.common.HttpMessage;
import org.apache.camel.spi.RoutePolicy;
import org.apache.camel.spi.RoutePolicyFactory;
import org.apache.camel.support.RoutePolicySupport;
import org.apache.camel.support.SynchronizationAdapter;

import java.time.OffsetDateTime;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/**
 * One {@link AuditEvent} per exchange that enters through {@code servlet:}: the request is read when the first route
 * begins, the event recorded when the exchange is done - camel-servlet completes it after writing the response, so the
 * status is the one the client got. No body and no query string.
 *
 * <p>Found by the {@code <camelContext>} factory bean and applied to every route, hence the guards (see
 * {@link com.creed.simple.config.RestApiAuditRoutePolicyFactory}).
 *
 * <p>A request Camel makes no exchange for is not an event: no such API (404), method not allowed (405), {@code OPTIONS},
 * or answered by a servlet filter.
 */
public class AuditEventRoutePolicyFactory implements RoutePolicyFactory {

    /** Copied into multicast / wireTap branches with the other properties, so those are not counted again. */
    private static final String ATTACHED = "CreedAuditEventAttached";

    private static final List<String> MASKED = List.of("***");

    private final AuditEventRecorder recorder;
    private final Set<String> maskedHeaders;
    private final String service;
    private final String instance;

    public AuditEventRoutePolicyFactory(AuditEventRecorder recorder, Set<String> maskedHeaders, String service,
                                        String instance) {
        this.recorder = recorder;
        this.maskedHeaders = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        this.maskedHeaders.addAll(maskedHeaders);
        this.service = service;
        this.instance = instance;
    }

    private final RoutePolicy policy = new RoutePolicySupport() {
        @Override
        public void onExchangeBegin(Route route, Exchange exchange) {
            // only camel-servlet's own exchange carries an HttpMessage this early; a wireTap copy="false" does not
            if (exchange.getProperty(ATTACHED) == null && exchange.getIn() instanceof HttpMessage message) {
                exchange.setProperty(ATTACHED, Boolean.TRUE);
                exchange.getExchangeExtension().addOnCompletion(completion(message));
            }
        }
    };

    private SynchronizationAdapter completion(HttpMessage message) {
        OffsetDateTime occurredAt = OffsetDateTime.now();
        HttpServletRequest request = received(message.getRequest());
        HttpServletResponse response = message.getResponse();
        String method = request.getMethod();
        String path = request.getRequestURI();
        String clientIp = request.getRemoteAddr();
        String forwardedFor = request.getHeader("X-Forwarded-For");
        Map<String, List<String>> headers = headers(request);
        return new SynchronizationAdapter() {
            @Override
            public void onDone(Exchange exchange) {
                recorder.record(new AuditEvent(UUID.randomUUID().toString(), occurredAt.toString(), service, instance, method,
                        path, clientIp, forwardedFor, response.getStatus(), exchange.getClock().elapsed(),
                        response.getHeader("traceId"), // set by TracingFilter
                        headers));
            }
        };
    }

    /** Behind the wrappers of the cookie and header filters, which hide what they block. */
    private static HttpServletRequest received(HttpServletRequest request) {
        while (request instanceof HttpServletRequestWrapper wrapper
                && wrapper.getRequest() instanceof HttpServletRequest inner) {
            request = inner;
        }
        return request;
    }

    private Map<String, List<String>> headers(HttpServletRequest request) {
        Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (String name : Collections.list(request.getHeaderNames())) {
            headers.put(name, maskedHeaders.contains(name) ? MASKED : Collections.list(request.getHeaders(name)));
        }
        return headers;
    }

    @Override
    public RoutePolicy createRoutePolicy(CamelContext camelContext, String routeId, NamedNode route) {
        return policy;
    }
}
