package com.creed.resource.jdbc.sql;

import com.creed.resource.jdbc.config.SqlTemplateConfiguration;
import com.creed.resource.jdbc.config.SqlTemplateProperties;
import freemarker.template.Configuration;
import freemarker.template.Template;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;

import java.io.StringReader;
import java.io.StringWriter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The shipped templates rendered with the module's real FreeMarker configuration - no Spring context, no database. */
class SqlTemplatesTest {

    final Configuration freemarker = new SqlTemplateConfiguration()
            .sqlFreemarker(new SqlTemplateProperties(null, null), new DefaultResourceLoader());
    final SqlTemplates templates = new SqlTemplates(freemarker);

    @Test
    void noFilterMeansNoWhere() {
        RenderedSql sql = templates.render("order/count", Map.of());
        assertThat(sql.sql()).isEqualTo("""
                SELECT COUNT(*)
                FROM orders o
                JOIN customer c ON c.id = o.customer_id""");
    }

    @Test
    void eachPresentParameterAddsItsConditionAndTheFirstLosesItsAnd() {
        Map<String, Object> params = new HashMap<>();
        params.put("status", "PAID");
        params.put("ids", List.of(1L, 2L));
        params.put("sort", "amount");
        params.put("direction", "desc");
        params.put("limit", 20);
        params.put("offset", 40);

        RenderedSql sql = templates.render("order/search", params);

        assertThat(sql.sql()).isEqualTo("""
                SELECT o.id, o.customer_id, c.name AS customer_name, o.status, o.amount, o.created_at
                FROM orders o
                JOIN customer c ON c.id = o.customer_id
                WHERE o.status = :status
                AND o.id IN (:ids)
                ORDER BY o.amount DESC, o.id
                LIMIT :limit OFFSET :offset""");
        // the values never reach the text - only the map that is bound
        assertThat(sql.sql()).doesNotContain("PAID");
        assertThat(sql.params()).containsEntry("status", "PAID");
    }

    @Test
    void sortDefaultsWhenAbsent() {
        RenderedSql sql = templates.render("order/search", Map.of("limit", 20, "offset", 0));
        assertThat(sql.sql()).contains("ORDER BY o.created_at ASC, o.id");
    }

    @Test
    void anUnknownSortKeyIsAnErrorNotAFallback() {
        assertThatThrownBy(() -> templates.render("order/search",
                Map.of("sort", "o.id; DROP TABLE orders", "limit", 20, "offset", 0)))
                .isInstanceOf(SqlTemplateException.class)
                .hasMessageContaining("order/search.ftl")
                .hasMessageContaining("is not one of [id, created, amount]");
    }

    @Test
    void aDirectionOtherThanAscOrDescIsRefused() {
        assertThatThrownBy(() -> templates.render("order/search",
                Map.of("direction", "desc; --", "limit", 20, "offset", 0)))
                .isInstanceOf(SqlTemplateException.class)
                .hasMessageContaining("is not asc / desc");
    }

    @Test
    void groupByPicksTheTemplatesOwnColumn() {
        RenderedSql sql = templates.render("report/order-stats", Map.of("groupBy", "TIER", "excludeCancelled", true));
        assertThat(sql.sql()).isEqualTo("""
                SELECT c.tier AS group_key,
                COUNT(*) AS order_count,
                SUM(o.amount) AS amount
                FROM orders o
                JOIN customer c ON c.id = o.customer_id
                WHERE o.status <> 'CANCELLED'
                GROUP BY c.tier
                ORDER BY group_key""");
    }

    @Test
    void aWhitelistMappingToAnythingButAColumnIsRefused() throws Exception {
        Template template = new Template("inline",
                new StringReader("ORDER BY <@orderBy of=\"x\" from={\"x\": \"id; DROP TABLE t\"}/>"), freemarker);
        assertThatThrownBy(() -> template.process(Map.of(), new StringWriter()))
                .hasMessageContaining("not a plain [table.]column");
    }

    @Test
    void aTemplateCannotInstantiateClasses() throws Exception {
        Template template = new Template("inline",
                new StringReader("<#assign ex = \"freemarker.template.utility.Execute\"?new()>${ex(\"id\")}"), freemarker);
        assertThatThrownBy(() -> template.process(Map.of(), new StringWriter()))
                .hasMessageContaining("Instantiating freemarker.template.utility.Execute is not allowed");
    }

    @Test
    void likeEscapesWildcards() {
        assertThat(SqlLike.contains(" 100% ")).isEqualTo("%100\\%%");
        assertThat(SqlLike.contains("snake_")).isEqualTo("%snake\\_%");
        assertThat(SqlLike.contains("a\\b")).isEqualTo("%a\\\\b%");
        assertThat(SqlLike.contains("  ")).isNull();
    }
}
