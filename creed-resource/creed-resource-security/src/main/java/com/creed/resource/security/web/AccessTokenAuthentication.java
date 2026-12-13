package com.creed.resource.security.web;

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

    private final Jwt token;

    public AccessTokenAuthentication(Jwt token) {
        super(authorities(token));
        this.token = token;
        setAuthenticated(true);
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
