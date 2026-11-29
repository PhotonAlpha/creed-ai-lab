package com.creed.resource.envmatrix.service;

import com.creed.resource.envmatrix.api.dto.JsonSchemaValidateRequest;
import com.creed.resource.envmatrix.api.dto.JsonSchemaValidateResponse;
import com.creed.resource.envmatrix.api.dto.JsonSchemaValidateResponse.Issue;
import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaException;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SchemaRegistryConfig;
import com.networknt.schema.SpecificationVersion;
import com.networknt.schema.path.PathType;
import com.networknt.schema.serialization.JsonMapperFactory;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.TokenStreamLocation;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.MissingNode;

import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The JSON Schema page's only server-side step: is this JSON valid against this schema. Generating schemas and
 * samples happens in the browser; this is the single judge, so every page and script gets the same answer.
 *
 * <p>Three outcomes, kept apart on purpose:
 * <ul>
 *   <li>{@code json} is not JSON - a {@code valid: false} answer with one {@code syntax} issue (line, column): the
 *       instance is what is being judged, and "not JSON" is a verdict on it;</li>
 *   <li>the schema is broken (not JSON, a {@code $ref} that does not resolve, an unknown {@code $schema}) -
 *       {@link InvalidSchemaException}, a 422: there is nothing to judge the instance against;</li>
 *   <li>otherwise the validator's errors, each with a JSON Pointer the page can highlight.</li>
 * </ul>
 */
@Service
@Slf4j
public class JsonSchemaValidationService {

    /** {@code defaultDialect} values, as the page offers them. */
    public static final Map<String, SpecificationVersion> DIALECTS = dialects();

    private static final String DEFAULT_DIALECT = "2020-12";

    /**
     * networknt's own mapper (it carries the validator's tree deserializer), plus duplicate-key detection: Jackson
     * otherwise keeps the last of two equal keys, and a validator that silently drops one of them would call a
     * document valid that other parsers read differently.
     */
    private static final ObjectMapper MAPPER = ((JsonMapper) JsonMapperFactory.getInstance()).rebuild()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build();

    /** {@code resources}: enough for an envelope split over a few files, not a way to upload a schema library. */
    static final int MAX_RESOURCES = 20;

    private final int maxChars;

    public JsonSchemaValidationService(@Value("${env-matrix.json-schema.max-chars:2000000}") int maxChars) {
        this.maxChars = maxChars;
    }

    public JsonSchemaValidateResponse validate(JsonSchemaValidateRequest request) {
        requireSize("schema", request.schema());
        requireSize("json", request.json());
        boolean formatAssertions = !Boolean.FALSE.equals(request.formatAssertions());
        SpecificationVersion fallback = dialect(request.defaultDialect());

        Map<String, String> resources = resources(request.resources());

        JsonNode schemaNode = parseSchema(request.schema());
        requireLocalRefsResolve(schemaNode);
        SpecificationVersion version = SpecificationVersion.fromSchemaNode(schemaNode).orElse(fallback);
        Schema schema = load(schemaNode, fallback, formatAssertions, resources);
        String dialect = label(version);

        JsonNode instance;
        try {
            instance = MAPPER.readTree(request.json());
        } catch (JacksonException e) {
            return new JsonSchemaValidateResponse(false, dialect, formatAssertions, List.of(syntax(e)));
        }
        List<Error> errors;
        try {
            errors = schema.validate(instance);
        } catch (SchemaException e) {
            // a $ref only reached for this instance (preload covers the rest)
            throw new InvalidSchemaException(e.getMessage(), e);
        }
        return new JsonSchemaValidateResponse(errors.isEmpty(), dialect, formatAssertions,
                errors.stream().map(JsonSchemaValidationService::issue).toList());
    }

    private void requireSize(String field, String value) {
        if (value != null && value.length() > maxChars) {
            throw new InvalidRequestException(field, field + " is " + value.length() + " characters, the limit is "
                    + maxChars + " (env-matrix.json-schema.max-chars)");
        }
    }

