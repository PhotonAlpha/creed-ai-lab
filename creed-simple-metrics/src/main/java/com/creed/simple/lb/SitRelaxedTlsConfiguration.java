package com.creed.simple.lb;

import lombok.extern.slf4j.Slf4j;
import org.apache.hc.client5.http.ssl.*;
import org.apache.hc.core5.ssl.SSLContexts;
import org.springframework.boot.ssl.SslManagerBundle;
import org.springframework.boot.ssl.SslStoreBundle;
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
     * must exist in the keystore and an unset key password falls back to the store password, and the fallback
     * truststore is the bundle's, not the JVM's {@code cacerts} (what {@code loadTrustMaterial(strategy)} without a
     * truststore falls back to). The alias does not pin the client certificate: Spring's alias key manager forces it
     * only for {@code chooseEngineServerAlias}; on the client side JSSE picks the key by the server's requested issuers.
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

    // Kept for reference, NOT registered: two ClientTlsPolicy beans fail startup on purpose. Measured against policy 1
    // (2026-12-16): same result for a self-signed / mutually-imported JKS pair. It differs in three ways: a chain
    // longer than one is checked against the JVM's cacerts, not the bundle's truststore; key.alias is not checked
    // (a wrong alias still connects); an unset key.password fails ("Cannot recover key") instead of using the store
    // password.
//  @Bean
//  ClientTlsPolicy sitRelaxedTlsPolicy2() {
//      log.warn("Profile 'sit': outbound HTTP pools accept self-signed server certificates (TrustSelfSignedStrategy)"
//              + " and skip host name verification (NoopHostnameVerifier)");
//      return bundle -> {
//          SslStoreBundle stores = bundle.getStores();
//          String pw = bundle.getKey().getPassword();
//          char[] keyPw = pw != null ? pw.toCharArray() : new char[0];
//          try {
//              SSLContext sslContext = SSLContexts.custom()
//                      .loadKeyMaterial(stores.getKeyStore(), keyPw)
//                      .loadTrustMaterial(TrustSelfSignedStrategy.INSTANCE)
//                      .build();
//
//              return ClientTlsStrategyBuilder.create()
//                      .setSslContext(sslContext)
//                      .setHostVerificationPolicy(HostnameVerificationPolicy.CLIENT)
//                      .setHostnameVerifier(NoopHostnameVerifier.INSTANCE)
//                      .buildClassic();
//          } catch (GeneralSecurityException e) {
//              throw new IllegalStateException("Cannot initialize the client SSL context: " + e.getMessage(), e);
//          }
//      };
//  }
}
