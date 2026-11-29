package com.creed.framework.tracker;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * The servlet request / response as {@link HeaderStatsFilter} - outermost of the tracker's filters - received them,
 * kept as the request attribute {@link #ATTRIBUTE}. Logbook masks headers ({@code logbook.obfuscate.headers}) in the
 * copy it hands its sink; this is the unmasked one.
 *
 * <p>A request attribute, not a ThreadLocal (2026-11-29, asked for): it travels with the request, so the response
 * line of an async request - written on whatever thread completes it - finds it, and nothing is left on a pooled thread
 * when a filter's clean-up is skipped.
 *
 * <p>The request's headers are measured once, on entry, before any filter has run; the response's are measured
 * when asked - they are only complete when the response is written.
 */
public final class RawExchange {

    public static final String ATTRIBUTE = RawExchange.class.getName();

    private final HttpServletRequest request;
    private final HttpServletResponse response;
    private final HeaderStats requestHeaders;

    RawExchange(HttpServletRequest request, HttpServletResponse response) {
        this.request = request;
        this.response = response;
        this.requestHeaders = HeaderStats.of(request);
    }

    /** The exchange {@link HeaderStatsFilter} kept on {@code request}, or {@code null}. */
    public static RawExchange of(HttpServletRequest request) {
        return request.getAttribute(ATTRIBUTE) instanceof RawExchange exchange ? exchange : null;
    }

    public HttpServletRequest request() {
        return request;
    }

    public HttpServletResponse response() {
        return response;
    }

    /** Measured when the request arrived. */
    public HeaderStats requestHeaders() {
        return requestHeaders;
    }

    /** Measured now: call it when the response is written, not before. */
    public HeaderStats responseHeaders() {
        return HeaderStats.of(response);
    }
}
