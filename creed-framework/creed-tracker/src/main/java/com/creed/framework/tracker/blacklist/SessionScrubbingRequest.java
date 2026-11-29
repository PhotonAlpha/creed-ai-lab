package com.creed.framework.tracker.blacklist;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpSession;

/**
 * Tomcat adds the session cookie ({@code JSESSIONID}) straight onto its own response when a session is created or its
 * id changed - past every wrapper. So the response is scrubbed right after, while it is most likely not committed yet.
 */
final class SessionScrubbingRequest extends HttpServletRequestWrapper {

    private final Runnable scrub;

    SessionScrubbingRequest(HttpServletRequest request, Runnable scrub) {
        super(request);
        this.scrub = scrub;
    }

    @Override
    public HttpSession getSession(boolean create) {
        HttpSession session = super.getSession(create);
        scrub.run();
        return session;
    }

    @Override
    public HttpSession getSession() {
        return getSession(true);
    }

    @Override
    public String changeSessionId() {
        String id = super.changeSessionId();
        scrub.run();
        return id;
    }
}
