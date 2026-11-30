package com.creed.simple.lb;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundleKey;
import org.springframework.boot.ssl.SslStoreBundle;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import javax.net.ssl.SSLContext;
import java.security.KeyStore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Which {@link ClientTlsPolicy} the pools get per profile: strict unless {@code sit} is active (and {@code prod} is
 * not), strict with no bean at all - and what each policy reads from the bundle. No PKI: bundles are mocks.
 */
class ClientTlsPolicyTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(SitRelaxedTlsConfiguration.class);

    @Test
    void noRegisteredPolicyResolvesToStrict() {
        assertThat(ClientTlsPolicy.resolve(new DefaultListableBeanFactory().getBeanProvider(ClientTlsPolicy.class)))
                .isSameAs(ClientTlsPolicy.STRICT);
    }

    @Test
    void withoutSitTheRelaxedPolicyIsNotRegistered() {
        runner.withPropertyValues("spring.profiles.active=primary").run(ctx -> {
            assertThat(ctx).doesNotHaveBean(ClientTlsPolicy.class);
            assertThat(ClientTlsPolicy.resolve(ctx.getBeanProvider(ClientTlsPolicy.class)))
                    .isSameAs(ClientTlsPolicy.STRICT);
        });
    }

    @Test
    void sitRegistersTheRelaxedPolicy() {
        runner.withPropertyValues("spring.profiles.active=primary,sit").run(ctx -> {
            assertThat(ctx).hasSingleBean(ClientTlsPolicy.class);
            assertThat(ClientTlsPolicy.resolve(ctx.getBeanProvider(ClientTlsPolicy.class)))
                    .isNotSameAs(ClientTlsPolicy.STRICT);
        });
    }

    @Test
    void sitTogetherWithProdStaysStrict() {
        runner.withPropertyValues("spring.profiles.active=sit,prod").run(ctx ->
                assertThat(ctx).doesNotHaveBean(ClientTlsPolicy.class));
    }

    @Test
    void strictUsesTheBundlesOwnSslContext() throws Exception {
        SslBundle bundle = mock(SslBundle.class);
        when(bundle.createSslContext()).thenReturn(SSLContext.getDefault());

        assertThat(ClientTlsPolicy.STRICT.tlsStrategy(bundle)).isNotNull();

        // keystore + the bundle's truststore (Creed CA), not a hand-built context
        verify(bundle).createSslContext();
        verify(bundle, never()).getStores();
    }

    @Test
    void relaxedBuildsItsOwnContextFromTheKeyStoreOnly() throws Exception {
        KeyStore empty = KeyStore.getInstance("PKCS12");
        empty.load(null, null);
        SslStoreBundle stores = mock(SslStoreBundle.class);
        when(stores.getKeyStore()).thenReturn(empty);
        SslBundle bundle = mock(SslBundle.class);
        when(bundle.getStores()).thenReturn(stores);
        when(bundle.getKey()).thenReturn(SslBundleKey.of("changeit"));

        assertThat(SitRelaxedTlsConfiguration.relaxed(bundle)).isNotNull();

        verify(bundle, never()).createSslContext();
        verify(stores, never()).getTrustStore();
    }
}
