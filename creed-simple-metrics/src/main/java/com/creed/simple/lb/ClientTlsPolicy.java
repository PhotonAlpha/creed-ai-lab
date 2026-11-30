package com.creed.simple.lb;

import org.apache.hc.client5.http.ssl.ClientTlsStrategyBuilder;
import org.apache.hc.client5.http.ssl.HostnameVerificationPolicy;
import org.apache.hc.client5.http.ssl.TlsSocketStrategy;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ssl.SslBundle;

/**
 * How an outbound pool turns the client {@link SslBundle} into a TLS strategy - three independent, pluggable parts:
 * <ul>
 *   <li>{@link ClientSslContextProvider} - how the {@code SSLContext} is built (default {@code BUNDLE}: the bundle's
 *       keystore + truststore);</li>
 *   <li>{@link ClientTrustStrategy} - which server certificates are accepted before the truststore is asked
 *       (default {@code STRICT}: none, the truststore decides);</li>
 *   <li>{@link ClientHostnameVerifierProvider} - the host-name check (default {@code STRICT}: SAN must match).</li>
 * </ul>
 * Every pool built by {@link RestClientSuppliers} goes through one.
 *
 * <p><strong>Strict is not a bean, it is the fallback</strong> of {@link #resolve}: each part is looked up through an
 * {@link ObjectProvider} and is its default constant when nothing is registered. The only registered implementations
 * are {@link SitRelaxedTlsConfiguration}'s, under {@code @Profile("sit & !prod")} - so a missing profile, a typo or a
 * test context that did not scan that class all end up strict, never relaxed and never failing for want of a bean.
 * Don't add {@code @Profile("!sit")} strict beans: two mutually exclusive beans make the safe side depend on the profile
 * expression being right too. Two beans of one part (neither {@code @Primary}) fail startup - on purpose, nothing
 * should guess between trust settings.
 */
public record ClientTlsPolicy(ClientSslContextProvider sslContext,
                              ClientTrustStrategy trustStrategy,
                              ClientHostnameVerifierProvider hostnameVerifier) {

    /**
     * The bundle's own context (Creed CA truststore), nothing trusted beyond it, and the default host-name check
     * against the certificate's SANs. The host checked is the instance the load balancer resolved
     * ({@code LoadBalancerRoutePlanner} builds the route from it), not the service-id - {@code CA-Generation.sh} signs
     * {@code DNS:<name>,DNS:localhost}, so an instance registered by IP or by another host name fails the handshake.
     */
    public static final ClientTlsPolicy STRICT = new ClientTlsPolicy(ClientSslContextProvider.BUNDLE,
            ClientTrustStrategy.STRICT, ClientHostnameVerifierProvider.STRICT);

    public TlsSocketStrategy tlsStrategy(SslBundle bundle) {
        return ClientTlsStrategyBuilder.create()
                .setSslContext(sslContext.sslContext(bundle, trustStrategy))
                // Explicit, not the builder's default: CLIENT = only the verifier below decides, no JSSE endpoint
                // identification - otherwise a relaxed verifier would still be overruled by JSSE's own check.
                .setHostVerificationPolicy(HostnameVerificationPolicy.CLIENT)
                .setHostnameVerifier(hostnameVerifier.hostnameVerifier())
                .buildClassic();
    }

    /** Each registered part (profile {@code sit}), else that part's default; all three default = {@link #STRICT}. */
    public static ClientTlsPolicy resolve(ObjectProvider<ClientSslContextProvider> sslContext,
                                          ObjectProvider<ClientTrustStrategy> trustStrategy,
                                          ObjectProvider<ClientHostnameVerifierProvider> hostnameVerifier) {
        ClientTlsPolicy policy = new ClientTlsPolicy(
                sslContext.getIfAvailable(() -> ClientSslContextProvider.BUNDLE),
                trustStrategy.getIfAvailable(() -> ClientTrustStrategy.STRICT),
                hostnameVerifier.getIfAvailable(() -> ClientHostnameVerifierProvider.STRICT));
        return policy.equals(STRICT) ? STRICT : policy;
    }

    /** {@link #resolve(ObjectProvider, ObjectProvider, ObjectProvider)} from a {@link BeanFactory}. */
    public static ClientTlsPolicy resolve(BeanFactory beanFactory) {
        return resolve(beanFactory.getBeanProvider(ClientSslContextProvider.class),
                beanFactory.getBeanProvider(ClientTrustStrategy.class),
                beanFactory.getBeanProvider(ClientHostnameVerifierProvider.class));
    }
}
