package com.creed.simple.config;

import com.creed.metrics.ConnectionPoolMetrics;
import com.creed.simple.lb.HttpPoolProperties;
import com.creed.simple.lb.LoadBalancerRoutePlanner;
import com.creed.simple.lb.PoolMetricNames;
import com.creed.simple.lb.RestClientSuppliers;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import io.micrometer.observation.ObservationRegistry;
import org.apache.camel.Endpoint;
import org.apache.camel.component.http.HttpComponent;
import org.apache.hc.client5.http.impl.ChainElement;
import org.apache.hc.client5.http.impl.DefaultConnectionKeepAliveStrategy;
import org.apache.hc.client5.http.impl.IdleConnectionEvictor;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.observation.ObservingOptions;
import org.apache.hc.client5.http.observation.impl.ObservationClassicExecInterceptor;
import org.springframework.boot.context.properties.bind.BindHandler;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertyName;
import org.springframework.boot.context.properties.source.ConfigurationPropertySource;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.Environment;
import org.zalando.logbook.Logbook;
import org.zalando.logbook.httpclient5.LogbookHttpExecHandler;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The one factory every camel-http component of this module is built by - the default {@code http} / {@code https}
 * and each named one under {@code creed.camel.http-components.<name>} - so they all carry the same route planner,
 * keep-alive strategy and exec chain (Logbook outermost, circuit breaker right outside RETRY, observation inside RETRY,
 * lbAudit innermost) and differ only in their pool, timeouts and whether the breaker is on.
 *
 * <p>Each component owns its whole pool stack ({@link PooledHttpComponent}): the pool, its idle / expired sweep and
 * its gauges. One Spring bean per component, one lifecycle - Camel's.
 */
public final class CamelHttpComponents {

    /** Where named components are declared: {@code creed.camel.http-components.<name>.*}, unset keys from {@link #DEFAULTS}. */
    public static final String NAMED = "creed.camel.http-components";
    /** The default pool's keys, and the fallback of every named component. */
    public static final String DEFAULTS = "creed.camel.http";
    /** The default component's bean name and Camel scheme ... */
    public static final String DEFAULT_NAME = "http";
    /** ... and its alias: one component serves {@code http://} and {@code https://} endpoints. */
    public static final String DEFAULT_ALIAS = "https";

