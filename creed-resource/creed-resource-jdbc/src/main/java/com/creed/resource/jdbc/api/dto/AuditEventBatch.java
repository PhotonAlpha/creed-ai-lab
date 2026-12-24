package com.creed.resource.jdbc.api.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;

import java.util.List;

/** Body of {@code POST /audit-events}. */
public record AuditEventBatch(@NotEmpty @Size(max = 500) List<@Valid AuditEvent> events) {
}
