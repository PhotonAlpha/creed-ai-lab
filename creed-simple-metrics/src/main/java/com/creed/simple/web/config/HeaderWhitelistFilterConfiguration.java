package com.creed.simple.web.config;

import com.creed.simple.web.filter.HeaderWhitelist;
import com.creed.simple.web.filter.HeaderWhitelistFilter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/**
 * Registers {@link HeaderWhitelistFilter} on {@code /camel/*}, just inside the cookie filter
 * ({@link Ordered#HIGHEST_PRECEDENCE} {@code + 11}; audit {@code + 0}, cookies {@code + 10}): the audit log still sees the
 * raw request, the cookie rules run first. Not a {@code @Component}, which Boot would map to {@code /*}.
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(HeaderWhitelistProperties.class)
public class HeaderWhitelistFilterConfiguration {

    static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 11;

    @Bean
    FilterRegistrationBean<HeaderWhitelistFilter> headerWhitelistFilter(HeaderWhitelistProperties properties) {
        HeaderWhitelist whitelist = properties.toWhitelist();
        if (whitelist.enabled() && (whitelist.request().isEmpty() || whitelist.response().isEmpty())) {
            log.warn("creed.header-whitelist is enabled with an empty list: only the always-kept headers (framing, Host, "
                    + "Cookie / Set-Cookie) pass on that side - {}", whitelist);
        } else {
            log.info("header whitelist on /camel/*: {}", whitelist);
        }
        FilterRegistrationBean<HeaderWhitelistFilter> registration =
                new FilterRegistrationBean<>(new HeaderWhitelistFilter(whitelist));
        registration.addUrlPatterns("/camel/*");
        registration.setName("headerWhitelistFilter");
        registration.setOrder(ORDER);
        return registration;
    }
}
