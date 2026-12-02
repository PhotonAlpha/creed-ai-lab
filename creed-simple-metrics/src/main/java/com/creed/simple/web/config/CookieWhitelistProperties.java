package com.creed.simple.web.config;

import com.creed.simple.web.filter.CookieWhitelist;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.List;

/**
 * {@code creed.cookie-whitelist.*} - which cookie names reach {@code /camel/*} and leave it, and how the others are
 * cleared in the browser. See {@link CookieWhitelist} and {@code CookieSanitizingFilter}.
 *
 * @param enabled         off (default): only the RFC 6265 check runs
 * @param names           allowed names, globs ({@code *} any run, {@code ?} one character)
 * @param ignoreCase      match names case-insensitively (default; RFC 6265 names are case-sensitive, {@code false} matches
 *                        exactly)
 * @param expireInBrowser send an expiring {@code Set-Cookie} for every non-whitelisted cookie a request carries
 * @param expirePaths     paths to expire on; the context path is always added
 * @param expireDomains   domains to expire on as well, besides host-only
 */
@ConfigurationProperties("creed.cookie-whitelist")
public record CookieWhitelistProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue List<String> names,
        @DefaultValue("true") boolean ignoreCase,
        @DefaultValue("true") boolean expireInBrowser,
        @DefaultValue("/") List<String> expirePaths,
        @DefaultValue List<String> expireDomains) {

    public CookieWhitelist toWhitelist() {
        return new CookieWhitelist(enabled, names, ignoreCase, expireInBrowser, expirePaths, expireDomains);
    }
}
