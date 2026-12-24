package com.creed.resource.lbhealth.downstream;

import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.retry.RetryRegistry;
import io.github.resilience4j.retry.annotation.Retry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@link DownstreamCaller#call} with resilience4j's {@code @Retry} and a fallback. Settings, and which exceptions are
 * retried: {@code resilience4j.retry.instances.downstream}. (Spring Framework 7's own {@code @Retryable} has no fallback.)
 *
 * <p>Nesting: {@code Fallback( Retry( Bulkhead( CircuitBreaker( call ) ) ) )}. Every attempt goes through the load balancer
 * again, so a retry normally reaches another instance, and every attempt is recorded by the breaker.
 *
 * <p>Works through a proxy: a call from within this class is neither retried nor given a fallback. Only for calls that may
 * be repeated: after a read timeout the first one may have been carried out.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RetryingDownstreamCaller {

    static final String RETRY = "downstream";

    private final DownstreamCaller caller;
    private final RetryRegistry retries;

    /** Per cluster, in memory: one entry each, as the cluster names are a fixed set. */
    private final Map<String, Map<?, ?>> lastGood = new ConcurrentHashMap<>();

    /**
     * @param degraded {@code data} is not from this call: the last good answer, or empty if there never was one
     * @param reason   why, {@code null} when not degraded
     */
    public record Answer(Map<?, ?> data, boolean degraded, String reason) {
    }

    @PostConstruct
    void logAttempts() {
        retries.retry(RETRY).getEventPublisher()
                .onRetry(e -> log.info("[RETRY] attempt {} failed, next in {}: {}", e.getNumberOfRetryAttempts(),
                        e.getWaitInterval(), String.valueOf(e.getLastThrowable())));
    }

    @Retry(name = RETRY, fallbackMethod = "fallback")
    public Answer call(String cluster) {
        Map<?, ?> data = caller.call(cluster);
        lastGood.put(cluster, data);
        return new Answer(data, false, null);
    }

    // One fallback per exception type: resilience4j takes the most specific match, and an exception without one (a 4xx, a
    // bug of ours) is thrown on - it must stay visible, not turn into old data. Same parameters as call() + the exception.
    // public on purpose: for a private one resilience4j 2.4.0 toggles setAccessible around every call, on a shared Method.

    /** I/O error, retries used up. */
    public Answer fallback(String cluster, ResourceAccessException e) {
        return degraded(cluster, e);
    }

    /** 5xx, retries used up. */
    public Answer fallback(String cluster, HttpServerErrorException e) {
        return degraded(cluster, e);
    }

    /** Breaker open: not retried. */
    public Answer fallback(String cluster, CallNotPermittedException e) {
        return degraded(cluster, e);
    }

    /** Bulkhead full: not retried. */
    public Answer fallback(String cluster, BulkheadFullException e) {
        return degraded(cluster, e);
    }

    /** The load balancer's "No instances available": not retried. */
    public Answer fallback(String cluster, IllegalStateException e) {
        return degraded(cluster, e);
    }

    private Answer degraded(String cluster, RuntimeException e) {
        log.warn("[FALLBACK] {}: {}", cluster, e.toString());
        return new Answer(lastGood.getOrDefault(cluster, Map.of()), true, e.getClass().getSimpleName());
    }
}
