package com.creed.simple.lb;

import lombok.extern.slf4j.Slf4j;
import org.apache.hc.client5.http.ssl.NoopHostnameVerifier;
import org.apache.hc.client5.http.ssl.TrustSelfSignedStrategy;
import org.springframework.boot.ssl.SslManagerBundle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import javax.net.ssl.SSLContext;
import java.security.GeneralSecurityException;

/**
 * The relaxed outbound TLS of the SIT environment, whose downstream certificates do not pass
 * {@link ClientTlsPolicy#STRICT}: one {@link ClientTlsPolicy} bean, registered only with profile {@code sit} - and never
 * together with {@code prod}, so a profile list that picked up both still goes out strict. Everywhere else
 * {@link ClientTlsPolicy#resolve} falls back to strict.
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
@Profile("sit & !prod")
public class SitRelaxedTlsConfiguration {

    /**
     * Client certificate from the bundle, a one-certificate (self-signed) server chain accepted outright, anything
     * longer still checked against the bundle's truststore (the Creed CA) - not "trust all" - and no host-name check.
     *
     * <p>The same three steps as {@code SSLContexts.custom().loadKeyMaterial(..).loadTrustMaterial(TrustSelfSignedStrategy)}
     * + {@code NoopHostnameVerifier}, but on Spring's bundle managers rather than a second keystore load: the key alias
     * ({@code ssl.bundle.*.key.alias}) is honoured, and the fallback truststore is the bundle's, not the JVM's
     * {@code cacerts} (what {@code loadTrustMaterial(strategy)} without a truststore falls back to).
     */
    @Bean
    ClientTlsPolicy sitRelaxedTlsPolicy() {
        log.warn("Profile 'sit': outbound HTTP pools accept self-signed server certificates (TrustSelfSignedStrategy)"
                + " and skip host name verification (NoopHostnameVerifier)");
        return bundle -> {
            SslManagerBundle managers = bundle.getManagers();
            try {
                SSLContext ctx = SSLContext.getInstance(bundle.getProtocol());
                ctx.init(managers.getKeyManagers(),
                        TrustStrategyTrustManager.wrap(managers.getTrustManagers(), TrustSelfSignedStrategy.INSTANCE),
                        null);
                return ClientTlsPolicy.tlsStrategy(ctx, NoopHostnameVerifier.INSTANCE);
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("Cannot initialize the client SSL context: " + e.getMessage(), e);
            }
        };
    }
}
