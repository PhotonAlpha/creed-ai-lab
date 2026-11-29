package com.creed.framework.tracker;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The Splunk RUM session id from the browser SDK's cookie ({@code @splunk/otel-web}, default name
 * {@code _splunk_rum_sid}), so a journey's {@code sid=} in the logs IS the RUM session id (2026-11-29, asked for):
 * one id finds the user's session in Splunk RUM and its requests in the logs.
 *
 * <p>The SDK writes {@code encodeURIComponent(JSON.stringify({expiresAt, id, source, startTime, state}))} from
 * JavaScript - not HttpOnly, {@code path=/}, the page's own origin - so every same-origin {@code /api} call carries it.
 * Only with the SDK's default {@code persistence: 'cookie'}: with {@code 'localStorage'} the server never sees it.
 *
 * <p>Client text, like the sid cookie: only an {@code id} that passes the same pattern is used. Parsed with a pattern
 * rather than a JSON mapper - one field is needed, and this library depends on no JSON binding.
 */
final class RumSession {

    private static final Pattern ID = Pattern.compile("\"id\"\\s*:\\s*\"([^\"]*)\"");
    private static final Pattern EXPIRES_AT = Pattern.compile("\"expiresAt\"\\s*:\\s*(\\d{1,15})");

    private RumSession() {
    }

    /**
     * The RUM session id in {@code cookieName}, or {@code null}: no such cookie, not the SDK's shape, an id that is
     * no sid, or a session already expired ({@code expiresAt}, epoch millis) - the SDK starts a new one on the next
     * activity, so the old id would name a session that no longer collects anything.
     */
    static String sessionId(HttpServletRequest request, String cookieName, Pattern sid, long nowMillis) {
        if (cookieName == null || cookieName.isBlank() || request.getCookies() == null) {
            return null;
        }
        for (Cookie c : request.getCookies()) {
            if (cookieName.equals(c.getName())) {
                return parse(c.getValue(), sid, nowMillis);
            }
        }
        return null;
    }

    static String parse(String raw, Pattern sid, long nowMillis) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        String json;
        try {
            json = URLDecoder.decode(raw, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return null; // a broken %-escape
        }
        Matcher id = ID.matcher(json);
        if (!id.find() || !sid.matcher(id.group(1)).matches()) {
            return null;
        }
        Matcher expires = EXPIRES_AT.matcher(json);
        if (expires.find() && Long.parseLong(expires.group(1)) < nowMillis) {
            return null;
        }
        return id.group(1);
    }
}
