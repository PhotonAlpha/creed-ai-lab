package com.creed.simple.lb;

import org.apache.hc.client5.http.ssl.DefaultHostnameVerifier;
import org.apache.hc.client5.http.ssl.HttpClientHostnameVerifier;
import org.apache.hc.core5.net.InetAddressUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.discovery.DiscoveryClient;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Host-name check for connections to pod IPs (profile {@code ocp}, {@link OcpServiceNameTlsConfiguration}).
 *
 * <p>With Kubernetes discovery every instance's host is a pod IP. All outbound paths connect to it - the camel-http
 * route planner, the {@code @LoadBalanced} RestClient (its URI is rewritten to the pod IP before hc5 sees it), the
 * load balancer's health check - and the default verifier then checks the certificate for that IP, which no
 * certificate carries. This one maps the IP back to the Service that owns it, through the same
 * {@link DiscoveryClient} the load balancer chose the pod from, and checks the certificate for that Service's name
 * ({@code template}, e.g. {@code {serviceId}.{namespace}.svc}) - so a catalog certificate still does not pass for a
 * payment pod. A host name, or an IP no Service owns, gets the default check unchanged.
 *
 * <p>Runs per TLS handshake (connections are pooled), against discovery's informer caches: in memory.
 */
public final class ServiceNameHostnameVerifier implements HttpClientHostnameVerifier {

    private static final String NAMESPACE_METADATA = "k8s_namespace";

    private final ObjectProvider<DiscoveryClient> discoveryClient;
    private final String template;
    private final DefaultHostnameVerifier delegate = new DefaultHostnameVerifier();

    /**
     * @param discoveryClient resolved at handshake time - the TLS policy is built with the pools, before discovery
     * @param template        {@code {serviceId}} and {@code {namespace}} placeholders
     */
    public ServiceNameHostnameVerifier(ObjectProvider<DiscoveryClient> discoveryClient, String template) {
        this.discoveryClient = discoveryClient;
        this.template = template;
    }

    @Override
    public void verify(String host, X509Certificate cert) throws SSLException {
        if (!InetAddressUtils.isIPv4(host) && !InetAddressUtils.isIPv6(host)) {
            delegate.verify(host, cert);
            return;
        }
        Set<String> names = serviceNames(host);
        if (names.isEmpty()) {
            delegate.verify(host, cert); // not a discovered pod: the plain IP check (and its usual failure)
            return;
        }
        SSLException last = null;
        for (String name : names) {
            try {
                delegate.verify(name, cert);
                return;
            } catch (SSLException ex) {
                last = ex;
            }
        }
        throw new SSLPeerUnverifiedException("pod " + host + " is " + names + ", and its certificate matches none of"
                + " them: " + last.getMessage());
    }

    @Override
    public boolean verify(String host, SSLSession session) {
        try {
            Certificate[] chain = session.getPeerCertificates();
            if (chain.length == 0 || !(chain[0] instanceof X509Certificate cert)) {
                return false;
            }
            verify(host, cert);
            return true;
        } catch (SSLException ex) {
            return false;
        }
    }

    /** The names {@code template} gives every Service with a pod at {@code ip}. */
    Set<String> serviceNames(String ip) {
        DiscoveryClient discovery = discoveryClient.getIfAvailable();
        Set<String> names = new LinkedHashSet<>();
        if (discovery == null) {
            return names;
        }
        for (String serviceId : discovery.getServices()) {
            for (ServiceInstance instance : discovery.getInstances(serviceId)) {
                if (ip.equals(instance.getHost())) {
                    String namespace = instance.getMetadata() == null ? null
                            : instance.getMetadata().get(NAMESPACE_METADATA);
                    String name = template.replace("{serviceId}", serviceId);
                    if (name.contains("{namespace}")) {
                        if (namespace == null) {
                            continue; // not a Kubernetes instance: nothing to name it by
                        }
                        name = name.replace("{namespace}", namespace);
                    }
                    names.add(name);
                }
            }
        }
        return names;
    }
}
