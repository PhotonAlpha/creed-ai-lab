package com.creed.simple.lb;

import lombok.extern.slf4j.Slf4j;
import org.apache.hc.client5.http.ssl.ClientTlsStrategyBuilder;
import org.apache.hc.client5.http.ssl.HostnameVerificationPolicy;
import org.apache.hc.client5.http.ssl.NoopHostnameVerifier;
import org.apache.hc.client5.http.ssl.TlsSocketStrategy;
import org.apache.hc.client5.http.ssl.TrustSelfSignedStrategy;
import org.apache.hc.core5.ssl.SSLContexts;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslStoreBundle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import javax.net.ssl.SSLContext;
import java.security.GeneralSecurityException;

/**
 * The relaxed outbound TLS of the SIT environment, whose downstream certificates do not pass {@link
 * ClientTlsPolicy#STRICT}: client certificate from the bundle, self-signed server certificates accepted, host name
 * not checked. Registered only with profile {@code sit} — and never together with {@code prod}, so a profile list
 * that picked up both still goes out strict. Everywhere else {@link ClientTlsPolicy#resolve} falls back to strict.
 *
 * <p>{@link TrustSelfSignedStrategy} is not "trust all": it accepts a one-certificate chain and hands anything longer
 * to the JVM's default trust managers (cacerts) — the bundle's truststore is not loaded here.
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
@Profile("sit & !prod")
public class SitRelaxedTlsConfiguration {

    @Bean
    ClientTlsPolicy relaxedClientTlsPolicy() {
        log.warn("Profile 'sit': outbound HTTP pools trust self-signed server certificates and skip host name"
                + " verification (ClientTlsPolicy relaxed). Every other profile uses the strict policy.");
        return SitRelaxedTlsConfiguration::relaxed;
    }

    static TlsSocketStrategy relaxed(SslBundle bundle) {
        SslStoreBundle stores = bundle.getStores();
        String pw = bundle.getKey().getPassword();
        char[] keyPw = pw != null ? pw.toCharArray() : new char[0];
        try {
            SSLContext ctx = SSLContexts.custom()
                    .loadKeyMaterial(stores.getKeyStore(), keyPw)
                    .loadTrustMaterial(TrustSelfSignedStrategy.INSTANCE)
                    .build();
            return ClientTlsStrategyBuilder.create()
                    .setSslContext(ctx)
                    .setHostVerificationPolicy(HostnameVerificationPolicy.CLIENT)
                    .setHostnameVerifier(NoopHostnameVerifier.INSTANCE)
                    .buildClassic();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Cannot initialize the relaxed (sit) SSL context: " + e.getMessage(), e);
        }
    }
}
