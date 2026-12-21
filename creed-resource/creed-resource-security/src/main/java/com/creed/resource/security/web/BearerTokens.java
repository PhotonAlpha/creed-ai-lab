package com.creed.resource.security.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.util.StringUtils;

import java.time.Duration;

/**
 * {@code Authorization: Bearer <token>} (RFC 6750 §2.1) - the only place a token is read from; never a query param.
 * A refreshed token goes back in {@value #REFRESHED_HEADER} / {@value #REFRESHED_EXPIRES_HEADER}.
 */
@Slf4j
public final class BearerTokens {

    /** The fresh access token of a sliding refresh; the client swaps it in for its next request. */
    public static final String REFRESHED_HEADER = "X-Refreshed-Access-Token";
    /** Its lifetime in seconds ({@code exp - iat}, i.e. the type's ttl), so the client needs no JWT parsing. */
    public static final String REFRESHED_EXPIRES_HEADER = "X-Refreshed-Access-Token-Expires-In";

    private static final String PREFIX = "bearer ";

    private BearerTokens() {
    }

    /** @return the token, {@code ""} for a Bearer header with nothing after it, {@code null} without a Bearer header */
    public static String resolve(HttpServletRequest request) {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header == null || !header.regionMatches(true, 0, PREFIX, 0, PREFIX.length())) {
            // "Bearer" alone (no space) is a Bearer header too, just an empty one
            return header != null && header.trim().equalsIgnoreCase("bearer") ? "" : null;
        }
        return header.substring(PREFIX.length()).trim();
    }

    /** CSRF exemption: a browser never adds this header by itself, so a request carrying it was not forged. */
    public static boolean present(HttpServletRequest request) {
        return StringUtils.hasText(resolve(request));
    }

    /**
     * Hands {@code token} to the client in {@value #REFRESHED_HEADER} / {@value #REFRESHED_EXPIRES_HEADER}
     * (replacing any earlier value). Call it before the body is written: on a committed response the container drops
     * new headers without a word, so this checks and says so.
     *
     * @return {@code false} when the response was already committed and nothing was set
     */
    public static boolean writeRefreshed(HttpServletResponse response, Jwt token) {
        if (response.isCommitted()) {
            log.warn("response already committed, refreshed access token not sent: jti={}", token.getId());
            return false;
        }
        response.setHeader(REFRESHED_HEADER, token.getTokenValue());
        if (token.getIssuedAt() != null && token.getExpiresAt() != null) {
            response.setHeader(REFRESHED_EXPIRES_HEADER,
                    String.valueOf(Duration.between(token.getIssuedAt(), token.getExpiresAt()).toSeconds()));
        }
        return true;
    }
}
