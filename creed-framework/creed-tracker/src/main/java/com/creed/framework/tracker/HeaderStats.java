package com.creed.framework.tracker;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;

import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;

/**
 * How big the headers of an exchange are on the wire, and how many cookies they carry - measured on the RAW servlet
 * request / response: Logbook's sink only sees headers after {@code logbook.obfuscate.headers}, where a 4KB
 * {@code Cookie} or {@code Authorization} is three X's and a {@code Set-Cookie} list is one masked value.
 *
 * <p>The count is what Tomcat holds against {@code server.tomcat.max-http-request-header-size} /
 * {@code max-http-response-header-size} (8KB each by default): every header as {@code Name: value\r\n}, plus the
 * request line, or for a response the status line and the headers Tomcat adds itself at commit (Date, Content-Type,
 * Transfer-Encoding...) - those are estimated, so a response's figure is approximate.
 *
 * @param bytes   header bytes, request / status line included
 * @param count   header lines ({@code Name: value}); a name sent twice counts twice - the container's own, at commit,
 *                not at all
 * @param cookies request: the cookies sent ({@code Cookie}); response: {@code Set-Cookie} headers
 * @param perName bytes per header name, for naming the largest
 */
public record HeaderStats(long bytes, int count, int cookies, Map<String, Integer> perName) {

    /** Status line and the headers Tomcat adds itself (Date, Content-Type, Transfer-Encoding...), roughly. */
    static final int CONTAINER_OVERHEAD = 128;

    public static HeaderStats of(HttpServletRequest request) {
        String query = request.getQueryString();
        // "GET /path?query HTTP/1.1\r\n"
        long line = request.getMethod().length() + 1 + utf8(request.getRequestURI())
                + (query == null ? 0 : 1 + utf8(query)) + 1 + request.getProtocol().length() + 2;
        Map<String, Integer> perName = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        long total = line;
        int count = 0;
        for (String name : Collections.list(request.getHeaderNames())) {
            Collection<String> values = Collections.list(request.getHeaders(name));
            int size = measure(name, values, perName);
            total += size;
            count += size == 0 ? 0 : values.size();
        }
        Cookie[] cookies = request.getCookies();
        return new HeaderStats(total, count, cookies == null ? 0 : cookies.length, perName);
    }

    public static HeaderStats of(HttpServletResponse response) {
        Map<String, Integer> perName = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        long total = CONTAINER_OVERHEAD;
        int count = 0;
        for (String name : response.getHeaderNames()) {
            Collection<String> values = response.getHeaders(name);
            int size = measure(name, values, perName);
            total += size;
            count += size == 0 ? 0 : values.size();
        }
        Collection<String> setCookies = response.getHeaders(HttpHeaders.SET_COOKIE);
        return new HeaderStats(total, count, setCookies == null ? 0 : setCookies.size(), perName);
    }

    private static int measure(String name, Collection<String> values, Map<String, Integer> perName) {
        int size = 0;
        for (String value : values) {
            // "Name: value\r\n"
            size += name.length() + 4 + utf8(value);
        }
        // getHeaders(name) is case-insensitive: a name listed twice, in any case, was already counted whole
        if (perName.putIfAbsent(name, size) != null) {
            return 0;
        }
        return size;
    }

    private static int utf8(String value) {
        return value == null ? 0 : value.getBytes(StandardCharsets.UTF_8).length;
    }
}
