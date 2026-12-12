package com.creed.resource.security.jwt;

import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Verify, and hand out a fresh token when the presented one is about to expire - sliding expiry:
 * <pre>
 *   now &lt; exp - refresh-window                 valid, no refresh
 *   exp - refresh-window &lt;= now &lt;= exp + leeway  valid, refreshed   (about to expire / expired less than leeway ago)
 *   now &gt; exp + leeway                          BadJwtException "Jwt expired at ..." (from the decoder)
 * </pre>
 * The fresh token is issued by the type's {@link JwtIssuer}: new {@code iat} / {@code nbf} / {@code exp} / {@code jti},
 * {@code iss} / {@code aud} from configuration, every other claim ({@code sub}, {@code scope}, {@code client_id} ...)
 * carried over. The old token stays valid until its own {@code exp + leeway} - nothing revokes it.
 *
 * <p>Sliding expiry has no end by itself: a client that keeps calling keeps getting fresh tokens. Cap it (an original
 * issue time carried in a claim, checked here) if a session must end.
 */
public class JwtRefresher {

    /** Regenerated on every issue, never carried over. */
    private static final Set<String> REISSUED = Set.of(JwtClaimNames.ISS, JwtClaimNames.AUD, JwtClaimNames.IAT,
            JwtClaimNames.NBF, JwtClaimNames.EXP, JwtClaimNames.JTI);

    /**
     * @param jwt       the presented token, verified
     * @param refreshed a fresh token when the presented one was due, else {@code null}
     */
    public record Result(Jwt jwt, Jwt refreshed) {

        public Optional<Jwt> refreshedToken() {
            return Optional.ofNullable(refreshed);
        }
    }

    private final JwtVerifier verifier;
    private final Map<TokenType, JwtIssuer> issuers = new EnumMap<>(TokenType.class);

    public JwtRefresher(JwtVerifier verifier, List<JwtIssuer> issuers) {
        this.verifier = verifier;
        for (JwtIssuer issuer : issuers) {
            if (this.issuers.put(issuer.type(), issuer) != null) {
                throw new IllegalStateException("two JwtIssuers for " + issuer.type());
            }
        }
    }

    /** @throws BadJwtException as {@link JwtVerifier#verify} - expired beyond the leeway included */
    public Result verify(TokenType expected, String token) {
        Jwt jwt = verifier.verify(expected, token);
        return new Result(jwt, refreshIfDue(expected, jwt).orElse(null));
    }

    /**
     * The second half of {@link #verify}, for a token something else already verified as {@code type} - the
     * resource-server filter chain, whose decoder is {@link JwtVerifier#verify} ({@code AccessTokenRefreshFilter}).
     *
     * @return a fresh token when {@code jwt} is due ({@link JwtVerifier#refreshDue}), else empty
     */
    public Optional<Jwt> refreshIfDue(TokenType type, Jwt jwt) {
        if (!verifier.refreshDue(type, jwt)) {
            return Optional.empty();
        }
        JwtIssuer issuer = issuers.get(type);
        if (issuer == null) {
            throw new IllegalStateException("no JwtIssuer for " + type + " to refresh with");
        }
        return Optional.of(issuer.issue(claims -> jwt.getClaims().forEach((name, value) -> {
            if (!REISSUED.contains(name)) {
                claims.claim(name, value);
            }
        })));
    }
}
