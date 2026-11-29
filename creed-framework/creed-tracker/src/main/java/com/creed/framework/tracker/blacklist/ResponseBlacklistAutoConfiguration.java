package com.creed.framework.tracker.blacklist;

import jakarta.servlet.DispatcherType;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;

/**
 * {@code creed.tracker.response-blacklist.*} - on by default, a no-op until a list has entries. Self-contained: off
 * with {@code enabled=false}; removed by deleting this package and its line in {@code AutoConfiguration.imports}.
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnBooleanProperty(name = "creed.tracker.response-blacklist.enabled", matchIfMissing = true)
@EnableConfigurationProperties(ResponseBlacklistProperties.class)
public class ResponseBlacklistAutoConfiguration {

    /**
     * Before the tracker ({@code HIGHEST_PRECEDENCE + 3}, which sets the sid cookie) and everything else that adds
     * headers, so those go through the wrapper; Logbook, innermost, logs the response as it will leave.
     */
    @Bean
    FilterRegistrationBean<ResponseBlacklistFilter> responseBlacklistFilter(ResponseBlacklistProperties properties) {
        ResponseBlacklist blacklist = new ResponseBlacklist(properties.getHeaders(), properties.getCookies());
        FilterRegistrationBean<ResponseBlacklistFilter> registration =
                new FilterRegistrationBean<>(new ResponseBlacklistFilter(blacklist));
        registration.setName("responseBlacklistFilter");
        registration.setDispatcherTypes(DispatcherType.REQUEST, DispatcherType.ASYNC, DispatcherType.ERROR);
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 2);
        return registration;
    }
}
