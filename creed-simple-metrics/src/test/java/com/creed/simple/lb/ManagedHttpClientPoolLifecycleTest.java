package com.creed.simple.lb;

import io.micrometer.observation.ObservationRegistry;
import org.apache.hc.client5.http.HttpRoute;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.util.Timeout;
import org.junit.jupiter.api.Test;
import org.springframework.boot.ssl.NoSuchSslBundleException;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The business pool ({@code clusterPool}, {@code creed.partner.http}) and the health-check pool ({@code healthCheckPool},
 * {@code creed.partner.health-check.http}) as {@link LoadBalancedRestClientConfiguration} declares them: two separate
 * pools, each with its own running sweep, and closing the context stops both sweeps and closes both pools.
 */
class ManagedHttpClientPoolLifecycleTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(LoadBalancedRestClientConfiguration.class)
            // bound by the configuration's own @EnableConfigurationProperties(PartnerProps), as in the app
            .withPropertyValues(
                    "creed.partner.http.max-total=40", "creed.partner.http.max-per-route=10",
                    "creed.partner.health-check.http.max-total=10", "creed.partner.health-check.http.max-per-route=5")
            .withBean(SslBundles.class, ManagedHttpClientPoolLifecycleTest::missingBundles)
            .withBean(ObservationRegistry.class, () -> ObservationRegistry.NOOP)
            .withBean(LoadBalancerAuditInterceptor.class, LoadBalancerAuditInterceptor::new);

    private static SslBundles missingBundles() {
        SslBundles bundles = mock(SslBundles.class);
        when(bundles.getBundle(anyString())).thenThrow(new NoSuchSslBundleException("creed-partner-client", "test"));
        return bundles;
    }

    @Test
    void businessAndHealthCheckPoolsAreSeparateAndBothAreClosedWithTheContext() {
        Map<String, ManagedHttpClientPool> pools = new LinkedHashMap<>();
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            pools.put("clusterPool", context.getBean("clusterPool", ManagedHttpClientPool.class));
            pools.put("healthCheckPool", context.getBean("healthCheckPool", ManagedHttpClientPool.class));

            assertThat(pools.get("clusterPool").connectionManager())
                    .isNotSameAs(pools.get("healthCheckPool").connectionManager());
            assertThat(pools.get("clusterPool").connectionManager().getMaxTotal()).isEqualTo(40);
            assertThat(pools.get("healthCheckPool").connectionManager().getMaxTotal()).isEqualTo(10);
            pools.forEach((name, pool) -> {
                assertThat(pool.evictorRunning()).as(name + " sweep running").isTrue();
                assertThatCode(() -> lease(pool.connectionManager())).as(name + " open").doesNotThrowAnyException();
            });
        });

        // context closed: destroyMethod "close" -> evictor shut down, then the pool closed - for both
        pools.forEach((name, pool) -> {
            assertThat(pool.evictorRunning()).as(name + " sweep stopped").isFalse();
            assertThatThrownBy(() -> lease(pool.connectionManager())).as(name + " closed")
                    .isInstanceOf(IllegalStateException.class);
        });
    }

    /** A closed pool refuses every lease ("Connection pool shut down"). */
    private static void lease(PoolingHttpClientConnectionManager pool) {
        pool.lease("test", new HttpRoute(new HttpHost("localhost", 1)), Timeout.ofMilliseconds(100), null).cancel();
    }
}
