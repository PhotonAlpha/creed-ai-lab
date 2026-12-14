package com.creed.resource.jdbc.api.dto;

import java.util.List;

public record PageResponse<T>(List<T> items, long total, int page, int size) {
}
