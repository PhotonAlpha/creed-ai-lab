package com.creed.resource.security.api.dto;

import java.time.Instant;

/** @param owner the {@code sub} of the token that created it */
public record Note(long id, String title, String content, String owner, Instant createdAt) {
}
