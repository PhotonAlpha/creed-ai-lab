/**
 * Every subschema position any of the five drafts (and OpenAPI) has, and one walker over them. The OpenAPI converter,
 * the readOnly / writeOnly projection, the ref collector and the version converter all used to carry their own list -
 * and the lists had drifted (one of them never looked inside `dependencies`).
 *
 * Data keywords (`default`, `enum`, `const`, `examples`, `example`) are never walked: a `"$ref"` inside a default
 * value is data, not a reference. The backend's JsonSchemaValidationService.DATA_KEYWORDS is the same list.
 */
import { isObject } from './json.ts';
import type { Json, JsonObject } from './json.ts';
import { escapeToken } from './pointer.ts';

/** `{name: schema}` maps. */
export const SCHEMA_MAPS = ['properties', 'patternProperties', '$defs', 'definitions', 'dependentSchemas'] as const;
/** `[schema, ...]` lists. */
export const SCHEMA_LISTS = ['allOf', 'anyOf', 'oneOf', 'prefixItems'] as const;
/** A single schema (`items` may also be a draft-04..2019-09 tuple: a list). */
export const SCHEMA_VALUES = ['items', 'additionalItems', 'additionalProperties', 'not', 'if', 'then', 'else', 'contains',
  'propertyNames', 'unevaluatedItems', 'unevaluatedProperties'] as const;
/** Keywords whose value is data, not a schema. */
export const DATA_KEYWORDS = ['default', 'enum', 'const', 'examples', 'example'] as const;
/** Keywords whose children are named by the user: a pointer segment after one of these is a name, never a keyword. */
export const NAME_MAPS = new Set<string>([...SCHEMA_MAPS, 'dependencies']);

export type Visit = (node: Json, at: string) => Json;

/**
 * Rebuilds `node`, calling `fn` on every schema in it - objects and boolean schemas - with its JSON Pointer.
 * Children first by default (`fn` sees converted subschemas); `preorder` calls `fn` on the original node first and
 * then walks whatever it returned.
 */
export function mapSchemas(node: Json, fn: Visit, options: { preorder?: boolean; at?: string } = {}): Json {
  const { preorder = false, at = '' } = options;
  const children = (object: JsonObject, base: string): JsonObject => {
    const out: JsonObject = { ...object };
    const child = (value: Json, path: string) => mapSchemas(value, fn, { preorder, at: path });
    for (const key of SCHEMA_MAPS) {
      const value = out[key];
      if (isObject(value)) {
        out[key] = Object.fromEntries(Object.entries(value).map(([name, v]) => [name, child(v, `${base}/${key}/${escapeToken(name)}`)]));
      }
    }
    for (const key of SCHEMA_LISTS) {
      const value = out[key];
      if (Array.isArray(value)) out[key] = value.map((v, i) => child(v, `${base}/${key}/${i}`));
    }
    for (const key of SCHEMA_VALUES) {
      const value = out[key];
      if (Array.isArray(value)) out[key] = value.map((v, i) => child(v, `${base}/${key}/${i}`));
      else if (isObject(value) || typeof value === 'boolean') out[key] = child(value, `${base}/${key}`);
    }
    // draft-04..07 `dependencies`: a schema value is a subschema, an array value is a list of property names
    if (isObject(out.dependencies)) {
      out.dependencies = Object.fromEntries(Object.entries(out.dependencies).map(([name, v]) =>
        [name, Array.isArray(v) ? v : child(v, `${base}/dependencies/${escapeToken(name)}`)]));
    }
    return out;
  };
  if (preorder) {
    const mapped = fn(node, at);
    return isObject(mapped) ? children(mapped, at) : mapped;
  }
  return fn(isObject(node) ? children(node, at) : node, at);
}

/** Visits every schema object (no rebuilding). */
export function forEachSchema(node: Json | undefined, fn: (object: JsonObject, at: string) => void): void {
  if (node === undefined) return;
  mapSchemas(node, (n, at) => {
    if (isObject(n)) fn(n, at);
    return n;
  });
}

/** Rewrites every `$ref` string in a document (anywhere - refs to schemas can sit in any subschema). */
export function mapRefs(node: Json, fn: (ref: string) => string): Json {
  if (Array.isArray(node)) return node.map((v) => mapRefs(v, fn));
  if (!isObject(node)) return node;
  const out: JsonObject = {};
  for (const [key, value] of Object.entries(node)) {
    if ((DATA_KEYWORDS as readonly string[]).includes(key)) out[key] = value;
    else out[key] = key === '$ref' && typeof value === 'string' ? fn(value) : mapRefs(value, fn);
  }
  return out;
}
