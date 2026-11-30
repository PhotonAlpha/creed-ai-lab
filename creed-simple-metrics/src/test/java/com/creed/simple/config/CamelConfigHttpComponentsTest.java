package com.creed.simple.config;

import com.creed.simple.config.CamelHttpComponents.PooledHttpComponent;
import com.creed.simple.lb.LoadBalancerRoutePlanner;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.apache.camel.component.http.HttpComponent;
import org.apache.camel.component.http.HttpEndpoint;
import org.apache.camel.spring.SpringCamelContext;
import com.creed.simple.lb.LoadBalancerAuditInterceptor;
import com.creed.simple.lb.ManagedHttpClientPool;
import org.apache.hc.client5.http.HttpRoute;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.util.Timeout;
import org.springframework.cloud.client.loadbalancer.LoadBalancerInterceptor;
import org.springframework.http.client.InterceptingClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;
import org.junit.jupiter.api.Test;
import org.springframework.boot.ssl.NoSuchSslBundleException;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.cloud.client.loadbalancer.LoadBalancerClient;
import org.zalando.logbook.Logbook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link CamelConfig.ManualHttpComponents}: the hand-written {@code http}/{@code https} and {@code catalog-bulk}
 * components on Spring-owned pools they share with a RestTemplate, and the switch that hands the job back to the deprecated {@link NamedHttpComponentRegistrar}.
 */
class CamelConfigHttpComponentsTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(CamelConfig.ManualHttpComponents.class)
            .withBean(SslBundles.class, CamelConfigHttpComponentsTest::missingBundles)
            .withBean(LoadBalancerRoutePlanner.class,
                    () -> new LoadBalancerRoutePlanner(mock(LoadBalancerClient.class), mock(DiscoveryClient.class)))
            .withBean(ObservationRegistry.class, () -> ObservationRegistry.NOOP)
            .withBean(Logbook.class, Logbook::create)
            .withBean(CircuitBreakerRegistry.class, CircuitBreakerRegistry::ofDefaults)
            .withBean(LoadBalancerInterceptor.class, () -> mock(LoadBalancerInterceptor.class))
            .withBean(LoadBalancerAuditInterceptor.class, LoadBalancerAuditInterceptor::new)
            .withPropertyValues(
                    "creed.camel.http.max-total=40",
                    "creed.camel.http-components.catalog-bulk.max-per-route=5");

    private static SslBundles missingBundles() {
        SslBundles bundles = mock(SslBundles.class);
        when(bundles.getBundle(anyString())).thenThrow(new NoSuchSslBundleException("creed-partner-server", "test"));
        return bundles;
    }

    private static PoolingHttpClientConnectionManager poolOf(HttpComponent component) {
        return (PoolingHttpClientConnectionManager) component.getClientConnectionManager();
    }

    @Test
    void theDefaultAndCatalogBulkAreHandWrittenBeansWithTheirOwnPools() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBeansOfType(HttpComponent.class)).containsOnlyKeys("http", "catalog-bulk");
            assertThat(context.getBean("https")).isSameAs(context.getBean("http"));

            PoolingHttpClientConnectionManager defaults = poolOf(context.getBean("http", HttpComponent.class));
            PoolingHttpClientConnectionManager bulk = poolOf(context.getBean("catalog-bulk", HttpComponent.class));
            assertThat(defaults).isSameAs(
                    context.getBean("camelHttpClientPool", ManagedHttpClientPool.class).connectionManager());
            assertThat(bulk).isSameAs(
                    context.getBean("catalogBulkClientPool", ManagedHttpClientPool.class).connectionManager());
            assertThat(defaults.getMaxTotal()).isEqualTo(40);
            // named keys over creed.camel.http.*
            assertThat(bulk.getDefaultMaxPerRoute()).isEqualTo(5);
            assertThat(bulk.getMaxTotal()).isEqualTo(40);
        });
    }

    @Test
    void gaugesComeOnceFromTheSpringOwnedPoolsUnderTheUnchangedTags() {
        runner.run(context -> {
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            context.getBeansOfType(MeterBinder.class).values().forEach(binder -> binder.bindTo(registry));
            // the borrowing components bind nothing: one gauge per pool, not two
            assertThat(registry.find("httpcomponents.httpclient.pool.total.max").gauges()).hasSize(2);
            assertThat(registry.get("httpcomponents.httpclient.pool.total.max").tag("httpclient", "camelHttpPool")
                    .gauge().value()).isEqualTo(40);
            assertThat(registry.get("httpcomponents.httpclient.pool.total.max")
                    .tag("httpclient", "camelHttpPool-catalog-bulk").gauge()).isNotNull();
        });
    }

    @Test
    void camelResolvesEachSchemeToItsBean() {
        runner.run(context -> {
            PooledHttpComponent bulk = context.getBean("catalog-bulk", PooledHttpComponent.class);
            SpringCamelContext camel = new SpringCamelContext(context);
            camel.start();
            try {
                assertThat(camel.getEndpoint("catalog-bulk:https://catalog-resource/api/catalog/bulk",
                        HttpEndpoint.class).getComponent()).isSameAs(bulk);
                assertThat(camel.getEndpoint("https://catalog-resource/api/catalog/items", HttpEndpoint.class)
                        .getComponent()).isSameAs(context.getBean("http"));
            } finally {
                camel.stop();
            }
        });
    }

    @Test
    void aRestTemplateSharesEachComponentsPool() {
        runner.run(context -> {
            ManagedHttpClientPool pool = context.getBean("catalogBulkClientPool", ManagedHttpClientPool.class);
            RestTemplate restTemplate = context.getBean("catalogBulkRestTemplate", RestTemplate.class);
            assertThat(restTemplate.getRequestFactory()).isInstanceOf(InterceptingClientHttpRequestFactory.class);
            assertThat(restTemplate.getInterceptors()).hasSize(2);
            assertThat(pool.requestFactory()).isNotNull();
            assertThat(context.getBean("camelHttpRestTemplate")).isNotSameAs(restTemplate);
        });
    }

    @Test
    void springClosesThePoolsWithTheContext() {
        ManagedHttpClientPool[] pool = new ManagedHttpClientPool[1];
        runner.run(context -> {
            pool[0] = context.getBean("catalogBulkClientPool", ManagedHttpClientPool.class);
            assertThatCode(() -> lease(pool[0].connectionManager())).doesNotThrowAnyException();
        });
        assertThatThrownBy(() -> lease(pool[0].connectionManager())).isInstanceOf(IllegalStateException.class);
    }

    /**
     * Accepted (2026-12-01, the RestTemplates are transitional): Camel's stop closes the shared pool -
     * HttpComponent.doStop() - and Spring's close afterwards is a no-op (the manager's close is idempotent).
     */
    @Test
    void stoppingCamelClosesTheSharedPool() {
        runner.run(context -> {
            PooledHttpComponent bulk = context.getBean("catalog-bulk", PooledHttpComponent.class);
            PoolingHttpClientConnectionManager pool = poolOf(bulk);

            SpringCamelContext camel = new SpringCamelContext(context);
            camel.start();
            camel.getEndpoint("catalog-bulk:https://catalog-resource/api/catalog/bulk", HttpEndpoint.class);
            camel.getEndpoint("https://catalog-resource/api/catalog/items", HttpEndpoint.class);
            camel.stop();

            assertThatThrownBy(() -> lease(pool)).isInstanceOf(IllegalStateException.class);
        });
    }

    private static void lease(PoolingHttpClientConnectionManager pool) {
        pool.lease("test", new HttpRoute(new HttpHost("localhost", 1)), Timeout.ofMilliseconds(100), null).cancel();
    }

    @Test
    void theRegistrarSwitchTurnsTheHandWrittenBeansOff() {
        runner.withPropertyValues("creed.camel.http-components-registrar.enabled=true")
                .run(context -> assertThat(context.getBeansOfType(HttpComponent.class)).isEmpty());
    }
}
