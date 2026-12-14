package com.creed.resource.jdbc.domain;

import java.math.BigDecimal;

/** report/order-stats: one group (a status, or a customer tier). */
public record OrderStat(String groupKey, long orderCount, BigDecimal amount) {
}
