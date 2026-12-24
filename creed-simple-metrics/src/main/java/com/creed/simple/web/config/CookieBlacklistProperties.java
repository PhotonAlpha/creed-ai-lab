package com.creed.simple.web.config;

import com.creed.simple.web.filter.CookieBlacklist;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.List;

/**
 * {@code creed.cookie-blacklist.*} - which cookie names are kept away from the Camel REST API (both ways) and cleared in
 * the browser. See {@link CookieBlacklist} and {@code CookieSanitizingFilter}.
 *
 * @param enabled                off (default): only the RFC 6265 check runs
 * @param names                  blocked names, globs ({@code *} any run, {@code ?} one character)
 * @param ignoreCase             match names case-insensitively (default; RFC 6265 names are case-sensitive, {@code false}
 *                               matches exactly)
 * @param expireInBrowser        send an expiring {@code Set-Cookie} for every blocked cookie a request carries
 * @param expirePaths            paths to expire on; the context path is always added
 * @param expireDomains          domains to expire on as well, besides host-only
 * @param maxExpiriesPerResponse at most this many expiry {@code Set-Cookie}s per response; the rest go out with later
 *                               requests
 * @param maxResponseHeaders     the most headers a response may carry in all (the proxy's limit): the expiries only
 *                               take what the response leaves free
 * @param reservedHeaders        headers the container adds only at commit (Content-Type, Content-Length /
 *                               Transfer-Encoding, Date, Connection, Keep-Alive), kept free on top
 */
@ConfigurationProperties("creed.cookie-blacklist")
public record CookieBlacklistProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue List<String> names,
        @DefaultValue("true") boolean ignoreCase,
        @DefaultValue("true") boolean expireInBrowser,
        @DefaultValue("/") List<String> expirePaths,
        @DefaultValue List<String> expireDomains,
        @DefaultValue("" + CookieBlacklist.DEFAULT_MAX_EXPIRIES) int maxExpiriesPerResponse,
        @DefaultValue("" + CookieBlacklist.DEFAULT_MAX_RESPONSE_HEADERS) int maxResponseHeaders,
        @DefaultValue("" + CookieBlacklist.DEFAULT_RESERVED_HEADERS) int reservedHeaders) {

    public CookieBlacklist toBlacklist() {
        return new CookieBlacklist(enabled, names, ignoreCase, expireInBrowser, expirePaths, expireDomains,
                new CookieBlacklist.Limits(maxExpiriesPerResponse, maxResponseHeaders, reservedHeaders));
    }
}
