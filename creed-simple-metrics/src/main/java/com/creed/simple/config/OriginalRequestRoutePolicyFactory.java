package com.creed.simple.config;

import org.apache.camel.CamelContext;
import org.apache.camel.Exchange;
import org.apache.camel.Message;
import org.apache.camel.NamedNode;
import org.apache.camel.Route;
import org.apache.camel.SafeCopyProperty;
import org.apache.camel.spi.RoutePolicy;
import org.apache.camel.spi.RoutePolicyFactory;
import org.apache.camel.support.DefaultMessage;
import org.apache.camel.support.RoutePolicySupport;
import org.apache.camel.util.CaseInsensitiveMap;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Keeps every REST request's original JSON body on the exchange, read with {@link #originalRequest(Exchange)},
 * so any processor of any route can read it - multicast branches and wireTap copies included.
 *
 * <p>Read-only by construction: it is a <em>safe-copy property</em>
 * ({@code ExchangeExtension.setSafeCopyProperty}), not an ordinary exchange property. Those live in a map of
 * their own, which {@code setProperty}, {@code removeProperty}, {@code removeProperties("*")} (and the XML DSL's
 * {@code <removeProperties pattern="*"/>}) never touch, while {@code Exchange.copy()} - what multicast and wireTap
 * branch from - carries them over. The value is an immutable record only this class can create, and the key is
 * private. An ordinary property could not be protected: the properties are a plain map and
 * {@code DefaultExchange} is final, so there is no write to intercept. The price: Simple's
 * {@code ${exchangeProperty.originalRequest}} cannot see it - call {@link #originalRequest(Exchange)} instead.
 *
 * <p>{@link #originalMessage(Exchange)} is the stand-in for {@code getUnitOfWork().getOriginalInMessage()}: the In
 * message's headers as the servlet consumer bound them, plus the JSON body - a fresh copy on every call.
 *
 * <p>Why not {@code exchange.getUnitOfWork().getOriginalInMessage()}: it throws while
 * {@code allowUseOriginalMessage} is off (Camel 4's default), and even when on, every multicast branch and
 * wireTap copy gets its own UnitOfWork whose "original" is the body at the split, not the HTTP request.
 *
 * <p>Timing: a route policy's {@code onExchangeBegin} runs before the REST binding advice ({@code RouteReifier}
 * adds the policy advice first), so the body is still the raw request, not yet the {@code bindingMode="json"}
 * Map. It is a one-shot stream: read once, it is put back as a String, which the binding unmarshals just the
 * same. JSON only - a multipart upload (tutorial API-8) must keep its stream.
 *
 * <p>Like {@link RestApiAuditRoutePolicyFactory}: discovered by the {@code <camelContext>} factory bean, applied
 * to every route, guarded to {@code servlet:} consumers, once per exchange (the nested {@code direct:} routes
 * see the same exchange begin again).
 */
@Component
public class OriginalRequestRoutePolicyFactory implements RoutePolicyFactory {

    private static final String ORIGINAL_REQUEST = "originalRequest";

    /**
     * Immutable (an unmodifiable header snapshot, a String body), so a branch's copy can share it rather than
     * duplicate it.
     */
    private record OriginalRequest(Map<String, Object> headers, String body) implements SafeCopyProperty {
        @Override
        public SafeCopyProperty safeCopy() {
            return this;
        }
    }

    private static OriginalRequest stored(Exchange exchange) {
        return exchange.getExchangeExtension().getSafeCopyProperty(ORIGINAL_REQUEST, OriginalRequest.class);
    }

    /** The inbound REST request body as received; {@code null} for a request without a JSON body. */
    public static String originalRequest(Exchange exchange) {
        OriginalRequest request = stored(exchange);
        return request == null ? null : request.body();
    }

    /**
     * The inbound REST request as a {@link Message} - what {@code getUnitOfWork().getOriginalInMessage()} would
     * give on the first processor: the headers as the servlet consumer bound them (HTTP headers left by the header
     * filters, query parameters, {@code CamelHttp*}) and the JSON body ({@code null} for any other content type).
     * {@code null} on an exchange that did not come in through {@code servlet:} (nor was carried over).
     *
     * <p>A new message on every call, bound to {@code exchange}: changing it changes nothing - neither the stored
     * original nor the exchange's own message. Not an {@code HttpMessage}: the servlet request is recycled once
     * the response is sent, and a wireTap copy may outlive it.
     */
    public static Message originalMessage(Exchange exchange) {
        OriginalRequest request = stored(exchange);
        if (request == null) {
            return null;
        }
        DefaultMessage message = new DefaultMessage(exchange);
        message.setHeaders(new CaseInsensitiveMap(request.headers()));
        message.setBody(request.body());
        return message;
    }

    /**
     * Carries the original request onto an exchange Camel did not copy from this one - one built for a
     * {@code ProducerTemplate} call, say - unless that exchange already has one. The only way to put it anywhere.
     */
    public static void carryOver(Exchange from, Exchange to) {
        OriginalRequest request = stored(from);
        if (request != null && stored(to) == null) {
            to.getExchangeExtension().setSafeCopyProperty(ORIGINAL_REQUEST, request);
        }
    }

    private final RoutePolicy policy = new RoutePolicySupport() {
        @Override
        public void onExchangeBegin(Route route, Exchange exchange) {
            if (!exchange.getFromEndpoint().getEndpointUri().startsWith("servlet:") || stored(exchange) != null) {
                return;
            }
            String contentType = exchange.getIn().getHeader(Exchange.CONTENT_TYPE, String.class);
            String body = null;
            // JSON only: a multipart upload (or any other stream) must reach the route unread
            if (contentType != null && contentType.toLowerCase().contains("json")) {
                body = exchange.getIn().getBody(String.class);
                exchange.getIn().setBody(body);
            }
            exchange.getExchangeExtension().setSafeCopyProperty(ORIGINAL_REQUEST,
                    new OriginalRequest(snapshot(exchange.getIn().getHeaders()), body));
        }
    };

    /** Case-insensitive like a message's own headers; a multi-valued header's list copied too. */
    private static Map<String, Object> snapshot(Map<String, Object> headers) {
        CaseInsensitiveMap copy = new CaseInsensitiveMap();
        headers.forEach((name, value) -> copy.put(name,
                value instanceof List<?> values ? Collections.unmodifiableList(new ArrayList<>(values)) : value));
        return Collections.unmodifiableMap(copy);
    }

    @Override
    public RoutePolicy createRoutePolicy(CamelContext camelContext, String routeId, NamedNode route) {
        return policy;
    }
}
