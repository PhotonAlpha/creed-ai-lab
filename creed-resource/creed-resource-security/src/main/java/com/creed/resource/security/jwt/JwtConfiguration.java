package com.creed.resource.security.jwt;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKMatcher;
import com.nimbusds.jose.jwk.JWKSelector;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyType;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundleKey;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.JwtTypeValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.util.Arrays;
import java.util.List;

/**
 * JWTs signed and verified with the RSA key of SSL bundle {@code creed.jwt.key-bundle} - the same design as
 * creed-simple-metrics' {@code com.creed.simple.jwt}:
 * <ul>
 *   <li>{@link JwtEncoder} - signs whatever it is given. Issue through {@link AccessTokenIssuer}, which adds the
 *       standard claims, the checks and the {@code typ} header.</li>
 *   <li>{@link JwtDecoder} - what holds for every type: RS256 only, {@code exp} / {@code nbf} required ± leeway,
 *       {@code iss}, {@code typ} one of {@link TokenType}'s. Not which type, nor for whom: {@link JwtVerifier} adds
 *       that, and the resource-server filter chain authenticates with the verifier's ACCESS check, not with this bean
 *       ({@code SecurityConfiguration}).</li>
 * </ul>
 * One {@link Clock} for issuing, verifying and the refresh decision; a test replaces it to move time.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(JwtProperties.class)
public class JwtConfiguration {

    @Bean
    @ConditionalOnMissingBean
    Clock clock() {
        return Clock.systemUTC();
    }

    /**
     * The bundle's key entry as a one-key JWK set, the alias as {@code kid}. Opened at startup: a missing keystore or
     * alias fails here, not at the first login.
     */
    @Bean
    JWKSource<SecurityContext> jwkSource(SslBundles sslBundles, JwtProperties properties) {
        String name = properties.keyBundle();
        SslBundle bundle;
        KeyStore keyStore;
        try {
            bundle = sslBundles.getBundle(name);
            keyStore = bundle.getStores().getKeyStore(); // the file is read here, lazily
        } catch (RuntimeException ex) {
            // The usual cause on OpenShift is a missing password: the binder leaves an unresolvable ${...} as literal
            // text, so the store is opened with the string "${CREED_SECURITY_JWT_KEYSTORE_PASSWORD}" and the error
            // only says "keystore password was incorrect"
            throw new IllegalStateException("Cannot open the JWT signing key, SSL bundle '" + name + "': "
                    + ex.getMessage() + " - check the keystore file and its password (CREED_SECURITY_JWT_KEYSTORE_PASSWORD;"
                    + " on OpenShift Secrets resource-security-jwt-key / resource-security-passwords)", ex);
        }
        SslBundleKey key = bundle.getKey();
        try {
            // PKCS12 from CA-Generation.sh: the key password is the store password; the bundle must name it
            // (key.password), JWK.load cannot recover the private key without it
            char[] keyPassword = key.getPassword() != null ? key.getPassword().toCharArray() : null;
            JWK jwk = JWK.load(keyStore, key.getAlias(), keyPassword);
            if (jwk == null) { // returned, not thrown, when the alias has no key entry
                throw new IllegalStateException("SSL bundle '" + name + "' has no key entry for alias '"
                        + key.getAlias() + "'");
            }
            if (!jwk.isPrivate()) {
                throw new IllegalStateException("SSL bundle '" + name + "' alias '" + key.getAlias()
                        + "': no private key (key.password missing or wrong?)");
            }
            return new ImmutableJWKSet<>(new JWKSet(jwk));
        } catch (KeyStoreException | JOSEException ex) {
            throw new IllegalStateException("Cannot build the JWK source from SSL bundle '" + name + "' (alias '"
                    + key.getAlias() + "'): " + ex.getMessage(), ex);
        }
    }

    @Bean
    JwtEncoder jwtEncoder(JWKSource<SecurityContext> jwkSource) {
        return new NimbusJwtEncoder(jwkSource);
    }

    @Bean
    JwtDecoder jwtDecoder(JWKSource<SecurityContext> jwkSource, JwtProperties properties, Clock clock) {
        return jwtDecoder(rsaPublicKey(jwkSource, properties.keyBundle()), properties, clock);
    }

    @Bean
    AccessTokenIssuer accessTokenIssuer(JwtEncoder jwtEncoder, JwtProperties properties, Clock clock) {
        return new AccessTokenIssuer(jwtEncoder, properties, clock);
    }

    @Bean
    JwtVerifier jwtVerifier(JwtDecoder jwtDecoder, JwtProperties properties, Clock clock) {
        return new JwtVerifier(jwtDecoder, properties, clock);
    }

    @Bean
    JwtRefresher jwtRefresher(JwtVerifier jwtVerifier, List<JwtIssuer> issuers) {
        return new JwtRefresher(jwtVerifier, issuers);
    }

    static JwtDecoder jwtDecoder(RSAPublicKey publicKey, JwtProperties properties, Clock clock) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withPublicKey(publicKey)
                .signatureAlgorithm(SignatureAlgorithm.RS256)
                // typ is checked by JwtTypeValidator, not by Nimbus, whose own check accepts only "JWT" / none and
                // would refuse at+jwt
                .validateType(false)
                .build();
        JwtTimestampValidator timestamps = new JwtTimestampValidator(properties.leeway());
        timestamps.setAllowEmptyExpiryClaim(false);
        timestamps.setAllowEmptyNotBeforeClaim(false);
        timestamps.setClock(clock);
        JwtTypeValidator ourTypes = new JwtTypeValidator(Arrays.stream(TokenType.values()).map(TokenType::typ).toList());
        ourTypes.setAllowEmpty(false);
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(List.of(
                timestamps, new JwtIssuerValidator(properties.issuer()), ourTypes)));
        return decoder;
    }

    /** The one RSA key of the JWK set, public part. */
    static RSAPublicKey rsaPublicKey(JWKSource<SecurityContext> jwkSource, String bundleName) {
        try {
            List<JWK> keys = jwkSource.get(new JWKSelector(new JWKMatcher.Builder().keyType(KeyType.RSA).build()), null);
            if (keys.size() != 1) {
                throw new IllegalStateException("expected one RSA key in SSL bundle '" + bundleName + "', found "
                        + keys.size());
            }
            return keys.getFirst().toRSAKey().toRSAPublicKey();
        } catch (JOSEException ex) { // KeySourceException included
            throw new IllegalStateException("Cannot read the RSA public key of SSL bundle '" + bundleName + "': "
                    + ex.getMessage(), ex);
        }
    }
}
