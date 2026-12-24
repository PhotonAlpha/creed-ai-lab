package com.creed.simple.audit;

import java.util.List;
import java.util.Map;

/**
 * One received API request, as stored by creed-resource-jdbc ({@code POST /audit-events}) and handed to the downstream.
 *
 * @param occurredAt   ISO-8601 with offset
 * @param clientIp     the TCP peer: behind httpd / the OpenShift router, that proxy
 * @param forwardedFor {@code X-Forwarded-For} as received. The client can write anything into its first entries
 * @param headers      as received, credentials masked
 */
public record AuditEvent(String eventId, String occurredAt, String service, String instance, String method, String path,
                         String clientIp, String forwardedFor, int status, long durationMs, String traceId,
                         Map<String, List<String>> headers) {
}
