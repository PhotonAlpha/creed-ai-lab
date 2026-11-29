package com.creed.metrics;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.time.Duration;

import static com.creed.metrics.config.ThreadPoolConfig.TASK_EXECUTOR;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The self-reference is a {@code @Lazy} constructor argument: the bean must still start (no circular reference), and
 * {@code initTaskExecutor()} must still go through the {@code @Async} proxy - on the pool, not the caller's thread.
 */
class ActuatorMetricsLoggerWiringTest {

    @Configuration(proxyBeanMethods = false)
    @EnableAsync
    static class AsyncConfig {
        @Bean
        MeterRegistry meterRegistry() {
            return new SimpleMeterRegistry();
        }

        @Bean(TASK_EXECUTOR)
        ThreadPoolTaskExecutor taskExecutor() {
            ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
            executor.setThreadNamePrefix("wiring-test-");
            return executor;
        }
    }

    @Test
    void theLazySelfProxyKeepsInitTaskExecutorAsync() {
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        Logger metricsLog = (Logger) LoggerFactory.getLogger("METRICS");
        metricsLog.addAppender(appender);
        try {
            new ApplicationContextRunner()
                    .withUserConfiguration(AsyncConfig.class)
                    .withBean(ActuatorMetricsLogger.class)
                    .withPropertyValues("spring.application.name=wiring-test")
                    .run(context -> {
                        assertThat(context).hasNotFailed();
                        long start = System.nanoTime();
                        context.getBean(ActuatorMetricsLogger.class).logMetrics();
                        // initTaskExecutor sleeps 1 s: logMetrics returning at once means it did not run inline
                        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(900));
                        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(appender.list)
                                .anySatisfy(e -> {
                                    assertThat(e.getFormattedMessage()).isEqualTo("Initializing task executor successful");
                                    assertThat(e.getThreadName()).startsWith("wiring-test-");
                                }));
                    });
        } finally {
            metricsLog.detachAppender(appender);
        }
    }
}
