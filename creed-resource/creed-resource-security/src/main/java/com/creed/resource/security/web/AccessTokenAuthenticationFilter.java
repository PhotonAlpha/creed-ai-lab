package com.creed.resource.security.web;

import com.creed.resource.security.jwt.JwtRefresher;
import com.creed.resource.security.jwt.JwtVerifier;
import com.creed.resource.security.jwt.TokenType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextHolderStrategy;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Duration;

/**
 * Authenticates {@code Authorization: Bearer <access token>} - the job spring-security-oauth2-resource-server's
 * {@code BearerTokenAuthenticationFilter} would do, on plain Spring Security:
 * <ul>
 *   <li>no Bearer header → pass through unauthenticated; the URL rules decide (an open endpoint works, a protected
 *       one ends in the entry point's 401);</li>
 *   <li>a token → {@link JwtVerifier#verify} as ACCESS. Bad → 401 {@code invalid_token} right here, the chain stops
 *       (a bad token is never treated as "anonymous");</li>
 *   <li>good → {@link AccessTokenAuthentication} in the security context (this request only: stateless, nothing is
 *       saved to a session), and - sliding expiry - when the token is due ({@code exp - refresh-window <= now <= exp
 *       + leeway}) a fresh one in {@value #HEADER} / {@value #EXPIRES_HEADER}, and in the Authentication
 *       ({@link AccessTokenAuthentication#currentToken()}) for downstream calls of this same request.</li>
 * </ul>
 * The refresh headers are set before the rest of the chain: once the controller writes the body the response may be
 * committed and a later header is dropped. So a request that then fails authorization (403) still hands out the fresh
 * token - its identity was valid, only this request was not allowed.
 *
 * <p>Not a {@code @Bean}: Boot would also register a bean {@code Filter} in the servlet container, outside the
 * security chain.
 */
@Slf4j
public class AccessTokenAuthenticationFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-Refreshed-Access-Token";
    public static final String EXPIRES_HEADER = "X-Refreshed-Access-Token-Expires-In";

    private final JwtVerifier verifier;
    private final JwtRefresher refresher;
    private final AuthenticationEntryPoint entryPoint;
    private final SecurityContextHolderStrategy contexts = SecurityContextHolder.getContextHolderStrategy();

    public AccessTokenAuthenticationFilter(JwtVerifier verifier, JwtRefresher refresher,
                                           AuthenticationEntryPoint entryPoint) {
        this.verifier = verifier;
        this.refresher = refresher;
        this.entryPoint = entryPoint;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String token = BearerTokens.resolve(request);
        if (token == null) {
            chain.doFilter(request, response);
            return;
        }
        Jwt jwt;
        try {
            if (token.isEmpty()) {
                throw new JwtException("empty bearer token");
            }
            jwt = verifier.verify(TokenType.ACCESS, token);
        } catch (JwtException ex) {
            contexts.clearContext();
            log.debug("bearer token refused: {}", ex.getMessage());
            entryPoint.commence(request, response, new InvalidAccessTokenException(ex.getMessage(), ex));
            return;
        }

        // Refresh first: the fresh token goes into the Authentication too, so a downstream call made while this
        // request runs relays it (AccessTokenAuthentication#currentToken), not the one about to expire.
        Jwt fresh = refresher.refreshIfDue(TokenType.ACCESS, jwt).orElse(null);

        SecurityContext context = contexts.createEmptyContext();
        context.setAuthentication(new AccessTokenAuthentication(jwt, fresh));
        contexts.setContext(context);

        if (fresh != null) {
            response.setHeader(HEADER, fresh.getTokenValue());
            response.setHeader(EXPIRES_HEADER,
                    String.valueOf(Duration.between(fresh.getIssuedAt(), fresh.getExpiresAt()).toSeconds()));
            log.debug("access token refreshed: sub={} old jti={} new jti={}", jwt.getSubject(), jwt.getId(),
                    fresh.getId());
        }
        chain.doFilter(request, response);
    }
}
