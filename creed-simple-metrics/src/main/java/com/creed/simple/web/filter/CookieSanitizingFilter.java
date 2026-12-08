package com.creed.simple.web.filter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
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
import java.io.PrintWriter;
import java.io.Writer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * Keeps cookies the application must not see or hand out off the exchange, <em>before</em> business code runs and
 * <em>before</em> the client gets the response:
 * <ul>
 *   <li><b>RFC 6265</b>: a malformed inbound {@code Cookie:} pair or a bad {@code Set-Cookie} is dropped (always on);</li>
 *   <li><b>blacklist</b> ({@link CookieBlacklist}, {@code creed.cookie-blacklist}, glob names): a cookie whose name is
 *       listed is dropped from the request, is answered with an expiring {@code Set-Cookie} so the browser deletes it,
 *       and is dropped from the response; every other name passes. {@code JSESSIONID} is never touched (see
 *       {@link CookieBlacklist#SESSION_COOKIE}): the session cookie is the container's business.</li>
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
 * and a {@code Cookie:} request header says none of that. So each blocked cookie is expired on every
 * configured path (plus the context path) and domain (plus host-only) - {@code name=; Path=..; Max-Age=0; Expires=1970}.
 * A {@code __Host-} cookie only exists host-only on {@code Path=/} and with {@code Secure}, a {@code __Secure-} one only
 * with {@code Secure}: the expiry follows those rules or the browser ignores it. These headers go onto the container's
 * response directly (the wrapper would drop them - their names are blocked).
 *
 * <h2>Written at commit, into the headers left free (gradual deletion)</h2>
 * A proxy in front limits a response to {@link CookieBlacklist#maxResponseHeaders()} (30) headers, and one cookie costs
 * a {@code Set-Cookie} per path x domain. A fixed cap is not enough: a response that already carries 22 headers of its
 * own would still overflow. So the expiries are written at the <em>last moment the headers can still change</em> - the
 * response's first body byte, {@code flushBuffer}, {@code sendError} / {@code sendRedirect}, or the end of the chain,
 * whichever comes first - after counting the headers already there:
 * {@link CookieBlacklist#expiryBudget budget} = {@code min(max-expiries-per-response, max-response-headers -
 * reserved-headers - present)}. Reserved = what the container only adds while committing (Content-Type,
 * Content-Length / Transfer-Encoding, Date, Connection, Keep-Alive), so it cannot be counted yet.
 * <p>Whole cookies only (all of one cookie's variants or none - a cookie expired on half its paths is still there). The
 * rest are not lost: the browser still sends them (blocked again), so a later request - one with fewer headers of its
 * own, if need be - expires the next batch. The batch starts at a rotating offset, so a cookie whose expiry never takes
 * (set on a path or domain not configured) cannot hold the others back.
 * <p>Not counted: headers added after the first body byte (the expiries are in by then), and headers an outer filter
 * adds after the chain returns. An async request gets its expiries when the chain returns, before the async part writes.
 *
 * <h2>What it does not see</h2>
 * Only what goes through its wrappers: a {@code Set-Cookie} a filter ordered before this one adds, or the container
 * adds itself (Tomcat's session cookie - exempt anyway), is left as it is.
 */
@Slf4j
public class CookieSanitizingFilter extends OncePerRequestFilter {

    private final CookieBlacklist blacklist;

    /** Where the next response's batch of expiries starts (see the class comment). */
    private final AtomicInteger rotation = new AtomicInteger();

    /** RFC 6265 checks only (no blacklist). */
    public CookieSanitizingFilter() {
        this(CookieBlacklist.disabled());
    }

    public CookieSanitizingFilter(CookieBlacklist blacklist) {
        this.blacklist = blacklist;
    }

    public CookieBlacklist blacklist() {
        return blacklist;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        Inbound inbound = partition(request.getCookies());
        HttpServletRequest downstream = inbound.changed() ? new SanitizedCookieRequest(request, inbound.kept()) : request;
        Runnable expire = blacklist.expireInBrowser() && !inbound.toExpire().isEmpty()
                ? () -> expireInBrowser(inbound.toExpire(), request, response)
                : null;
        SanitizingResponseWrapper wrapper = new SanitizingResponseWrapper(response, blacklist, expire);
        try {
            filterChain.doFilter(downstream, wrapper);
        } finally {
            wrapper.beforeCommit(); // nothing committed it through the wrapper: the container will, after this
        }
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
            boolean allowed = blacklist.allows(name);
            if (valid && allowed) {
                kept.add(c);
            } else if (!valid) {
                log.warn("dropping invalid inbound cookie '{}' (RFC 6265)", name);
            } else {
                log.debug("dropping inbound cookie '{}' (blacklisted)", name);
            }
            if (!allowed) {
                toExpire.add(name);
            }
        }
        return new Inbound(kept, toExpire, kept.size() != original.length);
    }

    /**
     * Writes the expiries straight onto the container's response (through the wrapper they would be dropped), into
     * what the response leaves free. Runs once, just before the response commits.
     */
    private void expireInBrowser(Set<String> toExpire, HttpServletRequest request, HttpServletResponse response) {
        if (response.isCommitted()) {
            log.debug("response already committed, expiring {} deferred to a later request", toExpire);
            return;
        }
        int present = headerCount(response);
        int budget = blacklist.expiryBudget(present);
        if (budget == 0) {
            log.warn("response to {} {} already has {} headers (+{} the container adds) of {} allowed: no room to expire "
                            + "{} in the browser, deferred to a later request", request.getMethod(),
                    request.getRequestURI(), present, blacklist.reservedHeaders(), blacklist.maxResponseHeaders(),
                    toExpire);
            return;
        }
        expiryHeaders(toExpire, request, budget).forEach(h -> response.addHeader(HttpHeaders.SET_COOKIE, h));
    }

    /** Header lines the response has so far: every value of every name ({@code getHeaderNames} may repeat a name). */
    public static int headerCount(HttpServletResponse response) {
        Set<String> names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        names.addAll(response.getHeaderNames());
        int count = 0;
        for (String name : names) {
            count += response.getHeaders(name).size();
        }
        return count;
    }

    /**
     * {@code name=; Path=p; [Domain=d;] Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT[; Secure]} for every name x
     * path x domain - see the class comment for why all of them and for the {@code __Host-} / {@code __Secure-} rules -
     * as many whole cookies as {@code budget} headers hold, from a rotating start.
     */
    List<String> expiryHeaders(Collection<String> names, HttpServletRequest request, int budget) {
        Set<String> paths = expiryPaths(request.getContextPath());
        List<String> domains = new ArrayList<>();
        domains.add(null); // host-only
        domains.addAll(blacklist.expireDomains());

        // a name that cannot appear in a Set-Cookie cannot be expired either
        List<String> expirable = names.stream().filter(n -> isRfc6265Valid(n, "", null, null)).toList();
        if (expirable.isEmpty()) {
            return List.of();
        }
        int start = Math.floorMod(rotation.getAndIncrement(), expirable.size());
        List<String> headers = new ArrayList<>();
        List<String> expired = new ArrayList<>();
        for (int i = 0; i < expirable.size() && budget > 0; i++) {
            String name = expirable.get((start + i) % expirable.size());
            List<String> variants = expiryHeaders(name, request.isSecure(), paths, domains);
            if (variants.size() > budget) {
                if (!headers.isEmpty()) {
                    continue; // a later, cheaper one (__Host-: a single header) may still fit
                }
                // more variants than a whole response may carry: the best this cookie will ever get
                variants = variants.subList(0, budget);
            }
            headers.addAll(variants);
            expired.add(name);
            budget -= variants.size();
        }
        if (expired.size() < expirable.size()) {
            log.debug("expiring {} in the browser ({} headers); deferred to a later request: {}", expired,
                    headers.size(), expirable.stream().filter(n -> !expired.contains(n)).toList());
        } else {
            log.debug("expiring {} in the browser ({} headers)", expired, headers.size());
        }
        return headers;
    }

    /** How many expiry headers one cookie costs on this configuration (a {@code __Host-} one costs 1). */
    public int expiryHeadersPerCookie(String contextPath) {
        return expiryPaths(contextPath).size() * (1 + blacklist.expireDomains().size());
    }

    private Set<String> expiryPaths(String contextPath) {
        Set<String> paths = new LinkedHashSet<>(blacklist.expirePaths());
        if (paths.isEmpty()) {
            paths.add("/");
        }
        if (StringUtils.hasText(contextPath)) {
            paths.add(contextPath);
        }
        return paths;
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
     * {@code addHeader}/{@code setHeader} paths — and silently drops any that fail RFC 6265 or are blacklisted, so such
     * a {@code Set-Cookie} never reaches the client. It also runs the browser expiry once, at the last moment the
     * headers can change: before the first body byte, {@code flushBuffer}, {@code sendError} or {@code sendRedirect}.
     */
    private static final class SanitizingResponseWrapper extends HttpServletResponseWrapper {

        private final CookieBlacklist blacklist;
        private Runnable beforeCommit; // null once run, or when there is nothing to expire
        private ServletOutputStream outputStream;
        private PrintWriter writer;

        SanitizingResponseWrapper(HttpServletResponse response, CookieBlacklist blacklist, Runnable beforeCommit) {
            super(response);
            this.blacklist = blacklist;
            this.beforeCommit = beforeCommit;
        }

        void beforeCommit() {
            Runnable run = beforeCommit;
            if (run != null) {
                beforeCommit = null;
                run.run();
            }
        }

        @Override
        public ServletOutputStream getOutputStream() throws IOException {
            if (beforeCommit == null) {
                return super.getOutputStream();
            }
            if (outputStream == null) {
                outputStream = new CommitAwareOutputStream(super.getOutputStream(), this::beforeCommit);
            }
            return outputStream;
        }

        @Override
        public PrintWriter getWriter() throws IOException {
            if (beforeCommit == null) {
                return super.getWriter();
            }
            if (writer == null) {
                writer = new PrintWriter(new CommitAwareWriter(super.getWriter(), this::beforeCommit));
            }
            return writer;
        }

        @Override
        public void flushBuffer() throws IOException {
            beforeCommit();
            super.flushBuffer();
        }

        @Override
        public void sendError(int sc) throws IOException {
            beforeCommit();
            super.sendError(sc);
        }

        @Override
        public void sendError(int sc, String msg) throws IOException {
            beforeCommit();
            super.sendError(sc, msg);
        }

        @Override
        public void sendRedirect(String location) throws IOException {
            beforeCommit();
            super.sendRedirect(location);
        }

        @Override
        public void sendRedirect(String location, int sc) throws IOException {
            beforeCommit();
            super.sendRedirect(location, sc);
        }

        @Override
        public void sendRedirect(String location, boolean clearBuffer) throws IOException {
            beforeCommit();
            super.sendRedirect(location, clearBuffer);
        }

        @Override
        public void sendRedirect(String location, int sc, boolean clearBuffer) throws IOException {
            beforeCommit();
            super.sendRedirect(location, sc, clearBuffer);
        }

        @Override
        public void addCookie(Cookie cookie) {
            String name = cookie.getName();
            if (!isRfc6265Valid(name, cookie.getValue(), cookie.getDomain(), cookie.getPath())) {
                log.warn("dropping invalid Set-Cookie '{}' (RFC 6265)", name);
            } else if (blacklist.blocks(name)) {
                log.debug("dropping Set-Cookie '{}' (blacklisted)", name);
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
            super.setHeader(name, value); // the expiries are not in yet: they are written at commit
        }

        private boolean dropped(String setCookie) {
            if (!isValidSetCookie(setCookie)) {
                log.warn("dropping invalid Set-Cookie header (RFC 6265)");
                return true;
            }
            String name = cookieName(setCookie);
            if (blacklist.blocks(name)) {
                log.debug("dropping Set-Cookie '{}' (blacklisted)", name);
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

    /** Runs {@code beforeCommit} before the first byte (or flush / close) reaches the container's stream. */
    private static final class CommitAwareOutputStream extends ServletOutputStream {

        private final ServletOutputStream delegate;
        private final Runnable beforeCommit;

        CommitAwareOutputStream(ServletOutputStream delegate, Runnable beforeCommit) {
            this.delegate = delegate;
            this.beforeCommit = beforeCommit;
        }

        @Override
        public void write(int b) throws IOException {
            beforeCommit.run();
            delegate.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            beforeCommit.run();
            delegate.write(b, off, len);
        }

        @Override
        public void flush() throws IOException {
            beforeCommit.run();
            delegate.flush();
        }

        @Override
        public void close() throws IOException {
            beforeCommit.run();
            delegate.close();
        }

        @Override
        public boolean isReady() {
            return delegate.isReady();
        }

        @Override
        public void setWriteListener(WriteListener listener) {
            delegate.setWriteListener(listener);
        }
    }

    /** {@link CommitAwareOutputStream} for {@code getWriter()}. */
    private static final class CommitAwareWriter extends Writer {

        private final PrintWriter delegate;
        private final Runnable beforeCommit;

        CommitAwareWriter(PrintWriter delegate, Runnable beforeCommit) {
            this.delegate = delegate;
            this.beforeCommit = beforeCommit;
        }

        @Override
        public void write(char[] cbuf, int off, int len) {
            beforeCommit.run();
            delegate.write(cbuf, off, len);
        }

        @Override
        public void write(String str, int off, int len) {
            beforeCommit.run();
            delegate.write(str, off, len);
        }

        @Override
        public void write(int c) {
            beforeCommit.run();
            delegate.write(c);
        }

        @Override
        public void flush() {
            beforeCommit.run();
            delegate.flush();
        }

        @Override
        public void close() {
            beforeCommit.run();
            delegate.close();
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
