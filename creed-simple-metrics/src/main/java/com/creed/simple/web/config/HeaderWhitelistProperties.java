package com.creed.simple.web.config;

import com.creed.simple.web.filter.HeaderWhitelist;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.List;

/**
 * {@code creed.header-whitelist.*} - which request headers business code on the Camel REST API may see, and which
 * response headers may leave. See {@link HeaderWhitelist} and {@code HeaderWhitelistFilter}.
 *
 * @param enabled  off (default): nothing is filtered
 * @param request  request header names, globs, case-insensitive
 * @param response response header names, globs, case-insensitive
 */
@ConfigurationProperties("creed.header-whitelist")
public record HeaderWhitelistProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue List<String> request,
        @DefaultValue List<String> response) {

    public HeaderWhitelist toWhitelist() {
        return new HeaderWhitelist(enabled, request, response);
    }
}
