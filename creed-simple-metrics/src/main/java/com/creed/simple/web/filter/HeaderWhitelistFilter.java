package com.creed.simple.web.filter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;

/**
 * Keeps headers that are not whitelisted ({@link HeaderWhitelist}, {@code creed.header-whitelist}) away from business
 * code and away from the client:
 * <ul>
 *   <li><b>request</b>: a non-whitelisted header does not exist for the code behind this filter - {@code getHeader} is
 *       {@code null}, {@code getHeaders} / {@code getHeaderNames} leave it out, {@code getIntHeader} /
 *       {@code getDateHeader} are {@code -1}. Camel's servlet binding copies the request headers through
 *       {@code getHeaderNames} / {@code getHeaders}, so they never reach the exchange either (query parameters are
 *       not headers and are not touched);</li>
 *   <li><b>response</b>: a non-whitelisted header the application writes ({@code setHeader}, {@code addHeader}, the
 *       int / date variants) is dropped as it is written. {@code setHeader(name, null)} - a removal - always passes.</li>
 * </ul>
 *
 * <p>Registered on the Camel REST API just inside {@link CookieSanitizingFilter}, so the audit log still records the raw
 * request and the cookie rules (it owns {@code Cookie} / {@code Set-Cookie}) run first.
 *
 * <p><b>Out of reach</b>: what bypasses the header API ({@code setContentType}, {@code setContentLength},
 * {@code sendRedirect}'s {@code Location}), what a filter ordered before this one adds, and what the container adds
 * at commit ({@code Date}, {@code Keep-Alive}, {@code Connection}...). Only what goes through this wrapper is filtered.
 */
@Slf4j
public class HeaderWhitelistFilter extends OncePerRequestFilter {

    private final HeaderWhitelist whitelist;

    public HeaderWhitelistFilter(HeaderWhitelist whitelist) {
        this.whitelist = whitelist;
    }

    public HeaderWhitelist whitelist() {
        return whitelist;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!whitelist.enabled()) {
            chain.doFilter(request, response);
            return;
        }
        if (log.isDebugEnabled()) {
            List<String> dropped = Collections.list(request.getHeaderNames()).stream()
                    .filter(name -> !whitelist.allowsRequest(name)).toList();
            if (!dropped.isEmpty()) {
                log.debug("hiding request headers {} (not whitelisted)", dropped);
            }
        }
        chain.doFilter(new WhitelistedRequest(request, whitelist), new WhitelistedResponse(response, whitelist));
    }

    /** Request view in which non-whitelisted headers do not exist. */
    private static final class WhitelistedRequest extends HttpServletRequestWrapper {

        private final HeaderWhitelist whitelist;

        WhitelistedRequest(HttpServletRequest request, HeaderWhitelist whitelist) {
            super(request);
            this.whitelist = whitelist;
        }

        @Override
        public String getHeader(String name) {
            return whitelist.allowsRequest(name) ? super.getHeader(name) : null;
        }

        @Override
        public Enumeration<String> getHeaders(String name) {
            return whitelist.allowsRequest(name) ? super.getHeaders(name) : Collections.emptyEnumeration();
        }

        @Override
        public Enumeration<String> getHeaderNames() {
            List<String> names = new ArrayList<>();
            for (Enumeration<String> e = super.getHeaderNames(); e.hasMoreElements(); ) {
                String name = e.nextElement();
                if (whitelist.allowsRequest(name)) {
                    names.add(name);
                }
            }
            return Collections.enumeration(names);
        }

        @Override
        public int getIntHeader(String name) {
            return whitelist.allowsRequest(name) ? super.getIntHeader(name) : -1;
        }

        @Override
        public long getDateHeader(String name) {
            return whitelist.allowsRequest(name) ? super.getDateHeader(name) : -1L;
        }
    }

    /** Response view that drops a non-whitelisted header as it is written. */
    private static final class WhitelistedResponse extends HttpServletResponseWrapper {

        private final HeaderWhitelist whitelist;

        WhitelistedResponse(HttpServletResponse response, HeaderWhitelist whitelist) {
            super(response);
            this.whitelist = whitelist;
        }

        private boolean dropped(String name) {
            if (whitelist.allowsResponse(name)) {
                return false;
            }
            log.debug("dropping response header '{}' (not whitelisted)", name);
            return true;
        }

        @Override
        public void setHeader(String name, String value) {
            // null removes a header (Servlet 6.1): never harmful, so never blocked
            if (value == null || !dropped(name)) {
                super.setHeader(name, value);
            }
        }

        @Override
        public void addHeader(String name, String value) {
            if (!dropped(name)) {
                super.addHeader(name, value);
            }
        }

        @Override
        public void setIntHeader(String name, int value) {
            if (!dropped(name)) {
                super.setIntHeader(name, value);
            }
        }

        @Override
        public void addIntHeader(String name, int value) {
            if (!dropped(name)) {
                super.addIntHeader(name, value);
            }
        }

        @Override
        public void setDateHeader(String name, long date) {
            if (!dropped(name)) {
                super.setDateHeader(name, date);
            }
        }

        @Override
        public void addDateHeader(String name, long date) {
            if (!dropped(name)) {
                super.addDateHeader(name, date);
            }
        }
    }
}
