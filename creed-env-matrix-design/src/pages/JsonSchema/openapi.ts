/**
 * openapi.yaml -> JSON Schema, in the browser. Pure functions, no React: `openapi.test.mjs` runs them under node.
 *
 * The result is one self-contained JSON Schema document per request / response body: the body's schema at the
 * root and every component schema it reaches copied under `$defs` (`definitions` for draft-04), with the refs
 * rewritten to match. Refs stay refs - inlining them would loop forever on a recursive model (a tree, a category
 * with sub-categories) and turn a 20-line schema into 2000.
 *
 * Version matters, because an OpenAPI schema is only sometimes a JSON Schema:
 * - **3.1** schemas ARE JSON Schema 2020-12: copied as they are.
 * - **3.0** schemas are a dialect of draft-04 (boolean `exclusiveMinimum`, `nullable`, no `examples`), so they are
 *   converted ({@link convert30}) and labelled draft-04 - labelling them 2020-12 would silently change what
 *   `exclusiveMinimum: true` means.
 * - **Swagger 2.0** is refused with a message: a different document layout, not worth a second code path here.
 */

import { forEachSchema, isObject, mapSchemas, resolvePointer, SCHEMA_URI, unescapeToken } from '../../common/jsonSchema/index.ts';
import type { Json, JsonObject, SchemaDialect } from '../../common/jsonSchema/index.ts';

export type Direction = 'request' | 'response';
/** What an OpenAPI document's schemas are: 3.0 -> draft-04, 3.1 -> 2020-12. */
export type Dialect = Extract<SchemaDialect, 'draft-04' | '2020-12'>;

export interface OpenApiDocument {
  version: '3.0' | '3.1';
  dialect: Dialect;
  title: string;
  raw: JsonObject;
}

/** One body that can be turned into a schema: a request body or a response, per content type. */
export interface BodyTarget {
  key: string;
  direction: Direction;
  method: string;
  path: string;
  operationId?: string;
  summary?: string;
  /** response status code (`200`, `4XX`, `default`); undefined for a request body */
  status?: string;
  contentType: string;
  schema: Json;
}

/** A component schema, for "just give me the schema of `Order`" without going through an operation. */
export interface ComponentTarget {
  key: string;
  name: string;
  schema: Json;
}

export interface Conversion {
  schema: JsonObject;
  dialect: Dialect;
  /** things the user should know: an external $ref kept as is, an OAS-only format dropped ... */
  warnings: string[];
}

const METHODS = ['get', 'put', 'post', 'delete', 'options', 'head', 'patch', 'trace'];
const COMPONENT_PREFIX = '#/components/schemas/';

export class OpenApiError extends Error {}

/** `raw` is the parsed YAML / JSON (the page parses it with the `yaml` package, which reads both). */
export function readOpenApi(raw: unknown): OpenApiDocument {
  if (!isObject(raw)) {
    throw new OpenApiError('not an OpenAPI document: the top level must be an object');
  }
  if (typeof raw.swagger === 'string') {
    throw new OpenApiError(`Swagger ${raw.swagger} is not supported - convert it to OpenAPI 3 first`);
  }
  const declared = typeof raw.openapi === 'string' ? raw.openapi : '';
  const version = declared.startsWith('3.1') ? '3.1' : declared.startsWith('3.0') ? '3.0' : null;
  if (!version) {
    throw new OpenApiError(`unsupported "openapi" version '${declared || '(missing)'}' - expected 3.0.x or 3.1.x`);
  }
  const info = isObject(raw.info) ? raw.info : {};
  return {
    version,
    dialect: version === '3.1' ? '2020-12' : 'draft-04',
    title: `${typeof info.title === 'string' ? info.title : 'API'}${typeof info.version === 'string' ? ` ${info.version}` : ''}`,
    raw,
  };
}

/** Every request body and response body schema, per content type; refs to `components/*` followed. */
export function listBodies(doc: OpenApiDocument): BodyTarget[] {
  const targets: BodyTarget[] = [];
  const paths = isObject(doc.raw.paths) ? doc.raw.paths : {};
  for (const [path, rawItem] of Object.entries(paths)) {
    const item = deref(doc.raw, rawItem);
    if (!isObject(item)) continue;
    for (const method of METHODS) {
      const operation = item[method];
      if (!isObject(operation)) continue;
      const base = {
        method: method.toUpperCase(),
        path,
        operationId: typeof operation.operationId === 'string' ? operation.operationId : undefined,
        summary: typeof operation.summary === 'string' ? operation.summary : undefined,
      };
      const body = deref(doc.raw, operation.requestBody);
      for (const [contentType, schema] of mediaSchemas(doc.raw, body)) {
        targets.push({ ...base, key: `${base.method} ${path} request ${contentType}`, direction: 'request', contentType, schema });
      }
      const responses = isObject(operation.responses) ? operation.responses : {};
      for (const [status, rawResponse] of Object.entries(responses)) {
        for (const [contentType, schema] of mediaSchemas(doc.raw, deref(doc.raw, rawResponse))) {
          targets.push({
            ...base, key: `${base.method} ${path} ${status} ${contentType}`, direction: 'response', status, contentType, schema,
          });
        }
      }
    }
  }
  return targets;
}

