package com.creed.framework.tracker.blacklist;

import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The two lists and what they block; {@link #scrub} takes blocked entries off a response that already has them. One
 * instance serves all three layers ({@link BlacklistedResponse}, {@link SessionScrubbingRequest}, the filter's
 * before/after scrub), so a header and a {@code Set-Cookie} are judged by the same rule however they were added.
 *
 * <p>Entries are really removed, never hidden by overriding {@code getHeaderNames} / {@code getHeaders}: Tomcat writes
 * its own coyote response's headers at commit without asking any wrapper, so a hidden header still leaves - while the
 * log, read through the wrapper, says it did not. And Tomcat's session cookie is added past every wrapper anyway.
 */
public final class ResponseBlacklist {

    static final Logger LOG = LoggerFactory.getLogger("creed.tracker.response-blacklist");

    private final Set<String> headers;
    private final Set<String> cookies;

    public ResponseBlacklist(Collection<String> headers, Collection<String> cookies) {
        this.headers = headers.stream().map(String::trim).filter(h -> !h.isEmpty())
                .map(h -> h.toLowerCase(Locale.ROOT)).collect(Collectors.toUnmodifiableSet());
        this.cookies = cookies.stream().map(String::trim).filter(c -> !c.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }

    public boolean isEmpty() {
        return headers.isEmpty() && cookies.isEmpty();
    }

    public boolean headerBlocked(String name) {
        return name != null && headers.contains(name.toLowerCase(Locale.ROOT));
    }

    public boolean cookieBlocked(String cookieName) {
        return cookieName != null && cookies.contains(cookieName);
    }

    /** A header with this value would be blocked: by its name, or - a {@code Set-Cookie} - by its cookie's name. */
    public boolean blocked(String name, String value) {
        return headerBlocked(name)
                || HttpHeaders.SET_COOKIE.equalsIgnoreCase(name) && value != null && cookieBlocked(cookieName(value));
    }

    /** {@code "a=1; Path=/"} → {@code a}. */
    static String cookieName(String setCookie) {
        int eq = setCookie.indexOf('=');
        return (eq < 0 ? setCookie : setCookie.substring(0, eq)).trim();
    }

    /**
     * Removes blocked headers and {@code Set-Cookie}s already on {@code response} - the ones the wrapper never saw: added
     * by a filter before this one, or by the container itself (Tomcat's session cookie). Too late once committed.
     * {@code setHeader(name, null)} removes a header (Servlet 6.1); the {@code Set-Cookie}s kept are added back.
     */
    public void scrub(HttpServletResponse response) {
        if (response.isCommitted()) {
            return;
        }
        for (String name : List.copyOf(response.getHeaderNames())) {
            if (headerBlocked(name)) {
                response.setHeader(name, null);
                LOG.debug("removed response header {}", name);
            }
        }
        Collection<String> setCookies = response.getHeaders(HttpHeaders.SET_COOKIE);
        List<String> kept = new ArrayList<>();
        for (String value : setCookies) {
            if (cookieBlocked(cookieName(value))) {
                LOG.debug("removed Set-Cookie {}", cookieName(value));
            } else {
                kept.add(value);
            }
        }
        if (kept.size() != setCookies.size()) {
            response.setHeader(HttpHeaders.SET_COOKIE, null);
            kept.forEach(value -> response.addHeader(HttpHeaders.SET_COOKIE, value));
        }
    }
}
