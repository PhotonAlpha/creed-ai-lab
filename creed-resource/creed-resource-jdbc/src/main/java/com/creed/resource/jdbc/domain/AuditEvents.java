package com.creed.resource.jdbc.domain;

import com.creed.resource.jdbc.api.dto.AuditEvent;
import com.creed.resource.jdbc.sql.RenderedSql;
import com.creed.resource.jdbc.sql.SqlTemplates;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * The module's only writes: they go through {@code auditWriteDataSource}, everything else stays on the read-only pool.
 * No transaction around a batch: a half-inserted one is repeated by the caller, and known event ids are skipped.
 */
@Repository
public class AuditEvents {

    private static final TypeReference<Map<String, List<String>>> HEADERS = new TypeReference<>() {
    };

    private final SqlTemplates templates;
    private final JdbcClient reader;
    private final NamedParameterJdbcTemplate writer;
    private final JsonMapper json;

    public AuditEvents(SqlTemplates templates, JdbcClient reader,
                       @Qualifier("auditWriteDataSource") DataSource writeDataSource, JsonMapper json) {
        this.templates = templates;
        this.reader = reader;
        this.writer = new NamedParameterJdbcTemplate(writeDataSource);
        this.writer.getJdbcTemplate().setQueryTimeout(10);
        this.json = json;
    }

    public int insert(List<AuditEvent> events) {
        MapSqlParameterSource[] rows = events.stream().map(this::parameters).toArray(MapSqlParameterSource[]::new);
        return Arrays.stream(writer.batchUpdate(templates.render("audit/insert", Map.of()).sql(), rows)).sum();
    }

    public List<AuditEvent> pending(int limit) {
        RenderedSql sql = templates.render("audit/pending", Map.of("limit", limit));
        return reader.sql(sql.sql()).params(sql.params()).query(Row.class).list().stream().map(this::event).toList();
    }

    public int markSent(List<String> eventIds) {
        RenderedSql sql = templates.render("audit/mark-sent", Map.of("eventIds", eventIds));
        return writer.update(sql.sql(), sql.params());
    }

    private MapSqlParameterSource parameters(AuditEvent e) {
        return new MapSqlParameterSource()
                .addValue("eventId", e.eventId()).addValue("occurredAt", e.occurredAt())
                .addValue("service", e.service()).addValue("instance", e.instance())
                .addValue("method", e.method()).addValue("path", e.path())
                .addValue("clientIp", e.clientIp()).addValue("forwardedFor", e.forwardedFor())
                .addValue("status", e.status()).addValue("durationMs", e.durationMs())
                .addValue("traceId", e.traceId()).addValue("headers", json.writeValueAsString(e.headers()));
    }

    private AuditEvent event(Row r) {
        return new AuditEvent(r.eventId(), r.occurredAt(), r.service(), r.instance(), r.method(), r.path(), r.clientIp(),
                r.forwardedFor(), r.status(), r.durationMs(), r.traceId(), json.readValue(r.headers(), HEADERS));
    }

    record Row(String eventId, OffsetDateTime occurredAt, String service, String instance, String method, String path,
               String clientIp, String forwardedFor, int status, long durationMs, String traceId, String headers) {
    }
}
