package com.creed.simple.config;

import com.creed.simple.config.logging.MyMDCScopeDecorator;
import com.creed.simple.config.logging.TracingConfig;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.brave.bridge.BraveTracer;
import org.apache.camel.CamelContext;
import org.apache.camel.ProducerTemplate;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.impl.DefaultCamelContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.micrometer.observation.autoconfigure.ObservationAutoConfiguration;
import org.springframework.boot.micrometer.tracing.autoconfigure.MicrometerTracingAutoConfiguration;
import org.springframework.boot.micrometer.tracing.autoconfigure.NoopTracerAutoConfiguration;
import org.springframework.boot.micrometer.tracing.brave.autoconfigure.BraveAutoConfiguration;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.UUID;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The traceId on {@code producerTemplate.asyncRequestBody(..)}'s pool thread: Boot's own tracing auto-configuration (as
 * the app gets it) + this module's {@link TracingConfig} ({@link MyMDCScopeDecorator}: the MDC {@code traceId} shows the
 * {@code correlationTraceId} local baggage that {@code TracingFilter} sets) + {@link CamelConfig#producerTemplate}.
 * Until 2026-12-09 the module had only the Brave bridge, not Boot 4's {@code spring-boot-micrometer-tracing-brave}: the
 * tracer was the noop one, the baggage field went nowhere and the pool thread's MDC had no traceId. Sampling must not
 * matter - Brave writes the MDC for unsampled traces too.
 */
class ProducerTemplateTracePropagationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ObservationAutoConfiguration.class,
                    MicrometerTracingAutoConfiguration.class, BraveAutoConfiguration.class,
                    NoopTracerAutoConfiguration.class))
            .withUserConfiguration(TracingConfig.class);

    @ParameterizedTest
    @ValueSource(strings = {"1.0", "0.0"})
    void thePoolThreadLogsTheCallersTraceId(String probability) {
        runner.withPropertyValues("management.tracing.sampling.probability=" + probability).run(context -> {
            String[] ids = callAsync(context, camel -> new CamelConfig().producerTemplate(camel));
            assertThat(ids[1]).as("pool thread: the correlationTraceId").isEqualTo(ids[0]);
        });
    }

    /**
     * What camel-spring-boot's auto-configured template does ({@code CamelAutoConfiguration.producerTemplate}:
     * {@code createProducerTemplate(cacheSize)}, executor created lazily as the same default pool, unwrapped): the
     * submit captures nothing, the pool thread opens no Brave scope, its MDC has no traceId.
     */
    @Test
    void theAutoConfiguredTemplateLosesIt() {
        runner.run(context -> {
            String[] ids = callAsync(context, camel -> camel.createProducerTemplate(1000));
            assertThat(ids[1]).as("pool thread").isNull();
        });
    }

    /** @return {the caller's correlation id, the MDC traceId the pool thread saw} */
    private static String[] callAsync(AssertableApplicationContext context,
                                      Function<CamelContext, ProducerTemplate> templateFactory) throws Exception {
        Tracer tracer = context.getBean(Tracer.class);
        assertThat(tracer).as("Brave, not the noop tracer").isInstanceOf(BraveTracer.class);
        ObservationRegistry registry = context.getBean(ObservationRegistry.class);

        AtomicReference<String> poolTraceId = new AtomicReference<>();
        AtomicReference<String> poolThread = new AtomicReference<>();
        try (CamelContext camel = new DefaultCamelContext()) {
            camel.addRoutes(new RouteBuilder() {
                @Override
                public void configure() {
                    from("direct:async").process(e -> {
                        poolTraceId.set(MDC.get("traceId"));
                        poolThread.set(Thread.currentThread().getName());
                    });
                }
            });
            camel.start();
            ProducerTemplate template = templateFactory.apply(camel);

            Observation observation = Observation.start("http.server.requests", registry);
            String correlationId = UUID.randomUUID().toString();
            try (Observation.Scope ignored = observation.openScope()) {
                assertThat(tracer.currentSpan().context().traceId()).as("a real Brave trace").isNotBlank();
                // what TracingFilter does on the request thread
                MyMDCScopeDecorator.CORRELATION_FIELD.updateValue(correlationId);
                MDC.put("traceId", correlationId);
                template.asyncRequestBody("direct:async", "x").get(5, TimeUnit.SECONDS);
            } finally {
                observation.stop();
                MDC.remove("traceId");
            }
            assertThat(poolThread.get()).as("ran on a pool thread").startsWith("Camel (").contains("ProducerTemplate");
            return new String[]{correlationId, poolTraceId.get()};
        }
    }
}
