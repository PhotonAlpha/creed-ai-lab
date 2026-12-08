package com.creed.simple.config;

import com.creed.simple.config.CamelHttpComponents.PooledHttpComponent;
import com.creed.simple.lb.ClientTlsPolicy;
import com.creed.simple.lb.HttpPoolProperties;
import com.creed.simple.lb.LoadBalancerAuditInterceptor;
import com.creed.simple.lb.ManagedHttpClientPool;
import com.creed.simple.lb.PoolMetricNames;
import com.creed.simple.lb.LoadBalancerRoutePlanner;
import com.creed.simple.lb.RestClientSuppliers;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.context.ContextExecutorService;
import io.micrometer.context.ContextSnapshotFactory;
import io.micrometer.observation.ObservationRegistry;
import org.apache.camel.CamelContext;
import org.apache.camel.ProducerTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.cloud.client.loadbalancer.LoadBalancerClient;
import org.springframework.cloud.client.loadbalancer.LoadBalancerInterceptor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.web.client.RestTemplate;
import org.zalando.logbook.Logbook;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;

/**
 * camel-http components ({@code http} / {@code https}) with Spring Cloud LoadBalancer routing — the
 * replacement for the removed ServiceCall EIP: routes keep plain
 * {@code https://<service-id>/...} endpoint URIs and the {@link LoadBalancerRoutePlanner} resolves the
 * service-id to an alive instance at connect time (see {@code fetch-catalog} / {@code fetch-order} in
 * {@code camel-context.xml}).
 *
 * <p>Camel resolves endpoint schemes against registry bean <em>names</em>, so the component bean is
 * registered under both {@code http} and {@code https}; without the {@code https} name Camel would fall
 * back to the component factory and silently create an unconfigured {@code HttpComponent} for https
 * endpoints.
 *
 * <p>Every component - the default {@code http} / {@code https} and each per-endpoint one such as
 * {@code catalog-bulk} - is a hand-written {@code @Bean} pair in {@link ManualHttpComponents}: its own pool
 * and its own {@link PooledHttpComponent}, all built by {@link CamelHttpComponents} so none misses the route
 * planner / Logbook / observation / circuit breaker / lbAudit. The {@link NamedHttpComponentRegistrar}
 * ({@code BeanDefinitionRegistry}, one component per {@code creed.camel.http-components.<name>} without code)
 * is deprecated and opt-in: {@value #REGISTRAR_ENABLED}{@code =true}.
 *
 * <p>Each pool carries the same mTLS material ({@code creed.partner.client-bundle}) as the
 * {@code @LoadBalanced} RestClient, with the same degraded non-mTLS fallback when the bundle is missing.
 * Each pool is a Spring-managed {@link ManagedHttpClientPool}, shared for now with a RestTemplate (details in
 * {@link ManualHttpComponents}).
 *
 * <p>Pool sizing, timeouts, TTL and idle eviction bind from {@code creed.camel.http.*} (a named component:
 * {@code creed.camel.http-components.<name>.*} over those) into the same {@link HttpPoolProperties} the
 * RestClient pools use; keep-alive is HttpClient's default strategy. The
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

    private static final Logger log = LoggerFactory.getLogger(CamelConfig.class);

    /** Bean name = Camel scheme of the bulk catalog component. */
    static final String CATALOG_BULK = "catalog-bulk";

    /**
     * Replaces the camel-spring-boot auto-configured template so its async methods
     * ({@code asyncRequestBody*}) run on a context-propagating executor: {@code captureAll()} snapshots
     * the caller thread's ThreadLocals (the Micrometer Observation scope) at submit time and restores
     * them on the pool thread, where reopening the Observation scope reopens the Brave span scope and with
     * it {@code MyMDCScopeDecorator} (the pool thread's MDC {@code traceId} = the {@code correlationTraceId}
     * local baggage, {@code spanId} = Brave's). An
     * in-process hop carries no HTTP headers, so this snapshot is the only way the pool thread inherits the
     * trace. It needs a real Brave tracer: with the noop one (Boot 4 without
     * {@code spring-boot-micrometer-tracing-brave}, until 2026-12-09) the scope reopens but nothing writes
     * the MDC - {@code ProducerTemplateTracePropagationTest}. The raw pool is created through the {@link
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
     * The opt-in switch of the deprecated {@link NamedHttpComponentRegistrar}: {@code true} = the registrar
     * registers every component from {@code creed.camel.http-components.*} and {@link ManualHttpComponents}
     * steps aside; unset / {@code false} = the hand-written beans below.
     */
    static final String REGISTRAR_ENABLED = "creed.camel.http-components-registrar.enabled";

    /**
     * Opt-in only ({@value #REGISTRAR_ENABLED}{@code =true}). {@code static}: a registry post-processor must not
     * drag this configuration in early.
     *
     * @deprecated each camel-http component is a hand-written {@code @Bean} in {@link ManualHttpComponents}
     */
    @Deprecated(since = "2026-11-30")
    @Bean
    @ConditionalOnProperty(name = REGISTRAR_ENABLED, havingValue = "true")
    static NamedHttpComponentRegistrar namedHttpComponentRegistrar() {
        return new NamedHttpComponentRegistrar();
    }

    /**
     * Per camel-http component, hand-written: one {@link ManagedHttpClientPool} bean ({@code <x>ClientPool}), the
     * component on it, and a {@link RestTemplate} on the same pool ({@code <x>RestTemplate}) - native camel-http calls
     * and RestTemplate calls share connections, limits and gauges.
     *
     * <p><strong>Spring manages the pool</strong>: {@code ManagedHttpClientPool} runs the idle sweep, is the
     * {@code MeterBinder} (tags {@code camelHttpPool}, {@code camelHttpPool-<name>}, unchanged) and closes the pool
     * ({@code destroyMethod="close"}). Camel's stop closes it too, a moment earlier, at shutdown - accepted, the
     * RestTemplates are transitional (see {@link PooledHttpComponent}).
     *
     * <p>Two clients on one pool, two client-side settings: the component keeps HttpClient's default keep-alive
     * strategy and its exec chain (route planner, Logbook, observation, circuit breaker, lbAudit); the RestTemplate
     * gets the pool's {@code keep-alive} cap and the {@code LoadBalancerInterceptor} + audit interceptor. Same mTLS,
     * same timeouts.
     *
     * <p>A new component = a new {@code creed.camel.http-components.<name>} block <em>and</em> its pool + component
     * (+ RestTemplate) {@code @Bean}s here; a declared name without its beans is only warned about at startup.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = REGISTRAR_ENABLED, havingValue = "false", matchIfMissing = true)
    static class ManualHttpComponents {

        /** Bean names of the hand-written named components; keep in step with the {@code @Bean}s below. */
        static final Set<String> WIRED = Set.of(CATALOG_BULK);

        ManualHttpComponents(Environment environment) {
            List<String> unwired = CamelHttpComponents.names(environment).stream()
                    .filter(name -> !WIRED.contains(name))
                    .toList();
            if (!unwired.isEmpty()) {
                log.warn("{}.{} declared but no @Bean wires them in CamelConfig - endpoints using them will fail"
                        + " to resolve; add the beans or set {}=true", CamelHttpComponents.NAMED, unwired,
                        REGISTRAR_ENABLED);
            }
        }

        // ---- default: http / https (creed.camel.http.*) ----

        @Bean(destroyMethod = "close")
        ManagedHttpClientPool camelHttpClientPool(
                SslBundles sslBundles,
                @Value("${" + NamedHttpComponentRegistrar.CLIENT_BUNDLE + ":"
                        + NamedHttpComponentRegistrar.CLIENT_BUNDLE_DEFAULT + "}") String bundleName,
                ObjectProvider<ClientTlsPolicy> tlsPolicy,
                Environment environment) {
            return RestClientSuppliers.pool(sslBundles, bundleName,
                    ClientTlsPolicy.resolve(tlsPolicy),
                    CamelHttpComponents.defaults(environment), PoolMetricNames.of(PoolMetricNames.CAMEL_HTTP));
        }

        /**
         * One instance, two registry names: Camel resolves components by scheme against the bean
         * name/alias, and {@code HttpComponent} itself is scheme-agnostic (each endpoint derives its
         * security from the endpoint URI), so the same component serves {@code http://} and
         * {@code https://} endpoints.
         */
        @Bean(name = {CamelHttpComponents.DEFAULT_NAME, CamelHttpComponents.DEFAULT_ALIAS})
        PooledHttpComponent httpComponent(
                @Qualifier("camelHttpClientPool") ManagedHttpClientPool pool,
                LoadBalancerRoutePlanner routePlanner,
                ObservationRegistry observationRegistry,
                Logbook logbook,
                ObjectProvider<CircuitBreakerRegistry> circuitBreakers,
                Environment environment) {
            return CamelHttpComponents.create(pool.connectionManager(), CamelHttpComponents.defaults(environment),
                    shared(routePlanner, observationRegistry, logbook, circuitBreakers, environment, null));
        }

        // ---- catalog-bulk (creed.camel.http-components.catalog-bulk.*, unset keys from creed.camel.http.*) ----

        @Bean(destroyMethod = "close")
        ManagedHttpClientPool catalogBulkClientPool(
                SslBundles sslBundles,
                @Value("${" + NamedHttpComponentRegistrar.CLIENT_BUNDLE + ":"
                        + NamedHttpComponentRegistrar.CLIENT_BUNDLE_DEFAULT + "}") String bundleName,
                ObjectProvider<ClientTlsPolicy> tlsPolicy,
                Environment environment) {
            return RestClientSuppliers.pool(sslBundles, bundleName,
                    ClientTlsPolicy.resolve(tlsPolicy),
                    CamelHttpComponents.named(environment, CATALOG_BULK), PoolMetricNames.of(PoolMetricNames.CAMEL_HTTP, CATALOG_BULK));
        }

        /** Endpoints: {@code catalog-bulk:https://catalog-resource/...} (the protocol is required). */
        @Bean(name = CATALOG_BULK)
        PooledHttpComponent catalogBulkComponent(
                @Qualifier("catalogBulkClientPool") ManagedHttpClientPool pool,
                LoadBalancerRoutePlanner routePlanner,
                ObservationRegistry observationRegistry,
                Logbook logbook,
                ObjectProvider<CircuitBreakerRegistry> circuitBreakers,
                Environment environment) {
            return CamelHttpComponents.createNamed(CATALOG_BULK, pool.connectionManager(),
                    CamelHttpComponents.named(environment, CATALOG_BULK),
                    shared(routePlanner, observationRegistry, logbook, circuitBreakers, environment, CATALOG_BULK));
        }

        // ---- RestTemplates on the SAME pools: a RestTemplate call and a camel-http call to one instance share
        // its connections, max-per-route and gauges ----

        @Bean
        RestTemplate camelHttpRestTemplate(@Qualifier("camelHttpClientPool") ManagedHttpClientPool pool,
                                           LoadBalancerInterceptor loadBalancerInterceptor,
                                           LoadBalancerAuditInterceptor auditInterceptor,
                                           ObservationRegistry observationRegistry) {
            return restTemplate(pool, loadBalancerInterceptor, auditInterceptor, observationRegistry);
        }

        @Bean
        RestTemplate catalogBulkRestTemplate(@Qualifier("catalogBulkClientPool") ManagedHttpClientPool pool,
                                             LoadBalancerInterceptor loadBalancerInterceptor,
                                             LoadBalancerAuditInterceptor auditInterceptor,
                                             ObservationRegistry observationRegistry) {
            return restTemplate(pool, loadBalancerInterceptor, auditInterceptor, observationRegistry);
        }

        /**
         * As {@code LoadBalancedRestTemplateConfiguration.clusterRestTemplate}: no {@code @LoadBalanced} (it would
         * append its interceptor after ours), the list in execution order - LB rewrites {@code https://<service-id>}
         * to the instance first, the audit inside it sees {@code host:port} - and observation set by hand.
         */
        private static RestTemplate restTemplate(ManagedHttpClientPool pool,
                                                 LoadBalancerInterceptor loadBalancerInterceptor,
                                                 LoadBalancerAuditInterceptor auditInterceptor,
                                                 ObservationRegistry observationRegistry) {
            RestTemplate restTemplate = new RestTemplate(pool.requestFactory());
            restTemplate.setInterceptors(List.<ClientHttpRequestInterceptor>of(loadBalancerInterceptor, auditInterceptor));
            restTemplate.setObservationRegistry(observationRegistry);
            return restTemplate;
        }

        private static CamelHttpComponents.Shared shared(LoadBalancerRoutePlanner routePlanner,
                                                         ObservationRegistry observationRegistry, Logbook logbook,
                                                         ObjectProvider<CircuitBreakerRegistry> circuitBreakers,
                                                         Environment environment, String name) {
            // Binder, not @Value: "1s" -> Duration with Boot's conversion, and read exactly as the registrar reads it
            Binder binder = Binder.get(environment);
            CamelHttpComponents.Shared shared = new CamelHttpComponents.Shared(routePlanner, observationRegistry,
                    logbook,
                    binder.bind("creed.audit.pool-stats.every", Integer.class).orElse(100),
                    binder.bind("creed.audit.pool-stats.slow-threshold", Duration.class).orElse(Duration.ofSeconds(1)));
            // getObject, not getIfAvailable: a breaker switched on with no registry is a wiring error, not "off"
            return CamelHttpComponents.circuitBreakerEnabled(environment, name)
                    ? shared.withCircuitBreakers(circuitBreakers.getObject()) : shared;
        }
    }
}
