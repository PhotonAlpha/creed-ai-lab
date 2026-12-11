package com.creed.simple.lb;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * Profile {@code ocp}: the outbound {@link ClientTlsPolicy} - strict trust (the client bundle's Creed CA truststore,
 * nothing beyond it), with the host-name check of {@link ServiceNameHostnameVerifier}: a pod IP is checked as the name
 * of the Service it belongs to ({@code creed.lb.tls-server-name}, default {@code {serviceId}.{namespace}.svc}). Every
 * outbound pool resolves its policy through {@link ClientTlsPolicy#resolve}, so camel-http, the {@code @LoadBalanced}
 * RestClients and the load balancer's health check all get it.
 *
 * <p>Only trust stays as {@link ClientTlsPolicy#STRICT}; the downstream certificates must carry that name as a SAN.
 * {@code sit} + {@code ocp} together = two policy beans = startup fails, on purpose (see {@link ClientTlsPolicy}).
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
@Profile("ocp")
public class OcpServiceNameTlsConfiguration {

    @Bean
    ClientTlsPolicy ocpServiceNameTlsPolicy(ObjectProvider<DiscoveryClient> discoveryClient,
                                            @Value("${creed.lb.tls-server-name:{serviceId}.{namespace}.svc}")
                                            String template) {
        log.info("Profile 'ocp': outbound TLS checks a pod IP's certificate for its Service name '{}'", template);
        ServiceNameHostnameVerifier verifier = new ServiceNameHostnameVerifier(discoveryClient, template);
        return bundle -> ClientTlsPolicy.tlsStrategy(bundle.createSslContext(), verifier);
    }
}
