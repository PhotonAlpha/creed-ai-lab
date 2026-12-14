package com.creed.resource.jdbc.domain;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

/** order/by-id: an order with its customer. */
public record OrderDetail(long id, long customerId, String customerName, String customerEmail, String customerTier,
                          String status, BigDecimal amount, OffsetDateTime createdAt) {
}
