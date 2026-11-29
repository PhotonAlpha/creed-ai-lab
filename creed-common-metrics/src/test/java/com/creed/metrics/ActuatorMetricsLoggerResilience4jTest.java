package com.creed.metrics;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The resilience4j lines, from meters registered exactly as resilience4j-micrometer does. */
class ActuatorMetricsLoggerResilience4jTest {

    private static final String PREFIX = "actuator-metrics metric=";

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final ActuatorMetricsLogger logger = new ActuatorMetricsLogger(meters, "test-app", null);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private final Logger metricsLog = (Logger) LoggerFactory.getLogger("METRICS");

    @BeforeEach
    void capture() {
        appender.start();
        metricsLog.addAppender(appender);
    }

    @AfterEach
    void release() {
        metricsLog.detachAppender(appender);
    }

    private List<String> lines() {
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    @Test
    void anOpenBreakerIsOneStateLinePlusItsCallsRejectionsAndRates() {
        CircuitBreakerRegistry breakers = CircuitBreakerRegistry.of(CircuitBreakerConfig.custom()
                .slidingWindowSize(4).minimumNumberOfCalls(4).failureRateThreshold(50)
                .waitDurationInOpenState(Duration.ofMinutes(5)).build());
        TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(breakers).bindTo(meters);
        CircuitBreaker breaker = breakers.circuitBreaker("http-catalog-resource");
        for (int i = 0; i < 4; i++) {
            breaker.onError(20, TimeUnit.MILLISECONDS, new RuntimeException("down"));
        }
        assertThatThrownBy(breaker::acquirePermission).isInstanceOf(CallNotPermittedException.class);

        logger.loggingResilience4jMetrics();

        // tags in Micrometer's order: by key (kind, name, state)
        String app = " application=test-app";
        String name = " name=http-catalog-resource";
        assertThat(lines())
                .contains(PREFIX + "resilience4j_circuitbreaker_state" + app + name + " state=open value=1.0",
                        PREFIX + "resilience4j_circuitbreaker_calls_seconds_count" + app + " kind=failed" + name + " value=4",
                        PREFIX + "resilience4j_circuitbreaker_calls_seconds_sum" + app + " kind=failed" + name + " value=0.080",
                        PREFIX + "resilience4j_circuitbreaker_calls_seconds_max" + app + " kind=failed" + name + " value=0.020",
                        PREFIX + "resilience4j_circuitbreaker_not_permitted_calls_total" + app + " kind=not_permitted" + name
                                + " value=1",
                        PREFIX + "resilience4j_circuitbreaker_failure_rate" + app + name + " value=100.0",
                        PREFIX + "resilience4j_circuitbreaker_buffered_calls" + app + " kind=failed" + name + " value=4.0")
                // the five other states are 0: no line for them
                .filteredOn(line -> line.contains("metric=resilience4j_circuitbreaker_state ")).hasSize(1);
    }

    @Test
    void withoutResilience4jOneNoteLine() {
        logger.loggingResilience4jMetrics();

        assertThat(lines()).containsExactly(PREFIX + "resilience4j application=test-app note=no_meters_registered");
    }
}
