package com.creed.resource.security.jwt;

import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

import java.time.Clock;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Map;

/** {@link TokenType#ACCESS}: {@code typ: at+jwt}, {@code sub} = the user, {@code scope} space-separated (RFC 9068 §2.2.3). */
public class AccessTokenIssuer extends AbstractJwtIssuer {

    public AccessTokenIssuer(JwtEncoder encoder, JwtProperties properties, Clock clock) {
        super(TokenType.ACCESS, encoder, properties, clock);
    }

    public Jwt issue(String subject, Collection<String> scopes) {
        return issue(subject, scopes, Map.of());
    }

    /** @param extraClaims further claims ({@code client_id}, {@code roles} ...); cannot replace {@code sub} / {@code scope} */
    public Jwt issue(String subject, Collection<String> scopes, Map<String, Object> extraClaims) {
        Assert.hasText(subject, "subject is required");
        Assert.notEmpty(scopes, "at least one scope is required");
        String scope = String.join(" ", new LinkedHashSet<>(scopes.stream().filter(StringUtils::hasText).toList()));
        Assert.hasText(scope, "at least one non-blank scope is required");
        return issue(c -> {
            extraClaims.forEach(c::claim);
            c.subject(subject).claim("scope", scope);
        });
    }
}
