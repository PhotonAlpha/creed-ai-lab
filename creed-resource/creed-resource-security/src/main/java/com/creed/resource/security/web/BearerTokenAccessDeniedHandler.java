package com.creed.resource.security.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.csrf.CsrfException;

import java.io.IOException;

/**
 * 403. The CSRF filter reports through this handler too, so the two are told apart: a missing / bad CSRF token is
 * {@code {"error":"csrf"}} without a Bearer challenge (no token would help - the request had none to begin with);
 * anything else - URL rule, {@code @PreAuthorize} - is RFC 6750's {@code error="insufficient_scope"}.
 */
public class BearerTokenAccessDeniedHandler implements AccessDeniedHandler {

    @Override
    public void handle(HttpServletRequest request, HttpServletResponse response, AccessDeniedException ex)
            throws IOException {
        response.setStatus(HttpStatus.FORBIDDEN.value());
        if (ex instanceof CsrfException) {
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.getWriter().write("{\"error\":\"csrf\",\"error_description\":\"state-changing request without a"
                    + " bearer token\"}");
            return;
        }
        BearerErrors.write(response, "insufficient_scope", "the token does not allow this request");
    }
}
