package com.creed.simple.lb;

import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslManagerBundle;

import javax.net.ssl.SSLContext;
import java.security.GeneralSecurityException;

/**
 * Which {@link SSLContext} an outbound pool uses for the client {@link SslBundle}. One of the three pluggable parts
 * of {@link ClientTlsPolicy}: register a bean of this type to replace how the context is built altogether (e.g. a
 * different keystore). With no bean, {@link #BUNDLE}.
 *
 * <p>It receives the resolved {@link ClientTrustStrategy}; a replacement that ignores it also ignores whatever
 * trust strategy is plugged in - say so where it is registered.
 */
@FunctionalInterface
public interface ClientSslContextProvider {

    SSLContext sslContext(SslBundle bundle, ClientTrustStrategy trustStrategy);

    /**
     * The bundle's own managers - its keystore (client certificate, key alias honoured) and its truststore (the Creed
     * CA) - with the trust strategy consulted first. With {@link ClientTrustStrategy#STRICT} that wrapper would be a
     * no-op, so it is exactly {@link SslBundle#createSslContext()}.
     */
    ClientSslContextProvider BUNDLE = (bundle, trustStrategy) -> {
        if (trustStrategy == ClientTrustStrategy.STRICT) {
            return bundle.createSslContext();
        }
        // Mirrors SslBundle.createSslContext(), only the trust managers are wrapped: same protocol, same key managers
        // (Spring's alias-aware ones), same truststore - no second keystore loader to keep in step with the bundle.
        SslManagerBundle managers = bundle.getManagers();
        try {
            SSLContext ctx = SSLContext.getInstance(bundle.getProtocol());
            ctx.init(managers.getKeyManagers(),
                    TrustStrategyTrustManager.wrap(managers.getTrustManagers(), trustStrategy), null);
            return ctx;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Cannot initialize the client SSL context: " + e.getMessage(), e);
        }
    };
}
