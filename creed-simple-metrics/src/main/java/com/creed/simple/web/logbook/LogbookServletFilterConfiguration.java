package com.creed.simple.web.logbook;

import jakarta.servlet.DispatcherType;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.zalando.logbook.Logbook;
import org.zalando.logbook.autoconfigure.LogbookProperties;
import org.zalando.logbook.servlet.AsyncOnCompleteListenerWrapper;
import org.zalando.logbook.servlet.LogbookFilter;

/**
 * Replaces Logbook's own servlet-filter registration so its position in the filter chain is configurable.
 *
 * <p>Logbook 4.2.0 registers {@code logbookFilter} at {@code Ordered.LOWEST_PRECEDENCE} and has no property to change
 * that; its bean is {@code @ConditionalOnMissingBean(name = "logbookFilter")}, so a bean of the same name here backs it
 * off. The filter is built exactly as the auto-configuration builds it (form-request mode, async listener wrapper,
 * REQUEST + ASYNC dispatch). Dropping ASYNC would lose the response of every async request.
 *
 * <p>The order is relative to this module's chain, outermost first (measured with a thread dump, not read off
 * {@code /actuator/mappings}, whose list is unordered): AuditLoggingFilter / CharacterEncodingFilter (MIN) →
 * ServerHttpObservationFilter / otel (MIN+1) → CookieSanitizingFilter (MIN+10) → HeaderWhitelistFilter (MIN+11) →
 * FormContentFilter (-9900) → RequestContextFilter (-105) → TracingFilter (1) → <b>logbookFilter</b> →
 * Base64FileMultipartFilter (MAX). The default of 2 keeps Logbook right after TracingFilter, so its lines carry the
 * traceId from the MDC, and after the cookie/header whitelists, so it logs what the routes actually receive. Moving it
 * before TracingFilter (order &lt; 1) loses the traceId. Moving it before the whitelists (&lt; MIN+10) logs the raw
 * request. Equal orders are run in no guaranteed order, so pick a free value.
 *
 * <p>Only active with {@code logbook.filter.enabled=true}. The module ships it off, because inbound /camel/* calls are
 * audited by AuditLoggingFilter.
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "logbook.filter.enabled", havingValue = "true")
public class LogbookServletFilterConfiguration {

    public static final String FILTER_NAME = "logbookFilter";

    @Bean(name = FILTER_NAME)
    FilterRegistrationBean<LogbookFilter> logbookFilter(
            Logbook logbook,
            LogbookProperties properties,
            AsyncOnCompleteListenerWrapper asyncOnCompleteListenerWrapper,
            @Value("${creed.logbook.filter.order:2}") int order,
            @Value("${creed.logbook.filter.url-patterns:/*}") String[] urlPatterns) {
        LogbookFilter filter = new LogbookFilter(logbook)
                .withFormRequestMode(properties.getFilter().getFormRequestMode())
                .withAsyncOnCompleteListenerWrapper(asyncOnCompleteListenerWrapper);
        FilterRegistrationBean<LogbookFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setName(FILTER_NAME);
        registration.setDispatcherTypes(DispatcherType.REQUEST, DispatcherType.ASYNC);
        registration.setOrder(order);
        registration.addUrlPatterns(urlPatterns);
        log.info("Logbook servlet filter: order={} urlPatterns={}", order, String.join(",", urlPatterns));
        return registration;
    }
}
