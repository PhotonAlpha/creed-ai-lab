/**
 * JSON Schema dialect conversion: draft-04 / 06 / 07 / 2019-09 / 2020-12, either direction. Pure, no React.
 *
 * Changing `$schema` alone is not a conversion: the same meaning is spelled differently per draft
 * (`exclusiveMinimum: true` + `minimum` vs `exclusiveMinimum: <bound>`, `definitions` vs `$defs`, tuple `items` vs
 * `prefixItems` ...), and a keyword under the wrong draft is either rejected or silently means something else.
 *
 * Two passes: **up** to 2020-12 (lossless - every older keyword has a newer spelling), then **down** to the target.
 * Down is lossy where the older draft has no way to say it (`unevaluatedProperties`, `if`/`then`/`else` before
 * draft-07, `contains` before draft-06 ...): such a keyword is dropped and named in `warnings`, never silently.
 */

import { isObject } from './json.ts';
import type { Json, JsonObject } from './json.ts';
import { rank, SCHEMA_URI } from './dialect.ts';
import type { SchemaDialect } from './dialect.ts';
import { mapRefs, mapSchemas, NAME_MAPS } from './walk.ts';

export interface DialectConversion {
  schema: Json;
  from: SchemaDialect;
  to: SchemaDialect;
  /** what could not be carried over (or changed shape), each with where it was */
  warnings: string[];
}

export function convertDialect(schema: Json, from: SchemaDialect, to: SchemaDialect): DialectConversion {
  if (from === to) return { schema, from, to, warnings: [] };
  const warnings: string[] = [];
  const up = rank(from) < rank('2020-12') ? mapSchemas(schema, (node, at) => upgrade(node, at, from, warnings)) : schema;
  const upRefs = rewriteRefs(up, from, '2020-12');
  const down = to === '2020-12' ? upRefs : mapSchemas(upRefs, (node, at) => downgrade(node, at, to, warnings));
  const result = rewriteRefs(down, '2020-12', to);
  if (isObject(result)) {
    // `$schema` first, so the converted document reads like a hand-written one
    const { $schema: _ignored, ...rest } = result;
    void _ignored;
    return { schema: { $schema: SCHEMA_URI[to], ...rest }, from, to, warnings: dedupe(warnings) };
  }
  return { schema: result, from, to, warnings: dedupe(warnings) };
}

function dedupe(list: string[]): string[] {
  return [...new Set(list)];
}

const where = (at: string) => (at === '' ? '/' : at);

// ---------------------------------------------------------------------------------------------------------------
// Up: older draft -> 2020-12. Lossless.

/** Keywords that may sit next to `$ref` without changing what it means, in any draft. */
const REF_COMPANIONS = new Set(['$ref', '$schema', '$id', 'id', '$comment', 'title', 'description', 'definitions', '$defs',
  'examples', 'default', 'deprecated', 'readOnly', 'writeOnly']);

function upgrade(node: Json, at: string, from: SchemaDialect, warnings: string[]): Json {
  if (!isObject(node)) return node;
  const out: JsonObject = { ...node };

  if (rank(from) < rank('2019-09') && typeof out.$ref === 'string') {
    // up to draft-07 everything beside $ref is ignored; from 2019-09 it applies - keeping it would change the meaning
    const ignored = Object.keys(out).filter((key) => !REF_COMPANIONS.has(key));
    if (ignored.length > 0) {
      for (const key of ignored) delete out[key];
      warnings.push(`${where(at)}: ${ignored.join(', ')} next to $ref was ignored in ${from} and is dropped (it would apply in 2019-09+)`);
    }
  }
  if (from === 'draft-04') {
    if (typeof out.id === 'string') {
      out.$id = out.id;
      delete out.id;
    }
    for (const [exclusive, bound] of [['exclusiveMinimum', 'minimum'], ['exclusiveMaximum', 'maximum']] as const) {
      if (typeof out[exclusive] !== 'boolean') continue;
      if (out[exclusive] === true && typeof out[bound] === 'number') {
        out[exclusive] = out[bound];
        delete out[bound];
      } else {
        delete out[exclusive];
      }
    }
  }
  if (rank(from) < rank('2019-09')) {
    if (isObject(out.definitions)) {
      out.$defs = { ...(isObject(out.$defs) ? out.$defs : {}), ...out.definitions };
      delete out.definitions;
    }
    if (isObject(out.dependencies)) {
      const required: JsonObject = {};
      const schemas: JsonObject = {};
      for (const [name, value] of Object.entries(out.dependencies)) {
        if (Array.isArray(value)) required[name] = value;
        else schemas[name] = value;
      }
      delete out.dependencies;
      if (Object.keys(required).length) out.dependentRequired = required;
      if (Object.keys(schemas).length) out.dependentSchemas = schemas;
    }
  }
  if (rank(from) < rank('2020-12')) {
    if (Array.isArray(out.items)) {
      out.prefixItems = out.items;
      delete out.items;
      if (out.additionalItems !== undefined) out.items = out.additionalItems;
    }
    delete out.additionalItems; // without tuple items it had no effect
    if (typeof out.$recursiveRef === 'string' || out.$recursiveAnchor !== undefined) {
      warnings.push(`${where(at)}: $recursiveRef / $recursiveAnchor (2019-09) have no exact 2020-12 equivalent - left as is, review by hand`);
    }
  }
  return out;
}