    /**
     * The other documents the schema refers to (a shared {@code base.json}), by absolute IRI. Each is checked like the
     * schema itself - JSON, size, its own {@code #/...} refs - so a broken one is a 422 naming it, not a confusing
     * failure deep inside the validator. The page generates them; nothing is stored here.
     */
    private Map<String, String> resources(Map<String, String> given) {
        if (given == null || given.isEmpty()) {
            return Map.of();
        }
        if (given.size() > MAX_RESOURCES) {
            throw new InvalidRequestException("resources", given.size() + " documents, the limit is " + MAX_RESOURCES);
        }
        for (Map.Entry<String, String> entry : given.entrySet()) {
            String iri = entry.getKey();
            if (!isAbsoluteIri(iri)) {
                throw new InvalidRequestException("resources", "'" + iri + "' is not an absolute IRI without a fragment"
                        + " - use the document's $id, e.g. https://schema.example/common/base.json");
            }
            requireSize("resources", entry.getValue());
            try {
                requireLocalRefsResolve(parseSchema(entry.getValue()));
            } catch (InvalidSchemaException e) {
                throw new InvalidSchemaException(iri + ": " + e.getMessage(), e);
            }
        }
        return given;
    }

    private static boolean isAbsoluteIri(String iri) {
        try {
            URI uri = new URI(iri);
            return uri.isAbsolute() && uri.getFragment() == null && !"classpath".equalsIgnoreCase(uri.getScheme());
        } catch (URISyntaxException e) {
            return false;
        }
    }

    private static SpecificationVersion dialect(String name) {
        String key = name == null || name.isBlank() ? DEFAULT_DIALECT : name.trim();
        SpecificationVersion version = DIALECTS.get(key);
        if (version == null) {
            throw new InvalidRequestException("defaultDialect", "unknown dialect '" + key + "', expected one of "
                    + DIALECTS.keySet());
        }
        return version;
    }

    private static JsonNode parseSchema(String text) {
        JsonNode node;
        try {
            node = MAPPER.readTree(text);
        } catch (JacksonException e) {
            Issue issue = syntax(e);
            throw new InvalidSchemaException("schema is not valid JSON (line " + issue.line() + ", column "
                    + issue.column() + "): " + issue.message(), e);
        }
        if (node == null || !(node.isObject() || node.isBoolean())) {
            throw new InvalidSchemaException("a schema is a JSON object or a boolean", null);
        }
        return node;
    }

    /**
     * A new registry per call, never a shared one: the registry caches schemas by {@code $id}, so a shared one would
     * keep answering with the first schema a user posted under an id, however they edited it since - and grow
     * without bound.
     */
    private static Schema load(JsonNode schemaNode, SpecificationVersion fallback, boolean formatAssertions,
                               Map<String, String> resources) {
        SchemaRegistryConfig config = SchemaRegistryConfig.builder()
                .formatAssertionsEnabled(formatAssertions)
                .pathType(PathType.JSON_POINTER)
                // resolve every $ref now, so a broken schema is a 422 even for an instance that never reaches it
                .preloadSchema(true)
                .build();
        SchemaRegistry registry = SchemaRegistry.withDefaultDialect(fallback, builder -> builder
                .schemaRegistryConfig(config)
                // Documents sent with the request (a base.json the schema $refs), served by their IRI.
                .schemas(resources)
                // Remote fetching is off by default; this also shuts the classpath loader, which would otherwise
                // read "classpath:..." refs off this application's classpath. Only the meta-schemas (mapped onto
                // the validator's bundled copies, never fetched) and the documents sent along get through.
                .schemaLoader(loader -> loader.allow(iri -> isMetaSchema(iri.toString())
                        || resources.containsKey(iri.toString()))));
        try {
            return registry.getSchema(schemaNode);
        } catch (SchemaException e) {
            throw new InvalidSchemaException(e.getMessage(), e);
        } catch (RuntimeException e) {
            // an unknown $schema and friends surface as plain runtime exceptions
            log.debug("schema rejected", e);
            throw new InvalidSchemaException(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(), e);
        }
    }

    /** Keywords whose value is data, not a schema: a "$ref" key inside one is not a reference. */
    private static final Set<String> DATA_KEYWORDS = Set.of("default", "examples", "example", "const", "enum");

    /**
     * Every in-document {@code $ref} ({@code #/...}) must point at something. The validator only resolves one when an
     * instance reaches it - even with {@code preloadSchema} - so a typo in a branch the sample does not take would
     * otherwise come back "valid". A subschema with its own {@code $id} / {@code id} is the base of the
     * {@code #/...} refs inside it. Anchors ({@code #name}) and refs to other documents are left to the validator.
     */
    static void requireLocalRefsResolve(JsonNode schema) {
        List<String> missing = new ArrayList<>();
        collectMissingRefs(schema, schema, "", missing);
        if (!missing.isEmpty()) {
            throw new InvalidSchemaException("unresolvable $ref: " + String.join(", ", missing), null);
        }
    }

