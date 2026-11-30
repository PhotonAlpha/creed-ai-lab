package com.creed.simple.lb;

import org.apache.hc.client5.http.ssl.HttpsSupport;

import javax.net.ssl.HostnameVerifier;

/**
 * Which {@link HostnameVerifier} an outbound pool checks the server certificate with. One half of
 * {@link ClientTlsPolicy}, pluggable on its own: register a bean of this type to replace it, independently of
 * {@link ClientSslContextProvider}. With no bean, {@link #STRICT}.
 *
 * <p>A provider type of our own rather than a {@code HostnameVerifier} bean: any library's {@code HostnameVerifier}
 * bean would otherwise be picked up as ours. It hands out the verifier object itself, not a wrapper, because hc5 calls
 * {@code verify(host, X509Certificate)} on an {@code HttpClientHostnameVerifier} and keeps its failure message
 * (which SAN did not match); a lambda would fall back to {@code verify(host, SSLSession)} and a bare "not verified".
 */
@FunctionalInterface
public interface ClientHostnameVerifierProvider {

    HostnameVerifier hostnameVerifier();

    /** HttpClient's {@code DefaultHostnameVerifier}: the host must match a SAN of the server certificate. */
    ClientHostnameVerifierProvider STRICT = HttpsSupport::getDefaultHostnameVerifier;
}
