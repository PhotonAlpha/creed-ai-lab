package com.creed.simple.config;

import org.apache.camel.Endpoint;
import org.apache.camel.Exchange;
import org.apache.camel.http.common.HttpCommonEndpoint;
import org.apache.camel.spi.CamelEvent;
import org.apache.camel.support.EventNotifierSupport;
import org.apache.camel.util.URISupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Times every outbound HTTPS call in the context — each {@code <to>}/{@code <toD>} in a route, wireTap/multicast
 * branches and ProducerTemplate sends — via {@link CamelEvent.ExchangeSentEvent}, whose {@code timeTaken} is
 * measured by Camel around the producer call. Only camel-http endpoints whose target URI is {@code https}, judged on
 * the endpoint, not its string: a named pool component's URI is {@code catalog-bulk:https://...}. Everything else
 * ({@code direct:}, {@code bean:}, {@code freemarker:}, ...) is in-JVM glue whose time sits inside an outer call.
 *
 * <p><b>ExchangeSentEvent, not ExchangeCompletedEvent</b> (measured 2026-12-08): a {@code <to uri="https://...">} in a
 * route creates no exchange of its own, so it never completes on its own - {@code /api/catalog}'s HTTPS call produced
 * one Completed event, from {@code servlet:}. Completed fires per exchange (the request, each multicast / wireTap copy,
 * each ProducerTemplate exchange); Sent fires once per send.
 *
 * <p>Just a {@code @Component}: the classic {@code <camelContext>} factory bean discovers every
 * {@code EventNotifier} bean in the Spring registry and adds it to the management strategy.
 *
 * <p>Lines go to the {@code METRICS.camel-send} logger (see {@code logback-spring.xml}): the {@code *-metrics.log} file
 * through its parent {@code METRICS}, plus the console and the business log, next to the request's {@code CAMEL-AUDIT}
 * line - single-line key=value records for easy scraping — alongside what
 * Micrometer already tags on {@code http.client.requests} for the RestClient side.
 *
 * <p>One event, ONE log call: a second {@code log.info} of the same line here once made every non-{@code direct:}
 * send look like it fired twice (metrics file + business log, both lines on the console when the {@code METRICS}
 * logger's CONSOLE appender-ref is switched on). Camel emits exactly one {@code ExchangeSentEvent} per send — the
 * {@code <camelContext>} factory bean registers the notifier once and skips duplicates. Console output is a
 * {@code logback-spring.xml} switch, not a second logger.
 */
@Component
public class CamelSendTimingEventNotifier extends EventNotifierSupport {

    /**
     * A child of {@code METRICS}: {@code logback-spring.xml} gives it CONSOLE + BUSINESS, and additivity carries the same
     * event on to the parent's metrics file. One call, one line in each place - never a second logger call.
     */
    private static final Logger METRICS = LoggerFactory.getLogger("METRICS.camel-send");

    @Override
    public boolean isEnabled(CamelEvent event) {
        return event instanceof CamelEvent.ExchangeSentEvent;
    }

    @Override
    public void notify(CamelEvent event) {
        CamelEvent.ExchangeSentEvent sent = (CamelEvent.ExchangeSentEvent) event;
        if (!isHttps(sent.getEndpoint())) {
            return;
        }
        String uri = sent.getEndpoint().getEndpointUri();
        Exchange exchange = sent.getExchange();
        Integer status = exchange.getMessage().getHeader(Exchange.HTTP_RESPONSE_CODE, Integer.class);
        METRICS.info("camel-send endpoint={} status={} timeMs={} failed={} fromRoute={} exchangeId={}",
                URISupport.sanitizeUri(uri),
                status != null ? status : "-",
                sent.getTimeTaken(),
                exchange.isFailed(),
                exchange.getFromRouteId(),
                exchange.getExchangeId());
    }

    /** A camel-http endpoint ({@code http}/{@code https} or a named pool component) whose target is https. */
    static boolean isHttps(Endpoint endpoint) {
        return endpoint instanceof HttpCommonEndpoint http
                && http.getHttpUri() != null
                && "https".equalsIgnoreCase(http.getHttpUri().getScheme());
    }
}
