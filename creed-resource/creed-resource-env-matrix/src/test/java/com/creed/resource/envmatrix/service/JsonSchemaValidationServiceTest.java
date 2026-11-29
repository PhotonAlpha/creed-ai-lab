package com.creed.resource.envmatrix.service;

import com.creed.resource.envmatrix.api.dto.JsonSchemaValidateRequest;
import com.creed.resource.envmatrix.api.dto.JsonSchemaValidateResponse;
import com.creed.resource.envmatrix.api.dto.JsonSchemaValidateResponse.Issue;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

/** The validator with no Spring context: every outcome the page distinguishes. */
class JsonSchemaValidationServiceTest {

    private final JsonSchemaValidationService service = new JsonSchemaValidationService(10_000);

    private static final String ORDER = """
            {
              "$schema": "https://json-schema.org/draft/2020-12/schema",
              "type": "object",
              "required": ["id", "items"],
              "properties": {
                "id": {"type": "string"},
                "email": {"type": "string", "format": "email"},
                "items": {"type": "array", "items": {"$ref": "#/$defs/Item"}}
              },
              "$defs": {
                "Item": {
                  "type": "object",
                  "required": ["sku"],
                  "properties": {"sku": {"type": "string"}, "price": {"type": "number", "minimum": 0}}
                }
              }
            }""";

    private JsonSchemaValidateResponse validate(String schema, String json) {
        return service.validate(new JsonSchemaValidateRequest(schema, json, null, null, null));
    }

    @Test
    void aMatchingDocumentIsValid() {
        JsonSchemaValidateResponse result = validate(ORDER, """
                {"id": "o-1", "items": [{"sku": "A", "price": 1.5}]}""");

        assertThat(result.valid()).isTrue();
        assertThat(result.errors()).isEmpty();
        assertThat(result.dialect()).isEqualTo("2020-12");
        assertThat(result.formatAssertions()).isTrue();
    }

