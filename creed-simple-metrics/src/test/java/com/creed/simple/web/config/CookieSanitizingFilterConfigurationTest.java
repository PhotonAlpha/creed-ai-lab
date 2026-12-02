package com.creed.simple.web.config;

import com.creed.simple.web.filter.CookieSanitizingFilter;
import com.creed.simple.web.filter.CookieWhitelist;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.core.Ordered;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link CookieSanitizingFilterConfiguration}: the {@link CookieSanitizingFilter} is
 * registered scoped to {@code /camel/*} and ordered just inside the audit filter
 * ({@link Ordered#HIGHEST_PRECEDENCE} {@code + 10}), so the audit log still records the raw cookies
 * while downstream code receives the sanitized view.
 */
class CookieSanitizingFilterConfigurationTest {

    private static final CookieWhitelistProperties DEFAULTS =
            new CookieWhitelistProperties(false, List.of(), true, true, List.of("/"), List.of());

    private final CookieSanitizingFilterConfiguration config = new CookieSanitizingFilterConfiguration();

    @Test
    void registersSanitizerScopedToCamelJustInsideTheAuditFilter() {
        FilterRegistrationBean<CookieSanitizingFilter> registration = config.cookieSanitizingFilter(DEFAULTS);

        assertThat(registration.getFilter()).isInstanceOf(CookieSanitizingFilter.class);
        assertThat(registration.getUrlPatterns()).containsExactly("/camel/*");
        assertThat(registration.getOrder()).isEqualTo(Ordered.HIGHEST_PRECEDENCE + 10);
    }

    @Test
    void sanitizerRunsInsideTheAuditFilter() {
        int auditOrder = new AuditLoggingFilterConfiguration().auditLoggingFilter().getOrder();
        int sanitizerOrder = config.cookieSanitizingFilter(DEFAULTS).getOrder();
        assertThat(sanitizerOrder).isGreaterThan(auditOrder);
    }

    @Test
    void whitelistIsOffUnlessConfigured() {
        new ApplicationContextRunner()
                .withUserConfiguration(CookieSanitizingFilterConfiguration.class)
                .run(context -> {
                    CookieWhitelist whitelist = filter(context).whitelist();
                    assertThat(whitelist.enabled()).isFalse();
                    assertThat(whitelist.allows("anything")).isTrue();
                });
    }

    @Test
    void bindsTheWhitelistBlock() {
        new ApplicationContextRunner()
                .withUserConfiguration(CookieSanitizingFilterConfiguration.class)
                .withPropertyValues("creed.cookie-whitelist.enabled=true",
                        "creed.cookie-whitelist.names=JSESSIONID,stickyId,_splunk_rum_*",
                        "creed.cookie-whitelist.expire-domains=.example.com")
                .run(context -> {
                    CookieWhitelist whitelist = filter(context).whitelist();
                    assertThat(whitelist.enabled()).isTrue();
                    assertThat(whitelist.names()).containsExactly("JSESSIONID", "stickyId", "_splunk_rum_*");
                    assertThat(whitelist.allows("_splunk_rum_sid")).isTrue();
                    assertThat(whitelist.allows("tracking")).isFalse();
                    assertThat(whitelist.ignoreCase()).as("default").isTrue();
                    assertThat(whitelist.allows("STICKYID")).as("so any case matches").isTrue();
                    assertThat(whitelist.expireInBrowser()).as("default").isTrue();
                    assertThat(whitelist.expirePaths()).as("default").containsExactly("/");
                    assertThat(whitelist.expireDomains()).containsExactly(".example.com");
                });
    }

    @SuppressWarnings("unchecked")
    private static CookieSanitizingFilter filter(org.springframework.context.ApplicationContext context) {
        return ((FilterRegistrationBean<CookieSanitizingFilter>) context.getBean("cookieSanitizingFilter")).getFilter();
    }
}
