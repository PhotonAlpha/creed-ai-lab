package com.creed.simple.config;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.springboot.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration;
import io.github.resilience4j.springboot.circuitbreaker.autoconfigure.CircuitBreakerMetricsAutoConfiguration;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.micrometer.metrics.autoconfigure.CompositeMeterRegistryAutoConfiguration;
import org.springframework.boot.micrometer.metrics.autoconfigure.MetricsAutoConfiguration;
import org.springframework.boot.micrometer.metrics.autoconfigure.export.simple.SimpleMetricsExportAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The breakers' meters with Boot 4's real metrics auto-configuration and resilience4j-spring-boot4's own - no binder of
 * ours. The breakers are created on first call, long after start-up, so the meters must follow the registry's events.
 * (resilience4j-spring-boot3 2.3.0 bound nothing on Boot 4 and needed our own {@code TaggedCircuitBreakerMetrics}
 * binder; 2.4.0's spring-boot3 module refuses to start on Boot 4 at all.)
 */
class CircuitBreakerMetricsTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    MetricsAutoConfiguration.class, CompositeMeterRegistryAutoConfiguration.class,
                    SimpleMetricsExportAutoConfiguration.class,
                    CircuitBreakerAutoConfiguration.class, CircuitBreakerMetricsAutoConfiguration.class))
            .withPropertyValues("resilience4j.circuitbreaker.configs.default.sliding-window-size=10",
                    "resilience4j.circuitbreaker.configs.default.register-health-indicator=false");

    @Test
    void aBreakerCreatedOnFirstCallGetsItsMeters() {
        runner.run(context -> {
            MeterRegistry meters = context.getBean(MeterRegistry.class);
            context.getBean(CircuitBreakerRegistry.class).circuitBreaker("http-catalog-resource");

            assertThat(meters.find("resilience4j.circuitbreaker.state").tag("name", "http-catalog-resource").gauges())
                    .isNotEmpty();
            assertThat(meters.find("resilience4j.circuitbreaker.calls").tag("name", "http-catalog-resource").meters())
                    .isNotEmpty();
            assertThat(meters.find("resilience4j.circuitbreaker.not.permitted.calls").tag("name", "http-catalog-resource")
                    .counters()).isNotEmpty();
        });
    }
}