    private static void collectMissingRefs(JsonNode node, JsonNode base, String at, List<String> missing) {
        if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                collectMissingRefs(node.get(i), base, at + "/" + i, missing);
            }
            return;
        }
        if (!node.isObject()) {
            return;
        }
        JsonNode resourceBase = !at.isEmpty() && (isIdString(node.get("$id")) || isIdString(node.get("id")))
                ? node : base;
        JsonNode ref = node.get("$ref");
        if (ref != null && ref.isString() && ref.asString().startsWith("#/")) {
            if (resolve(resourceBase, ref.asString().substring(1)).isMissingNode()) {
                missing.add(ref.asString() + " (at " + (at.isEmpty() ? "/" : at) + ")");
            }
        }
        for (Map.Entry<String, JsonNode> property : node.properties()) {
            if (!DATA_KEYWORDS.contains(property.getKey()) && !property.getKey().equals("$ref")) {
                collectMissingRefs(property.getValue(), resourceBase, at + "/" + escape(property.getKey()), missing);
            }
        }
    }

    private static boolean isIdString(JsonNode id) {
        return id != null && id.isString() && !id.asString().startsWith("#");
    }

    /** A URI fragment is percent-encoded on top of the JSON Pointer escaping. */
    private static JsonNode resolve(JsonNode base, String pointer) {
        try {
            return base.at(URLDecoder.decode(pointer.replace("+", "%2B"), StandardCharsets.UTF_8));
        } catch (IllegalArgumentException e) {
            return MissingNode.getInstance();
        }
    }

    private static String escape(String key) {
        return key.replace("~", "~0").replace("/", "~1");
    }

    static boolean isMetaSchema(String iri) {
        return iri.startsWith("https://json-schema.org/") || iri.startsWith("http://json-schema.org/");
    }

    private static Issue issue(Error error) {
        String path = error.getInstanceLocation() == null ? "" : error.getInstanceLocation().toString();
        return new Issue(path, error.getKeyword(), stripPath(path, error.getMessage()),
                error.getEvaluationPath() == null ? null : error.getEvaluationPath().toString(),
                error.getSchemaLocation() == null ? null : error.getSchemaLocation().toString(),
                null, null);
    }

    /** The validator prefixes every message with the instance path; the page shows the path in its own column. */
    static String stripPath(String path, String message) {
        if (message == null) {
            return null;
        }
        String prefix = path + ": ";
        return message.startsWith(prefix) ? message.substring(prefix.length()) : message;
    }

    private static Issue syntax(JacksonException e) {
        TokenStreamLocation location = e.getLocation();
        Integer line = location == null || location.getLineNr() < 1 ? null : location.getLineNr();
        Integer column = location == null || location.getColumnNr() < 1 ? null : location.getColumnNr();
        return new Issue("", "syntax", e.getOriginalMessage(), null, null, line, column);
    }

    private static String label(SpecificationVersion version) {
        return DIALECTS.entrySet().stream().filter(entry -> entry.getValue() == version)
                .map(Map.Entry::getKey).findFirst().orElse(version.name());
    }

    private static Map<String, SpecificationVersion> dialects() {
        Map<String, SpecificationVersion> map = new LinkedHashMap<>();
        map.put("draft-04", SpecificationVersion.DRAFT_4);
        map.put("draft-06", SpecificationVersion.DRAFT_6);
        map.put("draft-07", SpecificationVersion.DRAFT_7);
        map.put("2019-09", SpecificationVersion.DRAFT_2019_09);
        map.put("2020-12", SpecificationVersion.DRAFT_2020_12);
        return Collections.unmodifiableMap(map);
    }

    /** The schema itself cannot be used: 422, with the validator's reason. */
    public static class InvalidSchemaException extends RuntimeException {
        public InvalidSchemaException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** A request field that is wrong regardless of content (size, an unknown dialect name): 400 naming it. */
    public static class InvalidRequestException extends RuntimeException {
        private final String field;

        public InvalidRequestException(String field, String message) {
            super(message);
            this.field = field;
        }

        public String field() {
            return field;
        }
    }
}
