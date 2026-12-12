package com.creed.resource.security.jwt;

import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * What every {@link JwtIssuer} does the same way:
 * <ol>
 *   <li>standard claims from {@code creed.jwt.types.<type>}: {@code iss}, {@code aud}, {@code iat} = now,
 *       {@code nbf} = now, {@code exp} = now + ttl, {@code jti} = random UUID;</li>
 *   <li>the caller's claims - last, so they may override the above, within the rules below;</li>
 *   <li>checks, then RS256 with {@code typ} = {@link TokenType#typ()} ({@code kid} from the key).</li>
 * </ol>
 * Refused ({@link IllegalArgumentException}, nothing signed): another {@code iss} (would never verify), an {@code exp}
 * past {@code iat + ttl} (no caller makes a longer-lived token than the type allows), a required claim missing. Claims
 * are checked by name, not via {@code getIssuer()}, which converts to {@code URL}.
 *
 * <p>{@code issue(Consumer)} is final: a subclass adds typed methods on top of it, it cannot skip the checks.
 */
public abstract class AbstractJwtIssuer implements JwtIssuer {

    private final TokenType type;
    private final JwtEncoder encoder;
    private final JwtProperties properties;
    private final Clock clock;

    protected AbstractJwtIssuer(TokenType type, JwtEncoder encoder, JwtProperties properties, Clock clock) {
        this.type = type;
        this.encoder = encoder;
        this.properties = properties;
        this.clock = clock;
    }

    @Override
    public final TokenType type() {
        return type;
    }

    @Override
    public final Jwt issue(Consumer<JwtClaimsSet.Builder> claims) {
        JwtProperties.TypeSettings settings = properties.settings(type);
        Instant now = clock.instant();
        JwtClaimsSet.Builder builder = JwtClaimsSet.builder()
                .issuer(properties.issuer())
                .audience(settings.audience())
                .issuedAt(now)
                .notBefore(now)
                .expiresAt(now.plus(settings.ttl()))
                .id(UUID.randomUUID().toString());
        claims.accept(builder);
        JwtClaimsSet built = builder.build();
        check(settings, built);
        JwsHeader header = JwsHeader.with(SignatureAlgorithm.RS256).type(type.typ()).build();
        return encoder.encode(JwtEncoderParameters.from(header, built));
    }

    private void check(JwtProperties.TypeSettings settings, JwtClaimsSet claims) {
        Map<String, Object> c = claims.getClaims();
        if (!properties.issuer().equals(String.valueOf(c.get(JwtClaimNames.ISS)))) {
            throw new IllegalArgumentException(type + ": iss must be " + properties.issuer());
        }
        Instant issuedAt = claims.getIssuedAt();
        Instant expiresAt = claims.getExpiresAt();
        if (issuedAt == null || expiresAt == null || expiresAt.isAfter(issuedAt.plus(settings.ttl()))) {
            throw new IllegalArgumentException(type + ": exp must be within iat + " + settings.ttl());
        }
        for (String name : settings.requiredClaims()) {
            if (c.get(name) == null) {
                throw new IllegalArgumentException(type + ": claim '" + name + "' is required");
            }
        }
    }
}
