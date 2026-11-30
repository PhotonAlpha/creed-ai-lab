package com.creed.simple.lb;

import org.apache.hc.client5.http.ssl.NoopHostnameVerifier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslManagerBundle;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Which {@link ClientTlsPolicy} the pools get per profile - strict unless {@code sit} is active (and {@code prod} is
 * not), strict with no bean at all - each of its three parts pluggable on its own, and what the SSLContext reads from
 * the bundle. No PKI: bundles and trust managers are mocks.
 */
class ClientTlsPolicyTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(SitRelaxedTlsConfiguration.class);

    @Test
    void nothingRegisteredResolvesToStrict() {
        assertThat(ClientTlsPolicy.resolve(new DefaultListableBeanFactory())).isSameAs(ClientTlsPolicy.STRICT);
    }

    @Test
    void withoutSitNoPartIsRegistered() {
        runner.withPropertyValues("spring.profiles.active=primary").run(ctx -> {
            assertThat(ctx).doesNotHaveBean(ClientSslContextProvider.class)
                    .doesNotHaveBean(ClientTrustStrategy.class)
                    .doesNotHaveBean(ClientHostnameVerifierProvider.class);
            assertThat(ClientTlsPolicy.resolve(ctx)).isSameAs(ClientTlsPolicy.STRICT);
        });
    }

    @Test
    void sitRelaxesTrustAndHostnameButKeepsTheBundleSslContext() {
        runner.withPropertyValues("spring.profiles.active=primary,sit").run(ctx -> {
            ClientTlsPolicy policy = ClientTlsPolicy.resolve(ctx);
            assertThat(policy.sslContext()).isSameAs(ClientSslContextProvider.BUNDLE);
            assertThat(policy.trustStrategy()).isNotSameAs(ClientTrustStrategy.STRICT);
            assertThat(policy.hostnameVerifier().hostnameVerifier()).isSameAs(NoopHostnameVerifier.INSTANCE);
        });
    }

    @Test
    void sitTogetherWithProdStaysStrict() {
        runner.withPropertyValues("spring.profiles.active=sit,prod").run(ctx ->
                assertThat(ClientTlsPolicy.resolve(ctx)).isSameAs(ClientTlsPolicy.STRICT));
    }

    @Test
    void eachPartIsPluggableOnItsOwn() {
        ClientSslContextProvider custom = (bundle, trust) -> null;
        new ApplicationContextRunner()
                .withBean(ClientSslContextProvider.class, () -> custom)
                .run(ctx -> {
                    ClientTlsPolicy policy = ClientTlsPolicy.resolve(ctx);
                    assertThat(policy.sslContext()).isSameAs(custom);
                    assertThat(policy.trustStrategy()).isSameAs(ClientTrustStrategy.STRICT);
                    assertThat(policy.hostnameVerifier()).isSameAs(ClientHostnameVerifierProvider.STRICT);
                });
    }

    @Test
    void strictTrustUsesTheBundlesOwnSslContext() throws Exception {
        SslBundle bundle = mock(SslBundle.class);
        when(bundle.createSslContext()).thenReturn(SSLContext.getDefault());

        assertThat(ClientTlsPolicy.STRICT.tlsStrategy(bundle)).isNotNull();

        verify(bundle).createSslContext();
        verify(bundle, never()).getManagers();
    }

    @Test
    void aPluggedTrustStrategyWrapsTheBundlesTrustManagers() {
        X509ExtendedTrustManager truststore = mock(X509ExtendedTrustManager.class);
        SslManagerBundle managers = mock(SslManagerBundle.class);
        when(managers.getKeyManagers()).thenReturn(new KeyManager[0]);
        when(managers.getTrustManagers()).thenReturn(new TrustManager[] {truststore});
        SslBundle bundle = mock(SslBundle.class);
        when(bundle.getManagers()).thenReturn(managers);
        when(bundle.getProtocol()).thenReturn("TLS");

        SSLContext ctx = ClientSslContextProvider.BUNDLE.sslContext(bundle, (chain, authType) -> true);

        assertThat(ctx.getProtocol()).isEqualTo("TLS");
        verify(bundle, never()).createSslContext();
        verify(managers).getKeyManagers();
    }

    @Test
    void trustStrategyTrueSkipsTheTruststoreFalseDefersToIt() throws Exception {
        X509ExtendedTrustManager truststore = mock(X509ExtendedTrustManager.class);
        X509Certificate[] chain = {mock(X509Certificate.class)};
        doThrow(new CertificateException("not in truststore"))
                .when(truststore).checkServerTrusted(any(X509Certificate[].class), anyString());

        var trusting = (X509ExtendedTrustManager) TrustStrategyTrustManager.wrap(
                new TrustManager[] {truststore}, (c, a) -> c.length == 1)[0];
        trusting.checkServerTrusted(chain, "RSA");
        verify(truststore, never()).checkServerTrusted(any(X509Certificate[].class), anyString());

        var strict = (X509ExtendedTrustManager) TrustStrategyTrustManager.wrap(
                new TrustManager[] {truststore}, ClientTrustStrategy.STRICT)[0];
        assertThatThrownBy(() -> strict.checkServerTrusted(chain, "RSA"))
                .isInstanceOf(CertificateException.class).hasMessage("not in truststore");
    }
}
