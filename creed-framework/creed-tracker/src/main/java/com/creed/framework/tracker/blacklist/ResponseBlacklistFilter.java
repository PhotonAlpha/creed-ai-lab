package com.creed.framework.tracker.blacklist;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Keeps blacklisted headers and cookies out of every response, three ways - a servlet response cannot have a header
 * removed once it is committed, and a filter's after-the-chain code often runs after that:
 * <ol>
 *   <li>{@link BlacklistedResponse}: whatever the application (or a later filter) adds is dropped as it is added;</li>
 *   <li>{@link SessionScrubbingRequest}: the container's own session cookie is removed right after it is set;</li>
 *   <li>{@link ResponseBlacklist#scrub}: before the chain (headers earlier filters added) and after it, if not
 *       committed yet.</li>
 * </ol>
 * What a filter ordered before this one adds after the chain, or Tomcat adds at commit (Date, Content-Type...), is
 * out of reach.
 */
public class ResponseBlacklistFilter extends OncePerRequestFilter {

    private final ResponseBlacklist blacklist;

    public ResponseBlacklistFilter(ResponseBlacklist blacklist) {
        this.blacklist = blacklist;
    }

    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        return false;
    }

    @Override
    protected boolean shouldNotFilterErrorDispatch() {
        return false;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (blacklist.isEmpty()) {
            chain.doFilter(request, response);
            return;
        }
        blacklist.scrub(response);
        try {
            chain.doFilter(new SessionScrubbingRequest(request, () -> blacklist.scrub(response)),
                    new BlacklistedResponse(response, blacklist));
        } finally {
            blacklist.scrub(response);
        }
    }
}
