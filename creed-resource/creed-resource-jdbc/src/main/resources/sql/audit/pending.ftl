<#-- GET /audit-events/pending: oldest first -->
SELECT event_id, occurred_at, service, instance, method, path, client_ip, forwarded_for, status, duration_ms,
       trace_id, headers
FROM audit_event
WHERE sent_at IS NULL
ORDER BY id
LIMIT :limit
