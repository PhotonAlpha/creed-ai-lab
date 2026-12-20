package com.creed.resource.security.web;

import lombok.AccessLevel;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.util.StringUtils;

import java.util.Arrays;
import java.util.Collection;
import java.util.List;

/**
 * A request authenticated by a verified access token: name = {@code sub}, authorities = {@code SCOPE_<scope>} per
 * entry of the space-separated {@code scope} claim (the convention {@code hasAuthority("SCOPE_notes.read")} and
 * {@code management.endpoint.health.roles} are written against).
 */
@Getter
@EqualsAndHashCode(callSuper = true)
public class AccessTokenAuthentication extends AbstractAuthenticationToken {

    public static final String SCOPE_PREFIX = "SCOPE_";

    /** The token this request was authenticated with: authorities, name and audit (its {@code jti}) come from it. */
    private final Jwt token;

    /** The fresh token {@link AccessTokenAuthenticationFilter} issued for this request, {@code null} if none was due. */
    @Getter(AccessLevel.NONE)
    private final Jwt refreshed;

    public AccessTokenAuthentication(Jwt token) {
        this(token, null);
    }

    /**
     * @param refreshed the token issued in this request's sliding refresh, or {@code null}. Same claims as
     *                  {@code token} apart from iat / nbf / exp / jti, so the authorities are {@code token}'s.
     */
    public AccessTokenAuthentication(Jwt token, Jwt refreshed) {
        super(authorities(token));
        this.token = token;
        this.refreshed = refreshed;
        setAuthenticated(true);
    }

    /**
     * The token to send downstream: the refreshed one if this request issued it, else the one it came with. A long
     * request or a task it hands off can outlive the incoming token ({@code refresh-window} + leeway); the fresh one
     * has a whole ttl left. Read by {@link com.creed.resource.security.client.BearerRelayInterceptor}.
     */
    public Jwt currentToken() {
        return refreshed != null ? refreshed : token;
    }

    /** The token value: {@code getCredentials()} is what {@code eraseCredentials} and loggers may touch - keep it the Jwt. */
    @Override
    public Object getCredentials() {
        return getToken();
    }

    @Override
    public Object getPrincipal() {
        return token.getSubject();
    }

    @Override
    public String getName() {
        return token.getSubject();
    }

    static Collection<GrantedAuthority> authorities(Jwt token) {
        String scope = token.getClaimAsString("scope");
        if (!StringUtils.hasText(scope)) {
            return List.of();
        }
        return Arrays.stream(scope.trim().split("\\s+"))
                .<GrantedAuthority>map(s -> new SimpleGrantedAuthority(SCOPE_PREFIX + s))
                .toList();
    }
}
