package com.creed.simple.web.filter;

import java.util.Collection;
import java.util.List;

/**
 * The cookie names {@link CookieSanitizingFilter} keeps out, and how it clears them in the browser. Every name not
 * listed passes (2026-12-08, asked for: was a whitelist, which also deleted every sibling app's cookie on the host).
 *
 * <p>Patterns are globs: {@code *} = any run of characters (none included), {@code ?} = exactly one, everything else
 * literal ({@code .}, {@code -}, {@code [} included). Case-insensitive by default ({@code creed.cookie-blacklist.ignore-case}),
 * although RFC 6265 cookie names are case-sensitive ({@code ab_test} and {@code AB_TEST} are two cookies to a browser):
 * {@code ignoreCase = false} matches exactly.
 *
 * <p>{@link #disabled()} blocks nothing and expires nothing: the filter then only does its RFC 6265 check.
 *
 * <p>{@link #SESSION_COOKIE} is never blocked, even when a glob matches it: the session cookie is the container's
 * (Tomcat creates, renews and expires it), so it is neither stripped, expired in the browser nor dropped from the
 * response.
 *
 * <p><b>Expiry budget</b>: one blocked cookie costs a {@code Set-Cookie} per path x domain, and a proxy in front limits a
 * response to {@link #maxResponseHeaders()} (30) headers. The expiries are written just before the response commits,
 * into what is left: {@code min(maxExpiriesPerResponse, maxResponseHeaders - reservedHeaders - headers already there)}.
 * {@link #reservedHeaders()} = what the container adds only at commit (Content-Type, Content-Length or
 * Transfer-Encoding, Date, Connection, Keep-Alive). The cookies left over still arrive with the next request (they are
 * blocked there too) and get their turn then - deletion spreads over the next calls.
 */
public final class CookieBlacklist {

    /** Never blocked (2026-12-02, asked for). Spring Boot's default {@code server.servlet.session.cookie.name}. */
    public static final String SESSION_COOKIE = "JSESSIONID";

    /** Default {@link #maxExpiriesPerResponse()}: a cap even on a response with few headers of its own. */
    public static final int DEFAULT_MAX_EXPIRIES = 10;

    /** Default {@link #maxResponseHeaders()}: the proxy's limit. */
    public static final int DEFAULT_MAX_RESPONSE_HEADERS = 30;

    /** Default {@link #reservedHeaders()}: Content-Type, Content-Length / Transfer-Encoding, Date, Connection, Keep-Alive. */
    public static final int DEFAULT_RESERVED_HEADERS = 5;

    private static final CookieBlacklist DISABLED =
            new CookieBlacklist(false, List.of(), true, false, List.of(), List.of(), DEFAULT_MAX_EXPIRIES);

    /**
     * The three numbers of the expiry budget, kept together (they only mean something side by side, and nine
     * constructor parameters were a Sonar S107).
     *
     * @param maxExpiriesPerResponse at most this many expiry {@code Set-Cookie} headers per response (at least 1)
     * @param maxResponseHeaders     the most headers a response may carry in all (the proxy's limit; at least 1)
     * @param reservedHeaders        headers the container adds only when the response commits, so not countable before
     */
    public record Limits(int maxExpiriesPerResponse, int maxResponseHeaders, int reservedHeaders) {

        public static final Limits DEFAULT =
                new Limits(DEFAULT_MAX_EXPIRIES, DEFAULT_MAX_RESPONSE_HEADERS, DEFAULT_RESERVED_HEADERS);

        public Limits {
            maxExpiriesPerResponse = Math.max(1, maxExpiriesPerResponse);
            maxResponseHeaders = Math.max(1, maxResponseHeaders);
            reservedHeaders = Math.max(0, reservedHeaders);
        }

        /** How many expiry headers still fit into a response that already has {@code headersSoFar} headers (may be 0). */
        public int expiryBudget(int headersSoFar) {
            // long: the subtraction cannot overflow; clamp(long, int, int) returns int. min 0 <= max (at least 1).
            return Math.clamp((long) maxResponseHeaders - reservedHeaders - headersSoFar, 0, maxExpiriesPerResponse);
        }
    }

    private final boolean enabled;
    private final NamePatterns names;
    private final boolean ignoreCase;
    private final boolean expireInBrowser;
    private final List<String> expirePaths;
    private final List<String> expireDomains;
    private final Limits limits;

    /**
     * @param enabled                off: nothing is blocked
     * @param names                  the blocked names, as globs
     * @param ignoreCase             match names case-insensitively
     * @param expireInBrowser        answer every blocked inbound cookie with an expiring {@code Set-Cookie}
     * @param expirePaths            the {@code Path}s to expire it on - the browser deletes a cookie only when name, path
     *                               and domain all match what it was set with, and a request does not say which those
     *                               were. The request's context path is always added.
     * @param expireDomains          {@code Domain}s to expire it on as well, besides host-only (e.g. {@code .example.com})
     * @param maxExpiriesPerResponse at most this many expiry {@code Set-Cookie} headers per response (at least 1)
     */
    public CookieBlacklist(boolean enabled, Collection<String> names, boolean ignoreCase, boolean expireInBrowser,
                           Collection<String> expirePaths, Collection<String> expireDomains, int maxExpiriesPerResponse) {
        this(enabled, names, ignoreCase, expireInBrowser, expirePaths, expireDomains,
                new Limits(maxExpiriesPerResponse, DEFAULT_MAX_RESPONSE_HEADERS, DEFAULT_RESERVED_HEADERS));
    }

    /**
     * @param limits the expiry budget's numbers
     * @see #CookieBlacklist(boolean, Collection, boolean, boolean, Collection, Collection, int)
     */
    public CookieBlacklist(boolean enabled, Collection<String> names, boolean ignoreCase, boolean expireInBrowser,
                           Collection<String> expirePaths, Collection<String> expireDomains, Limits limits) {
        this.enabled = enabled;
        this.names = NamePatterns.of(names, ignoreCase);
        this.ignoreCase = ignoreCase;
        this.expireInBrowser = enabled && expireInBrowser;
        this.expirePaths = NamePatterns.clean(expirePaths);
        this.expireDomains = NamePatterns.clean(expireDomains);
        this.limits = limits == null ? Limits.DEFAULT : limits;
    }

    public static CookieBlacklist disabled() {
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

    public Limits limits() {
        return limits;
    }

    public int maxExpiriesPerResponse() {
        return limits.maxExpiriesPerResponse();
    }

    public int maxResponseHeaders() {
        return limits.maxResponseHeaders();
    }

    public int reservedHeaders() {
        return limits.reservedHeaders();
    }

    /** {@link Limits#expiryBudget}. */
    public int expiryBudget(int headersSoFar) {
        return limits.expiryBudget(headersSoFar);
    }

    /** Is a cookie with this name kept out? Never when disabled, never for {@link #SESSION_COOKIE}. */
    public boolean blocks(String cookieName) {
        return enabled && !SESSION_COOKIE.equals(cookieName) && names.matches(cookieName);
    }

    /** {@code !blocks(name)}. */
    public boolean allows(String cookieName) {
        return !blocks(cookieName);
    }

    @Override
    public String toString() {
        if (!enabled) {
            return "CookieBlacklist[disabled]";
        }
        String base = "CookieBlacklist" + names + (ignoreCase ? " ignore-case" : " case-sensitive");
        if (!expireInBrowser) {
            return base;
        }
        return base + " expire" + expirePaths + expireDomains + " max " + limits.maxExpiriesPerResponse()
                + "/response within " + limits.maxResponseHeaders() + " headers (" + limits.reservedHeaders()
                + " reserved)";
    }
}
