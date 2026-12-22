package com.creed.simple.web.logbook;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;
import org.zalando.logbook.HttpLogFormatter;
import org.zalando.logbook.HttpRequest;
import org.zalando.logbook.Strategy;
import org.zalando.logbook.attributes.AttributeExtractor;

import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;

/**
 * Production-tuning extension points for the shared Zalando Logbook instance — used by both the
 * inbound servlet filter and the two hc5 {@code LogbookHttpExecHandler}s ({@code CamelConfig} /
 * {@code CookieRelayRestClientConfiguration}). Both beans below hook into
 * {@code LogbookAutoConfiguration}'s {@code @ConditionalOnMissingBean} extension points, so defining
 * them here backs off every property-driven default the auto-configuration would otherwise create.
 *
 * <p>All {@code creed.logbook.*} keys are bound to {@link CreedLogbookProperties}. The two {@code *.enabled} switches
 * are also read by {@code @ConditionalOnProperty}: whether a bean exists is decided before any properties bean is.
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(CreedLogbookProperties.class)
public class LogbookAuditConfiguration {

    /**
     * Replaces {@code LogbookAutoConfiguration.requestCondition()} (the default {@code $ -> true}) —
     * matched by <em>bean name</em>, not type, so this method must stay named exactly
     * {@code requestCondition}. {@code logbook.predicate.include}/{@code exclude} still apply on top of
     * whatever this returns (the auto-configuration ANDs/ORs them in afterwards) - that is where a path is dropped
     * from the audit entirely ({@code creed.logbook.skip-paths} only drops the response body, see
     * {@link #logbookStrategy}).
     *
     * <p>This runs as the top-level {@code Logbook.condition()} — i.e. <em>before</em> the
     * {@link Strategy}/body-filter pipeline even starts, so a request that fails the gate here never
     * pays for body buffering at all:
     * <ul>
     *   <li>only requests whose {@code Content-Type} matches one of
     *       {@code creed.logbook.allowed-content-types} are audited (default: {@code application/json}
     *       only); requests with no body at all (GET/DELETE/health probes) always pass. An empty list
     *       disables this gate entirely (path-based filtering only).</li>
     * </ul>
     */
    @Bean("requestCondition")
    @ConditionalOnProperty(name = "creed.logbook.request-condition.enabled", havingValue = "true", matchIfMissing = true)
    public Predicate<HttpRequest> requestCondition(CreedLogbookProperties properties) {
        List<String> normalizedAllowed = properties.allowedContentTypes();
        return request -> {
            if (normalizedAllowed.isEmpty()) {
                return true;
            }
            String contentType = request.getContentType();
            if (!StringUtils.hasText(contentType)) {
                return true;
            }
            String lowerContentType = contentType.toLowerCase(Locale.ROOT);
            return normalizedAllowed.stream().anyMatch(lowerContentType::startsWith);
        };
    }

    /**
     * The module's Logbook {@link Strategy} (see {@link ContentAwareBodyStrategy}): gates the response
     * body by content-type — the response-side counterpart of {@link #requestCondition} that
     * {@code Logbook.condition()} structurally cannot cover — and, optionally, by status.
     *
     * <p>Registered by default ({@code matchIfMissing = true}), so it takes over from Logbook's
     * property-driven strategy selection (the {@code logbook.strategy} property no longer applies while
     * this bean exists); set {@code creed.logbook.strategy.enabled=false} to fall back to the built-ins.
     * With the content-type list empty <em>and</em> {@code body-on-error} off it behaves exactly like
     * {@code DefaultStrategy}, so "always on" is a safe default.
     *
     * <ul>
     *   <li>{@code creed.logbook.skip-paths} — Ant patterns on the request path: the response body is never
     *       buffered, the request and the response's status / headers are still logged;</li>
     *   <li>{@code creed.logbook.allowed-content-types} — same list as the request gate; here it decides
     *       whether the <em>response</em> body is buffered (default {@code application/json} only);</li>
     *   <li>{@code creed.logbook.body-on-error.*} — when enabled, additionally keep the response body
     *       only for {@code status >= minimum-status} (off by default so dev/test see full bodies).</li>
     * </ul>
     */
    @Bean
    @ConditionalOnProperty(name = "creed.logbook.strategy.enabled", havingValue = "true", matchIfMissing = true)
    public Strategy logbookStrategy(CreedLogbookProperties properties) {
        List<String> allowed = properties.allowedContentTypes();
        CreedLogbookProperties.BodyOnError bodyOnError = properties.bodyOnError();
        log.info("Logbook Strategy active: response body buffered only when Content-Type matches {}{}{}",
                allowed.isEmpty() ? "(any)" : allowed,
                bodyOnError.enabled() ? " and status >= " + bodyOnError.minimumStatus() : "",
                properties.skipPaths().isEmpty() ? ""
                        : "; never for paths " + properties.skipPaths() + " (status and headers still logged)");
        return new ContentAwareBodyStrategy(allowed, bodyOnError.enabled(), bodyOnError.minimumStatus(),
                properties.skipPaths());
    }

    /**
     * Replaces the auto-configuration's {@code splunkHttpLogFormatter} (it backs off on any {@link HttpLogFormatter}
     * bean) under the same switch, {@code logbook.format.style: splunk}: {@code duration=317 ms}, plus
     * {@code splunk_rum_sid=} when {@link #splunkRumSidExtractor} is on. Every other style keeps Logbook's formatter.
     */
    @Bean
    @ConditionalOnProperty(name = "logbook.format.style", havingValue = "splunk")
    public HttpLogFormatter creedSplunkHttpLogFormatter() {
        return new CreedSplunkHttpLogFormatter();
    }

    /**
     * The Splunk RUM session id on every line ({@link SplunkRumSidExtractor}). Replaces the auto-configuration's
     * {@code attributeExtractor} ({@code @ConditionalOnMissingBean}), so {@code logbook.attribute-extractors} (none set
     * here) would no longer apply while this is on.
     */
    @Bean
    @ConditionalOnProperty(name = "creed.logbook.splunk-rum.enabled", havingValue = "true")
    public AttributeExtractor splunkRumSidExtractor(CreedLogbookProperties properties) {
        String cookie = properties.splunkRum().cookie();
        log.info("Splunk RUM session on the Logbook lines: splunk_rum_sid from cookie {}, {} without it", cookie,
                SplunkRumSidExtractor.NONE);
        return new SplunkRumSidExtractor(cookie);
    }
}
