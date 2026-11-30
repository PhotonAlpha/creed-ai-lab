package com.creed.simple.lb;

import org.apache.hc.client5.http.ssl.ClientTlsStrategyBuilder;
import org.apache.hc.client5.http.ssl.HostnameVerificationPolicy;
import org.apache.hc.client5.http.ssl.HttpsSupport;
import org.apache.hc.client5.http.ssl.TlsSocketStrategy;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ssl.SslBundle;

/**
 * How an outbound pool turns the client {@link SslBundle} into a TLS strategy: which certificates it trusts and
 * whether it checks the host name. Every pool built by {@link RestClientSuppliers} goes through one.
 *
 * <p><strong>{@link #STRICT} is not a bean, it is the fallback</strong> of {@link #resolve}: callers ask an
 * {@link ObjectProvider} and get {@code STRICT} when nothing is registered. The only registered implementation is
 * {@link SitRelaxedTlsConfiguration}'s, under {@code @Profile("sit & !prod")} — so a missing profile, a typo or a test
 * context that did not scan that class all end up strict, never relaxed and never failing for want of a bean. Don't
 * add a {@code @Profile("!sit")} strict bean: two mutually exclusive beans make the safe side depend on the profile
 * expression being right too.
 */
@FunctionalInterface
public interface ClientTlsPolicy {

    TlsSocketStrategy tlsStrategy(SslBundle bundle);

    /**
     * The bundle's own key material and truststore (the Creed CA), host name checked against the certificate's SANs.
     * The name checked is the instance the load balancer resolved ({@code LoadBalancerRoutePlanner} builds the route
     * from it), not the service-id — {@code CA-Generation.sh} signs {@code DNS:<name>,DNS:localhost}, so an instance
     * registered by IP or by another host name fails the handshake here.
     */
    ClientTlsPolicy STRICT = bundle -> ClientTlsStrategyBuilder.create()
            .setSslContext(bundle.createSslContext())
            // Explicit, not the builder's defaults: CLIENT = HttpClient's own verifier only, no JSSE endpoint check.
            .setHostVerificationPolicy(HostnameVerificationPolicy.CLIENT)
            .setHostnameVerifier(HttpsSupport.getDefaultHostnameVerifier())
            .buildClassic();

    /** The registered policy if any (profile {@code sit}), else {@link #STRICT}. */
    static ClientTlsPolicy resolve(ObjectProvider<ClientTlsPolicy> provider) {
        return provider.getIfAvailable(() -> STRICT);
    }
}
