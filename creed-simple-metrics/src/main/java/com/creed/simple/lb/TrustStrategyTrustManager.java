package com.creed.simple.lb;

import org.apache.hc.core5.ssl.TrustStrategy;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;
import javax.net.ssl.X509TrustManager;
import java.net.Socket;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;

/**
 * A trust manager that asks a {@link TrustStrategy} first and falls through to the real one when it says
 * {@code false} - what hc5's {@code SSLContextBuilder} does internally, but around Spring's bundle managers, so
 * {@link SitRelaxedTlsConfiguration}'s policy keeps the bundle's protocol, key alias and truststore. Extended, so JSSE does
 * not wrap it in its own adapter; client-side checks are passed straight through.
 */
final class TrustStrategyTrustManager extends X509ExtendedTrustManager {

    private final X509TrustManager delegate;
    private final TrustStrategy strategy;

    private TrustStrategyTrustManager(X509TrustManager delegate, TrustStrategy strategy) {
        this.delegate = delegate;
        this.strategy = strategy;
    }

    /** Every X.509 trust manager wrapped; anything else (there is none from a TrustManagerFactory) kept as is. */
    static TrustManager[] wrap(TrustManager[] managers, TrustStrategy strategy) {
        TrustManager[] wrapped = managers.clone();
        for (int i = 0; i < wrapped.length; i++) {
            if (wrapped[i] instanceof X509TrustManager x509) {
                wrapped[i] = new TrustStrategyTrustManager(x509, strategy);
            }
        }
        return wrapped;
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        if (!strategy.isTrusted(chain, authType)) {
            delegate.checkServerTrusted(chain, authType);
        }
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
            throws CertificateException {
        if (strategy.isTrusted(chain, authType)) {
            return;
        }
        if (delegate instanceof X509ExtendedTrustManager ext) {
            ext.checkServerTrusted(chain, authType, socket);
        } else {
            delegate.checkServerTrusted(chain, authType);
        }
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
            throws CertificateException {
        if (strategy.isTrusted(chain, authType)) {
            return;
        }
        if (delegate instanceof X509ExtendedTrustManager ext) {
            ext.checkServerTrusted(chain, authType, engine);
        } else {
            delegate.checkServerTrusted(chain, authType);
        }
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        delegate.checkClientTrusted(chain, authType);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
            throws CertificateException {
        if (delegate instanceof X509ExtendedTrustManager ext) {
            ext.checkClientTrusted(chain, authType, socket);
        } else {
            delegate.checkClientTrusted(chain, authType);
        }
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
            throws CertificateException {
        if (delegate instanceof X509ExtendedTrustManager ext) {
            ext.checkClientTrusted(chain, authType, engine);
        } else {
            delegate.checkClientTrusted(chain, authType);
        }
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
        return delegate.getAcceptedIssuers();
    }
}
