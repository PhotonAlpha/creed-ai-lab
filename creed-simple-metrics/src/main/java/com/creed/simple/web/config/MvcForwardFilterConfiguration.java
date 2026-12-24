package com.creed.simple.web.config;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.servlet.DispatcherServlet;

/**
 * Hands the Spring MVC paths to the {@code DispatcherServlet} when Camel's servlet is mapped at {@code /*}: by the
 * servlet spec {@code /*} beats the {@code DispatcherServlet}'s {@code /}, so without this actuator, {@code /admin},
 * the tutorial's {@code /mock} and Swagger UI all end in Camel's 404.
 *
 * <p>It calls the servlet itself, not {@code getNamedDispatcher(..).forward(..)}: Tomcat closes the response after a
 * forward, so a filter that writes its buffered body afterwards (Logbook, audit) sends an empty 200, and the error
 * dispatch to {@code /error} recursed until the stack overflowed (both measured, {@code MvcForwardFilterTest}).
 *
 * <p>Mapping the {@code DispatcherServlet} to {@code /actuator/*} as well does not work: Spring strips a matched
 * prefix, so {@code /actuator/health} is looked up as {@code /health}.
 *
 * <p>Innermost ({@link Ordered#LOWEST_PRECEDENCE}), so tracing, metrics and Logbook still see these requests.
 * {@code ERROR}: {@code /error} is a Spring MVC path too - this is what keeps Boot's error body, for Camel's 404s as
 * well. {@code ASYNC}: an async MVC result is dispatched to the original path, i.e. to Camel again.
 *
 * <p>A new controller outside {@link #MVC_PATTERNS} is a Camel 404 until its path is added here.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "camel.servlet.mapping.context-path", havingValue = "/*")
public class MvcForwardFilterConfiguration {

    static final String[] MVC_PATTERNS = {"/actuator/*", "/admin/*", "/mock/*", "/openapi/*",
            "/swagger-ui.html", "/swagger-ui/*", "/v3/api-docs/*", "/error"};

    @Bean
    FilterRegistrationBean<Filter> mvcForwardFilter(DispatcherServlet dispatcherServlet,
                                                    DispatcherServletRegistrationBean dispatcherRegistration,
                                                    @Qualifier("logbookFilter") ObjectProvider<FilterRegistrationBean<?>> logbookFilter) {
        // Lazy by default: the container would init() it on its first request, which never comes - all go through here.
        dispatcherRegistration.setLoadOnStartup(1);
        // Logbook registers at LOWEST_PRECEDENCE too, and on that tie it came second, i.e. never: this filter ends the chain.
        logbookFilter.ifAvailable(logbook -> logbook.setOrder(Ordered.LOWEST_PRECEDENCE - 1));
        FilterRegistrationBean<Filter> registration = new FilterRegistrationBean<>((request, response, chain) ->
                dispatcherServlet.service(request, response));
        registration.addUrlPatterns(MVC_PATTERNS);
        registration.setDispatcherTypes(DispatcherType.REQUEST, DispatcherType.ERROR, DispatcherType.ASYNC);
        registration.setName("mvcForwardFilter");
        registration.setOrder(Ordered.LOWEST_PRECEDENCE);
        return registration;
    }
}
