package com.creed.simple.web;

import org.springframework.util.StringUtils;

/**
 * Where the Camel REST API lives, derived from the servlet mapping ({@link #MAPPING}) - the one place the filters and the
 * metrics convention take their path from. They used to spell out {@code /camel/*} each: moving the mapping to
 * {@code /*} left them registered on a path nobody called any more, silently, with no cookie / header rules applied.
 *
 * <p>Every {@code <rest>} in this module sits under {@code /api}, so the prefix is {@code <mapping>/api/}
 * ({@code /*} -> {@code /api/}, {@code /camel/*} -> {@code /camel/api/}). Not the bare mapping: under {@code /*} that would
 * also catch the Spring MVC paths ({@link com.creed.simple.web.config.MvcForwardFilterConfiguration}). A
 * {@code <rest>} outside {@code /api} would be missed by all of them.
 */
public final class CamelPaths {

    /** For {@code @Value}; the default is camel-servlet-starter's own. */
    public static final String MAPPING = "${camel.servlet.mapping.context-path:/camel/*}";

    private CamelPaths() {
    }

    /** {@code /*} -> {@code /api/}: within the servlet context, no {@code server.servlet.context-path}. */
    public static String apiPrefix(String mapping) {
        String base = StringUtils.trimTrailingCharacter(mapping.trim(), '*');
        return StringUtils.trimTrailingCharacter(base, '/') + "/api/";
    }

    /** {@code /*} -> {@code /api/*}. */
    public static String apiPattern(String mapping) {
        return apiPrefix(mapping) + "*";
    }
}
