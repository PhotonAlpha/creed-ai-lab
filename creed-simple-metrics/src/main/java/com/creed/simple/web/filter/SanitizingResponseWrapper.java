package com.creed.simple.web.filter;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.io.PrintWriter;

@Slf4j
/**
 * Response view that validates cookies at write time — {@code addCookie} plus the raw
 * {@code addHeader}/{@code setHeader} paths — and silently drops any that fail RFC 6265 or are blacklisted, so such
 * a {@code Set-Cookie} never reaches the client. It also runs the browser expiry once, at the last moment the
 * headers can change: before the first body byte, {@code flushBuffer}, {@code sendError} or {@code sendRedirect}.
 */
final class SanitizingResponseWrapper extends HttpServletResponseWrapper {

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
            writer = new CommitAwareWriter(super.getWriter(), this::beforeCommit);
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
        if (!CookieSanitizingFilter.isRfc6265Valid(name, cookie.getValue(), cookie.getDomain(), cookie.getPath())) {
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
        String name = CookieSanitizingFilter.cookieName(setCookie);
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
        return CookieSanitizingFilter.isRfc6265Valid(name, value, domain, path);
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

    /**
     * {@link CommitAwareOutputStream} for {@code getWriter()}. A {@link PrintWriter} itself, over the container's one -
     * not a plain {@code Writer} wrapped in a second {@code PrintWriter}: a {@code PrintWriter} swallows the
     * {@code IOException} (client gone) into its own error flag, and {@link PrintWriter#checkError()} only reads the
     * flag of a {@code PrintWriter} it writes to directly. One layer between, and the caller never sees the error.
     */
    private static final class CommitAwareWriter extends PrintWriter {

        private final PrintWriter delegate;
        private final Runnable beforeCommit;

        CommitAwareWriter(PrintWriter delegate, Runnable beforeCommit) {
            super(delegate); // out = delegate: checkError() asks it
            this.delegate = delegate;
            this.beforeCommit = beforeCommit;
        }

        // print / format / append / write(String) / write(char[]) all end in one of these three
        @Override
        public void write(int c) {
            beforeCommit.run();
            delegate.write(c);
        }

        @Override
        public void write(char[] buf, int off, int len) {
            beforeCommit.run();
            delegate.write(buf, off, len);
        }

        @Override
        public void write(String s, int off, int len) {
            beforeCommit.run();
            delegate.write(s, off, len);
        }

        /** {@code PrintWriter.println()} writes the line separator straight to {@code out}, past the methods above. */
        @Override
        public void println() {
            beforeCommit.run();
            delegate.println();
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
}
