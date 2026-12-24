<#-- POST /audit-events/sent -->
UPDATE audit_event
SET sent_at = CURRENT_TIMESTAMP
WHERE event_id IN (:eventIds)
  AND sent_at IS NULL
