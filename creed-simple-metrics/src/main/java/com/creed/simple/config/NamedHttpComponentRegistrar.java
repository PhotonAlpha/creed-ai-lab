package com.creed.simple.config;

import com.creed.simple.config.CamelHttpComponents.PooledHttpComponent;
import com.creed.simple.lb.ClientTlsPolicy;
import com.creed.simple.lb.HttpPoolProperties;
import com.creed.simple.lb.LoadBalancerRoutePlanner;
import com.creed.simple.lb.ManagedHttpClientPool;
import com.creed.simple.lb.PoolMetricNames;
import com.creed.simple.lb.RestClientSuppliers;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.observation.ObservationRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.BeanFactoryAware;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.AbstractBeanDefinition;
import org.springframework.beans.factory.support.BeanDefinitionBuilder;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.Environment;
import org.zalando.logbook.Logbook;

import java.time.Duration;

/**
 * Every camel-http component of this module, from one place: the default {@code http} (alias {@code https}, from
 * {@code creed.camel.http.*}) and one per {@code creed.camel.http-components.<name>} - per-endpoint isolation (asked
 * for, 2026-11-11): a cluster's bulk and real-time calls on separate pools, so a slow bulk export cannot take the
 * connections the real-time path needs. A route picks one by its scheme: {@code catalog-bulk:https://catalog-resource/...}.
 *
 * <p>Two beans per component: a Spring-owned {@link ManagedHttpClientPool} ({@code camelHttpClientPool} /
 * {@code <name>ClientPool}: mTLS pool, idle sweep, gauges tagged {@code camelHttpPool} / {@code camelHttpPool-<name>})
 * and the {@link PooledHttpComponent} named after the component, on that pool (Spring closes it) - the
 * same shape as {@code CamelConfig}'s hand-written beans, so a RestTemplate can share either. The default goes through
 * the same path as the named ones on purpose: they used to be wired twice (here and as {@code @Bean}s in
 * {@link CamelConfig}), and the two copies had started to read the same keys differently.
 *
 * <p>A {@link BeanDefinitionRegistryPostProcessor} ({@code static @Bean}), as {@code ClusterClientBeanRegistrar} in
 * creed-gateway-partner: the names come straight off the {@link Environment}; every collaborator is resolved lazily
 * from the {@link BeanFactory} when the component is created. Camel finds a component by bean name or alias.
 *
 * @deprecated since 2026-11-30 every component is a hand-written {@code @Bean} in
 * {@code CamelConfig.ManualHttpComponents}. Kept as an opt-in alternative: {@code
 * creed.camel.http-components-registrar.enabled=true} registers this post-processor and switches the hand-written
 * beans off (the two would register the same names).
 */
