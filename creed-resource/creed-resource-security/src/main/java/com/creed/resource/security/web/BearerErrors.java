package com.creed.resource.security.web;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

import java.io.IOException;

/** The RFC 6750 §3 error, as {@code WWW-Authenticate} and as a JSON body. */
final class BearerErrors {

    private BearerErrors() {
    }

    static void write(HttpServletResponse response, String error, String description) throws IOException {
        String safe = description == null ? "" : description.replace("\\", "\\\\").replace("\"", "'")
                .replaceAll("[\\r\\n]+", " ");
        response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer realm=\"" + BearerTokenAuthenticationEntryPoint.REALM
                + "\", error=\"" + error + "\", error_description=\"" + safe + "\"");
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write("{\"error\":\"" + error + "\",\"error_description\":\"" + safe + "\"}");
    }
}
