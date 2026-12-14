package com.creed.resource.jdbc.domain;

import com.creed.resource.jdbc.sql.RenderedSql;
import com.creed.resource.jdbc.sql.SqlTemplates;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Each method = one template under {@code sql/}. Render, then hand the SQL and the same map to {@link JdbcClient}
 * (named parameters; rows to records by column name). No SQL text in Java.
 */
@Repository
@RequiredArgsConstructor
public class OrderQueries {

    private final SqlTemplates templates;
    private final JdbcClient jdbc;

    public List<OrderRow> search(Map<String, ?> params) {
        return statement("order/search", params).query(OrderRow.class).list();
    }

    public long count(Map<String, ?> params) {
        return statement("order/count", params).query(Long.class).single();
    }

    public Optional<OrderDetail> findById(long id) {
        return statement("order/by-id", Map.of("id", id)).query(OrderDetail.class).optional();
    }

    public List<OrderStat> stats(Map<String, ?> params) {
        return statement("report/order-stats", params).query(OrderStat.class).list();
    }

    private JdbcClient.StatementSpec statement(String template, Map<String, ?> params) {
        RenderedSql rendered = templates.render(template, params);
        return jdbc.sql(rendered.sql()).params(rendered.params());
    }
}
