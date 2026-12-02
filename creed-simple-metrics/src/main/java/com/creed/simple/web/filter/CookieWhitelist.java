package com.creed.simple.web.filter;

import org.springframework.util.StringUtils;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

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
    private final List<String> names;
    private final List<Pattern> patterns;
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
        this.names = clean(names);
        this.ignoreCase = ignoreCase;
        this.patterns = this.names.stream().map(n -> glob(n, ignoreCase)).toList();
        this.expireInBrowser = enabled && expireInBrowser;
        this.expirePaths = clean(expirePaths);
        this.expireDomains = clean(expireDomains);
    }

    public static CookieWhitelist disabled() {
        return DISABLED;
    }

    public boolean enabled() {
        return enabled;
    }

    public List<String> names() {
        return names;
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
        if (!enabled || SESSION_COOKIE.equals(cookieName)) {
            return true;
        }
        if (cookieName == null) {
            return false;
        }
        for (Pattern p : patterns) {
            if (p.matcher(cookieName).matches()) {
                return true;
            }
        }
        return false;
    }

    /** {@code "rum_*"} -> {@code \Qrum_\E.*} */
    static Pattern glob(String glob, boolean ignoreCase) {
        StringBuilder regex = new StringBuilder();
        StringBuilder literal = new StringBuilder();
        for (char c : glob.toCharArray()) {
            if (c == '*' || c == '?') {
                if (!literal.isEmpty()) {
                    regex.append(Pattern.quote(literal.toString()));
                    literal.setLength(0);
                }
                regex.append(c == '*' ? ".*" : ".");
            } else {
                literal.append(c);
            }
        }
        if (!literal.isEmpty()) {
            regex.append(Pattern.quote(literal.toString()));
        }
        return Pattern.compile(regex.toString(), ignoreCase ? Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE : 0);
    }

    private static List<String> clean(Collection<String> values) {
        if (values == null) {
            return List.of();
        }
        Set<String> out = new LinkedHashSet<>();
        for (String v : values) {
            if (StringUtils.hasText(v)) {
                out.add(v.trim());
            }
        }
        return List.copyOf(out);
    }

    @Override
    public String toString() {
        return enabled ? "CookieWhitelist" + names + (ignoreCase ? " ignore-case" : " case-sensitive") + (expireInBrowser ? " expire" + expirePaths + expireDomains : "")
                : "CookieWhitelist[disabled]";
    }
}
