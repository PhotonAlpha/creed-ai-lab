package com.creed.resource.security.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;

import java.io.IOException;

/**
 * 401 with an RFC 6750 §3 challenge. No token: {@code WWW-Authenticate: Bearer realm="…"}. A token that failed
 * ({@link InvalidAccessTokenException}): {@code error="invalid_token"} plus why, also as a JSON body.
 */
public class BearerTokenAuthenticationEntryPoint implements AuthenticationEntryPoint {

    static final String REALM = "creed-resource-security";

    @Override
    public void commence(HttpServletRequest request, HttpServletResponse response, AuthenticationException ex)
            throws IOException {
        response.setStatus(HttpStatus.UNAUTHORIZED.value());
        if (ex instanceof InvalidAccessTokenException) {
            BearerErrors.write(response, "invalid_token", ex.getMessage());
        } else {
            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer realm=\"" + REALM + "\"");
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.getWriter().write("{\"error\":\"unauthorized\",\"error_description\":\"a bearer token is required\"}");
        }
    }
}
