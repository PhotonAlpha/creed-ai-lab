package com.creed.simple.config;

import org.apache.camel.CamelContext;
import org.apache.camel.Exchange;
import org.apache.camel.NamedNode;
import org.apache.camel.Route;
import org.apache.camel.SafeCopyProperty;
import org.apache.camel.spi.RoutePolicy;
import org.apache.camel.spi.RoutePolicyFactory;
import org.apache.camel.support.RoutePolicySupport;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.TreeMap;

/**
 * Keeps every REST request's original request on the exchange - request line, the configured headers and the JSON
 * body - read with {@link #originalRequestInfo(Exchange)} (or just the body, {@link #originalRequest(Exchange)}), so
 * any processor of any route can read it - multicast branches and wireTap copies included.
 *
 * <p>Read-only by construction: it is a <em>safe-copy property</em>
 * ({@code ExchangeExtension.setSafeCopyProperty}), not an ordinary exchange property. Those live in a map of
 * their own, which {@code setProperty}, {@code removeProperty}, {@code removeProperties("*")} (and the XML DSL's
 * {@code <removeProperties pattern="*"/>}) never touch, while {@code Exchange.copy()} - what multicast and wireTap
 * branch from - carries them over. The value is an immutable snapshot only this class can create, and the key is
 * private. An ordinary property could not be protected: the properties are a plain map and
 * {@code DefaultExchange} is final, so there is no write to intercept. The price: Simple's
 * {@code ${exchangeProperty.originalRequest}} cannot see it - call {@link #originalRequest(Exchange)} instead.
 *
 * <p>Why a snapshot of plain values and not the Camel {@code Message}: a {@code Message} is mutable
 * ({@code setBody}/{@code setHeader}) and copies share one instance, so parallel multicast branches would write one
 * headers map concurrently; the servlet consumer's {@code HttpMessage} - and its {@code copy()} - holds the
 * {@code HttpServletRequest}/{@code Response}, which Tomcat recycles once the response is sent, while a wireTap
 * may still be running; and its {@code getExchange()} is the parent exchange, reachable from every branch.
 *
 * <p>Why not {@code exchange.getUnitOfWork().getOriginalInMessage()}: it throws while
 * {@code allowUseOriginalMessage} is off (Camel 4's default), and even when on, every multicast branch and
 * wireTap copy gets its own UnitOfWork whose "original" is the body at the split, not the HTTP request.
 *
 * <p>Timing: a route policy's {@code onExchangeBegin} runs before the REST binding advice ({@code RouteReifier}
 * adds the policy advice first), so the body is still the raw request, not yet the {@code bindingMode="json"}
 * Map, and the {@code CamelHttp*} headers are still there (the {@code fetch-*} routes strip them later). The body
 * is a one-shot stream: read once, it is put back as a String, which the binding unmarshals just the same. Body
 * for JSON only - a multipart upload (tutorial API-8) must keep its stream; it still gets the request line and
 * headers.
 *
 * <p>Headers are read off the exchange, i.e. after the servlet filters and {@link RestHeaderFilterStrategy}: a
 * header those drop ({@code Authorization} ...) is absent here whatever {@code creed.camel.original-request.headers}
 * lists.
 *
 * <p>Like {@link RestApiAuditRoutePolicyFactory}: discovered by the {@code <camelContext>} factory bean, applied
 * to every route, guarded to {@code servlet:} consumers, once per exchange (the nested {@code direct:} routes
 * see the same exchange begin again).
 */
@Component
public class OriginalRequestRoutePolicyFactory implements RoutePolicyFactory {

    private static final String ORIGINAL_REQUEST = "originalRequest";

    /**
     * The inbound REST request as received. Immutable; header names are case-insensitive, a multi-valued header is
     * one value joined with {@code ", "} (RFC 9110 field combining).
     */
    public sealed interface OriginalRequest permits Snapshot {

        /** {@code GET}, {@code POST} ... */
        String method();

        /** The request URI as the servlet saw it, context path included ({@code /simple/camel/api/...}). */
        String uri();

        /** The raw query string, {@code null} when there is none. */
        String query();

