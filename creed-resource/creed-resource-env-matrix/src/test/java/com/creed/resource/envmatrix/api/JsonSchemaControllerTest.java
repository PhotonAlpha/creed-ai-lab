package com.creed.resource.envmatrix.api;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The HTTP contract of the JSON Schema page: 200 verdicts, 422 for an unusable schema, 400 for a bad request. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class JsonSchemaControllerTest {

    private static final String URL = "/api/env-matrix/json-schema/validate";
    private static final String SCHEMA = """
            {"$schema": "https://json-schema.org/draft/2020-12/schema",
             "type": "object", "required": ["id"], "properties": {"id": {"type": "string"}}}""";

    @Autowired
    MockMvc mockMvc;
    @Autowired
    ObjectMapper objectMapper;

    private ResultActions post(Map<String, Object> body) throws Exception {
        return mockMvc.perform(MockMvcRequestBuilders.post(URL)
                .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body)));
    }

    private static Map<String, Object> body(String schema, String json) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("schema", schema);
        body.put("json", json);
        return body;
    }

    @Test
    void validAndInvalidInstancesAreBoth200() throws Exception {
        post(body(SCHEMA, "{\"id\": \"a\"}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(true))
                .andExpect(jsonPath("$.dialect").value("2020-12"))
                .andExpect(jsonPath("$.errors", hasSize(0)));
        post(body(SCHEMA, "{\"id\": 1}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(false))
                .andExpect(jsonPath("$.errors[0].path").value("/id"))
                .andExpect(jsonPath("$.errors[0].keyword").value("type"))
                .andExpect(jsonPath("$.errors[0].line").doesNotExist());
    }

    @Test
    void unparseableJsonIsA200WithASyntaxError() throws Exception {
        post(body(SCHEMA, "{\"id\": ")).andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(false))
                .andExpect(jsonPath("$.errors[0].keyword").value("syntax"))
                .andExpect(jsonPath("$.errors[0].line").value(1));
    }

    @Test
    void anUnusableSchemaIs422() throws Exception {
        post(body("{\"$ref\": \"https://example.com/x.json\"}", "{}")).andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error").value("invalid_schema"));
    }

    @Test
    void aMissingFieldOrAnUnknownDialectIs400NamingTheField() throws Exception {
        Map<String, Object> noSchema = body(null, "{}");
        post(noSchema).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("validation_failed"))
                .andExpect(jsonPath("$.fields[0].field").value("schema"));
        Map<String, Object> dialect = body(SCHEMA, "{}");
        dialect.put("defaultDialect", "draft-99");
        post(dialect).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fields[0].field").value("defaultDialect"));
    }

    @Test
    void documentsSentAlongResolveRefsAndNothingElseIsLoaded() throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("schema", """
                {"$schema": "https://json-schema.org/draft/2020-12/schema", "$id": "https://schema.example/m.json",
                 "$ref": "common/base.json#/$defs/Id"}""");
        body.put("json", "7");
        body.put("resources", Map.of("https://schema.example/common/base.json",
                "{\"$defs\": {\"Id\": {\"type\": \"string\"}}}"));
        post(body).andExpect(status().isOk()).andExpect(jsonPath("$.valid").value(false));

        body.remove("resources");
        post(body).andExpect(status().isUnprocessableEntity());
    }
}
