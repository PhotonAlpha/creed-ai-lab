package com.creed.resource.jdbc.sql;

import org.springframework.core.io.Resource;
import org.springframework.core.io.support.ResourcePatternResolver;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The one rule a SQL template must follow: a value is bound ({@code :name}), never interpolated.
 * {@code ${name}} would paste the value into the SQL text - SQL injection, and a new statement (no plan reuse) for
 * every value. So any interpolation is refused: {@code ${...}}, the legacy {@code #{...}}, and the square-bracket
 * {@code [=...]}. Identifiers that cannot be bound (a sort column, a GROUP BY) go through the
 * {@code <@column>} / {@code <@orderBy>} whitelists instead. Comments ({@code <#-- -->}) are not checked.
 */
public final class SqlTemplateLint {

    private static final Pattern COMMENT = Pattern.compile("<#--.*?-->", Pattern.DOTALL);
    private static final Pattern INTERPOLATION = Pattern.compile("\\$\\{|#\\{|\\[=");

    private SqlTemplateLint() {
    }

    /** @return one line per interpolation found ({@code order/search.ftl:12 ${...}}), empty when the source is clean */
    public static List<String> violations(String name, String source) {
        // blank the comments out, keeping their newlines, so the line numbers stay those of the file
        String code = COMMENT.matcher(source).replaceAll(m -> m.group().replaceAll("[^\n]", " "));
        List<String> found = new ArrayList<>();
        String[] lines = code.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            Matcher m = INTERPOLATION.matcher(lines[i]);
            if (m.find()) {
                found.add(name + ":" + (i + 1) + " " + lines[i].strip());
            }
        }
        return found;
    }

    /** Checks every {@code **}{@code /*.ftl} under {@code location}; throws listing all violations. */
    public static void check(ResourcePatternResolver resources, String location) {
        List<String> found = new ArrayList<>();
        try {
            for (Resource template : resources.getResources(location + "**/*.ftl")) {
                String source = template.getContentAsString(StandardCharsets.UTF_8);
                found.addAll(violations(String.valueOf(template.getFilename()), source));
            }
        } catch (IOException ex) {
            throw new SqlTemplateException("cannot read the SQL templates under " + location, ex);
        }
        if (!found.isEmpty()) {
            throw new SqlTemplateException("SQL templates must bind values as :name, not interpolate them:\n  "
                    + String.join("\n  ", found));
        }
    }
}