// ---------------------------------------------------------------------------------------------------------------
// Down: 2020-12 -> older draft. Lossy where the older draft has no spelling.

/** Keyword -> the first draft that has it. Absent from the target = dropped with a warning. */
const INTRODUCED: Record<string, SchemaDialect> = {
  const: 'draft-06', contains: 'draft-06', propertyNames: 'draft-06',
  if: 'draft-07', then: 'draft-07', else: 'draft-07',
  unevaluatedProperties: '2019-09', unevaluatedItems: '2019-09', minContains: '2019-09', maxContains: '2019-09',
  $anchor: '2019-09', dependentRequired: '2019-09', dependentSchemas: '2019-09',
  $dynamicRef: '2020-12', $dynamicAnchor: '2020-12', prefixItems: '2020-12',
};

function downgrade(node: Json, at: string, to: SchemaDialect, warnings: string[]): Json {
  if (typeof node === 'boolean') {
    // boolean schemas arrived in draft-06
    return to === 'draft-04' ? (node ? {} : { not: {} }) : node;
  }
  if (!isObject(node)) return node;
  let out: JsonObject = { ...node };

  if (rank(to) < rank('2020-12') && Array.isArray(out.prefixItems)) {
    const rest = out.items;
    out.items = out.prefixItems;
    delete out.prefixItems;
    if (rest !== undefined) out.additionalItems = rest;
  }
  if (rank(to) < rank('2019-09')) {
    if (isObject(out.$defs)) {
      out.definitions = { ...(isObject(out.definitions) ? out.definitions : {}), ...out.$defs };
      delete out.$defs;
    }
    if (isObject(out.dependentRequired) || isObject(out.dependentSchemas)) {
      out.dependencies = {
        ...(isObject(out.dependentSchemas) ? out.dependentSchemas : {}),
        ...(isObject(out.dependentRequired) ? out.dependentRequired : {}),
      };
      delete out.dependentRequired;
      delete out.dependentSchemas;
    }
  }
  if (to === 'draft-04') {
    // the two places draft-04 already takes a boolean: keep it rather than the {} / {not: {}} spelled out above
    for (const key of ['additionalItems', 'additionalProperties']) {
      const value = out[key];
      if (isObject(value) && Object.keys(value).length === 0) out[key] = true;
      else if (isObject(value) && Object.keys(value).length === 1 && isObject(value.not) && Object.keys(value.not).length === 0) out[key] = false;
    }
    if (out.const !== undefined) {
      out.enum = [out.const];
      delete out.const;
    }
    if (typeof out.$id === 'string') {
      out.id = out.$id;
      delete out.$id;
    }
    for (const [exclusive, bound] of [['exclusiveMinimum', 'minimum'], ['exclusiveMaximum', 'maximum']] as const) {
      if (typeof out[exclusive] !== 'number') continue;
      const limit = out[exclusive] as number;
      const current = out[bound];
      const stricter = typeof current !== 'number'
        || (exclusive === 'exclusiveMinimum' ? limit >= current : limit <= current);
      if (stricter) {
        out[bound] = limit;
        out[exclusive] = true;
      } else {
        delete out[exclusive]; // the inclusive bound is already the tighter one
      }
    }
  }

  for (const [keyword, since] of Object.entries(INTRODUCED)) {
    if (out[keyword] !== undefined && rank(to) < rank(since)) {
      delete out[keyword];
      warnings.push(`${where(at)}: ${keyword} does not exist before ${since} - dropped, so ${to} accepts more than the original`);
    }
  }

  // From 2019-09 keywords beside $ref apply; up to draft-07 they are ignored. allOf keeps them in force.
  if (rank(to) < rank('2019-09') && typeof out.$ref === 'string') {
    const siblings = Object.keys(out).filter((key) => !REF_COMPANIONS.has(key));
    if (siblings.length > 0) {
      const { $ref, ...rest } = out;
      out = { ...rest, allOf: [...(Array.isArray(rest.allOf) ? rest.allOf : []), { $ref }] };
    }
  }
  return out;
}

// ---------------------------------------------------------------------------------------------------------------
// $ref pointers follow the renamed containers.

function rewriteRefs(node: Json, from: SchemaDialect, to: SchemaDialect): Json {
  const toNew = rank(from) < rank(to);
  const rename = (ref: string): string => {
    if (!ref.startsWith('#/')) return ref;
    const segments = ref.slice(2).split('/');
    for (let i = 0; i < segments.length; i++) {
      if (i > 0 && NAME_MAPS.has(segments[i - 1])) continue;
      const segment = segments[i];
      const next = segments[i + 1];
      const indexed = next !== undefined && /^\d+$/.test(next);
      if (toNew) {
        if (segment === 'definitions' && rank(to) >= rank('2019-09')) segments[i] = '$defs';
        else if (segment === 'dependencies' && rank(to) >= rank('2019-09')) segments[i] = 'dependentSchemas';
        else if (segment === 'items' && indexed && rank(to) >= rank('2020-12')) segments[i] = 'prefixItems';
      } else {
        if (segment === '$defs' && rank(to) < rank('2019-09')) segments[i] = 'definitions';
        else if (segment === 'dependentSchemas' && rank(to) < rank('2019-09')) segments[i] = 'dependencies';
        else if (segment === 'prefixItems' && rank(to) < rank('2020-12')) segments[i] = 'items';
      }
    }
    return `#/${segments.join('/')}`;
  };
  return mapRefs(node, rename);
}
