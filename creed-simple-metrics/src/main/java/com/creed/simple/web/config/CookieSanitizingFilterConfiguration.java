package com.creed.simple.web.config;

import com.creed.simple.web.CamelPaths;
import com.creed.simple.web.filter.AuditLoggingFilter;
import com.creed.simple.web.filter.CookieSanitizingFilter;
import com.creed.simple.web.filter.CookieBlacklist;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/**
 * Registers {@link CookieSanitizingFilter} explicitly so it can be:
 * <ul>
 *   <li><b>scoped</b> to the Camel REST API ({@link CamelPaths}) — the same API surface as {@link AuditLoggingFilter}
 *       (actuator scrape traffic carries no cookies worth sanitizing);</li>
 *   <li><b>ordered just inside</b> the audit filter ({@link Ordered#HIGHEST_PRECEDENCE} {@code + 10}) so
 *       the audit log still records the raw inbound cookies while downstream business code receives the
 *       sanitized view.</li>
 * </ul>
 * Registering here (not via {@code @Component}) avoids Spring Boot's default "map every {@code Filter}
 * bean to {@code /*}" behaviour. The cookie blacklist comes from {@code creed.cookie-blacklist}
 * ({@link CookieBlacklistProperties}).
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(CookieBlacklistProperties.class)
public class CookieSanitizingFilterConfiguration {

    @Bean
    FilterRegistrationBean<CookieSanitizingFilter> cookieSanitizingFilter(
            CookieBlacklistProperties properties,
            @Value("${server.servlet.context-path:}") String contextPath,
            @Value(CamelPaths.MAPPING) String camelMapping) {
        String pattern = CamelPaths.apiPattern(camelMapping);
        CookieBlacklist blacklist = properties.toBlacklist();
        CookieSanitizingFilter filter = new CookieSanitizingFilter(blacklist);
        if (blacklist.enabled() && blacklist.names().isEmpty()) {
            log.warn("creed.cookie-blacklist is enabled with no names: it blocks nothing");
        } else {
            log.info("cookie sanitizing on {}: RFC 6265 + {}", pattern, blacklist);
        }
        int perCookie = filter.expiryHeadersPerCookie(contextPath);
        int mostEver = blacklist.expiryBudget(0); // a response with no headers of its own
        if (blacklist.expireInBrowser() && perCookie > mostEver) {
            log.warn("creed.cookie-blacklist: one cookie needs {} expiry headers (expire-paths + context path x "
                            + "host-only + expire-domains) but a response holds at most {} (max-expiries-per-response, "
                            + "max-response-headers - reserved-headers): only the first {} are ever sent, the cookie "
                            + "may survive on the others", perCookie, mostEver, mostEver);
        }
        FilterRegistrationBean<CookieSanitizingFilter> registration = new FilterRegistrationBean<>(filter);
        registration.addUrlPatterns(pattern);
        registration.setName("cookieSanitizingFilter");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
        return registration;
    }
}
