package com.creed.resource.security.jwt;

import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Verifies a token <em>as a given {@link TokenType}</em>, in two steps:
 * <ol>
 *   <li>{@code decoder.decode(token)} - the {@link JwtDecoder} bean, what holds for every type: RS256 signature with
 *       this key, {@code exp} / {@code nbf} required ± leeway, {@code iss}, {@code typ} one of ours
 *       ({@link JwtConfiguration#jwtDecoder});</li>
 *   <li>plain checks on the decoded {@link Jwt}: {@code typ} header = this type's, {@code aud} names one of its
 *       audiences, its required claims present. All problems are collected into one {@link BadJwtException}.</li>
 * </ol>
 * The decoder alone says "signed by us, current, ours" - not which kind of token, nor for whom. Code that authorizes a
 * request calls this with the type it expects.
 */
public class JwtVerifier {

    private final JwtDecoder decoder;
    private final JwtProperties properties;
    private final Clock clock;

    public JwtVerifier(JwtDecoder decoder, JwtProperties properties, Clock clock) {
        this.decoder = decoder;
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * Not expired yet, but within the type's refresh window of it: {@code exp - refresh-window <= now < exp} (access:
     * the last minute). Always false for a type without a refresh window.
     */
    public boolean isAboutToExpire(TokenType type, Jwt jwt) {
        JwtProperties.TypeSettings settings = properties.settings(type);
        Instant expiresAt = jwt.getExpiresAt();
        if (!settings.refreshes() || expiresAt == null) {
            return false;
        }
        Instant now = clock.instant();
        return !now.isBefore(expiresAt.minus(settings.refreshWindow())) && now.isBefore(expiresAt);
    }

    /**
     * Expired, but for less than the leeway: {@code exp <= now <= exp + leeway} (the first minute after). Such a token
     * still verifies - the decoder only refuses it past {@code exp + leeway}. Expired from {@code exp} on, as RFC 7519
     * §4.1.4 has it ("on or after").
     */
    public boolean isExpiredWithinLeeway(Jwt jwt) {
        Instant expiresAt = jwt.getExpiresAt();
        if (expiresAt == null) {
            return false;
        }
        Instant now = clock.instant();
        return !now.isBefore(expiresAt) && !now.isAfter(expiresAt.plus(properties.leeway()));
    }

    /**
     * Is this verified token due for a fresh one: {@link #isAboutToExpire} or {@link #isExpiredWithinLeeway}, i.e.
     * {@code exp - refresh-window <= now <= exp + leeway}. Only for a type with a refresh window.
     */
    public boolean refreshDue(TokenType type, Jwt jwt) {
        return properties.settings(type).refreshes() && (isAboutToExpire(type, jwt) || isExpiredWithinLeeway(jwt));
    }

    /**
     * @throws BadJwtException bad signature / algorithm, a failed decoder check (then a {@code JwtValidationException}),
     *                         or a token that is not of the {@code expected} type
     */
    public Jwt verify(TokenType expected, String token) {
        Jwt jwt = decoder.decode(token);
        JwtProperties.TypeSettings settings = properties.settings(expected);
        List<String> problems = new ArrayList<>();

        Object typ = jwt.getHeaders().get("typ");
        if (!(typ instanceof String t) || !expected.typ().equalsIgnoreCase(t)) {
            problems.add("typ is " + typ + ", expected " + expected.typ());
        }
        List<String> audience = jwt.getAudience();
        if (audience == null || audience.stream().noneMatch(settings.audience()::contains)) {
            problems.add("aud " + audience + " names none of " + settings.audience());
        }
        for (String name : settings.requiredClaims()) {
            if (jwt.getClaims().get(name) == null) {
                problems.add("claim '" + name + "' is missing");
            }
        }
        if (!problems.isEmpty()) {
            throw new BadJwtException("not a valid " + expected + " token: " + String.join("; ", problems));
        }
        return jwt;
    }
}
