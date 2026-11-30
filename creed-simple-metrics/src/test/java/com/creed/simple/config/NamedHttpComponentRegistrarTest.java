package com.creed.simple.config;

import com.creed.simple.config.CamelHttpComponents.PooledHttpComponent;
import com.creed.simple.lb.LoadBalancerRoutePlanner;
import com.creed.simple.lb.ManagedHttpClientPool;
import io.micrometer.core.instrument.binder.MeterBinder;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.apache.camel.component.http.HttpComponent;
import org.apache.camel.component.http.HttpEndpoint;
import org.apache.camel.spring.SpringCamelContext;
import org.apache.hc.client5.http.HttpRoute;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.util.Timeout;
import org.junit.jupiter.api.Test;
import org.springframework.boot.ssl.NoSuchSslBundleException;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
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
 * The registrar's beans as Camel sees them: one {@link PooledHttpComponent} per component - the default {@code http}
 * (alias {@code https}) and each {@code creed.camel.http-components.<name>} - resolved by a Spring-registry Camel
 * context, each on its own Spring-owned {@link ManagedHttpClientPool} bean (pool, sweep, gauges) that it only borrows.
 */
@SuppressWarnings("deprecation") // the registrar is deprecated, still opt-in and still tested
class NamedHttpComponentRegistrarTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(NamedHttpComponentRegistrar.class)
            .withBean(SslBundles.class, NamedHttpComponentRegistrarTest::missingBundles)
            .withBean(LoadBalancerRoutePlanner.class,
                    () -> new LoadBalancerRoutePlanner(mock(LoadBalancerClient.class), mock(DiscoveryClient.class)))
            .withBean(ObservationRegistry.class, () -> ObservationRegistry.NOOP)
            .withBean(Logbook.class, Logbook::create)
            .withBean(CircuitBreakerRegistry.class, CircuitBreakerRegistry::ofDefaults);

    private final ApplicationContextRunner withNamed = runner.withPropertyValues(
            "creed.camel.http.max-total=40",
            "creed.camel.http-components.catalog-bulk.max-per-route=5",
            "creed.camel.http-components.catalog-realtime.max-total=8");

    private static SslBundles missingBundles() {
        SslBundles bundles = mock(SslBundles.class);
        when(bundles.getBundle(anyString())).thenThrow(new NoSuchSslBundleException("creed-partner-server", "test"));
        return bundles;
    }

    private static PoolingHttpClientConnectionManager poolOf(HttpComponent component) {
        return (PoolingHttpClientConnectionManager) component.getClientConnectionManager();
    }

    @Test
    void nothingDeclaredRegistersOnlyTheDefaultUnderBothSchemes() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBeansOfType(HttpComponent.class)).containsOnlyKeys("http");
            assertThat(context.getBean("https")).isSameAs(context.getBean("http"));
        });
    }

    @Test
    void theDefaultPoolBindsCreedCamelHttpAndKeepsTheRecordDefaultsForTheRest() {
        runner.run(context -> {
            PoolingHttpClientConnectionManager pool = poolOf(context.getBean("http", HttpComponent.class));
            assertThat(pool.getMaxTotal()).isEqualTo(50);
            assertThat(pool.getDefaultMaxPerRoute()).isEqualTo(20);
        });
        runner.withPropertyValues("creed.camel.http.max-total=7", "creed.camel.http.max-per-route=3").run(context -> {
            PoolingHttpClientConnectionManager pool = poolOf(context.getBean("http", HttpComponent.class));
            assertThat(pool.getMaxTotal()).isEqualTo(7);
            assertThat(pool.getDefaultMaxPerRoute()).isEqualTo(3);
        });
    }

    @Test
    void eachNamedComponentGetsItsOwnPoolLayeredOverTheDefaultOne() {
        withNamed.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBeansOfType(HttpComponent.class))
                    .containsOnlyKeys("http", "catalog-bulk", "catalog-realtime");
            PoolingHttpClientConnectionManager bulk = poolOf(context.getBean("catalog-bulk", HttpComponent.class));
            assertThat(bulk.getDefaultMaxPerRoute()).isEqualTo(5);
            assertThat(bulk.getMaxTotal()).isEqualTo(40);
            assertThat(poolOf(context.getBean("catalog-realtime", HttpComponent.class)).getMaxTotal()).isEqualTo(8);
            assertThat(bulk).isNotSameAs(poolOf(context.getBean("http", HttpComponent.class)));
        });
    }

    @Test
    void eachComponentPublishesItsGaugesUnderItsOwnTag() {
        withNamed.run(context -> {
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            context.getBeansOfType(MeterBinder.class).values()
                    .forEach(binder -> binder.bindTo(registry));

            // the default keeps the base tag the dashboards filter on
            assertThat(registry.get("httpcomponents.httpclient.pool.total.max").tag("httpclient", "camelHttpPool")
                    .gauge().value()).isEqualTo(40);
            assertThat(registry.get("httpcomponents.httpclient.pool.total.max")
                    .tag("httpclient", "camelHttpPool-catalog-realtime").gauge().value()).isEqualTo(8);
            assertThat(registry.get("httpcomponents.httpclient.pool.total.max")
                    .tag("httpclient", "camelHttpPool-catalog-bulk").gauge()).isNotNull();
        });
    }

    @Test
    void camelFindsEveryComponentByItsBeanNameOnASpringOwnedPool() {
        ManagedHttpClientPool[] bulkPoolBean = new ManagedHttpClientPool[1];
        withNamed.run(context -> {
            PooledHttpComponent bulk = context.getBean("catalog-bulk", PooledHttpComponent.class);
            PooledHttpComponent defaults = context.getBean("http", PooledHttpComponent.class);
            bulkPoolBean[0] = context.getBean("catalog-bulkClientPool", ManagedHttpClientPool.class);
            PoolingHttpClientConnectionManager bulkPool = poolOf(bulk);
            assertThat(bulkPool).isSameAs(bulkPoolBean[0].connectionManager());
            assertThat(poolOf(defaults))
                    .isSameAs(context.getBean("camelHttpClientPool", ManagedHttpClientPool.class).connectionManager());

            SpringCamelContext camel = new SpringCamelContext(context);
            camel.start();
            try {
                HttpEndpoint endpoint = camel.getEndpoint(
                        "catalog-bulk:https://catalog-resource/api/catalog/bulk", HttpEndpoint.class);
                assertThat(endpoint.getComponent()).isSameAs(bulk);
                assertThat(endpoint.getClientConnectionManager()).isSameAs(bulkPool);
                assertThat(endpoint.getHttpUri()).hasScheme("https");
                assertThat(camel.getEndpoint("https://catalog-resource/api/catalog/items", HttpEndpoint.class)
                        .getComponent()).isSameAs(defaults);
            } finally {
                camel.stop();
            }

        });
    }

    @Test
    void springClosesEachPoolBeanWithTheContext() {
        ManagedHttpClientPool[] bulkPoolBean = new ManagedHttpClientPool[1];
        withNamed.run(context -> {
            bulkPoolBean[0] = context.getBean("catalog-bulkClientPool", ManagedHttpClientPool.class);
            assertThatCode(() -> bulkPoolBean[0].connectionManager().lease("test",
                    new HttpRoute(new HttpHost("localhost", 1)), Timeout.ofMilliseconds(100), null).cancel())
                    .doesNotThrowAnyException();
        });
        assertThatThrownBy(() -> bulkPoolBean[0].connectionManager().lease("test",
                new HttpRoute(new HttpHost("localhost", 1)), Timeout.ofSeconds(1), null))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aComponentNameAlreadyTakenByAnotherBeanIsRefused() {
        runner.withPropertyValues("creed.camel.http-components.catalog-bulk.max-total=5")
                .withBean("catalog-bulk", String.class, () -> "taken")
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().hasStackTraceContaining("camel-http component 'catalog-bulk': a bean of that name already exists"));
    }
}
