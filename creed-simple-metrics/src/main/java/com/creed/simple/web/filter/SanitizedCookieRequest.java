package com.creed.simple.web.filter;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import org.springframework.http.HttpHeaders;

import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Request view that exposes only the surviving cookies — both via {@link #getCookies()} and via a
 * rebuilt {@code Cookie} header, so code that re-parses the raw header sees the same clean set.
 */
final class SanitizedCookieRequest extends HttpServletRequestWrapper {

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
