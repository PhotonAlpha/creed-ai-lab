package com.creed.resource.jdbc.api.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;

import java.util.List;

/** Body of {@code POST /audit-events/sent}. */
public record AuditEventIds(@NotEmpty @Size(max = 500) List<@NotBlank String> eventIds) {
}
