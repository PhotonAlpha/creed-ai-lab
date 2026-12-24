package com.creed.simple.web.config;

import com.creed.simple.web.filter.HeaderWhitelist;
import com.creed.simple.web.filter.HeaderWhitelistFilter;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.ApplicationContext;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Registration (scope, order) and binding of {@code creed.header-whitelist}. */
class HeaderWhitelistFilterConfigurationTest {

    private static final HeaderWhitelistProperties DEFAULTS = new HeaderWhitelistProperties(false, List.of(), List.of());

    @Test
    void registeredOnCamelJustInsideTheCookieFilter() {
        FilterRegistrationBean<HeaderWhitelistFilter> registration =
                new HeaderWhitelistFilterConfiguration().headerWhitelistFilter(DEFAULTS, "/*");
        int cookieOrder = new CookieSanitizingFilterConfiguration().cookieSanitizingFilter(
                new CookieBlacklistProperties(false, List.of(), true, true, List.of("/"), List.of(), 10, 30, 5), "", "/*").getOrder();
        int auditOrder = new AuditLoggingFilterConfiguration().auditLoggingFilter("/*").getOrder();

        assertThat(registration.getUrlPatterns()).containsExactly("/api/*");
        assertThat(registration.getOrder()).isGreaterThan(cookieOrder).isGreaterThan(auditOrder);
    }

    @Test
    void offUnlessConfigured() {
        new ApplicationContextRunner()
                .withUserConfiguration(HeaderWhitelistFilterConfiguration.class)
                .run(context -> {
                    HeaderWhitelist whitelist = filter(context).whitelist();
                    assertThat(whitelist.enabled()).isFalse();
                    assertThat(whitelist.allowsRequest("Authorization")).isTrue();
                });
    }

    @Test
    void bindsTheWhitelistBlock() {
        new ApplicationContextRunner()
                .withUserConfiguration(HeaderWhitelistFilterConfiguration.class)
                .withPropertyValues("creed.header-whitelist.enabled=true",
                        "creed.header-whitelist.request=Accept,X-B3-*",
                        "creed.header-whitelist.response=Cache-Control,ETag")
                .run(context -> {
                    HeaderWhitelist whitelist = filter(context).whitelist();
                    assertThat(whitelist.request()).containsExactly("Accept", "X-B3-*");
                    assertThat(whitelist.response()).containsExactly("Cache-Control", "ETag");
                    assertThat(whitelist.allowsRequest("x-b3-traceid")).isTrue();
                    assertThat(whitelist.allowsRequest("Authorization")).isFalse();
                });
    }

    @SuppressWarnings("unchecked")
    private static HeaderWhitelistFilter filter(ApplicationContext context) {
        return ((FilterRegistrationBean<HeaderWhitelistFilter>) context.getBean("headerWhitelistFilter")).getFilter();
    }
}
