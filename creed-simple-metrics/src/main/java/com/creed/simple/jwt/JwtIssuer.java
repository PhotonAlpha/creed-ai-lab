package com.creed.simple.jwt;

import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;

import java.util.function.Consumer;

/**
 * Issues the tokens of one {@link TokenType}. One implementation per type ({@link AccessTokenIssuer},
 * {@link ServiceTokenIssuer}), all on {@link AbstractJwtIssuer}: standard claims, checks and signing are shared, the
 * type's own claims are typed parameters of the implementation's methods.
 *
 * <p>Inject the implementation, not this interface - there is one bean per type, so the interface alone is ambiguous.
 * Inject {@code List<JwtIssuer>} to go over all of them.
 */
public interface JwtIssuer {

    TokenType type();

    /**
     * The generic form: standard claims first, then {@code claims} (which may override them within the type's rules).
     * Prefer the implementation's typed methods; this one only finds a missing required claim at run time.
     *
     * @throws IllegalArgumentException another {@code iss}, {@code exp} past {@code iat + ttl}, a required claim missing
     */
    Jwt issue(Consumer<JwtClaimsSet.Builder> claims);
}
