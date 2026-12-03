package com.creed.simple.config;

import com.creed.simple.lb.HttpPoolProperties;
import com.creed.simple.lb.LoadBalancerRoutePlanner;
import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.apache.camel.Exchange;
import org.apache.camel.ProducerTemplate;
import org.apache.camel.impl.DefaultCamelContext;
import org.apache.hc.client5.http.HttpRoute;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.HttpRequest;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.cloud.client.loadbalancer.LoadBalancerClient;
import org.springframework.mock.env.MockEnvironment;
import org.zalando.logbook.Logbook;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * The breaker in a real camel-http component against a real loopback server: what opens it, what it costs when open
 * (nothing reaches the server), and that it is per component x cluster.
 */
class CircuitBreakerExecHandlerTest {

    /** Opens on 2 failures out of the last 4 calls, never on its own. */
    private final CircuitBreakerRegistry registry = CircuitBreakerRegistry.of(CircuitBreakerConfig.custom()
            .slidingWindowSize(4).minimumNumberOfCalls(4).failureRateThreshold(50)
            .waitDurationInOpenState(Duration.ofMinutes(5))
            .build());
    private final CamelHttpComponents.Shared shared = new CamelHttpComponents.Shared(
            new DirectPlanner(),
            ObservationRegistry.NOOP, Logbook.create(), 100, Duration.ofSeconds(1));
    /**
     * The breaker is under test, not the planner — which refuses any host that is not a registered service-id. Connect
     * to the loopback stub directly instead.
     */
    private static final class DirectPlanner extends LoadBalancerRoutePlanner {
        DirectPlanner() {
            super(mock(LoadBalancerClient.class), mock(DiscoveryClient.class));
        }

        @Override
        public HttpRoute determineRoute(HttpHost target, HttpRequest request, HttpContext context) {
            return new HttpRoute(target);
        }
    }

    private final HttpPoolProperties props = CamelHttpComponents.defaults(new MockEnvironment());

    private final AtomicInteger hits = new AtomicInteger();
    private volatile int status = 200;
    private HttpServer server;
    private DefaultCamelContext camel;
    private ProducerTemplate producer;
    private String host;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            hits.incrementAndGet();
            ex.sendResponseHeaders(status, -1);
            ex.close();
        });
        server.start();
        host = "127.0.0.1:" + server.getAddress().getPort();

        camel = new DefaultCamelContext();
        camel.getRegistry().bind("http", CamelHttpComponents.create(new PoolingHttpClientConnectionManager(), props,
                shared.withCircuitBreakers(registry)));
        camel.getRegistry().bind("catalog-bulk", CamelHttpComponents.createNamed("catalog-bulk",
                new PoolingHttpClientConnectionManager(), props, shared.withCircuitBreakers(registry)));
        camel.getRegistry().bind("plain", CamelHttpComponents.createNamed("plain",
                new PoolingHttpClientConnectionManager(), props, shared));
        camel.start();
        producer = camel.createProducerTemplate();
    }

    @AfterEach
    void stop() {
        camel.stop();
        server.stop(0);
    }

    private Exchange call(String component) {
        String uri = (component.equals("http") ? "" : component + ":") + "http://" + host + "/api/items";
        return producer.send(uri, e -> e.getMessage().setBody(null));
    }

    private CircuitBreaker breaker(String component) {
        return registry.circuitBreaker(component + "-" + host);
    }

    @Test
    void serverErrorsOpenTheBreakerAndAnOpenBreakerSendsNothing() {
        status = 503;
        for (int i = 0; i < 4; i++) {
            call("http");
        }
        assertThat(breaker("http").getState()).isEqualTo(CircuitBreaker.State.OPEN);
        // hc5's default retry strategy retries a 503 once: 8 requests reached the server, the breaker - outside
        // RETRY - recorded 4 operations, i.e. what the caller saw
        assertThat(hits).hasValue(8);
        assertThat(breaker("http").getMetrics().getNumberOfFailedCalls()).isEqualTo(4);

        Exchange rejected = call("http");

        assertThat(rejected.getException()).isInstanceOf(CallNotPermittedException.class)
                .hasMessageContaining("http-" + host);
        assertThat(hits).as("an open breaker sends nothing").hasValue(8);
        assertThat(breaker("http").getMetrics().getNumberOfNotPermittedCalls()).isEqualTo(1);
    }

    @Test
    void clientErrorsAreTheCallersAndNeverOpenIt() {
        status = 404;
        for (int i = 0; i < 6; i++) {
            call("http");
        }
        assertThat(breaker("http").getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(breaker("http").getMetrics().getNumberOfSuccessfulCalls()).isEqualTo(4);
    }

    @Test
    void aClusterThatRefusesConnectionsOpensItToo() throws IOException {
        int closed;
        try (ServerSocket s = new ServerSocket(0)) {
            closed = s.getLocalPort();
        }
        for (int i = 0; i < 4; i++) {
            producer.send("http://127.0.0.1:" + closed + "/api/items", e -> e.getMessage().setBody(null));
        }
        assertThat(registry.circuitBreaker("http-127.0.0.1:" + closed).getState()).isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(breaker("http").getMetrics().getNumberOfBufferedCalls()).as("another cluster, untouched").isZero();
    }

    @Test
    void eachComponentHasItsOwnBreakerForTheSameCluster() {
        status = 500;
        for (int i = 0; i < 4; i++) {
            call("catalog-bulk");
        }
        assertThat(breaker("catalog-bulk").getState()).isEqualTo(CircuitBreaker.State.OPEN);

        status = 200;
        Exchange realtime = call("http");

        assertThat(realtime.getException()).isNull();
        assertThat(breaker("http").getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void aComponentWithTheBreakerOffHasNone() {
        status = 500;
        for (int i = 0; i < 6; i++) {
            call("plain");
        }
        assertThat(hits).hasValue(6);
        assertThat(registry.getAllCircuitBreakers()).noneMatch(b -> b.getName().startsWith("plain-"));
    }

    @Test
    void enabledByDefaultAndPerComponent() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("creed.camel.http-components.catalog-bulk.circuit-breaker.enabled", "false");
        assertThat(CamelHttpComponents.circuitBreakerEnabled(env, null)).isTrue();
        assertThat(CamelHttpComponents.circuitBreakerEnabled(env, "catalog-bulk")).isFalse();
        assertThat(CamelHttpComponents.circuitBreakerEnabled(env, "other")).isTrue();

        env.setProperty("creed.camel.http.circuit-breaker.enabled", "false");
        assertThat(CamelHttpComponents.circuitBreakerEnabled(env, "other")).as("named ones inherit").isFalse();
    }
}
