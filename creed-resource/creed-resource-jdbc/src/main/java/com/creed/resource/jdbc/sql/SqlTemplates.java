package com.creed.resource.jdbc.sql;

import freemarker.template.Configuration;
import freemarker.template.Template;
import freemarker.template.TemplateException;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.StringWriter;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Renders {@code sql/<name>.ftl} into a {@link RenderedSql}.
 *
 * <p>One map is both the template's data model and the bind parameters: the template asks {@code <#if status??>}
 * to decide the SQL's shape, and writes {@code :status} where the value goes - the JDBC driver binds it. A
 * parameter the rendered SQL does not use is harmless ({@code NamedParameterJdbcTemplate} ignores it); a
 * {@code null} value counts as absent ({@code ??} is false).
 */
@Slf4j
public class SqlTemplates {

    private final Configuration freemarker;

    public SqlTemplates(Configuration freemarker) {
        this.freemarker = freemarker;
    }

    public RenderedSql render(String name, Map<String, ?> params) {
        Map<String, Object> model = new HashMap<>(params);
        StringWriter out = new StringWriter();
        try {
            Template template = freemarker.getTemplate(name + ".ftl");
            template.process(model, out);
        } catch (IOException ex) {
            throw new SqlTemplateException("SQL template " + name + ".ftl cannot be loaded: " + ex.getMessage(), ex);
        } catch (TemplateException ex) {
            throw new SqlTemplateException("SQL template " + name + ".ftl failed: " + ex.getMessage(), ex);
        }
        String sql = tidy(out.toString());
        if (log.isDebugEnabled()) {
            // names only at DEBUG: the values are user input, possibly personal data
            log.debug("sql [{}] params={}\n{}", name, model.keySet(), sql);
        }
        log.trace("sql [{}] values={}", name, model);
        return new RenderedSql(name, sql, Collections.unmodifiableMap(model));
    }

    /**
     * Drops the blank lines and indentation that {@code <#if>} branches leave behind. Only whitespace at the start or
     * end of a line goes - never inside one, so a string literal is untouched unless it spans lines.
     */
    static String tidy(String sql) {
        return sql.lines().map(String::strip).filter(line -> !line.isEmpty()).collect(Collectors.joining("\n"));
    }
}
