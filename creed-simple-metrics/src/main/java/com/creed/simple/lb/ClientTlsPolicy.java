package com.creed.simple.lb;

import org.apache.hc.client5.http.ssl.ClientTlsStrategyBuilder;
import org.apache.hc.client5.http.ssl.HostnameVerificationPolicy;
import org.apache.hc.client5.http.ssl.HttpsSupport;
import org.apache.hc.client5.http.ssl.TlsSocketStrategy;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ssl.SslBundle;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLContext;

/**
 * How an outbound pool turns the client {@link SslBundle} into a TLS strategy - SSLContext, trust and host-name check
 * decided together, in one place. Every pool built by {@link RestClientSuppliers} goes through one.
 *
 * <p>One replaceable unit, not three: the parts were pluggable separately (SSLContext provider / trust strategy /
 * host-name verifier), but the only replacement ever registered - {@link SitRelaxedTlsConfiguration} - changes trust
 * and host name together, and a context provider that ignored the trust strategy silently dropped it. Replace the whole
 * policy with one {@code ClientTlsPolicy} bean.
 *
 * <p><strong>Strict is not a bean, it is the fallback</strong> of {@link #resolve}: with no bean registered the pools
 * get {@link #STRICT}. The registered implementations are {@link SitRelaxedTlsConfiguration}'s, under
 * {@code @Profile("sit & !prod")}, and {@link OcpServiceNameTlsConfiguration}'s under {@code @Profile("ocp")} (strict
 * trust, a pod IP checked as its Service's name) - so a missing profile, a typo or a test context that did not scan that class all end
 * up strict, never relaxed and never failing for want of a bean. Don't add a {@code @Profile("!sit")} strict bean: two
 * mutually exclusive beans make the safe side depend on the profile expression being right too. Two policy beans
 * (neither {@code @Primary}) fail startup - on purpose, nothing should guess between trust settings.
 */
@FunctionalInterface
public interface ClientTlsPolicy {

    TlsSocketStrategy tlsStrategy(SslBundle bundle);

    /**
     * The bundle's own context (Creed CA truststore), nothing trusted beyond it, and the default host-name check
     * against the certificate's SANs. The host checked is the instance the load balancer resolved
     * ({@code LoadBalancerRoutePlanner} builds the route from it), not the service-id - {@code CA-Generation.sh} signs
     * {@code DNS:<name>,DNS:localhost}, so an instance registered by IP or by another host name fails the handshake.
     */
    ClientTlsPolicy STRICT = bundle -> tlsStrategy(bundle.createSslContext(), HttpsSupport.getDefaultHostnameVerifier());

    /**
     * The one way a policy builds its strategy. {@code CLIENT}: only {@code hostnameVerifier} decides, no JSSE endpoint
     * identification - otherwise a relaxed verifier would still be overruled by JSSE's own check. Pass hc5's verifier
     * objects themselves (not a lambda): hc5 calls {@code verify(host, X509Certificate)} on an
     * {@code HttpClientHostnameVerifier} and keeps its failure message (which SAN did not match).
     */
    static TlsSocketStrategy tlsStrategy(SSLContext sslContext, HostnameVerifier hostnameVerifier) {
        return ClientTlsStrategyBuilder.create()
                .setSslContext(sslContext)
                .setHostVerificationPolicy(HostnameVerificationPolicy.CLIENT)
                .setHostnameVerifier(hostnameVerifier)
                .buildClassic();
    }

    /** The registered policy (profile {@code sit}), else {@link #STRICT}. */
    static ClientTlsPolicy resolve(ObjectProvider<ClientTlsPolicy> policy) {
        return policy.getIfAvailable(() -> STRICT);
    }

    /** {@link #resolve(ObjectProvider)} from a {@link BeanFactory}. */
    static ClientTlsPolicy resolve(BeanFactory beanFactory) {
        return resolve(beanFactory.getBeanProvider(ClientTlsPolicy.class));
    }
}
