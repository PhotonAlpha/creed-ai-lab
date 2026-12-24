package com.creed.simple.web.config;

import com.creed.simple.web.filter.CookieBlacklist;
import com.creed.simple.web.filter.CookieSanitizingFilter;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.core.Ordered;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link CookieSanitizingFilterConfiguration}: the {@link CookieSanitizingFilter} is
 * registered scoped to the Camel REST API and ordered just inside the audit filter
 * ({@link Ordered#HIGHEST_PRECEDENCE} {@code + 10}), so the audit log still records the raw cookies
 * while downstream code receives the sanitized view.
 */
class CookieSanitizingFilterConfigurationTest {

    private static final CookieBlacklistProperties DEFAULTS =
            new CookieBlacklistProperties(false, List.of(), true, true, List.of("/"), List.of(), 10, 30, 5);

    private final CookieSanitizingFilterConfiguration config = new CookieSanitizingFilterConfiguration();

    @Test
    void registersSanitizerScopedToCamelJustInsideTheAuditFilter() {
        FilterRegistrationBean<CookieSanitizingFilter> registration = config.cookieSanitizingFilter(DEFAULTS, "/simple", "/*");

        assertThat(registration.getFilter()).isInstanceOf(CookieSanitizingFilter.class);
        assertThat(registration.getUrlPatterns()).containsExactly("/api/*");
        assertThat(registration.getOrder()).isEqualTo(Ordered.HIGHEST_PRECEDENCE + 10);
    }

    @Test
    void sanitizerRunsInsideTheAuditFilter() {
        int auditOrder = new AuditLoggingFilterConfiguration().auditLoggingFilter("/*").getOrder();
        int sanitizerOrder = config.cookieSanitizingFilter(DEFAULTS, "/simple", "/*").getOrder();
        assertThat(sanitizerOrder).isGreaterThan(auditOrder);
    }

    @Test
    void blacklistIsOffUnlessConfigured() {
        new ApplicationContextRunner()
                .withUserConfiguration(CookieSanitizingFilterConfiguration.class)
                .run(context -> {
                    CookieBlacklist blacklist = filter(context).blacklist();
                    assertThat(blacklist.enabled()).isFalse();
                    assertThat(blacklist.blocks("anything")).isFalse();
                    assertThat(blacklist.maxExpiriesPerResponse()).isEqualTo(CookieBlacklist.DEFAULT_MAX_EXPIRIES);
                    assertThat(blacklist.maxResponseHeaders()).isEqualTo(30);
                });
    }

    @Test
    void bindsTheBlacklistBlock() {
        new ApplicationContextRunner()
                .withUserConfiguration(CookieSanitizingFilterConfiguration.class)
                .withPropertyValues("creed.cookie-blacklist.enabled=true",
                        "creed.cookie-blacklist.names=tracking,_ga*",
                        "creed.cookie-blacklist.expire-domains=.example.com",
                        "creed.cookie-blacklist.max-expiries-per-response=6",
                        "creed.cookie-blacklist.max-response-headers=40")
                .run(context -> {
                    CookieBlacklist blacklist = filter(context).blacklist();
                    assertThat(blacklist.enabled()).isTrue();
                    assertThat(blacklist.names()).containsExactly("tracking", "_ga*");
                    assertThat(blacklist.blocks("_ga_X1")).isTrue();
                    assertThat(blacklist.blocks("stickyId")).isFalse();
                    assertThat(blacklist.ignoreCase()).as("default").isTrue();
                    assertThat(blacklist.blocks("TRACKING")).as("so any case matches").isTrue();
                    assertThat(blacklist.expireInBrowser()).as("default").isTrue();
                    assertThat(blacklist.expirePaths()).as("default").containsExactly("/");
                    assertThat(blacklist.expireDomains()).containsExactly(".example.com");
                    assertThat(blacklist.maxExpiriesPerResponse()).isEqualTo(6);
                    assertThat(blacklist.maxResponseHeaders()).isEqualTo(40);
                    assertThat(blacklist.reservedHeaders()).as("default").isEqualTo(5);
                });
    }

    @Test
    void oneCookieCostsAHeaderPerPathAndDomain() {
        CookieSanitizingFilter filter = new CookieSanitizingFilter(new CookieBlacklist(true, List.of("t"), true, true,
                List.of("/", "/camel"), List.of(".example.com"), 10));
        assertThat(filter.expiryHeadersPerCookie("/simple")).as("3 paths x (host-only + 1 domain)").isEqualTo(6);
        assertThat(filter.expiryHeadersPerCookie("")).isEqualTo(4);
    }

    @SuppressWarnings("unchecked")
    private static CookieSanitizingFilter filter(org.springframework.context.ApplicationContext context) {
        return ((FilterRegistrationBean<CookieSanitizingFilter>) context.getBean("cookieSanitizingFilter")).getFilter();
    }
}
