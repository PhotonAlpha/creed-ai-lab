package com.creed.simple.jwt;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKMatcher;
import com.nimbusds.jose.jwk.JWKSelector;
import com.nimbusds.jose.jwk.KeyType;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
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

import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.util.Arrays;
import java.util.List;

/**
 * JWTs signed and verified with the {@code creed-partner-server} SSL bundle's RSA key (2048-bit, alias
 * {@code creed-gateway-partner}), from {@code SslBundleConfiguration#jwkSource} - validated at startup by then.
 *
 * <ul>
 *   <li>{@link JwtEncoder} - signs whatever it is given ({@link NimbusJwtEncoder}). The low-level piece: issue through
 *       {@link AccessTokenIssuer} / {@link ServiceTokenIssuer}, which add the standard claims, the checks and the
 *       {@code typ} header. A token signed here directly carries none of that, and {@link #jwtDecoder} refuses it
 *       unless it has them.</li>
 *   <li>{@link JwtDecoder} - the checks common to every type: RS256 only (RS512 / HS256 / {@code none} refused, even
 *       with this key), {@code exp} and {@code nbf} <b>required</b> and checked with {@code creed.jwt.leeway}
 *       ({@link JwtTimestampValidator} lets a token without them pass unless told otherwise - one without {@code exp}
 *       never expires), {@code iss}, {@code typ} one of {@link TokenType}'s. It does not say which type or for whom:
 *       {@link JwtVerifier} adds that.</li>
 *   <li>{@link AccessTokenIssuer}, {@link ServiceTokenIssuer}, {@link JwtVerifier}, {@link JwtRefresher} (verify +
 *       a fresh token inside the type's refresh window).</li>
 * </ul>
 * No spring-security-web here: the decoder is a bean to call, not a filter chain. A resource-server starter would pick
 * up this {@link JwtDecoder} - and then accept service tokens too; give it {@code jwtVerifier}'s ACCESS check then.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(JwtProperties.class)
public class JwtConfiguration {

    @Bean
    JwtEncoder jwtEncoder(JWKSource<SecurityContext> jwkSource) {
        return new NimbusJwtEncoder(jwkSource);
    }

    @Bean
    JwtDecoder jwtDecoder(JWKSource<SecurityContext> jwkSource, JwtProperties properties) {
        return jwtDecoder(rsaPublicKey(jwkSource), properties, Clock.systemUTC());
    }

    @Bean
    AccessTokenIssuer accessTokenIssuer(JwtEncoder jwtEncoder, JwtProperties properties) {
        return new AccessTokenIssuer(jwtEncoder, properties, Clock.systemUTC());
    }

    @Bean
    ServiceTokenIssuer serviceTokenIssuer(JwtEncoder jwtEncoder, JwtProperties properties) {
        return new ServiceTokenIssuer(jwtEncoder, properties, Clock.systemUTC());
    }

    @Bean
    JwtVerifier jwtVerifier(JwtDecoder jwtDecoder, JwtProperties properties) {
        return new JwtVerifier(jwtDecoder, properties, Clock.systemUTC());
    }

    @Bean
    JwtRefresher jwtRefresher(JwtVerifier jwtVerifier, List<JwtIssuer> issuers) {
        return new JwtRefresher(jwtVerifier, issuers);
    }

    static JwtDecoder jwtDecoder(RSAPublicKey publicKey, JwtProperties properties, Clock clock) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withPublicKey(publicKey)
                .signatureAlgorithm(SignatureAlgorithm.RS256)
                // typ is checked by JwtTypeValidator (Spring Security's advice since 6.5), not by Nimbus, whose own
                // check accepts only "JWT" / none and would refuse at+jwt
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

    /** The one RSA key of the bundle's JWK set, public part. */
    static RSAPublicKey rsaPublicKey(JWKSource<SecurityContext> jwkSource) {
        try {
            List<JWK> keys = jwkSource.get(new JWKSelector(new JWKMatcher.Builder().keyType(KeyType.RSA).build()), null);
            if (keys.size() != 1) {
                throw new IllegalStateException("expected one RSA key in SSL bundle 'creed-partner-server', found "
                        + keys.size());
            }
            return keys.getFirst().toRSAKey().toRSAPublicKey();
        } catch (JOSEException ex) { // KeySourceException included
            throw new IllegalStateException("Cannot read the RSA public key of SSL bundle 'creed-partner-server': "
                    + ex.getMessage(), ex);
        }
    }
}
