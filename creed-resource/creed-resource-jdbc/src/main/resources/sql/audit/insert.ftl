<#-- POST /audit-events: one event of a batch; an event_id that is already there is skipped (the caller retries) -->
INSERT INTO audit_event (event_id, occurred_at, service, instance, method, path, client_ip, forwarded_for, status,
                         duration_ms, trace_id, headers)
VALUES (:eventId, :occurredAt, :service, :instance, :method, :path, :clientIp, :forwardedFor, :status,
        :durationMs, :traceId, :headers)
ON CONFLICT DO NOTHING
