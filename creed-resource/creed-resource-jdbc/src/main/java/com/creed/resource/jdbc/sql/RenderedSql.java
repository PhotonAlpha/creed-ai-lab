package com.creed.resource.jdbc.sql;

import java.util.Map;

/**
 * A rendered template: SQL text with {@code :name} placeholders, and the values to bind to them.
 *
 * @param template the template name, for logs and errors ({@code order/search})
 */
public record RenderedSql(String template, String sql, Map<String, Object> params) {
}