export function listComponents(doc: OpenApiDocument): ComponentTarget[] {
  const components = isObject(doc.raw.components) && isObject(doc.raw.components.schemas) ? doc.raw.components.schemas : {};
  return Object.entries(components).map(([name, schema]) => ({ key: `component ${name}`, name, schema }));
}

function mediaSchemas(root: JsonObject, holder: Json | undefined): [string, Json][] {
  if (!isObject(holder) || !isObject(holder.content)) return [];
  return Object.entries(holder.content)
    .filter(([, media]) => isObject(media) && media.schema !== undefined)
    .map(([contentType, media]): [string, Json] => [contentType, deref(root, (media as JsonObject).schema, false) ?? null]);
}

/**
 * Follows a `$ref` to another part of the same document (`components/requestBodies`, `responses`, `pathItems`).
 * `schemas` refs are NOT followed by default: those become `$defs` entries instead.
 */
function deref(root: JsonObject, value: Json | undefined, followSchemas = true): Json | undefined {
  let current = value;
  for (let hops = 0; hops < 32 && isObject(current) && typeof current.$ref === 'string'; hops++) {
    if (!followSchemas && current.$ref.startsWith(COMPONENT_PREFIX)) return current;
    const target = resolvePointer(root, current.$ref);
    if (target === undefined) return current;
    current = target;
  }
  return current;
}

export { resolvePointer };

/**
 * The body (or component) schema as a standalone JSON Schema document for one direction.
 *
 * Direction is applied here, not in the validator: OpenAPI says a `readOnly` property is not sent in a request and a
 * `writeOnly` one is not returned - so in that direction it must not be `required` either. The validator's own
 * readOnly mode only rejects the property's presence, does nothing for `required`, and does not exist before
 * draft-07; dropping the property from `properties` and `required` behaves the same for 3.0 and 3.1.
 */
export function toJsonSchema(doc: OpenApiDocument, schema: Json, direction: Direction | 'both'): Conversion {
  const warnings: string[] = [];
  const defsKey = doc.dialect === 'draft-04' ? 'definitions' : '$defs';
  const components = isObject(doc.raw.components) && isObject(doc.raw.components.schemas) ? doc.raw.components.schemas : {};

  const used = new Set<string>();
  const collect = (node: Json | undefined) => forEachSchema(node, (object) => {
    if (doc.version === '3.1') {
      // a document bumped to 3.1 without rewriting its schemas: the validator rejects (or misreads) these
      if (typeof object.exclusiveMinimum === 'boolean' || typeof object.exclusiveMaximum === 'boolean') {
        warnings.push('boolean exclusiveMinimum / exclusiveMaximum is OpenAPI 3.0 - in 3.1 (JSON Schema 2020-12) it is the bound itself, e.g. exclusiveMinimum: 0');
      }
      if (object.nullable !== undefined) {
        warnings.push("nullable is OpenAPI 3.0 and ignored in 3.1 - use type: [string, 'null']");
      }
    }
    const ref = object.$ref;
    if (typeof ref !== 'string') return;
    if (ref.startsWith(COMPONENT_PREFIX)) {
      const name = unescapeToken(decodeURIComponent(ref.slice(COMPONENT_PREFIX.length).split('/')[0]));
      if (!used.has(name) && components[name] !== undefined) {
        used.add(name);
        collect(components[name]);
      } else if (components[name] === undefined) {
        warnings.push(`$ref '${ref}' points at a component that does not exist`);
      }
    } else if (!ref.startsWith('#')) {
      warnings.push(`external $ref '${ref}' kept as is - the validator does not fetch other documents`);
    }
  });
  collect(schema);

  const convert = (node: Json): Json => {
    const rewritten = rewriteRefs(node, defsKey, warnings);
    const converted = doc.version === '3.0' ? convert30(rewritten, warnings) : rewritten;
    return direction === 'both' ? converted : project(converted, direction, (ref) => resolveDef(ref));
  };
  // project() needs the converted $defs to see through a property that is a $ref to a readOnly schema
  const rawDefs: JsonObject = {};
  for (const name of [...used].sort()) {
    rawDefs[name] = doc.version === '3.0' ? convert30(rewriteRefs(components[name], defsKey, warnings), warnings) : rewriteRefs(components[name], defsKey, warnings);
  }
  const defsPrefix = `#/${defsKey}/`;
  const resolveDef = (ref: string): Json | undefined =>
    ref.startsWith(defsPrefix) ? rawDefs[unescapeToken(decodeURIComponent(ref.slice(defsPrefix.length)))] : undefined;

  const root = convert(schema);
  const defs: JsonObject = {};
  for (const name of Object.keys(rawDefs)) {
    defs[name] = direction === 'both' ? rawDefs[name] : project(rawDefs[name], direction, resolveDef);
  }

  const document: JsonObject = { $schema: SCHEMA_URI[doc.dialect] };
  if (isObject(root)) {
    // draft-04 ignores every keyword next to a $ref: a root that is only a ref is wrapped so `definitions` stays seen
    if (doc.dialect === 'draft-04' && typeof root.$ref === 'string') document.allOf = [root];
    else Object.assign(document, root);
  } else {
    document.allOf = [root];
  }
  if (Object.keys(defs).length > 0) document[defsKey] = defs;
  return { schema: document, dialect: doc.dialect, warnings: [...new Set(warnings)] };
}

