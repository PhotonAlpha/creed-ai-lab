package com.creed.resource.security.client;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

/**
 * {@code downstreamRestClient}: calls a downstream service with the caller's access token
 * ({@link BearerRelayInterceptor}). Only when {@code creed.downstream.base-url} is set (env
 * {@code CREED_DOWNSTREAM_BASE_URL}) - this service has no downstream by default. Don't give the key an empty fallback in
 * application.yml: {@code @ConditionalOnProperty} counts an empty value as set.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty("creed.downstream.base-url")
public class DownstreamClientConfiguration {

    @Bean
    RestClient downstreamRestClient(RestClient.Builder builder,
                                    @Value("${creed.downstream.base-url}") String baseUrl) {
        // Boot's RestClient.Builder bean is a prototype: this one is ours, the interceptor reaches no other client
        return builder
                .baseUrl(baseUrl)
                .requestInterceptor(new BearerRelayInterceptor())
                .build();
    }
}