@Deprecated(since = "2026-11-30")
@Slf4j
public class NamedHttpComponentRegistrar
        implements BeanDefinitionRegistryPostProcessor, EnvironmentAware, BeanFactoryAware {

    /** Outbound mTLS bundle of every camel-http pool; a missing bundle degrades to a non-mTLS pool. */
    static final String CLIENT_BUNDLE = "creed.partner.client-bundle";
    static final String CLIENT_BUNDLE_DEFAULT = "creed-partner-server";

    private Environment environment;
    private BeanFactory beanFactory;

    @Override
    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    @Override
    public void setBeanFactory(BeanFactory beanFactory) throws BeansException {
        this.beanFactory = beanFactory;
    }

    @Override
    public void postProcessBeanDefinitionRegistry(BeanDefinitionRegistry registry) {
        register(registry, CamelHttpComponents.DEFAULT_NAME, false, CamelHttpComponents.defaults(environment));
        requireFree(registry, CamelHttpComponents.DEFAULT_ALIAS);
        registry.registerAlias(CamelHttpComponents.DEFAULT_NAME, CamelHttpComponents.DEFAULT_ALIAS);
        for (String name : CamelHttpComponents.names(environment)) {
            register(registry, name, true, CamelHttpComponents.named(environment, name));
        }
    }

    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
        // all registration happens in postProcessBeanDefinitionRegistry
    }

    private void register(BeanDefinitionRegistry registry, String name, boolean named, HttpPoolProperties props) {
        requireFree(registry, name);
        String poolName = poolBeanName(name, named);
        requireFree(registry, poolName);
        // definitions only: the pool is built when Spring creates the bean
        log.info("Registering camel-http component '{}' on pool bean '{}' (max-total {}, max-per-route {},"
                        + " response-timeout {}, circuit-breaker {})",
                name, poolName, props.maxTotal(), props.maxPerRoute(), props.responseTimeout(),
                CamelHttpComponents.circuitBreakerEnabled(environment, named ? name : null) ? "on" : "off");
        // Spring owns the pool (sweep, gauges, close) - a RestTemplate may share it via requestFactory()
        AbstractBeanDefinition pool = BeanDefinitionBuilder
                .genericBeanDefinition(ManagedHttpClientPool.class, () -> createPool(name, named, props))
                .getBeanDefinition();
        pool.setDestroyMethodName("close");
        registry.registerBeanDefinition(poolName, pool);
        // dependsOn: Spring destroys the component BEFORE the pool it uses
        registry.registerBeanDefinition(name, BeanDefinitionBuilder
                .genericBeanDefinition(PooledHttpComponent.class,
                        () -> createComponent(name, named, props, beanFactory.getBean(poolName, ManagedHttpClientPool.class)))
                .addDependsOn(poolName)
                .getBeanDefinition());
    }

    /**
     * {@code camelHttpClientPool} for the default (as {@code CamelConfig}), {@code <name>ClientPool} otherwise - not
     * {@code <name>Pool}, which is {@code NamedRestClientRegistrar}'s for {@code creed.partner.rest-clients.<name>}.
     */
    static String poolBeanName(String name, boolean named) {
        return named ? name + "ClientPool" : "camelHttpClientPool";
    }

    private ManagedHttpClientPool createPool(String name, boolean named, HttpPoolProperties props) {
        return RestClientSuppliers.pool(beanFactory.getBean(SslBundles.class),
                environment.getProperty(CLIENT_BUNDLE, CLIENT_BUNDLE_DEFAULT),
                ClientTlsPolicy.resolve(beanFactory.getBeanProvider(ClientTlsPolicy.class)), props,
                named ? PoolMetricNames.of(PoolMetricNames.CAMEL_HTTP, name) : PoolMetricNames.of(PoolMetricNames.CAMEL_HTTP));
    }

    private PooledHttpComponent createComponent(String name, boolean named, HttpPoolProperties props,
                                                ManagedHttpClientPool pool) {
        CamelHttpComponents.Shared shared = shared();
        if (CamelHttpComponents.circuitBreakerEnabled(environment, named ? name : null)) {
            shared = shared.withCircuitBreakers(beanFactory.getBean(CircuitBreakerRegistry.class));
        }
        return named
                ? CamelHttpComponents.createNamed(name, pool.connectionManager(), props, shared)
                : CamelHttpComponents.create(pool.connectionManager(), props, shared);
    }

    private CamelHttpComponents.Shared shared() {
        // Binder, not Environment.getProperty: "1s" -> Duration needs Boot's conversion
        Binder binder = Binder.get(environment);
        return new CamelHttpComponents.Shared(
                beanFactory.getBean(LoadBalancerRoutePlanner.class),
                beanFactory.getBean(ObservationRegistry.class),
                beanFactory.getBean(Logbook.class),
                binder.bind("creed.audit.pool-stats.every", Integer.class).orElse(100),
                binder.bind("creed.audit.pool-stats.slow-threshold", Duration.class).orElse(Duration.ofSeconds(1)));
    }

    private static void requireFree(BeanDefinitionRegistry registry, String name) {
        if (registry.containsBeanDefinition(name) || registry.isAlias(name)) {
            throw new IllegalStateException("camel-http component '" + name
                    + "': a bean of that name already exists - pick another component name");
        }
    }
}
