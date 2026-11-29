/**
 * Field rules on top of an inferred schema: which fields are required, which strings may not be empty, which may be
 * null. A sample cannot say any of this - `required` from inference is "every key seen" - so the page lists every
 * field and lets the user decide, per path, or paste a field list copied from the interface spec.
 *
 * `required` in JSON Schema only checks that the key is there: `"channelId": ""` passes. A required string therefore
 * gets `minLength: 1` (or, with `noBlank`, `pattern: "\\S"` - at least one non-space character). An optional field
 * that is present may be empty (the agreed convention), unless the user ticks "not empty" for it.
 *
 * The same rules are applied to the message schema and to the common JSON before its parts are cut out, so a field
 * of `RequesterContext` gets its constraint inside `$defs` / base.json too. Pure functions: `fields.test.mts`.
 */
import { isObject } from '../../common/jsonSchema/index.ts';
import type { Json, JsonObject } from '../../common/jsonSchema/index.ts';

export interface FieldOverride {
  /** the real type of a field the sample only shows as `null` (`"remark": null`) */
  type?: string;
  required?: boolean;
  nonEmpty?: boolean;
  nullable?: boolean;
}

export interface FieldRules {
  /** by field path (`serviceRequestHeader.requesterContext.channelId`, `items[].sku`) */
  overrides: Record<string, FieldOverride>;
  /** required strings get `minLength: 1` / `pattern` (default on) */
  nonEmptyRequired: boolean;
  /** "not empty" also rejects whitespace only: `pattern: "\\S"` instead of `minLength: 1` */
  noBlank: boolean;
}

export interface Field {
  path: string;
  type: string;
  required: boolean;
  nonEmpty: boolean;
  nullable: boolean;
  /** strings only: "not empty" means nothing for a number */
  isString: boolean;
  /** the sample says only `null`: the page offers a type to pick (kept once picked) */
  retypable: boolean;
  overridden: boolean;
}

export const NO_BLANK = '\\S';

const typesOf = (schema: JsonObject): string[] =>
  typeof schema.type === 'string' ? [schema.type] : Array.isArray(schema.type) ? schema.type.filter((t): t is string => typeof t === 'string') : [];
const child = (parent: string, key: string) => (parent ? `${parent}.${key}` : key);

/** Walks every property (through `properties` and array `items`), parents before children. */
function walk(schema: Json, visit: (owner: JsonObject, key: string, prop: JsonObject, path: string) => void, path = ''): void {
  if (!isObject(schema)) return;
  if (isObject(schema.properties)) {
    for (const [key, prop] of Object.entries(schema.properties)) {
      if (!isObject(prop)) continue;
      const at = child(path, key);
      visit(schema, key, prop, at);
      walk(prop, visit, at);
    }
  }
  if (isObject(schema.items)) walk(schema.items, visit, `${path}[]`);
}

/** The rules applied to a fresh copy: `required` per object, `minLength` / `pattern` per string, `null` per type. */
export function applyFieldRules(schema: JsonObject, rules: FieldRules): JsonObject {
  const result = JSON.parse(JSON.stringify(schema)) as JsonObject;
  walk(result, (owner, key, prop, path) => {
    const override = rules.overrides[path] ?? {};
    const list = Array.isArray(owner.required) ? owner.required.filter((k) => k !== key) : [];
    const required = override.required ?? (Array.isArray(owner.required) && owner.required.includes(key));
    if (required) list.push(key);
    if (list.length > 0) owner.required = list;
    else delete owner.required;

    if (override.type) {
      // a field seen only as null: the user names its type; it stays nullable unless they say otherwise
      prop.type = typesOf(prop).includes('null') || typesOf(prop).length === 0 ? [override.type, 'null'] : override.type;
    }
    const types = typesOf(prop);
    if (override.nullable !== undefined && types.length > 0) {
      const rest = types.filter((t) => t !== 'null');
      const next = override.nullable ? [...rest, 'null'] : rest;
      if (next.length > 0) prop.type = next.length === 1 ? next[0] : next;
    }
    if (typesOf(prop).includes('string')) {
      delete prop.minLength;
      if (prop.pattern === NO_BLANK) delete prop.pattern;
      if (override.nonEmpty ?? (required && rules.nonEmptyRequired)) {
        if (rules.noBlank) prop.pattern = NO_BLANK;
        else prop.minLength = 1;
      }
    }
  });
  return result;
}

/** Every field of a schema (after {@link applyFieldRules}), for the page's table. */
export function listFields(schema: JsonObject, overrides: Record<string, FieldOverride> = {}): Field[] {
  const fields: Field[] = [];
  walk(schema, (owner, key, prop, path) => {
    const types = typesOf(prop);
    const shown = types.filter((t) => t !== 'null');
    fields.push({
      path,
      type: shown.length > 0 ? shown.join(' | ') : types.includes('null') ? 'null' : prop.$ref ? '$ref' : 'any',
      required: Array.isArray(owner.required) && owner.required.includes(key),
      nonEmpty: prop.minLength === 1 || prop.pattern === NO_BLANK,
      nullable: types.includes('null'),
      isString: types.includes('string'),
      retypable: (shown.length === 0 && types.includes('null')) || overrides[path]?.type !== undefined,
      overridden: overrides[path] !== undefined,
    });
  });
  return fields;
}

export interface ParsedList {
  required: Record<string, boolean>;
  /** lines that were neither `path<sep>flag` nor a header */
  skipped: string[];
}

const YES = new Set(['y', 'yes', 'true', '1', 'm', 'mandatory', 'required', 'r', '是', '必填', '必输', '必须']);
const NO = new Set(['n', 'no', 'false', '0', 'o', 'optional', 'c', '否', '可选', '非必填', '选填', '非必输']);

/**
 * A field list copied from a spec (Excel copies tab-separated, or `path,Y`): the first column is the path, the
 * first later column that reads as yes/no (`Y`/`N`, `M`/`O`, `必填`/`可选` ...) is "required". A header row and
 * blank lines are skipped silently; anything else unreadable is reported.
 */
export function parseFieldList(text: string): ParsedList {
  const required: Record<string, boolean> = {};
  const skipped: string[] = [];
  text.split(/\r?\n/).forEach((line, index) => {
    if (!line.trim()) return;
    const cells = line.split(/\t|,|;/).map((c) => c.trim());
    const path = cells[0].replace(/\[\d*\]/g, '[]').replace(/^\$\.?/, '').replace(/^\//, '').replace(/\//g, '.');
    const flag = cells.slice(1).map((c) => c.toLowerCase()).find((c) => YES.has(c) || NO.has(c));
    if (path && flag !== undefined) required[path] = YES.has(flag);
    else if (index > 0 || cells.length < 2) skipped.push(line);
  });
  return { required, skipped };
}
