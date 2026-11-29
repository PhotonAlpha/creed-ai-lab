package com.creed.simple.config;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.apache.hc.client5.http.classic.ExecChain;
import org.apache.hc.client5.http.classic.ExecChainHandler;
import org.apache.hc.core5.http.ClassicHttpRequest;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.HttpException;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.net.URIAuthority;

import java.io.IOException;

/**
 * A resilience4j circuit breaker in a camel-http component's exec chain (2026-11-29, asked for): one breaker per
 * <b>component x downstream cluster</b>, named {@code <component>-<service-id>} ({@code http-catalog-resource},
 * {@code catalog-bulk-catalog-resource}), taken from the {@link CircuitBreakerRegistry} - so
 * {@code resilience4j.circuitbreaker.instances.<that name>} tunes one of them, {@code configs.default} the rest, and
 * the registry's meters / actuator endpoints see every one.
 *
 * <ul>
 *   <li><b>Per cluster, not per instance</b>: before RETRY the request still names the logical service-id
 *       (the route planner picks an instance at connect time). A bad instance is the LB health check's business; the
 *       breaker answers "is this cluster usable from this pool". Components are isolated: the bulk pool's breaker
 *       opening leaves the real-time one closed.</li>
 *   <li><b>Before RETRY</b> ({@code addExecInterceptorBefore(RETRY)}): one call = one operation, retries included, so
 *       the breaker sees the outcome the caller sees - inside RETRY one failed operation would count N times.</li>
 *   <li><b>What fails</b>: an exception ({@code IOException}: refused, reset, timeout) and a 5xx response, recorded as
 *       {@link DownstreamServerErrorException} (never thrown - the response goes back as it came). A 4xx is the
 *       caller's fault, a success here. {@code record-exceptions} / {@code ignore-exceptions} /
 *       {@code record-failure-predicate} see these exception types.</li>
 *   <li><b>Open</b>: {@link CallNotPermittedException} (a RuntimeException) before anything is sent - no connection,
 *       no Logbook request line, no {@code http.client.request} observation (that sits inside RETRY). camel-http puts
 *       it on the exchange like any connection failure; a route's {@code doCatch} / {@code onException} decides the
 *       answer. Rejections are counted only by the breaker's own meters ({@code kind="not_permitted"}).</li>
 *   <li><b>Duration</b> = until the response headers: the chain returns before camel-http reads the body, so a
 *       slow-call threshold measures time to first byte, not the whole download.</li>
 * </ul>
 */
public final class CircuitBreakerExecHandler implements ExecChainHandler {

    private final CircuitBreakerRegistry registry;
    private final String component;

    public CircuitBreakerExecHandler(CircuitBreakerRegistry registry, String component) {
        this.registry = registry;
        this.component = component;
    }

    @Override
    public ClassicHttpResponse execute(ClassicHttpRequest request, ExecChain.Scope scope, ExecChain chain)
            throws IOException, HttpException {
        CircuitBreaker breaker = registry.circuitBreaker(nameFor(request, scope));
        breaker.acquirePermission(); // CallNotPermittedException when OPEN (or HALF_OPEN with no permits left)
        long start = breaker.getCurrentTimestamp();
        try {
            ClassicHttpResponse response = chain.proceed(request, scope);
            long elapsed = breaker.getCurrentTimestamp() - start;
            if (response.getCode() >= 500) {
                breaker.onError(elapsed, breaker.getTimestampUnit(), new DownstreamServerErrorException(response.getCode()));
            } else {
                breaker.onSuccess(elapsed, breaker.getTimestampUnit());
            }
            return response;
        } catch (IOException | HttpException | RuntimeException e) {
            breaker.onError(breaker.getCurrentTimestamp() - start, breaker.getTimestampUnit(), e);
            throw e;
        } catch (Error e) {
            // not the downstream's fault; a permit taken and never released would starve HALF_OPEN
            breaker.releasePermission();
            throw e;
        }
    }

    /** {@code <component>-<service-id>}; a host with an explicit port keeps it ({@code http-localhost:8096}). */
    String nameFor(ClassicHttpRequest request, ExecChain.Scope scope) {
        URIAuthority authority = request.getAuthority();
        if (authority != null) {
            return name(authority.getHostName(), authority.getPort());
        }
        HttpHost target = scope.route.getTargetHost();
        return name(target.getHostName(), target.getPort());
    }

    private String name(String host, int port) {
        return component + "-" + (port > 0 ? host + ":" + port : host);
    }

    /** A 5xx answer, as the breaker records it. Never thrown, so no stack trace is filled in. */
    public static final class DownstreamServerErrorException extends RuntimeException {

        private final int status;

        public DownstreamServerErrorException(int status) {
            super("downstream answered " + status, null, false, false);
            this.status = status;
        }

        public int status() {
            return status;
        }
    }
}
