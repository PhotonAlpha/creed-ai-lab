package com.creed.simple.web.filter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Keeps cookies the application must not see or hand out off the exchange, <em>before</em> business code runs and
 * <em>before</em> the client gets the response:
 * <ul>
 *   <li><b>RFC 6265</b>: a malformed inbound {@code Cookie:} pair or a bad {@code Set-Cookie} is dropped (always on);</li>
 *   <li><b>whitelist</b> ({@link CookieWhitelist}, {@code creed.cookie-whitelist}, glob names): a cookie whose name is
 *       not whitelisted is dropped from the request, is answered with an expiring {@code Set-Cookie} so the browser
 *       deletes it, and is dropped from the response. {@code JSESSIONID} is never touched (see
 *       {@link CookieWhitelist#SESSION_COOKIE}): the session cookie is the container's business.</li>
 * </ul>
 *
 * <h2>Why a separate filter (not {@link AuditLoggingFilter})</h2>
 * The audit filter is deliberately read-only and registered outermost, so it records what actually
 * arrived. This filter <em>mutates</em> the request/response and is registered just inside it — the
 * audit log therefore still captures the raw (possibly hostile) cookies, while the downstream Camel
 * routes only ever receive the sanitized view.
 *
 * <h2>The validation gate</h2>
 * Spring's {@code Rfc6265Utils} (name/value/domain/path validators) is package-private to
 * {@code org.springframework.http}. Building a {@link ResponseCookie} runs those exact four checks in
 * its constructor, so {@link #isRfc6265Valid} uses the public builder as the gate — invalid input
 * throws {@link IllegalArgumentException}. Inbound {@code Cookie:} pairs carry no Domain/Path, so only
 * name and value are checked on the request side; all four apply to response {@code Set-Cookie}.
 *
 * <h2>Clearing a cookie in the browser</h2>
 * The browser deletes a cookie only on a {@code Set-Cookie} with the same name, path and domain it was stored with,
 * and a {@code Cookie:} request header says none of that. So each non-whitelisted cookie is expired on every
 * configured path (plus the context path) and domain (plus host-only) - {@code name=; Path=..; Max-Age=0; Expires=1970}.
 * A {@code __Host-} cookie only exists host-only on {@code Path=/} and with {@code Secure}, a {@code __Secure-} one only
 * with {@code Secure}: the expiry follows those rules or the browser ignores it. These headers go onto the container's
 * response directly (the wrapper would drop them - their names are not whitelisted) and survive a later
 * {@code setHeader("Set-Cookie", ..)}.
 *
 * <h2>What it does not see</h2>
 * Only what goes through its wrappers: a {@code Set-Cookie} a filter ordered before this one adds, or the container
 * adds itself (Tomcat's session cookie - exempt anyway), is left as it is.
 */
@Slf4j
public class CookieSanitizingFilter extends OncePerRequestFilter {

    private final CookieWhitelist whitelist;

    /** RFC 6265 checks only (no whitelist). */
    public CookieSanitizingFilter() {
        this(CookieWhitelist.disabled());
    }

    public CookieSanitizingFilter(CookieWhitelist whitelist) {
        this.whitelist = whitelist;
    }

    public CookieWhitelist whitelist() {
        return whitelist;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        Inbound inbound = partition(request.getCookies());
        List<String> expiries = expireInBrowser(inbound.toExpire(), request, response);
        HttpServletRequest downstream = inbound.changed() ? new SanitizedCookieRequest(request, inbound.kept()) : request;
        filterChain.doFilter(downstream, new SanitizingResponseWrapper(response, whitelist, expiries));
    }

    /** The inbound cookies split into what business code may see and what the browser should delete. */
    private record Inbound(List<Cookie> kept, Set<String> toExpire, boolean changed) {
    }

    private Inbound partition(Cookie[] original) {
        if (original == null) {
            return new Inbound(List.of(), Set.of(), false);
        }
        List<Cookie> kept = new ArrayList<>(original.length);
        Set<String> toExpire = new LinkedHashSet<>();
        for (Cookie c : original) {
            String name = c.getName();
            boolean valid = isRfc6265Valid(name, c.getValue(), null, null);
            boolean allowed = whitelist.allows(name);
            if (valid && allowed) {
                kept.add(c);
            } else if (!valid) {
                log.warn("dropping invalid inbound cookie '{}' (RFC 6265)", name);
            } else {
                log.debug("dropping inbound cookie '{}' (not whitelisted)", name);
            }
            if (!allowed) {
                toExpire.add(name);
            }
        }
        return new Inbound(kept, toExpire, kept.size() != original.length);
    }

    /** Writes the expiries straight onto the container's response: through the wrapper they would be dropped. */
    private List<String> expireInBrowser(Set<String> toExpire, HttpServletRequest request, HttpServletResponse response) {
        if (!whitelist.expireInBrowser() || toExpire.isEmpty()) {
            return List.of();
        }
        List<String> expiries = expiryHeaders(toExpire, request);
        expiries.forEach(h -> response.addHeader(HttpHeaders.SET_COOKIE, h));
        log.debug("expiring {} in the browser", toExpire);
        return expiries;
    }

    /**
     * {@code name=; Path=p; [Domain=d;] Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT[; Secure]} for every name x
     * path x domain - see the class comment for why all of them and for the {@code __Host-} / {@code __Secure-} rules.
     */
    List<String> expiryHeaders(Collection<String> names, HttpServletRequest request) {
        Set<String> paths = new LinkedHashSet<>(whitelist.expirePaths());
        if (paths.isEmpty()) {
            paths.add("/");
        }
        if (StringUtils.hasText(request.getContextPath())) {
            paths.add(request.getContextPath());
        }
        List<String> domains = new ArrayList<>();
        domains.add(null); // host-only
        domains.addAll(whitelist.expireDomains());

        List<String> headers = new ArrayList<>();
        for (String name : names) {
            // a name that cannot appear in a Set-Cookie cannot be expired either
            if (isRfc6265Valid(name, "", null, null)) {
                headers.addAll(expiryHeaders(name, request.isSecure(), paths, domains));
            }
        }
        return headers;
    }

    private static List<String> expiryHeaders(String name, boolean secureRequest, Collection<String> paths,
                                              List<String> domains) {
        if (name.startsWith("__Host-")) {
            // host-only, Path=/ and Secure, or the browser ignores it
            return List.of(expiry(name, "/", null, true));
        }
        boolean secure = secureRequest || name.startsWith("__Secure-");
        List<String> headers = new ArrayList<>(paths.size() * domains.size());
        for (String path : paths) {
            for (String domain : domains) {
                headers.add(expiry(name, path, domain, secure));
            }
        }
        return headers;
    }

    private static String expiry(String name, String path, String domain, boolean secure) {
        return ResponseCookie.from(name, "").path(path).domain(domain).maxAge(0).secure(secure).build().toString();
    }

    /**
     * Request view that exposes only the surviving cookies — both via {@link #getCookies()} and via a
     * rebuilt {@code Cookie} header, so code that re-parses the raw header sees the same clean set.
     */
    private static final class SanitizedCookieRequest extends HttpServletRequestWrapper {

        private final Cookie[] cookies;
        private final String cookieHeader; // null when every cookie was stripped

        SanitizedCookieRequest(HttpServletRequest request, List<Cookie> valid) {
            super(request);
            this.cookies = valid.toArray(new Cookie[0]);
            this.cookieHeader = valid.isEmpty() ? null : valid.stream()
                    .map(c -> c.getName() + "=" + c.getValue())
                    .collect(Collectors.joining("; "));
        }

        /** {@code null} without cookies: that is the servlet contract ({@code HttpServletRequest#getCookies}). */
        @Override
        public Cookie[] getCookies() {
            return cookies.length == 0 ? null : cookies.clone();
        }

        @Override
        public String getHeader(String name) {
            return HttpHeaders.COOKIE.equalsIgnoreCase(name) ? cookieHeader : super.getHeader(name);
        }

        @Override
        public Enumeration<String> getHeaders(String name) {
            if (HttpHeaders.COOKIE.equalsIgnoreCase(name)) {
                return cookieHeader == null ? Collections.emptyEnumeration()
                        : Collections.enumeration(List.of(cookieHeader));
            }
            return super.getHeaders(name);
        }
    }

    /**
     * Response view that validates cookies at write time — {@code addCookie} plus the raw
     * {@code addHeader}/{@code setHeader} paths — and silently drops any that fail RFC 6265 or the whitelist, so such
     * a {@code Set-Cookie} never reaches the client. The browser-expiry headers survive everything.
     */
    private static final class SanitizingResponseWrapper extends HttpServletResponseWrapper {

        private final CookieWhitelist whitelist;
        private final List<String> expiries;

        SanitizingResponseWrapper(HttpServletResponse response, CookieWhitelist whitelist, List<String> expiries) {
            super(response);
            this.whitelist = whitelist;
            this.expiries = expiries;
        }

        @Override
        public void addCookie(Cookie cookie) {
            String name = cookie.getName();
            if (!isRfc6265Valid(name, cookie.getValue(), cookie.getDomain(), cookie.getPath())) {
                log.warn("dropping invalid Set-Cookie '{}' (RFC 6265)", name);
            } else if (!whitelist.allows(name)) {
                log.debug("dropping Set-Cookie '{}' (not whitelisted)", name);
            } else {
                super.addCookie(cookie);
            }
        }

        @Override
        public void addHeader(String name, String value) {
            if (isSetCookie(name) && dropped(value)) {
                return;
            }
            super.addHeader(name, value);
        }

        @Override
        public void setHeader(String name, String value) {
            if (!isSetCookie(name)) {
                super.setHeader(name, value);
                return;
            }
            if (value != null && dropped(value)) {
                return;
            }
            super.setHeader(name, value); // replaces every Set-Cookie, the expiries included: put those back
            expiries.forEach(h -> super.addHeader(HttpHeaders.SET_COOKIE, h));
        }

        private boolean dropped(String setCookie) {
            if (!isValidSetCookie(setCookie)) {
                log.warn("dropping invalid Set-Cookie header (RFC 6265)");
                return true;
            }
            String name = cookieName(setCookie);
            if (!whitelist.allows(name)) {
                log.debug("dropping Set-Cookie '{}' (not whitelisted)", name);
                return true;
            }
            return false;
        }

        private static boolean isSetCookie(String name) {
            return HttpHeaders.SET_COOKIE.equalsIgnoreCase(name);
        }

        /**
         * Parses a raw {@code Set-Cookie} header into name=value plus {@code Domain}/{@code Path} and runs
         * it through {@link CookieSanitizingFilter#isRfc6265Valid}. Non char-set attributes (Max-Age, Secure, HttpOnly, SameSite)
         * are not part of RFC 6265 name/value/domain/path validation and are ignored.
         */
        private static boolean isValidSetCookie(String setCookie) {
            if (!StringUtils.hasText(setCookie)) {
                return false;
            }
            String name = null;
            String value = null;
            String domain = null;
            String path = null;
            boolean first = true;
            for (String part : setCookie.split(";")) {
                String token = part.trim();
                if (first) {
                    first = false;
                    int eq = token.indexOf('=');
                    name = eq >= 0 ? token.substring(0, eq) : token;
                    value = eq >= 0 ? token.substring(eq + 1) : null;
                } else if (token.regionMatches(true, 0, "Domain=", 0, 7)) {
                    domain = token.substring(7);
                } else if (token.regionMatches(true, 0, "Path=", 0, 5)) {
                    path = token.substring(5);
                }
            }
            return isRfc6265Valid(name, value, domain, path);
        }
    }

    /** {@code "a=1; Path=/"} -> {@code a}. */
    static String cookieName(String setCookie) {
        int semi = setCookie.indexOf(';');
        String pair = semi < 0 ? setCookie : setCookie.substring(0, semi);
        int eq = pair.indexOf('=');
        return (eq < 0 ? pair : pair.substring(0, eq)).trim();
    }

    /**
     * RFC 6265 validity gate: building a {@link ResponseCookie} runs {@code Rfc6265Utils}'
     * validateCookieName/Value/Domain/Path in its constructor. Invalid input throws
     * {@link IllegalArgumentException}.
     */
    private static boolean isRfc6265Valid(String name, String value, String domain, String path) {
        if (!StringUtils.hasText(name)) {
            return false;
        }
        try {
            ResponseCookie.from(name, value).domain(domain).path(path).build();
            return true;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }
}
