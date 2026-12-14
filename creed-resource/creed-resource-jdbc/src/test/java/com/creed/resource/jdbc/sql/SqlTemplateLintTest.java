package com.creed.resource.jdbc.sql;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SqlTemplateLintTest {

    @Test
    void everyShippedTemplateBindsInsteadOfInterpolating() {
        // the build-time half of the check SqlTemplateConfiguration also runs at startup
        assertThatCode(() -> SqlTemplateLint.check(new PathMatchingResourcePatternResolver(), "classpath:/sql/"))
                .doesNotThrowAnyException();
    }

    @Test
    void everyInterpolationSyntaxIsReportedWithItsLine() {
        String source = """
                SELECT * FROM orders
                WHERE status = '${status}'
                  AND id = #{id}
                  AND name = [=name]
                """;
        assertThat(SqlTemplateLint.violations("bad.ftl", source)).containsExactly(
                "bad.ftl:2 WHERE status = '${status}'",
                "bad.ftl:3 AND id = #{id}",
                "bad.ftl:4 AND name = [=name]");
    }

    @Test
    void commentsAreNotChecked() {
        String source = """
                <#-- never write ${status} here,
                     bind it: :status -->
                SELECT * FROM orders WHERE status = :status
                """;
        assertThat(SqlTemplateLint.violations("ok.ftl", source)).isEmpty();
    }

    @Test
    void checkFailsListingTheOffenders() {
        assertThatThrownBy(() -> SqlTemplateLint.check(new PathMatchingResourcePatternResolver(), "classpath:/lint-bad/"))
                .isInstanceOf(SqlTemplateException.class)
                .hasMessageContaining("interpolating.ftl:2");
    }
}
