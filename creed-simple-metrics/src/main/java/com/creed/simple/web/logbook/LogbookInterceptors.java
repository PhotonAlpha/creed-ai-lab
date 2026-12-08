package com.creed.simple.web.logbook;

import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;
import org.zalando.logbook.Logbook;
import org.zalando.logbook.httpclient5.LogbookHttpRequestInterceptor;
import org.zalando.logbook.httpclient5.LogbookHttpResponseInterceptor;

/**
 * How Logbook hooks into an hc5 classic client - one rule for every client of this module (camel-http components, the
 * cookie-relay RestClient, the tutorial's {@code @HttpExchange} client).
 *
 * <p><b>Protocol interceptors, request interceptor LAST</b> (2026-12-08, asked for: the request half should show the
 * request headers). In hc5 5.6 the headers a client adds itself - {@code Host}, {@code Content-Length},
 * {@code Content-Type}, {@code User-Agent}, {@code Connection}, {@code Cookie} - come from the protocol interceptors
 * that {@code MainClientExec} (the innermost, terminal chain element) runs right before writing the request. No exec
 * handler sees them at any position: first in the chain (the old {@code LogbookHttpExecHandler} placement) the request
 * half showed only the headers Camel set, after PROTOCOL only COMPRESS's {@code Accept-Encoding} more (measured,
 * {@code LogbookInterceptorsTest}). A request interceptor added last runs after all of them, in the same processor.
 * What that costs, against the old outermost exec handler:
 * <ul>
 *   <li><b>One block per attempt</b>: a retried 503 or a followed redirect is logged once per attempt (before: once per
 *       operation, final result only).</li>
 *   <li><b>Only calls that got a connection are logged</b>: MainClientExec runs after CONNECT, so a refused connection, a
 *       connect timeout, a pool wait timeout or an open circuit breaker leaves no Logbook block (the exception still
 *       reaches the route, CAMEL-AUDIT and lbAudit). A response timeout still logs the request, without a response.</li>
 *   <li><b>The response is seen before COMPRESS decodes it</b>: {@code decompressResponse=true} makes Logbook gunzip its
 *       own copy for the log (gzip / x-gzip only); {@link ContentAwareBodyStrategy} drops any other encoded body.</li>
 * </ul>
 * Retries keep working: the request interceptor buffers the body into a repeatable {@code ByteArrayEntity} on the request
 * object RETRY handed down (no proxy: {@code ProtocolExec} passes it through).
 */
public final class LogbookInterceptors {

    private LogbookInterceptors() {
    }

    public static HttpClientBuilder addTo(HttpClientBuilder builder, Logbook logbook) {
        return builder
                .addRequestInterceptorLast(new LogbookHttpRequestInterceptor(logbook))
                .addResponseInterceptorLast(new LogbookHttpResponseInterceptor(true));
    }
}
