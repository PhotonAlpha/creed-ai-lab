package com.creed.resource.jdbc.api.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * One API request some application received. The caller masks credentials in {@code headers} before sending.
 *
 * @param eventId      the caller's id; a second insert with it is ignored
 * @param clientIp     the TCP peer - behind a proxy, the proxy
 * @param forwardedFor {@code X-Forwarded-For} as received: the client's claim plus what each proxy appended
 */
public record AuditEvent(
        @NotBlank @Size(max = 36) String eventId,
        @NotNull OffsetDateTime occurredAt,
        @NotBlank @Size(max = 100) String service,
        @Size(max = 255) String instance,
        @NotBlank @Size(max = 20) String method,
        @NotBlank String path,
        @Size(max = 64) String clientIp,
        String forwardedFor,
        int status,
        long durationMs,
        @Size(max = 64) String traceId,
        @NotNull Map<String, List<String>> headers) {
}
