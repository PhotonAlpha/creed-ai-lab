package com.creed.resource.envmatrix.api.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * @param valid            no errors - neither a syntax error in {@code json} nor a schema violation
 * @param dialect          the dialect the schema was evaluated with ({@code $schema}, else the request's default)
 * @param formatAssertions whether {@code format} was asserted
 * @param errors           in the validator's order; a syntax error is the only entry when {@code json} is not JSON
 */
public record JsonSchemaValidateResponse(boolean valid, String dialect, boolean formatAssertions,
                                         List<Issue> errors) {

    /**
     * @param path           JSON Pointer into the instance ({@code ""} = the root), what the page highlights
     * @param keyword        the failing keyword ({@code required}, {@code type} ...), {@code syntax} for unparseable JSON
     * @param message        human-readable, without the path prefix the validator puts in front
     * @param schemaPath     evaluation path through the schema ({@code /properties/items/items/$ref/...})
     * @param schemaLocation where the keyword is written ({@code #/$defs/Item/properties/price/minimum})
     * @param line           1-based, syntax errors only
     * @param column         1-based, syntax errors only
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Issue(String path, String keyword, String message, String schemaPath, String schemaLocation,
                        Integer line, Integer column) {
    }
}
