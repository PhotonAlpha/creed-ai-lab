package com.creed.simple.config;

import jakarta.servlet.http.HttpServletResponse;
import org.apache.camel.Exchange;
import org.apache.camel.support.SynchronizationAdapter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Per-exchange audit callback: one {@code CAMEL-AUDIT} line when the whole REST API exchange is done
 * (the servlet consumer's UnitOfWork completes — i.e. after the response has been produced), covering
 * every nested {@code direct:} route the exchange traversed.
 *
 * <p>Attached once per inbound REST exchange by {@link RestApiAuditRoutePolicyFactory}. The request
 * method/URI are captured at attach time: the downstream routes strip the inbound HTTP headers
 * ({@code <removeHeaders pattern="CamelHttp*"/>}) before calling the clusters, so by completion time
 * {@code CamelHttpMethod}/{@code CamelHttpUri} are gone from the exchange.
 *
 * <p><b>Fires once per REST request, after the response is written</b>: camel-servlet's {@code CamelServlet.afterProcess}
 * calls {@code writeResponse} and only then {@code doneUoW}, which runs this callback. So {@code exchange.getClock()
 * .elapsed()} covers the whole request inside Camel (routing, downstream calls, JSON marshalling, writing the body), and
 * the status is the one the client gets: read from the {@link HttpServletResponse}, which is final by then. Not from
 * {@code CamelHttpResponseCode} - measured null at completion on every route (the fetch routes strip headers), which
 * made every line say 200/500. The header is only the fallback when no servlet response was captured.
 *
 * <p>Why not an {@code EventNotifier} on {@code ExchangeCompletedEvent}: it fires for every exchange with a UoW done -
 * each multicast branch (same {@code servlet:} from-endpoint, measured: 4 events for one /api/aggregate) and each
 * ProducerTemplate exchange. Telling the request apart would need the {@code CamelCorrelationId} property; this policy
 * is attached exactly once instead. Timing STATISTICS are {@code http_server_requests_seconds} (Boot's observation
 * filter, {@code uri} tags from {@code CamelRestObservationConvention}); this is the per-request log line.
 */
public class RestApiAuditSynchronization extends SynchronizationAdapter {

    private static final Logger log = LoggerFactory.getLogger(RestApiAuditSynchronization.class);

    private final String method;
    private final String uri;
    private final HttpServletResponse response;

    public RestApiAuditSynchronization(String method, String uri, HttpServletResponse response) {
        this.method = method;
        this.uri = uri;
        this.response = response;
    }

    @Override
    public void onComplete(Exchange exchange) {
        log.info("CAMEL-AUDIT {} {} status={} in {}ms exchangeId={} route={}",
                method, uri, status(exchange, 200), exchange.getClock().elapsed(),
                exchange.getExchangeId(), exchange.getFromRouteId());
    }

    @Override
    public void onFailure(Exchange exchange) {
        log.warn("CAMEL-AUDIT {} {} status={} FAILED in {}ms exchangeId={} route={} error={}",
                method, uri, status(exchange, 500), exchange.getClock().elapsed(),
                exchange.getExchangeId(), exchange.getFromRouteId(),
                String.valueOf(exchange.getException()));
    }

    private int status(Exchange exchange, int fallback) {
        if (response != null) {
            return response.getStatus();
        }
        Integer code = exchange.getMessage().getHeader(Exchange.HTTP_RESPONSE_CODE, Integer.class);
        return code != null ? code : fallback;
    }
}
