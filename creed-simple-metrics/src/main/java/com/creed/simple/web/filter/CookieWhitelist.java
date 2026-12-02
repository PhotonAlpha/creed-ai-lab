package com.creed.simple.web.filter;

import java.util.Collection;
import java.util.List;

/**
 * The cookie names {@link CookieSanitizingFilter} lets through, and how it clears the others in the browser.
 *
 * <p>Patterns are globs: {@code *} = any run of characters (none included), {@code ?} = exactly one, everything else
 * literal ({@code .}, {@code -}, {@code [} included). Case-insensitive by default ({@code creed.cookie-whitelist.ignore-case},
 * asked for 2026-12-02), although RFC 6265 cookie names are case-sensitive ({@code stickyId} and {@code stickyid} are two
 * cookies to a browser): {@code ignoreCase = false} matches exactly.
 *
 * <p>{@link #disabled()} lets every name through and expires nothing: the filter then only does its RFC 6265 check.
 *
 * <p>{@link #SESSION_COOKIE} is always let through, listed or not: the session cookie is the container's (Tomcat
 * creates, renews and expires it), so it is neither stripped, expired in the browser nor dropped from the response.
 */
public final class CookieWhitelist {

    /** Never filtered (2026-12-02, asked for). Spring Boot's default {@code server.servlet.session.cookie.name}. */
    public static final String SESSION_COOKIE = "JSESSIONID";

    private static final CookieWhitelist DISABLED = new CookieWhitelist(false, List.of(), true, false, List.of(), List.of());

    private final boolean enabled;
    private final NamePatterns names;
    private final boolean ignoreCase;
    private final boolean expireInBrowser;
    private final List<String> expirePaths;
    private final List<String> expireDomains;

    /**
     * @param enabled         off: no whitelist at all
     * @param names           the allowed names, as globs
     * @param ignoreCase      match names case-insensitively
     * @param expireInBrowser answer every non-whitelisted inbound cookie with an expiring {@code Set-Cookie}
     * @param expirePaths     the {@code Path}s to expire it on - the browser deletes a cookie only when name, path and
     *                        domain all match what it was set with, and a request does not say which those were. The
     *                        request's context path is always added.
     * @param expireDomains   {@code Domain}s to expire it on as well, besides host-only (e.g. {@code .example.com})
     */
    public CookieWhitelist(boolean enabled, Collection<String> names, boolean ignoreCase, boolean expireInBrowser,
                           Collection<String> expirePaths, Collection<String> expireDomains) {
        this.enabled = enabled;
        this.names = NamePatterns.of(names, ignoreCase);
        this.ignoreCase = ignoreCase;
        this.expireInBrowser = enabled && expireInBrowser;
        this.expirePaths = NamePatterns.clean(expirePaths);
        this.expireDomains = NamePatterns.clean(expireDomains);
    }

    public static CookieWhitelist disabled() {
        return DISABLED;
    }

    public boolean enabled() {
        return enabled;
    }

    public List<String> names() {
        return names.globs();
    }

    public boolean ignoreCase() {
        return ignoreCase;
    }

    public boolean expireInBrowser() {
        return expireInBrowser;
    }

    public List<String> expirePaths() {
        return expirePaths;
    }

    public List<String> expireDomains() {
        return expireDomains;
    }

    /** Is a cookie with this name let through? Always true when disabled, and for {@link #SESSION_COOKIE}. */
    public boolean allows(String cookieName) {
        return !enabled || SESSION_COOKIE.equals(cookieName) || names.matches(cookieName);
    }

    @Override
    public String toString() {
        if (!enabled) {
            return "CookieWhitelist[disabled]";
        }
        return "CookieWhitelist" + names + (ignoreCase ? " ignore-case" : " case-sensitive")
                + (expireInBrowser ? " expire" + expirePaths + expireDomains : "");
    }
}
