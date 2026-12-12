package com.creed.resource.security.api.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/** RFC 6749 §5.1 field names, so OAuth2 tooling (and the IDE's HTTP client) reads it as a token response. */
public record TokenResponse(
        @JsonProperty("access_token") String accessToken,
        @JsonProperty("token_type") String tokenType,
        @JsonProperty("expires_in") long expiresIn,
        String scope) {
}
