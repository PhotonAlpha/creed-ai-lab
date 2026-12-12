package com.creed.resource.security.jwt;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code creed.jwt.*} - the JWTs this service issues ({@link JwtIssuer}) and accepts ({@link JwtVerifier}), signed with
 * the private key of SSL bundle {@code key-bundle}.
 *
 * @param issuer {@code iss} of every token, required on every token verified. A URL by convention:
 *               {@code Jwt#getIssuer()} converts the claim to a {@code URL} and throws on anything else.
 * @param leeway clock skew tolerated on {@code exp} and {@code nbf} when verifying: a token expired less than this long
 *               ago still verifies (and, inside a type's refresh window, is refreshed - {@link JwtRefresher})
 * @param keyBundle the SSL bundle ({@code spring.ssl.bundle.*}) whose key entry signs and verifies: one RSA key, its
 *                  alias the {@code kid}
 * @param types  one entry per {@link TokenType}, key {@code access}; every type must be configured (checked at
 *               binding: a missing one fails startup, not the first token)
 */
@ConfigurationProperties("creed.jwt")
public record JwtProperties(
        @DefaultValue("http://localhost:18113/api/security") String issuer,
        @DefaultValue("60s") Duration leeway,
        @DefaultValue("creed-security-jwt") String keyBundle,
        Map<TokenType, TypeSettings> types) {

    /**
     * @param audience       {@code aud} written into this type's tokens; a verified token must name at least one
     * @param ttl            the longest a token of this type lives: {@code exp} defaults to {@code iat + ttl}, and a
     *                       caller may shorten it but not extend it
     * @param requiredClaims claims a token of this type must carry besides the standard ones (issue and verify)
     * @param refreshWindow  a verified token whose {@code exp} is this close (or already past, within the leeway) gets a
     *                       fresh one ({@link JwtRefresher}); 0 / absent = never refreshed. Must stay below {@code ttl},
     *                       or every token would be refreshed the moment it is issued.
     */
    public record TypeSettings(List<String> audience, Duration ttl, Set<String> requiredClaims, Duration refreshWindow) {

        public TypeSettings {
            audience = audience == null ? List.of() : List.copyOf(audience);
            requiredClaims = requiredClaims == null ? Set.of() : Set.copyOf(requiredClaims);
            refreshWindow = refreshWindow == null ? Duration.ZERO : refreshWindow;
        }

        public boolean refreshes() {
            return refreshWindow.isPositive();
        }
    }

    public JwtProperties {
        if (!StringUtils.hasText(issuer)) {
            throw new IllegalArgumentException("creed.jwt.issuer is required");
        }
        if (!StringUtils.hasText(keyBundle)) {
            throw new IllegalArgumentException("creed.jwt.key-bundle is required");
        }
        if (leeway == null || leeway.isNegative()) {
            throw new IllegalArgumentException("creed.jwt.leeway must be >= 0");
        }
        Map<TokenType, TypeSettings> checked = new EnumMap<>(TokenType.class);
        for (TokenType type : TokenType.values()) {
            TypeSettings s = types == null ? null : types.get(type);
            String key = "creed.jwt.types." + type.name().toLowerCase();
            if (s == null) {
                throw new IllegalArgumentException(key + " is not configured");
            }
            if (s.audience().isEmpty()) {
                throw new IllegalArgumentException(key + ".audience is empty");
            }
            if (s.ttl() == null || s.ttl().isNegative() || s.ttl().isZero()) {
                throw new IllegalArgumentException(key + ".ttl must be > 0");
            }
            if (s.refreshWindow().isNegative() || s.refreshWindow().compareTo(s.ttl()) >= 0) {
                throw new IllegalArgumentException(key + ".refresh-window must be >= 0 and < ttl (" + s.ttl() + ")");
            }
            checked.put(type, s);
        }
        types = Map.copyOf(checked);
    }

    public TypeSettings settings(TokenType type) {
        return types.get(type);
    }
}
