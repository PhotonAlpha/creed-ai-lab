package com.creed.resource.jdbc.api.dto;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.format.annotation.DateTimeFormat;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * {@code GET /orders} query parameters, all optional. Validated here, before any SQL: {@code sort} and
 * {@code direction} are also whitelisted by the template ({@code <@orderBy>}), but a bad value should be a 400 that
 * names the parameter, not a template error.
 *
 * @param customer part of the customer's name, case-insensitive; {@code %} and {@code _} match literally
 * @param ids      {@code ids=1&ids=2} or {@code ids=1,2}
 * @param from     inclusive, ISO-8601 with offset ({@code 2026-12-01T00:00:00Z})
 * @param to       exclusive
 * @param sort     {@code id} / {@code created} (default) / {@code amount}
 */
public record OrderSearchRequest(
        @Pattern(regexp = "NEW|PAID|SHIPPED|CANCELLED") String status,
        @Size(max = 100) String customer,
        @Size(max = 100) List<Long> ids,
        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime from,
        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime to,
        @DecimalMin("0") BigDecimal minAmount,
        @Pattern(regexp = "id|created|amount") String sort,
        @Pattern(regexp = "(?i)asc|desc") String direction,
        @Min(0) @Max(10_000) Integer page,
        @Min(1) @Max(200) Integer size) {

    public int pageOrDefault() {
        return page == null ? 0 : page;
    }

    public int sizeOrDefault() {
        return size == null ? 20 : size;
    }
}
