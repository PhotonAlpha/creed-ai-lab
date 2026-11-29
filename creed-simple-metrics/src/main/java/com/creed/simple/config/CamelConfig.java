package com.creed.simple.config;

import com.creed.simple.lb.LoadBalancerRoutePlanner;
import io.micrometer.context.ContextExecutorService;
import io.micrometer.context.ContextSnapshotFactory;
import org.apache.camel.CamelContext;
import org.apache.camel.ProducerTemplate;
import org.apache.camel.component.http.HttpComponent;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.cloud.client.loadbalancer.LoadBalancerClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.ExecutorService;

/**
 * camel-http components ({@code http} / {@code https}) with Spring Cloud LoadBalancer routing — the
 * replacement for the removed ServiceCall EIP: routes keep plain
 * {@code https://<service-id>/...} endpoint URIs and the {@link LoadBalancerRoutePlanner} resolves the
 * service-id to an alive instance at connect time (see {@code fetch-catalog} / {@code fetch-order} in
 * {@code camel-context.xml}).
 *
 * <p>The components themselves are registered by {@link NamedHttpComponentRegistrar}, the default one too.
 * Camel resolves endpoint schemes against registry bean <em>names</em>, so the default is registered as
 * {@code http} with the alias {@code https}; without the {@code https} name Camel would fall back to the
 * component factory and silently create an unconfigured {@code HttpComponent} for https endpoints.
 *
 * <p>Each pool carries the same mTLS material ({@code creed.partner.client-bundle}) as the
 * {@code @LoadBalanced} RestClient, with the same degraded non-mTLS fallback when the bundle is missing, and
 * is owned by its component ({@link CamelHttpComponents.PooledHttpComponent}): Camel closes it, not Spring.
 *
 * <p>Pool sizing, timeouts, TTL and idle eviction bind from {@code creed.camel.http.*} into the same
 * {@code HttpPoolProperties} the RestClient pools use; keep-alive is HttpClient's default strategy. The
 * component's own {@code connectionTimeToLive} option is NOT that TTL: camel-http only applies it to a
 * pool it builds itself, and this one is handed in.
 *
 * <h2>This is the Camel half of an either/or</h2>
 * Active only when Camel is on the classpath <em>and</em> {@code creed.camel.enabled} is not
 * {@code false} (the default is on, so nothing changes unless you ask). Switching it off takes the
 * routes with it ({@link com.creed.simple.config.CamelRoutesConfiguration}) and hands the same REST
 * surface to {@link com.creed.simple.rest.RestConfig}'s plain Spring MVC + RestClient implementation.
 * The class-level condition matters as much as the property one: every bean below is typed against
 * Camel, so the configuration must not even be <em>read</em> when the dependency is gone.
 */
@Configuration(proxyBeanMethods = false)
//@ConditionalOnClass({CamelContext.class, HttpComponent.class})
//@ConditionalOnProperty(prefix = "creed.camel", name = "enabled", havingValue = "true", matchIfMissing = true)
public class CamelConfig {

    /**
     * Replaces the camel-spring-boot auto-configured template so its async methods
     * ({@code asyncRequestBody*}) run on a context-propagating executor: {@code captureAll()} snapshots
     * the caller thread's ThreadLocals (the Micrometer Observation scope) at submit time and restores
     * them on the pool thread, where reopening the Observation scope reopens the Brave span scope and
     * the {@code MyMDCScopeDecorator} MDC keys. With {@code correlationTraceId} now a <em>local</em>
     * baggage field it no longer rides on HTTP headers, so this in-process snapshot is the only way the
     * pool thread inherits it. The raw pool is created through the {@link
     * org.apache.camel.spi.ExecutorServiceManager} so Camel still owns its shutdown; only the wrapper is
     * handed to the template.
     */
    @Bean
    ProducerTemplate producerTemplate(CamelContext camelContext) {
        ProducerTemplate template = camelContext.createProducerTemplate();
        ExecutorService pool = camelContext.getExecutorServiceManager()
                .newDefaultThreadPool(template, "ProducerTemplate");
        ContextSnapshotFactory snapshotFactory = ContextSnapshotFactory.builder().build();
        template.setExecutorService(ContextExecutorService.wrap(pool, snapshotFactory::captureAll));
        return template;
    }

    @Bean
    LoadBalancerRoutePlanner camelLoadBalancerRoutePlanner(
            LoadBalancerClient loadBalancerClient, DiscoveryClient discoveryClient) {
        return new LoadBalancerRoutePlanner(loadBalancerClient, discoveryClient);
    }

    /**
     * Every camel-http component: the default {@code http} / {@code https} and one per
     * {@code creed.camel.http-components.<name>} (used as {@code <name>:https://<service-id>/...}), each owning its
     * pool, idle sweep and gauges. {@code static}: a registry post-processor must not drag this configuration in early.
     */
    @Bean
    static NamedHttpComponentRegistrar namedHttpComponentRegistrar() {
        return new NamedHttpComponentRegistrar();
    }
}