    /**
     * A component name is a URI scheme ({@code catalog-bulk:https://...}): letters, digits, {@code + - .}, starting
     * with a letter. Lower case only - Spring bean names are case-sensitive, Camel's scheme lookup is not.
     */
    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9+.-]*");

    private CamelHttpComponents() {
    }

    /**
     * The collaborators every component shares; built by {@link NamedHttpComponentRegistrar}.
     *
     * @param circuitBreakers where {@link CircuitBreakerExecHandler} takes its breakers; {@code null} = no breaker on
     *                        this component ({@code circuit-breaker.enabled: false})
     */
    public record Shared(LoadBalancerRoutePlanner routePlanner, ObservationRegistry observationRegistry,
                         Logbook logbook, int poolStatsEvery, Duration poolStatsSlowThreshold,
                         CircuitBreakerRegistry circuitBreakers) {

        /** Without a circuit breaker. */
        public Shared(LoadBalancerRoutePlanner routePlanner, ObservationRegistry observationRegistry,
                      Logbook logbook, int poolStatsEvery, Duration poolStatsSlowThreshold) {
            this(routePlanner, observationRegistry, logbook, poolStatsEvery, poolStatsSlowThreshold, null);
        }

        public Shared withCircuitBreakers(CircuitBreakerRegistry registry) {
            return new Shared(routePlanner, observationRegistry, logbook, poolStatsEvery, poolStatsSlowThreshold, registry);
        }
    }

    /**
     * {@code <prefix>.circuit-breaker.enabled} of one component: {@code creed.camel.http-components.<name>.*} for a
     * named one, falling back to {@code creed.camel.http.circuit-breaker.enabled} (default {@code true}).
     */
    public static boolean circuitBreakerEnabled(Environment environment, String name) {
        Binder binder = Binder.get(environment);
        boolean byDefault = binder.bind(DEFAULTS + ".circuit-breaker.enabled", Boolean.class).orElse(true);
        return name == null ? byDefault
                : binder.bind(NAMED + "." + name + ".circuit-breaker.enabled", Boolean.class).orElse(byDefault);
    }

    /**
     * The default component ({@code http} / {@code https}): {@code https://<service-id>/...} as before. Its gauges keep
     * the family's base tag ({@code camelHttpPool}): the dashboards filter on it.
     *
     * @param pool owned from here on: closed by the component's {@code doStop()}
     */
    public static PooledHttpComponent create(PoolingHttpClientConnectionManager pool, HttpPoolProperties props,
                                             Shared shared) {
        return configure(new PooledHttpComponent(null, pool, props, PoolMetricNames.of(PoolMetricNames.CAMEL_HTTP)),
                DEFAULT_NAME, pool, props, shared);
    }

    /**
     * A named component: its endpoints must spell the protocol ({@code catalog-bulk:https://catalog-resource/...}).
     * camel-http decides TLS by {@code uri.startsWith("https")} ({@code HttpHelper.isSecureConnection}), so
     * {@code catalog-bulk://catalog-resource/...} would silently go out as plain HTTP to an mTLS server - refused here
     * at endpoint creation instead.
     */
    public static PooledHttpComponent createNamed(String name, PoolingHttpClientConnectionManager pool,
                                                  HttpPoolProperties props, Shared shared) {
        return configure(new PooledHttpComponent(name, pool, props, PoolMetricNames.of(PoolMetricNames.CAMEL_HTTP, name)),
                name, pool, props, shared);
    }

    private static PooledHttpComponent configure(PooledHttpComponent component, String name,
                                                 PoolingHttpClientConnectionManager pool, HttpPoolProperties props,
                                                 Shared shared) {
        // component-level, so HttpEndpoint marks it connectionManagerShared and only the component's doStop()
        // closes it - an endpoint stopping (route removed, toD cache eviction) leaves it open for the others
        component.setClientConnectionManager(pool);
        // HttpEndpoint applies the configurer after its own builder setup, so the planner is not overridden
        component.setHttpClientConfigurer(builder -> {
            builder
                .setRoutePlanner(shared.routePlanner())
                // HttpClient's stock strategy: header-less Tomcat responses get RequestConfig's 3-minute
                // keep-alive, so idle connections are bounded by the pool evictor's max-idle-time
                // (closeIdle), not by keep-alive
                .setKeepAliveStrategy(DefaultConnectionKeepAliveStrategy.INSTANCE)
                // Zalando Logbook: the FULL request/response audit (headers/cookies/bodies with
                // obfuscation, `logbook.*` config). First per the Logbook docs, so it sees the
                // message before other interceptors touch it.
                .addExecInterceptorFirst("logbook", new LogbookHttpExecHandler(shared.logbook()))
                // Apache's hc5 observation support: an `http.client.request` Observation (timer +
                // trace propagation) per attempt — the camel-http twin of the RestClient's
                // `http.client.requests`. Still placed right inside RETRY, so it times each
                // ATTEMPT, not the whole retried operation, and so it brackets the same work the
                // lbAudit handler below logs.
                //
                // Deliberately constructed directly rather than via
                // HttpClientObservationSupport.enable(builder, ...): that helper installs every
                // interceptor with addExecInterceptorFirst, which would (a) move this outside RETRY
                // and silently change it from per-attempt to per-operation timing, and (b) also bind
                // its own ConnPoolMeters, duplicating the pool gauges ConnectionPoolMetrics already
                // publishes under the names the dashboards use.
                //
                // Name change from the retired Micrometer handler: the Observation (and therefore
                // the derived timer and span) is `http.client.request`, was
                // `httpcomponents.httpclient.request`. Nothing in monitoring/ queried the old name.
                .addExecInterceptorAfter(ChainElement.RETRY.name(), "micrometer",
                        new ObservationClassicExecInterceptor(shared.observationRegistry(), ObservingOptions.DEFAULT))
                // innermost (inside retry): logs the instance the route planner picked, per attempt,
                // plus route/total occupancy of THIS component's pool (sampled: creed.audit.pool-stats.*)
                .addExecInterceptorLast("lbAudit", new PoolingHttpClientConnectionManagerAuditExecHandler(
                        pool, shared.poolStatsEvery(), shared.poolStatsSlowThreshold()));
            if (shared.circuitBreakers() != null) {
                // per component x cluster, right OUTSIDE RETRY: one operation, retries included, is one call to the
                // breaker; an open breaker rejects before anything is sent (Logbook, outermost, still sees it)
                builder.addExecInterceptorBefore(ChainElement.RETRY.name(), "circuitBreaker",
                        new CircuitBreakerExecHandler(shared.circuitBreakers(), name));
            }
        });
        component.setConnectionRequestTimeout(props.connectionRequestTimeout().toMillis());
        component.setResponseTimeout(props.responseTimeout().toMillis());
        return component;
    }

    /** {@code creed.camel.http.*}, with {@link HttpPoolProperties}' defaults for anything unset. */
    public static HttpPoolProperties defaults(Environment environment) {
        return Binder.get(environment).bindOrCreate(DEFAULTS, HttpPoolProperties.class);
    }

    /**
     * {@code creed.camel.http-components.<name>.*}, each unset key taken from {@code creed.camel.http.*} (then the
     * record's defaults): a named pool states only what differs from the default one.
     */
    public static HttpPoolProperties named(Environment environment, String name) {
        return HttpPoolProperties.layered(environment, NAMED + "." + name, DEFAULTS);
    }

    /** The names declared under {@code creed.camel.http-components}, validated as URI schemes. */
    public static List<String> names(Environment environment) {
        Map<String, Object> declared = Binder.get(environment)
                .bind(NAMED, Bindable.mapOf(String.class, Object.class))
                .orElse(Map.of());
        declared.keySet().forEach(CamelHttpComponents::requireValidName);
        return List.copyOf(declared.keySet());
    }

    static void requireValidName(String name) {
        if (!NAME.matcher(name).matches()) {
            throw new IllegalStateException(NAMED + "." + name + ": a component name is a URI scheme - lower-case"
                    + " letters, digits, '+', '-', '.', starting with a letter (e.g. catalog-bulk)");
        }
        if (name.equals("http") || name.equals("https")) {
            throw new IllegalStateException(NAMED + "." + name + ": 'http' / 'https' is the default component"
                    + " (creed.camel.http.*), pick another name");
        }
    }

    /**
     * A camel-http component that owns its pool stack, so nothing about a pool lives outside it:
     * <ul>
     *   <li>the pool - {@code HttpComponent.doStop()} closes the one it was handed (endpoints mark it
     *       {@code connectionManagerShared} and never close it themselves);</li>
     *   <li>the idle / expired sweep - started in {@code doStart()}, shut down in {@code doStop()} before the pool
     *       closes. Needed at all because {@code HttpClientBuilder.evictIdleConnections()} is a no-op on a shared pool.
     *       A component no route ever resolves is never started, so it has no sweep - and no connections to sweep;</li>
     *   <li>the gauges - a {@link MeterBinder}, so Boot's metrics auto-configuration binds it like any binder bean.</li>
     * </ul>
     * A named one ({@code requiredProtocolFor != null}) also refuses {@code name://host/...}: the endpoint must say
     * {@code name:https://...} or {@code name:http://...}.
     */
    public static final class PooledHttpComponent extends HttpComponent implements MeterBinder {

        private final String requiredProtocolFor;
        private final PoolingHttpClientConnectionManager pool;
        private final HttpPoolProperties props;
        private final ConnectionPoolMetrics metrics;
        private IdleConnectionEvictor evictor;

        PooledHttpComponent(String requiredProtocolFor, PoolingHttpClientConnectionManager pool,
                            HttpPoolProperties props, String metricName) {
            this.requiredProtocolFor = requiredProtocolFor;
            this.pool = pool;
            this.props = props;
            this.metrics = new ConnectionPoolMetrics(pool, metricName);
        }

        @Override
        protected Endpoint createEndpoint(String uri, String remaining, Map<String, Object> parameters) throws Exception {
            if (requiredProtocolFor != null && !remaining.startsWith("https:") && !remaining.startsWith("http:")) {
                throw new IllegalArgumentException("camel-http component '" + requiredProtocolFor + "' needs the"
                        + " protocol in the endpoint URI - " + requiredProtocolFor + ":https://<service-id>/... (or "
                        + requiredProtocolFor + ":http://...); '" + uri + "' would be sent as plain HTTP");
            }
            return super.createEndpoint(uri, remaining, parameters);
        }

        @Override
        public void doStart() throws Exception {
            super.doStart();
            // a new one per start: a Thread cannot be restarted, and a stopped component may be started again
            evictor = RestClientSuppliers.evictorFor(pool, props);
            evictor.start();
        }

        @Override
        public void doStop() throws Exception {
            if (evictor != null) {
                evictor.shutdown();
                evictor = null;
            }
            super.doStop();
        }

        @Override
        public void bindTo(MeterRegistry registry) {
            metrics.bindTo(registry);
        }

        /** For tests: whether the idle / expired sweep is running. */
        boolean isEvictorRunning() {
            return evictor != null && evictor.isRunning();
        }
    }
}