    @Test
    void violationsCarryAJsonPointerTheKeywordAndAMessageWithoutThePathPrefix() {
        JsonSchemaValidateResponse result = validate(ORDER, """
                {"items": [{"sku": "A", "price": -1}, {"price": 2}]}""");

        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).extracting(Issue::path, Issue::keyword).containsExactlyInAnyOrder(
                tuple("", "required"),
                tuple("/items/0/price", "minimum"),
                tuple("/items/1", "required"));
        Issue minimum = result.errors().stream().filter(e -> e.keyword().equals("minimum")).findFirst().orElseThrow();
        assertThat(minimum.message()).doesNotStartWith("/items/0/price");
        assertThat(minimum.schemaLocation()).endsWith("#/$defs/Item/properties/price/minimum");
        assertThat(minimum.schemaPath()).contains("$ref");
        assertThat(minimum.line()).isNull();
    }

    @Test
    void formatIsAssertedByDefaultAndOnlyAnAnnotationWhenSwitchedOff() {
        String json = """
                {"id": "o-1", "items": [], "email": "not-an-email"}""";

        assertThat(validate(ORDER, json).errors()).extracting(Issue::path, Issue::keyword)
                .containsExactly(tuple("/email", "format"));
        JsonSchemaValidateResponse off = service.validate(new JsonSchemaValidateRequest(ORDER, json, false, null, null));
        assertThat(off.valid()).isTrue();
        assertThat(off.formatAssertions()).isFalse();
    }

    @Test
    void jsonThatIsNotJsonIsAnInvalidVerdictWithLineAndColumn() {
        JsonSchemaValidateResponse result = validate(ORDER, "{\n  \"id\": \"o-1\",\n  \"items\": [,]\n}");

        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).singleElement().satisfies(issue -> {
            assertThat(issue.keyword()).isEqualTo("syntax");
            assertThat(issue.line()).isEqualTo(3);
            assertThat(issue.column()).isPositive();
        });
    }

    @Test
    void aDuplicateKeyIsASyntaxErrorNotASilentLastWins() {
        JsonSchemaValidateResponse result = validate(ORDER, """
                {"id": "o-1", "id": 2, "items": []}""");

        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).singleElement().extracting(Issue::keyword, Issue::message)
                .satisfies(values -> {
                    assertThat(values.get(0)).isEqualTo("syntax");
                    assertThat((String) values.get(1)).contains("id");
                });
    }

    @Test
    void aSchemaThatIsNotJsonIsRejectedWithItsPosition() {
        assertThatThrownBy(() -> validate("{\"type\": }", "{}"))
                .isInstanceOf(JsonSchemaValidationService.InvalidSchemaException.class)
                .hasMessageContaining("line 1");
        assertThatThrownBy(() -> validate("[]", "{}"))
                .isInstanceOf(JsonSchemaValidationService.InvalidSchemaException.class)
                .hasMessageContaining("object or a boolean");
    }

    private static final String BASE_IRI = "https://schema.example/common/base.json";
    private static final String BASE = """
            {"$schema": "https://json-schema.org/draft/2020-12/schema",
             "$id": "https://schema.example/common/base.json",
             "$defs": {
               "Envelope": {"type": "object", "required": ["header"],
                            "properties": {"header": {"$ref": "#/$defs/Header"}}},
               "Header": {"type": "object", "required": ["channelId"], "properties": {"channelId": {"type": "string"}}}
             }}""";
    private static final String MESSAGE = """
            {"$schema": "https://json-schema.org/draft/2020-12/schema",
             "$id": "https://schema.example/message.json",
             "allOf": [
               {"$ref": "common/base.json#/$defs/Envelope"},
               {"properties": {"data": {"type": "object"}}, "required": ["data"]}
             ]}""";

    private JsonSchemaValidateResponse validate(String schema, String json, Map<String, String> resources) {
        return service.validate(new JsonSchemaValidateRequest(schema, json, null, null, resources));
    }

    @Test
    void aRefToADocumentSentAlongResolvesByItsIri() {
        Map<String, String> base = Map.of(BASE_IRI, BASE);
        assertThat(validate(MESSAGE, "{\"header\": {\"channelId\": \"c\"}, \"data\": {}}", base).valid()).isTrue();

        JsonSchemaValidateResponse result = validate(MESSAGE, "{\"header\": {}}", base);
        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).extracting(Issue::path).contains("/header", "");
    }

    @Test
    void aRefToADocumentNotSentAlongIsABrokenSchema() {
        assertThatThrownBy(() -> validate(MESSAGE, "{}"))
                .isInstanceOf(JsonSchemaValidationService.InvalidSchemaException.class);
        // sent under another IRI: the relative ref resolves to one that was not sent
        assertThatThrownBy(() -> validate(MESSAGE, "{}", Map.of("https://schema.example/other/base.json", BASE)))
                .isInstanceOf(JsonSchemaValidationService.InvalidSchemaException.class);
        for (String ref : new String[] {"https://example.org/other.json", "classpath:application.yml"}) {
            String schema = "{\"$schema\": \"https://json-schema.org/draft/2020-12/schema\", \"$ref\": \"" + ref + "\"}";
            assertThatThrownBy(() -> validate(schema, "{}", Map.of(BASE_IRI, BASE)))
                    .as(ref).isInstanceOf(JsonSchemaValidationService.InvalidSchemaException.class);
        }
    }

    @Test
    void aBrokenDocumentSentAlongIsNamedInThe422() {
        String broken = BASE.replace("#/$defs/Header", "#/$defs/Nope");
        assertThatThrownBy(() -> validate(MESSAGE, "{}", Map.of(BASE_IRI, broken)))
                .isInstanceOf(JsonSchemaValidationService.InvalidSchemaException.class)
                .hasMessageContaining(BASE_IRI).hasMessageContaining("#/$defs/Nope");
        assertThatThrownBy(() -> validate(MESSAGE, "{}", Map.of(BASE_IRI, "{")))
                .isInstanceOf(JsonSchemaValidationService.InvalidSchemaException.class)
                .hasMessageContaining(BASE_IRI);
    }

    @Test
    void resourcesMustBeKeyedByAnAbsoluteIriAndAreLimited() {
        for (String iri : new String[] {"common/base.json", "https://schema.example/base.json#/x", "classpath:schema/b.json"}) {
            assertThatThrownBy(() -> validate(MESSAGE, "{}", Map.of(iri, BASE)))
                    .as(iri).isInstanceOfSatisfying(JsonSchemaValidationService.InvalidRequestException.class,
                            e -> assertThat(e.field()).isEqualTo("resources"));
        }
        Map<String, String> many = new java.util.HashMap<>();
        for (int i = 0; i <= JsonSchemaValidationService.MAX_RESOURCES; i++) {
            many.put("https://schema.example/" + i + ".json", "{}");
        }
        assertThatThrownBy(() -> validate(MESSAGE, "{}", many))
                .isInstanceOf(JsonSchemaValidationService.InvalidRequestException.class);
    }

    @Test
    void anUnresolvableRefIsABrokenSchemaEvenForAnInstanceThatNeverReachesIt() {
        String schema = """
                {"$schema": "https://json-schema.org/draft/2020-12/schema",
                 "properties": {"a": {"$ref": "#/$defs/Missing"}}}""";

        assertThatThrownBy(() -> validate(schema, "{}"))
                .isInstanceOf(JsonSchemaValidationService.InvalidSchemaException.class)
                .hasMessageContaining("#/$defs/Missing (at /properties/a)");
    }

    @Test
    void localRefsResolveAgainstTheNearestIdAndRefsInsideDataAreIgnored() {
        String schema = """
                {"$schema": "https://json-schema.org/draft/2020-12/schema",
                 "properties": {
                   "a": {"$ref": "#/$defs/a~1b"},
                   "b": {"$id": "https://example.com/b.json", "$defs": {"x": {"type": "string"}}, "$ref": "#/$defs/x"},
                   "c": {"type": "object", "default": {"$ref": "#/nowhere"}, "examples": [{"$ref": "#/nowhere"}]}
                 },
                 "$defs": {"a/b": {"type": "integer"}}}""";

        assertThat(validate(schema, "{\"a\": 1, \"b\": \"s\"}").valid()).isTrue();
        assertThat(validate(schema, "{\"b\": 1}").errors()).extracting(Issue::path).containsExactly("/b");
    }

    @Test
    void neitherRemoteNorClasspathRefsAreLoaded() {
        for (String ref : new String[] {"https://example.com/other.json", "classpath:application.yml"}) {
            String schema = """
                    {"$schema": "https://json-schema.org/draft/2020-12/schema",
                     "properties": {"a": {"$ref": "%s"}}}""".formatted(ref);
            assertThatThrownBy(() -> validate(schema, "{\"a\": 1}")).as(ref)
                    .isInstanceOf(JsonSchemaValidationService.InvalidSchemaException.class);
        }
    }

    @Test
    void aSchemaWithItsOwnIdStillResolvesItsInternalRefs() {
        String schema = """
                {"$schema": "https://json-schema.org/draft/2020-12/schema",
                 "$id": "https://example.com/order.json",
                 "properties": {"n": {"$ref": "#/$defs/N"}},
                 "$defs": {"N": {"type": "integer"}}}""";

        assertThat(validate(schema, "{\"n\": 1}").valid()).isTrue();
        assertThat(validate(schema, "{\"n\": \"x\"}").errors()).extracting(Issue::path).containsExactly("/n");
    }

    @Test
    void theDraft04OutputOfAnOpenApi30ConversionKeepsItsBooleanExclusiveMinimum() {
        // what the page produces from an OpenAPI 3.0 schema: draft-04, nullable as a "null" type
        String schema = """
                {"$schema": "http://json-schema.org/draft-04/schema#",
                 "type": "object",
                 "properties": {
                   "qty": {"type": "integer", "minimum": 0, "exclusiveMinimum": true},
                   "note": {"type": ["string", "null"]}
                 }}""";

        JsonSchemaValidateResponse result = validate(schema, "{\"qty\": 0, \"note\": null}");
        assertThat(result.dialect()).isEqualTo("draft-04");
        assertThat(result.errors()).extracting(Issue::path).containsExactly("/qty");
        assertThat(validate(schema, "{\"qty\": 1, \"note\": \"x\"}").valid()).isTrue();
    }

    @Test
    void aSchemaWithoutDollarSchemaUsesTheRequestedDefaultDialect() {
        String schema = "{\"type\": \"integer\", \"minimum\": 0, \"exclusiveMinimum\": true}";

        JsonSchemaValidateResponse draft4 = service.validate(new JsonSchemaValidateRequest(schema, "0", null, "draft-04", null));
        assertThat(draft4.dialect()).isEqualTo("draft-04");
        assertThat(draft4.valid()).isFalse();
        // in 2020-12 exclusiveMinimum is a number; a boolean is not a keyword it can use
        assertThat(validate("{\"type\": \"integer\"}", "0").dialect()).isEqualTo("2020-12");
    }

    @Test
    void anUnknownDialectNameAndAnOversizedFieldAreRequestErrorsNamingTheField() {
        assertThatThrownBy(() -> service.validate(new JsonSchemaValidateRequest("{}", "{}", null, "draft-99", null)))
                .isInstanceOfSatisfying(JsonSchemaValidationService.InvalidRequestException.class,
                        e -> assertThat(e.field()).isEqualTo("defaultDialect"));
        String big = "[" + "1,".repeat(6_000) + "1]";
        assertThatThrownBy(() -> validate("{}", big))
                .isInstanceOfSatisfying(JsonSchemaValidationService.InvalidRequestException.class,
                        e -> assertThat(e.field()).isEqualTo("json"));
    }

    @Test
    void stripPathOnlyRemovesTheLeadingPointer() {
        assertThat(JsonSchemaValidationService.stripPath("/a", "/a: must be a string")).isEqualTo("must be a string");
        assertThat(JsonSchemaValidationService.stripPath("", ": required property 'id' not found"))
                .isEqualTo("required property 'id' not found");
        assertThat(JsonSchemaValidationService.stripPath("/a", "something else")).isEqualTo("something else");
    }
}