        /** The configured headers the request carried; read-only, case-insensitive keys. */
        Map<String, String> headers();

        /** The body as received for a JSON request; {@code null} for any other request. */
        String body();

        /** One header, case-insensitive; {@code null} when absent or not configured. */
        default String header(String name) {
            return headers().get(name);
        }
    }

    /** Immutable, so a branch's copy can share it rather than duplicate the body. Private: only this class makes one. */
    private record Snapshot(String method, String uri, String query, Map<String, String> headers, String body)
            implements OriginalRequest, SafeCopyProperty {

        @Override
        public SafeCopyProperty safeCopy() {
            return this;
        }

        @Override
        public String toString() {
            return method + " " + uri + (query == null ? "" : "?" + query) + " " + headers
                    + (body == null ? "" : " " + body);
        }
    }

    private final List<String> headerNames;

    public OriginalRequestRoutePolicyFactory(
            @Value("${creed.camel.original-request.headers:Content-Type,Accept}") List<String> headerNames) {
        this.headerNames = headerNames.stream().map(String::trim).filter(name -> !name.isEmpty()).toList();
    }

    /** The inbound REST request; {@code null} on an exchange that did not come in through a {@code servlet:} consumer. */
    public static OriginalRequest originalRequestInfo(Exchange exchange) {
        return exchange.getExchangeExtension().getSafeCopyProperty(ORIGINAL_REQUEST, Snapshot.class);
    }

    /** The inbound REST request body as received; {@code null} for a request without a JSON body. */
    public static String originalRequest(Exchange exchange) {
        OriginalRequest request = originalRequestInfo(exchange);
        return request == null ? null : request.body();
    }

    /**
     * Carries the original request onto an exchange Camel did not copy from this one - one built for a
     * {@code ProducerTemplate} call, say - unless that exchange already has one. The only way to put it anywhere.
     */
    public static void carryOver(Exchange from, Exchange to) {
        Snapshot request = from.getExchangeExtension().getSafeCopyProperty(ORIGINAL_REQUEST, Snapshot.class);
        if (request != null && originalRequestInfo(to) == null) {
            to.getExchangeExtension().setSafeCopyProperty(ORIGINAL_REQUEST, request);
        }
    }

    private final RoutePolicy policy = new RoutePolicySupport() {
        @Override
        public void onExchangeBegin(Route route, Exchange exchange) {
            if (!exchange.getFromEndpoint().getEndpointUri().startsWith("servlet:")
                    || originalRequestInfo(exchange) != null) {
                return;
            }
            exchange.getExchangeExtension().setSafeCopyProperty(ORIGINAL_REQUEST, snapshot(exchange));
        }
    };

    private Snapshot snapshot(Exchange exchange) {
        var in = exchange.getIn();
        String uri = in.getHeader(Exchange.HTTP_URI, String.class);
        if (uri == null) {
            uri = in.getHeader(Exchange.HTTP_PATH, String.class);
        }
        String query = in.getHeader(Exchange.HTTP_QUERY, String.class);

        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (String name : headerNames) {
            String value = headerValue(in.getHeader(name));
            if (value != null) {
                headers.put(name, value);
            }
        }

        String body = null;
        String contentType = in.getHeader(Exchange.CONTENT_TYPE, String.class);
        if (contentType != null && contentType.toLowerCase().contains("json")) {
            body = in.getBody(String.class);
            if (body != null) {
                in.setBody(body);
            }
        }
        return new Snapshot(in.getHeader(Exchange.HTTP_METHOD, String.class), uri,
                query == null || query.isEmpty() ? null : query, Collections.unmodifiableMap(headers), body);
    }

    /** camel-http keeps a repeated request header as a List; flattened to one String so nothing mutable is kept. */
    private static String headerValue(Object value) {
        if (value instanceof Iterable<?> values) {
            StringJoiner joined = new StringJoiner(", ");
            values.forEach(v -> joined.add(String.valueOf(v)));
            return joined.toString();
        }
        return value == null ? null : value.toString();
    }

    @Override
    public RoutePolicy createRoutePolicy(CamelContext camelContext, String routeId, NamedNode route) {
        return policy;
    }
}
