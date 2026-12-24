package com.creed.simple.audit;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.List;

/**
 * The scheduled job ({@code audit-sync} in camel/scheduled-routes.xml): hands the stored, unsent events to the downstream,
 * oldest first. Any failure ends the run; what was not marked sent is pending again at the next one.
 *
 * <p>At least once, not exactly once: sent but not yet marked (a crash, the store away, a leader change) is sent again.
 * The downstream must ignore an {@code eventId} it already has.
 */
@Slf4j
@RequiredArgsConstructor
public class AuditEventSync {

    private final AuditEventClient client;
    private final AuditEventProperties.Sync settings;

    /** Called by the route; the number of events handed over. */
    public int run() {
        int sent = 0;
        for (int i = 0; i < settings.maxBatches(); i++) {
            List<AuditEvent> events = client.pending(settings.batchSize());
            if (events.isEmpty()) {
                return sent;
            }
            client.sendDownstream(events);
            client.markSent(events.stream().map(AuditEvent::eventId).toList());
            sent += events.size();
        }
        log.warn("audit sync: still events pending after {} batches, the next run continues", settings.maxBatches());
        return sent;
    }
}
