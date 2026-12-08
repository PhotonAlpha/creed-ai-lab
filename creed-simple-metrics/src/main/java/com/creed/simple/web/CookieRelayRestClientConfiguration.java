package com.creed.simple.web;

import com.creed.simple.config.PoolingHttpClientConnectionManagerAuditExecHandler;
import com.creed.simple.lb.ManagedHttpClientPool;
import com.creed.simple.lb.PartnerProps;
import io.micrometer.observation.ObservationRegistry;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.core5.util.Timeout;
import com.creed.simple.web.logbook.LogbookInterceptors;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.client.loadbalancer.LoadBalanced;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.zalando.logbook.Logbook;

import java.time.Duration;

/**
 * Dedicated {@link RestClient} for the {@code POST /camel/api/cookie-relay} demo
 * (see {@link com.creed.simple.route.CookieRelayProcessor}), which reproduces the
 * {@code $Path="/"; $Domain=...} Cookie-header corruption on the wire log.
 *
 * <p>Why not reuse {@code clusterRestClient}: its HttpClient keeps the default <b>cookie
 * management</b>, so the JSESSIONID from {@code POST /session} would land in HttpClient's own
 * cookie store and be re-sent automatically as a second, clean {@code Cookie} header on the next
 * request — masking exactly the corruption the demo exists to show. This client calls
 * {@code disableCookieManagement()} so the only {@code Cookie} header on the wire is the one the
 * processor builds by hand.
 *
 * <p>It shares {@code clusterHttpConnectionManager} (both clients mark the pool shared; Spring owns
 * its lifecycle) and is {@code @LoadBalanced}, so {@code https://<service-id>/...} URLs resolve the
 * same way as the business client's.
 */
@Configuration(proxyBeanMethods = false)
public class CookieRelayRestClientConfiguration {

    @Bean
    ClientHttpRequestFactory cookieRelayRequestFactory(
            ManagedHttpClientPool clusterPool,
            Logbook logbook,
            PartnerProps props,
            @Value("${creed.audit.pool-stats.every:100}") int poolStatsEvery,
            @Value("${creed.audit.pool-stats.slow-threshold:1s}") Duration poolStatsSlowThreshold) {
        PoolingHttpClientConnectionManager clusterHttpConnectionManager = clusterPool.connectionManager();
        RequestConfig requestConfig = RequestConfig.custom()
                .setConnectionRequestTimeout(Timeout.ofMilliseconds(props.http().connectionRequestTimeout().toMillis()))
                .setResponseTimeout(Timeout.ofMilliseconds(props.http().responseTimeout().toMillis()))
                .build();
        HttpClientBuilder builder = HttpClients.custom()
                .setConnectionManager(clusterHttpConnectionManager)
                .setConnectionManagerShared(true)
                // keep-alive lives on the client, not the pool — reuse the pool's cap
                .setKeepAliveStrategy(clusterPool.keepAliveStrategy())
                .setDefaultRequestConfig(requestConfig)
                // The relay forwards the Cookie header BY HAND — that is the whole point of the demo.
                .disableCookieManagement()
                // One-line LB-resolved-instance log, same as the camel-http component; pool stats
                // reflect the shared clusterHttpConnectionManager this client rides on.
                .addExecInterceptorLast("lbAudit", new PoolingHttpClientConnectionManagerAuditExecHandler(
                        clusterHttpConnectionManager, poolStatsEvery, poolStatsSlowThreshold));
        // Logbook audits the wire including the hand-built Cookie header this demo is about (LogbookInterceptors).
        CloseableHttpClient httpClient = LogbookInterceptors.addTo(builder, logbook).build();
        return new HttpComponentsClientHttpRequestFactory(httpClient);
    }

    @Bean
    @LoadBalanced
    RestClient.Builder cookieRelayRestClientBuilder(
            @Qualifier("cookieRelayRequestFactory") ClientHttpRequestFactory cookieRelayRequestFactory,
            ObservationRegistry observationRegistry) {
        return RestClient.builder()
                .requestFactory(cookieRelayRequestFactory)
                // The downstream's JSESSIONID never reaches the caller; WSASID and the rest do.
                .requestInterceptor(new JsessionIdStrippingInterceptor())
                .observationRegistry(observationRegistry);
    }

    @Bean
    RestClient cookieRelayRestClient(
            @Qualifier("cookieRelayRestClientBuilder") RestClient.Builder cookieRelayRestClientBuilder) {
        return cookieRelayRestClientBuilder.build();
    }
}
