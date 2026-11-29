package com.creed.resource.envmatrix.api.dto;

import com.creed.resource.envmatrix.service.JsonSchemaValidationService;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.util.Map;

/**
 * Both documents travel as text, not as nested JSON: the tool's job includes telling the user the input is not JSON
 * at all (with a line and column), which a JSON body field could never carry.
 *
 * @param schema           the JSON Schema; its {@code $schema} picks the dialect
 * @param json             the instance to validate
 * @param formatAssertions {@code format} as an assertion ({@code email}, {@code date-time} ... must match), default
 *                         {@code true}. Since 2019-09 {@code format} is only an annotation unless switched on - a
 *                         wrong date would otherwise come back "valid"
 * @param defaultDialect   the dialect for a schema without {@code $schema}: {@code draft-04}, {@code draft-06},
 *                         {@code draft-07}, {@code 2019-09}, {@code 2020-12} (default); see
 *                         {@link JsonSchemaValidationService#DIALECTS}
 * @param resources        other documents the schema {@code $ref}s, by absolute IRI (their {@code $id}), as text -
 *                         e.g. the {@code base.json} a generated message schema points at with
 *                         {@code common/base.json#/$defs/Envelope}. Nothing else is ever loaded; optional
 */
public record JsonSchemaValidateRequest(
        @NotBlank String schema,
        @NotNull String json,
        Boolean formatAssertions,
        String defaultDialect,
        Map<String, String> resources) {
}
