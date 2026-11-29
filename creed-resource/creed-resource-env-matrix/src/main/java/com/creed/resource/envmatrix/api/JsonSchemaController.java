package com.creed.resource.envmatrix.api;

import com.creed.resource.envmatrix.api.dto.JsonSchemaValidateRequest;
import com.creed.resource.envmatrix.api.dto.JsonSchemaValidateResponse;
import com.creed.resource.envmatrix.service.JsonSchemaValidationService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * JSON Schema page (development tool).
 *
 * <pre>
 * POST /json-schema/validate   {schema, json, formatAssertions?, defaultDialect?, resources?: {iri: schema}}
 *                              -> 200 {valid, dialect, formatAssertions, errors: [{path, keyword, message, schemaPath, schemaLocation, line?, column?}]}
 *                              -> 422 invalid_schema   (the schema itself is unusable)
 *                              -> 400 validation_failed (a field missing / too large / an unknown dialect name)
 * </pre>
 *
 * OpenAPI parsing, OpenAPI -> JSON Schema, sample generation and JSON -> schema inference all run in the browser;
 * validation is here so there is one judge. {@code json} that is not JSON is a 200 with {@code valid: false} and
 * one {@code syntax} error - it is the instance being judged.
 */
@RestController
@RequestMapping("/api/env-matrix/json-schema")
@RequiredArgsConstructor
public class JsonSchemaController {

    private final JsonSchemaValidationService validation;

    @PostMapping("/validate")
    public JsonSchemaValidateResponse validate(@Valid @RequestBody JsonSchemaValidateRequest body) {
        return validation.validate(body);
    }
}
