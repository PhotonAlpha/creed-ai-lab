package com.creed.simple.tutorial.client;

import com.creed.simple.tutorial.component.httpexchange.HttpExchangeContext;
import jakarta.servlet.http.HttpServletRequest;
import org.apache.camel.Exchange;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.service.invoker.HttpRequestValues;

import java.lang.reflect.Method;
import java.util.Map;

/**
 * The single place that decides which per-request headers {@link ArtisanClient} sends.
 *
 * <p>A {@link HttpRequestValues.Processor} on the proxy factory of {@code ArtisanClient} only: it runs for
 * every method of that interface and for nothing else, after the annotations have been applied and before
 * the request is sent. Methods declare their business arguments only; the header policy lives here. Unlike
 * a RestClient interceptor it sees the interface {@link Method}, so a header can be scoped to a method
 * without matching URL paths. (It was a RestClient interceptor while this module ran on Framework 6.2, which
 * has no such type.)
 *
 * <p>Three layers, each used for what it is good at:
 * <ul>
 *   <li>constant headers - {@code @HttpExchange(headers = ...)} on the interface (X-Client-Id);</li>
 *   <li>per-request headers - this processor: X-Trace-Id and X-Channel from the Camel Exchange for every
 *       method, the caller's Bearer token for {@link RelayBearerToken} methods;</li>
 *   <li>a one-off header for a single method - still possible with {@code @RequestHeader} on that
 *       method, which the {@code httpexchange:} component keeps binding from Exchange headers.</li>
 * </ul>
 * Headers are {@code set}, not added: the policy wins over a same-named {@code @RequestHeader} value.
 * The trace context itself (W3C {@code traceparent}) is not set here: the observation-instrumented
 * RestClient adds it on its own.
 *
 * <p><b>The Bearer token comes from the inbound servlet request, not from the Exchange.</b> The servlet
 * component's {@code RestHeaderFilterStrategy} keeps {@code Authorization} out of the Exchange
 * ({@code creed.camel.rest.headers.inbound-denied}) so the REST binding cannot echo it into the response;
 * it is read from {@link RequestContextHolder} instead, which Boot's {@code RequestContextFilter} fills for
 * every servlet, the Camel one included. The processor runs on the thread that calls the proxy, so this
 * works on the Tomcat request thread only: API-7's {@code servlet: -> direct: -> httpexchange:} chain is
 * synchronous, but a call made from a pool thread ({@code <threads>}, a parallel multicast, a wireTap)
 * finds no request and sends no token. Only a {@code Bearer} value is relayed - Basic credentials stay put.
 * With {@code creed.header-whitelist} on, {@code Authorization} must be in its request list: the holder sees
 * the filtered request. Logbook masks the value ({@code logbook.obfuscate.headers}).
 */
public class ArtisanHeaders implements HttpRequestValues.Processor {

    private static final String BEARER = "Bearer ";

    @Override
    public void process(Method method, MethodParameter[] parameters, Object[] arguments,
                        HttpRequestValues.Builder values) {
        // The proxy is invoked synchronously: this runs on the thread that holds the Exchange
        Exchange exchange = HttpExchangeContext.current();
        if (exchange != null) {
            values.configureHeaders(headers -> {
                headers.set("X-Trace-Id", exchange.getExchangeId());
                headers.set("X-Channel", channelOf(exchange));
            });
        }
        // else: called from plain Java rather than through the httpexchange: component

        if (method.isAnnotationPresent(RelayBearerToken.class)) {
            String bearer = inboundBearer();
            if (bearer != null) {
                values.configureHeaders(headers -> headers.set(HttpHeaders.AUTHORIZATION, bearer));
            }
        }
    }

    /** The inbound request's {@code Authorization: Bearer ...}, or null outside a servlet request thread. */
    static String inboundBearer() {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes)) {
            return null;
        }
        HttpServletRequest inbound = attributes.getRequest();
        String value = inbound.getHeader(HttpHeaders.AUTHORIZATION);
        return value != null && value.regionMatches(true, 0, BEARER, 0, BEARER.length()) ? value : null;
    }

    /** An explicit X-Channel header wins, otherwise the channel field of the order, otherwise WEB. */
    static String channelOf(Exchange exchange) {
        String header = exchange.getIn().getHeader("X-Channel", String.class);
        if (header != null) {
            return header;
        }
        if (exchange.getIn().getBody() instanceof Map<?, ?> order && order.get("channel") != null) {
            return String.valueOf(order.get("channel"));
        }
        return "WEB";
    }
}
