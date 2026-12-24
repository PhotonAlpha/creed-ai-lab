package com.creed.resource.jdbc.api;

import com.creed.resource.jdbc.api.dto.AuditEvent;
import com.creed.resource.jdbc.api.dto.AuditEventBatch;
import com.creed.resource.jdbc.api.dto.AuditEventIds;
import com.creed.resource.jdbc.domain.AuditEvents;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * Audit events: applications store them here, one job reads the unsent ones, hands them to the downstream audit system
 * and reports them sent. Every call may be repeated: inserts skip a known event id, marking sent twice changes nothing.
 */
@RestController
@RequestMapping("/audit-events")
@RequiredArgsConstructor
public class AuditEventController {

    private static final int MAX_LIMIT = 500;

    private final AuditEvents events;

    /** {@code {"inserted": n}} - fewer than sent = the others were there already. */
    @PostMapping
    public Map<String, Integer> insert(@Valid @RequestBody AuditEventBatch batch) {
        return Map.of("inserted", events.insert(batch.events()));
    }

    @GetMapping("/pending")
    public List<AuditEvent> pending(@RequestParam(defaultValue = "100") int limit) {
        return events.pending(Math.clamp(limit, 1, MAX_LIMIT));
    }

    @PostMapping("/sent")
    public Map<String, Integer> markSent(@Valid @RequestBody AuditEventIds ids) {
        return Map.of("marked", events.markSent(ids.eventIds()));
    }
}
