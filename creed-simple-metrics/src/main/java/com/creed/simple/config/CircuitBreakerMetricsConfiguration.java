package com.creed.simple.config;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The circuit breakers' meters ({@code resilience4j_circuitbreaker_*}, tag {@code name}), bound here because
 * resilience4j-spring-boot3 2.3.0's own {@code CircuitBreakerMetricsAutoConfiguration} binds NOTHING on Boot 4
 * (2026-11-29, {@code CircuitBreakerMetricsTest}): it orders itself after Boot 3's
 * {@code org.springframework.boot.actuate.autoconfigure.metrics.MetricsAutoConfiguration}, a class Boot 4 moved, so the
 * ordering is dropped, it sorts first ({@code io.github...} before {@code org.springframework...}) and its
 * {@code @ConditionalOnBean(MeterRegistry)} sees no registry yet. No error, no meters.
 *
 * <p>{@link TaggedCircuitBreakerMetrics} also follows the registry's entry events, so a breaker created on its first
 * call (every {@code <component>-<service-id>} one) gets its meters then. Should resilience4j's own publisher ever
 * work again, the two register the same meter ids and Micrometer keeps one.
 */
@Configuration(proxyBeanMethods = false)
public class CircuitBreakerMetricsConfiguration {

    @Bean
    MeterBinder circuitBreakerMeters(CircuitBreakerRegistry circuitBreakers) {
        return TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(circuitBreakers);
    }
}
