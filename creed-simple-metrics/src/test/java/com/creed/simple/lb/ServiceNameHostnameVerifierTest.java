package com.creed.simple.lb;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.cloud.client.DefaultServiceInstance;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.cloud.kubernetes.commons.discovery.DefaultKubernetesServiceInstance;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.security.auth.x500.X500Principal;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Pod IPs checked as their Service's name; host names and unknown IPs as before. No cluster, no PKI. */
class ServiceNameHostnameVerifierTest {

    private static final String TEMPLATE = "{serviceId}.{namespace}.svc";

    private static ServiceInstance pod(String serviceId, String ip) {
        return new DefaultKubernetesServiceInstance(ip, serviceId, ip, 8443, Map.of("k8s_namespace", "creed-lab"), true,
                "creed-lab", null, Map.of());
    }

    private static ServiceNameHostnameVerifier verifier(Map<String, List<ServiceInstance>> registry) {
        DiscoveryClient discovery = new DiscoveryClient() {
            @Override
            public String description() {
                return "test";
            }

            @Override
            public List<ServiceInstance> getInstances(String serviceId) {
                return registry.getOrDefault(serviceId, List.of());
            }

            @Override
            public List<String> getServices() {
                return List.copyOf(registry.keySet());
            }
        };
        StaticListableBeanFactory beans = new StaticListableBeanFactory(Map.of("discoveryClient", discovery));
        ObjectProvider<DiscoveryClient> provider = beans.getBeanProvider(DiscoveryClient.class);
        return new ServiceNameHostnameVerifier(provider, TEMPLATE);
    }

    /** A certificate whose only SAN is {@code dns} (what DefaultHostnameVerifier reads). */
    private static X509Certificate certFor(String dns) throws Exception {
        X509Certificate cert = mock(X509Certificate.class);
        when(cert.getSubjectAlternativeNames()).thenReturn(List.of(List.of(2, dns)));
        when(cert.getSubjectX500Principal()).thenReturn(new X500Principal("CN=" + dns));
        return cert;
    }

    private final ServiceNameHostnameVerifier verifier = verifier(Map.of(
            "catalog-resource", List.of(pod("catalog-resource", "10.128.2.17")),
            "payment-resource", List.of(pod("payment-resource", "10.128.2.30"), pod("payment-resource", "10.128.2.31"))));

    @Test
    void aPodIpIsCheckedAsItsServiceName() throws Exception {
        X509Certificate catalog = certFor("catalog-resource.creed-lab.svc");
        assertThatCode(() -> verifier.verify("10.128.2.17", catalog)).doesNotThrowAnyException();
    }

    @Test
    void anotherServicesCertificateDoesNotPassForThisPod() throws Exception {
        X509Certificate catalog = certFor("catalog-resource.creed-lab.svc");
        assertThatThrownBy(() -> verifier.verify("10.128.2.30", catalog))
                .isInstanceOf(SSLPeerUnverifiedException.class)
                .hasMessageContaining("payment-resource.creed-lab.svc");
    }

    @Test
    void anIpNoServiceOwnsGetsThePlainIpCheck() throws Exception {
        X509Certificate catalog = certFor("catalog-resource.creed-lab.svc");
        assertThatThrownBy(() -> verifier.verify("10.128.9.9", catalog)).isInstanceOf(SSLException.class);
    }

    @Test
    void hostNamesAreCheckedAsBefore() throws Exception {
        assertThatCode(() -> verifier.verify("localhost", certFor("localhost"))).doesNotThrowAnyException();
        assertThatThrownBy(() -> verifier.verify("localhost", certFor("catalog-resource.creed-lab.svc")))
                .isInstanceOf(SSLException.class);
    }

    @Test
    void anInstanceWithoutNamespaceMetadataIsNotNamed() {
        ServiceNameHostnameVerifier v = verifier(Map.of("catalog-resource",
                List.of(new DefaultServiceInstance("c1", "catalog-resource", "10.0.0.1", 8443, true))));
        assertThat(v.serviceNames("10.0.0.1")).isEmpty();
    }
}
