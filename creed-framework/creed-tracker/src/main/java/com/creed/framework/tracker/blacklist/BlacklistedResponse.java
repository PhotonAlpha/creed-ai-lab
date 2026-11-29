package com.creed.framework.tracker.blacklist;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;

/**
 * Drops a blocked header or cookie the moment the application adds it, so it is never there to remove - this holds even
 * after the response is committed (a streamed or large body), where nothing can be taken off any more.
 */
final class BlacklistedResponse extends HttpServletResponseWrapper {

    private final ResponseBlacklist blacklist;

    BlacklistedResponse(HttpServletResponse response, ResponseBlacklist blacklist) {
        super(response);
        this.blacklist = blacklist;
    }

    @Override
    public void setHeader(String name, String value) {
        if (!dropped(name, value)) {
            super.setHeader(name, value);
        }
    }

    @Override
    public void addHeader(String name, String value) {
        if (!dropped(name, value)) {
            super.addHeader(name, value);
        }
    }

    @Override
    public void setIntHeader(String name, int value) {
        if (!dropped(name, null)) {
            super.setIntHeader(name, value);
        }
    }

    @Override
    public void addIntHeader(String name, int value) {
        if (!dropped(name, null)) {
            super.addIntHeader(name, value);
        }
    }

    @Override
    public void setDateHeader(String name, long date) {
        if (!dropped(name, null)) {
            super.setDateHeader(name, date);
        }
    }

    @Override
    public void addDateHeader(String name, long date) {
        if (!dropped(name, null)) {
            super.addDateHeader(name, date);
        }
    }

    @Override
    public void addCookie(Cookie cookie) {
        if (blacklist.cookieBlocked(cookie.getName())) {
            ResponseBlacklist.LOG.debug("dropped cookie {}", cookie.getName());
            return;
        }
        super.addCookie(cookie);
    }

    private boolean dropped(String name, String value) {
        if (value == null && !blacklist.headerBlocked(name)) {
            return false;
        }
        if (blacklist.blocked(name, value)) {
            ResponseBlacklist.LOG.debug("dropped response header {}", name);
            return true;
        }
        return false;
    }
}
