package com.creed.resource.security.api.dto;

import java.time.Instant;
import java.util.List;

/**
 * Who the bearer token says the caller is, and where the token stands on its expiry line.
 *
 * @param aboutToExpire       {@code exp - refresh-window <= now < exp}
 * @param expiredWithinLeeway {@code exp <= now <= exp + leeway} - still accepted
 */
public record MeResponse(
        String subject,
        List<String> authorities,
        String tokenId,
        Instant issuedAt,
        Instant expiresAt,
        boolean aboutToExpire,
        boolean expiredWithinLeeway) {
}
