package com.creed.resource.security.web;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.util.StringUtils;

/** {@code Authorization: Bearer <token>} (RFC 6750 §2.1) - the only place a token is read from; never a query param. */
public final class BearerTokens {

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
}
