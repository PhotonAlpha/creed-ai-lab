package com.creed.simple.web.logbook;

import jakarta.servlet.DispatcherType;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.zalando.logbook.autoconfigure.LogbookAutoConfiguration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The override must win over Logbook's own {@code logbookFilter} (LOWEST_PRECEDENCE) and must keep ASYNC dispatch.
 */
class LogbookServletFilterConfigurationTest {

    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(LogbookAutoConfiguration.class))
            .withUserConfiguration(LogbookServletFilterConfiguration.class);

    @Test
    void defaultOrderSitsRightAfterTracingFilter() {
        runner.withPropertyValues("logbook.filter.enabled=true").run(context -> {
            FilterRegistrationBean<?> registration = context.getBean("logbookFilter", FilterRegistrationBean.class);
            assertThat(registration.getOrder()).isEqualTo(2);
            assertThat(registration.getUrlPatterns()).containsExactly("/*");
            assertThat(registration.determineDispatcherTypes())
                    .containsExactlyInAnyOrder(DispatcherType.REQUEST, DispatcherType.ASYNC);
        });
    }

    @Test
    void orderAndPathsAreConfigurable() {
        runner.withPropertyValues("logbook.filter.enabled=true",
                        "creed.logbook.filter.order=-100", "creed.logbook.filter.url-patterns=/camel/*")
                .run(context -> {
                    FilterRegistrationBean<?> registration =
                            context.getBean("logbookFilter", FilterRegistrationBean.class);
                    assertThat(registration.getOrder()).isEqualTo(-100);
                    assertThat(registration.getUrlPatterns()).containsExactly("/camel/*");
                });
    }

    @Test
    void offMeansNoFilterAtAll() {
        runner.withPropertyValues("logbook.filter.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean("logbookFilter"));
    }
}
