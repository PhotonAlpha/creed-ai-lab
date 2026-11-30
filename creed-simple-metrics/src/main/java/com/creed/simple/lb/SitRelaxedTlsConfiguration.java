package com.creed.simple.lb;

import lombok.extern.slf4j.Slf4j;
import org.apache.hc.client5.http.ssl.NoopHostnameVerifier;
import org.apache.hc.client5.http.ssl.TrustSelfSignedStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * The relaxed outbound TLS of the SIT environment, whose downstream certificates do not pass
 * {@link ClientTlsPolicy#STRICT}. One bean per relaxed part of {@link ClientTlsPolicy}, so either can be replaced or
 * dropped on its own; the {@code SSLContext} itself stays {@link ClientSslContextProvider#BUNDLE} (client certificate
 * and truststore from the bundle). Registered only with profile {@code sit} - and never together with {@code prod},
 * so a profile list that picked up both still goes out strict. Everywhere else {@link ClientTlsPolicy#resolve} falls
 * back to strict for each part.
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
@Profile("sit & !prod")
public class SitRelaxedTlsConfiguration {

    /**
     * A one-certificate (self-signed) chain is accepted outright; anything longer still goes to the bundle's
     * truststore (the Creed CA). Not "trust all".
     */
    @Bean
    ClientTrustStrategy selfSignedClientTrustStrategy() {
        log.warn("Profile 'sit': outbound HTTP pools accept self-signed server certificates (TrustSelfSignedStrategy)");
        return TrustSelfSignedStrategy.INSTANCE::isTrusted;
    }

    @Bean
    ClientHostnameVerifierProvider noopClientHostnameVerifierProvider() {
        log.warn("Profile 'sit': outbound HTTP pools skip host name verification (NoopHostnameVerifier)");
        return () -> NoopHostnameVerifier.INSTANCE;
    }
}
