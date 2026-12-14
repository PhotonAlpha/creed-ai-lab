package com.creed.resource.jdbc.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Where the SQL templates live and how often FreeMarker looks for a changed one.
 *
 * @param location             a Spring resource location ending in {@code /}: {@code classpath:/sql/} in the jar,
 *                             {@code file:.../src/main/resources/sql/} in the {@code dev} profile
 * @param templateUpdateDelay  how long a loaded template is trusted before its source is checked again. {@code null}
 *                             (the default) = never - a template is parsed once and cached for the life of the
 *                             process; {@code 0s} in {@code dev} = every render
 */
@ConfigurationProperties("creed.jdbc.sql")
public record SqlTemplateProperties(String location, Duration templateUpdateDelay) {

    public SqlTemplateProperties {
        if (location == null || location.isBlank()) {
            location = "classpath:/sql/";
        }
        if (!location.endsWith("/")) {
            location = location + "/";
        }
    }
}
