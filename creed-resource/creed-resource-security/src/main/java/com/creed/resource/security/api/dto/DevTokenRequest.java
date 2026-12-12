package com.creed.resource.security.api.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * {@code POST /dev/token}.
 *
 * @param subject {@code sub} of the token
 * @param scope   space-separated scopes, e.g. {@code "notes.read notes.write"}
 */
public record DevTokenRequest(@NotBlank String subject, @NotBlank String scope) {
}
