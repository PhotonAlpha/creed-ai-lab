package com.creed.simple.lb;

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
 * not), strict with no bean at all, one registered policy replacing it whole - and what the SSLContext reads from the
 * bundle. No PKI: bundles and trust managers are mocks.
 */
class ClientTlsPolicyTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(SitRelaxedTlsConfiguration.class);

    @Test
    void nothingRegisteredResolvesToStrict() {
        assertThat(ClientTlsPolicy.resolve(new DefaultListableBeanFactory().getBeanProvider(ClientTlsPolicy.class))).isSameAs(ClientTlsPolicy.STRICT);
    }

    @Test
    void withoutSitNoPolicyIsRegistered() {
        runner.withPropertyValues("spring.profiles.active=primary").run(ctx -> {
            assertThat(ctx).doesNotHaveBean(ClientTlsPolicy.class);
            assertThat(ClientTlsPolicy.resolve(ctx.getBeanProvider(ClientTlsPolicy.class))).isSameAs(ClientTlsPolicy.STRICT);
        });
    }

    @Test
    void sitRegistersOneRelaxedPolicy() {
        runner.withPropertyValues("spring.profiles.active=primary,sit").run(ctx -> {
            assertThat(ctx).hasSingleBean(ClientTlsPolicy.class);
            assertThat(ClientTlsPolicy.resolve(ctx.getBeanProvider(ClientTlsPolicy.class))).isSameAs(ctx.getBean(ClientTlsPolicy.class))
                    .isNotSameAs(ClientTlsPolicy.STRICT);
        });
    }

    @Test
    void sitTogetherWithProdStaysStrict() {
        runner.withPropertyValues("spring.profiles.active=sit,prod").run(ctx ->
                assertThat(ClientTlsPolicy.resolve(ctx.getBeanProvider(ClientTlsPolicy.class))).isSameAs(ClientTlsPolicy.STRICT));
    }

    @Test
    void aRegisteredPolicyReplacesStrictWhole() {
        ClientTlsPolicy custom = bundle -> null;
        new ApplicationContextRunner()
                .withBean(ClientTlsPolicy.class, () -> custom)
                .run(ctx -> assertThat(ClientTlsPolicy.resolve(ctx.getBeanProvider(ClientTlsPolicy.class))).isSameAs(custom));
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
    void sitPolicyBuildsOnTheBundlesManagersWithItsTrustManagersWrapped() {
        X509ExtendedTrustManager truststore = mock(X509ExtendedTrustManager.class);
        SslManagerBundle managers = mock(SslManagerBundle.class);
        when(managers.getKeyManagers()).thenReturn(new KeyManager[0]);
        when(managers.getTrustManagers()).thenReturn(new TrustManager[] {truststore});
        SslBundle bundle = mock(SslBundle.class);
        when(bundle.getManagers()).thenReturn(managers);
        when(bundle.getProtocol()).thenReturn("TLS");

        assertThat(new SitRelaxedTlsConfiguration().sitRelaxedTlsPolicy().tlsStrategy(bundle)).isNotNull();

        // the bundle's key managers + truststore, not a second keystore load and not its strict context
        verify(bundle, never()).createSslContext();
        verify(bundle).getProtocol();
        verify(managers).getKeyManagers();
        verify(managers).getTrustManagers();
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
                new TrustManager[] {truststore}, (c, a) -> false)[0];
        assertThatThrownBy(() -> strict.checkServerTrusted(chain, "RSA"))
                .isInstanceOf(CertificateException.class).hasMessage("not in truststore");
    }
}
