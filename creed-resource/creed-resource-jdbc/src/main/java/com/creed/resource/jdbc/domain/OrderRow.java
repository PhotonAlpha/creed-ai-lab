package com.creed.resource.jdbc.domain;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

/** A row of order/search. Columns map by name, snake_case to camelCase ({@code customer_name} → customerName). */
public record OrderRow(long id, long customerId, String customerName, String status, BigDecimal amount,
                       OffsetDateTime createdAt) {
}