function rewriteRefs(node: Json, defsKey: string, warnings: string[]): Json {
  return map(node, (object) => {
    if (typeof object.$ref === 'string' && object.$ref.startsWith(COMPONENT_PREFIX)) {
      return { ...object, $ref: `#/${defsKey}/${object.$ref.slice(COMPONENT_PREFIX.length)}` };
    }
    if (typeof object.$ref === 'string' && object.$ref.startsWith('#/') && !object.$ref.startsWith(`#/${defsKey}/`)) {
      warnings.push(`$ref '${object.$ref}' points outside components/schemas and will not resolve in the extracted schema`);
    }
    return object;
  });
}

/** Formats OpenAPI defines on top of JSON Schema's: as an assertion they are unknown, so they are dropped. */
const OAS_FORMATS = new Set(['int32', 'int64', 'float', 'double', 'byte', 'binary', 'password']);
/** OpenAPI 3.0 keywords JSON Schema does not have; kept out of the result rather than left as noise. */
const OAS30_ONLY = ['nullable', 'discriminator', 'xml', 'externalDocs', 'example', 'deprecated'];

/**
 * One OpenAPI 3.0 schema object -> draft-04 (applied to every nested schema by `map`):
 * - `nullable: true` -> `"null"` added to `type` (and to `enum`), or `anyOf [..., {type: null}]` without a type;
 * - `example` -> `examples: [example]`, which samplers and editors read;
 * - `discriminator`, `xml`, `externalDocs`, `deprecated` dropped;
 * - OpenAPI-only formats (`int32`, `byte`, ...) dropped: with format assertions on they are unknown formats.
 * `$ref` with siblings is left alone - OpenAPI 3.0 ignores them too, and so does draft-04.
 */
export function convert30(node: Json, warnings: string[] = []): Json {
  return map(node, (object) => {
    if (typeof object.$ref === 'string') return object;
    const result: JsonObject = {};
    for (const [key, value] of Object.entries(object)) {
      if (!OAS30_ONLY.includes(key)) result[key] = value;
    }
    if (object.example !== undefined && result.examples === undefined) result.examples = [object.example];
    if (typeof result.format === 'string' && OAS_FORMATS.has(result.format)) {
      delete result.format;
    }
    if (object.nullable === true) {
      if (typeof result.type === 'string') result.type = [result.type, 'null'];
      else if (Array.isArray(result.type) && !result.type.includes('null')) result.type = [...result.type, 'null'];
      else if (result.type === undefined) return { anyOf: [result, { type: 'null' }] };
      if (Array.isArray(result.enum) && !result.enum.includes(null)) result.enum = [...result.enum, null];
    }
    if (object.discriminator !== undefined) {
      warnings.push('discriminator dropped: JSON Schema picks the oneOf branch by trying each one');
    }
    return result;
  }, true);
}

/** Drops `readOnly` (request) / `writeOnly` (response) properties from `properties` and `required`. */
export function project(node: Json, direction: Direction, resolve: (ref: string) => Json | undefined): Json {
  const hidden = direction === 'request' ? 'readOnly' : 'writeOnly';
  const isHidden = (schema: Json): boolean => {
    if (!isObject(schema)) return false;
    if (schema[hidden] === true) return true;
    if (typeof schema.$ref === 'string') {
      const target = resolve(schema.$ref);
      return isObject(target) && target[hidden] === true;
    }
    // `allOf: [{$ref: X}], readOnly: true` is how 3.0 marks a ref read-only; that case is caught above
    return Array.isArray(schema.allOf) && schema.allOf.some((part) => isObject(part) && part[hidden] === true);
  };
  return map(node, (object) => {
    if (!isObject(object.properties)) return object;
    const properties: JsonObject = {};
    const dropped: string[] = [];
    for (const [name, schema] of Object.entries(object.properties)) {
      if (isHidden(schema)) dropped.push(name);
      else properties[name] = schema;
    }
    if (dropped.length === 0) return object;
    const result: JsonObject = { ...object, properties };
    if (Array.isArray(object.required)) result.required = object.required.filter((name) => !dropped.includes(name as string));
    if (Array.isArray(result.required) && result.required.length === 0) delete result.required;
    return result;
  });
}

/** `fn` on every schema object (booleans pass through); see `mapSchemas` for the positions walked. */
function map(node: Json, fn: (object: JsonObject) => Json, preorder = false): Json {
  return mapSchemas(node, (n) => (isObject(n) ? fn(n) : n), { preorder });
}
