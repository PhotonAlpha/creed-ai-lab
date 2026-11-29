/**
 * Shared ("common") parts of several messages -> `$defs` + `$ref`, on top of {@link inferSchema}.
 *
 * Messages of one platform share an envelope (`serviceRequestHeader.requesterContext`, `...profile.customerInfo`)
 * and differ in the rest (`serviceRequestBody.data`). Inferring each message alone repeats the envelope; here the
 * envelope is written once under `$defs` and every message points at it. Two sources for the parts:
 * - a **common JSON** the user supplies: the skeleton of the envelope, authoritative about *where* the parts are;
 * - **candidates** detected across several samples: same name + similar keys in at least two of them.
 *
 * A "part" is a *leaf object*: every direct child is a scalar (`requesterContext`, `customerInfo`) and it has at
 * least {@link MIN_FIELDS} fields. Containers (`serviceRequestBody`) are parts only when asked for, or when a shared
 * base file declares them; what a message adds inside a part is kept beside its `$ref` by `allOf`. Structure alone is a poor signal (`{id, name}` is everywhere),
 * so candidates must also agree on the property name.
 *
 * Pure functions, no React: `common.test.mts` runs them under node.
 */
import { isObject, SCHEMA_URI } from '../../common/jsonSchema/index.ts';
import type { Json, JsonObject } from '../../common/jsonSchema/index.ts';
import { inferSchema } from './infer.ts';

/** `*` stands for "each element of an array". */
export type Path = string[];

export interface CommonPart {
  /** `$defs` key, e.g. `RequesterContext` */
  name: string;
  schema: JsonObject;
  /** where it sits in a message; a candidate may sit in several places */
  paths: Path[];
  origin: 'skeleton' | 'candidate' | 'base';
  /** a part that lives in a shared file: the `$ref` to it (`common/base.json#/$defs/Envelope`); no `$defs` copy is made */
  ref?: string;
  /** an outer object (serviceRequestHeader) holding other parts: its own `$defs` entry refers to theirs */
  container?: boolean;
}

export interface Candidate {
  id: string;
  name: string;
  keys: string[];
  paths: string[];
  /** in how many samples it appears */
  samples: number;
  /** instances whose key set differs from the first one - they become optional in the part */
  variants: number;
  part: CommonPart;
}

export const MIN_FIELDS = 2;
/** Two objects of the same name are "the same thing" when their key sets overlap this much (Jaccard). */
export const SIMILARITY = 0.6;

const isScalar = (v: unknown): boolean => v === null || typeof v !== 'object';

interface Leaf { path: Path; value: JsonObject }

/** Every leaf object of a message, with its path; arrays are walked through as `*`. */
export function collectLeaves(root: Json, minFields = MIN_FIELDS): Leaf[] {
  const leaves: Leaf[] = [];
  const walk = (value: Json, path: Path) => {
    if (Array.isArray(value)) {
      value.forEach((item) => walk(item, [...path, '*']));
    } else if (isObject(value)) {
      const entries = Object.entries(value);
      if (path.length > 0 && entries.length >= minFields && entries.every(([, v]) => isScalar(v))) {
        leaves.push({ path, value });
        return;
      }
      for (const [key, child] of entries) walk(child, [...path, key]);
    }
  };
  walk(root, []);
  return leaves;
}

const lastName = (path: Path): string => [...path].reverse().find((s) => s !== '*') ?? 'part';
export const defName = (key: string): string => {
  const words = key.replace(/[^A-Za-z0-9]+/g, ' ').trim().split(' ').filter(Boolean);
  return words.map((w) => w[0].toUpperCase() + w.slice(1)).join('') || 'Part';
};
const unique = (name: string, taken: Set<string>): string => {
  let result = name;
  for (let n = 2; taken.has(result); n++) result = `${name}${n}`;
  taken.add(result);
  return result;
};
const partSchema = (instances: JsonObject[], required: boolean): JsonObject => {
  const { $schema: _dropped, ...schema } = inferSchema(instances, { required, arrayIsSamples: true });
  return schema;
};
const pathText = (path: Path) => path.join('.');

/** Rewrites an inferred schema before parts are cut from it: the page's field rules (required, not empty ...). */
export type Refine = (schema: JsonObject) => JsonObject;
const asIs: Refine = (schema) => schema;

/** The subschema at a message path (`*` = array items), without `$schema`; null when the path is not there. */
export function sliceAt(schema: JsonObject, path: Path): JsonObject | null {
  let node: Json | undefined = schema;
  for (const seg of path) {
    if (!isObject(node)) return null;
    node = seg === '*' ? node.items : isObject(node.properties) ? node.properties[seg] : undefined;
  }
  if (!isObject(node)) return null;
  const { $schema: _dropped, ...rest } = node;
  return clone(rest);
}

/**
 * The skeleton JSON -> one part per leaf object, in document order. With `containers`, every object directly under the
 * root (serviceRequestHeader, serviceRequestBody) is a part too: it is the message's fixed outer shape, and what a
 * message adds inside it (serviceRequestBody.data) is kept next to the `$ref` by `allOf`.
 *
 * The skeleton is inferred once and `refine`d as a whole (field rules are keyed by message path), then each part is
 * cut out of it - so `RequesterContext.channelId` carries the same `minLength` as the message would. Elements of an
 * array share one path and give one part.
 */
export function partsFromSkeleton(skeleton: Json, required: boolean, containers = false, refine: Refine = asIs): CommonPart[] {
  const full = refine(inferSchema(skeleton, { required, arrayIsSamples: false }));
  const taken = new Set<string>();
  const parts: CommonPart[] = [];
  const seen = new Set<string>();
  const leaves = collectLeaves(skeleton).filter((l) => !seen.has(pathText(l.path)) && seen.add(pathText(l.path)));
  const add = (path: Path, name: string, container: boolean) => {
    const schema = sliceAt(full, path);
    if (schema) parts.push({ name: unique(defName(name), taken), schema, paths: [path], origin: 'skeleton', ...(container ? { container } : {}) });
  };
  if (containers && isObject(skeleton)) {
    for (const [key, value] of Object.entries(skeleton)) {
      if (isObject(value) && !leaves.some((l) => l.path.length === 1 && l.path[0] === key)) add([key], key, true);
    }
  }
  for (const leaf of leaves) add(leaf.path, lastName(leaf.path), false);
  return parts;
}

const LOCAL_DEF = '#/$defs/';
const localRef = (node: Json | undefined): string | null =>
  isObject(node) && typeof node.$ref === 'string' && node.$ref.startsWith(LOCAL_DEF) ? node.$ref.slice(LOCAL_DEF.length) : null;

/** A def with its in-file `$ref`s replaced by what they point at, so it can be compared with an inferred node. */
function expandDef(node: Json, defs: JsonObject, depth = 0): Json {
  if (Array.isArray(node)) return node.map((item) => expandDef(item, defs, depth));
  if (!isObject(node)) return node;
  const name = localRef(node);
  if (name !== null && depth < 24 && isObject(defs[name])) return expandDef(defs[name], defs, depth + 1);
  return Object.fromEntries(Object.entries(node).map(([k, v]): [string, Json] => {
    if (k === 'properties' && isObject(v)) return [k, Object.fromEntries(Object.entries(v).map(([name, child]) => [name, expandDef(child, defs, depth)]))];
    return [k, k === 'items' || k === 'allOf' ? expandDef(v, defs, depth) : v];
  }));
}

/**
 * The parts of a shared schema document (the `base.json` {@link buildBase} makes): every def, and where in a
 * message it sits - found by walking from the defs nobody else refers to (the *roots*, e.g. `Envelope`, at path `[]`)
 * down through their `$ref`s. So the file needs no extra annotation: the envelope says where its parts are.
 *
 * `message` (the inferred schema) ranks the roots by how many top-level properties they share with it and drops the
 * ones sharing none, so a file with a request and a response envelope picks the one that fits. A part's `ref` is
 * `<file>#/$defs/<name>`, relative to the generated schema's `$id`.
 */
export function partsFromBase(base: JsonObject, file: string, message?: JsonObject): CommonPart[] {
  const defs = isObject(base.$defs) ? base.$defs : {};
  const referenced = new Set<string>();
  const refsIn = (node: Json) => {
    if (Array.isArray(node)) node.forEach(refsIn);
    else if (isObject(node)) {
      const name = localRef(node);
      if (name !== null) referenced.add(name);
      Object.values(node).forEach(refsIn);
    }
  };
  Object.values(defs).forEach(refsIn);

  const paths = new Map<string, Path[]>();
  const add = (name: string, path: Path) => {
    const list = paths.get(name) ?? [];
    if (!list.some((p) => pathText(p) === pathText(path))) list.push(path);
    paths.set(name, list);
  };
  const visit = (node: Json, path: Path) => {
    if (!isObject(node) || path.length > 24) return;
    const name = localRef(node);
    if (name !== null) {
      if (isObject(defs[name])) {
        add(name, path);
        visit(defs[name], path);
      }
      return;
    }
    if (isObject(node.properties)) for (const [key, child] of Object.entries(node.properties)) visit(child, [...path, key]);
    if (isObject(node.items)) visit(node.items, [...path, '*']);
  };

  const keysOf = (def: Json): string[] => (isObject(def) && isObject(def.properties) ? Object.keys(def.properties) : []);
  const messageKeys = new Set(message && isObject(message.properties) ? Object.keys(message.properties) : []);
  const overlaps = new Map(Object.keys(defs).filter((name) => !referenced.has(name))
    .map((name) => [name, keysOf(expandDef(defs[name] as Json, defs)).filter((k) => messageKeys.has(k)).length]));
  const roots = [...overlaps.keys()]
    .filter((name) => !message || (overlaps.get(name) ?? 0) > 0)
    .sort((a, b) => (overlaps.get(b) ?? 0) - (overlaps.get(a) ?? 0));
  for (const root of roots) {
    add(root, []);
    visit(defs[root] as Json, []);
  }
  return [...paths.entries()].map(([name, list]): CommonPart => {
    const { $schema: _dropped, ...schema } = expandDef(defs[name] as Json, defs) as JsonObject;
    return { name, schema, paths: list, origin: 'base', ref: `${file}${LOCAL_DEF}${name}` };
  });
}

/**
 * A shared schema file written from a skeleton JSON: `$defs` with the envelope as a root def (`rootName`, at path
 * `[]`), the outer objects and the leaf objects, each referring to the ones inside it. `id` is wherever the user will
 * publish it; the page shows it as a second output and sends it along when validating.
 */
export function buildBase(skeleton: Json, required: boolean, id: string, rootName = 'Envelope', refine: Refine = asIs): JsonObject {
  const full = refine(inferSchema(skeleton, { required, arrayIsSamples: false }));
  const root: CommonPart = { name: rootName, schema: sliceAt(full, []) ?? {}, paths: [[]], origin: 'skeleton', container: true };
  const parts = [root, ...partsFromSkeleton(skeleton, required, true, refine)];
  const { schema } = applyCommon(full, parts);
  return { $schema: SCHEMA_URI['2020-12'], $id: id, title: 'Common message parts', $defs: isObject(schema.$defs) ? schema.$defs : {} };
}

const jaccard = (a: Set<string>, b: Set<string>): number => {
  let shared = 0;
  for (const key of a) if (b.has(key)) shared++;
  return shared / (a.size + b.size - shared);
};

/**
 * Leaf objects that recur across samples: same property name, key sets overlapping by {@link SIMILARITY}, present in
 * at least two samples. Sorted by how many samples carry them. The part is inferred from all instances at once, so
 * a key missing from some of them is optional.
 */
export function findCandidates(samples: Json[], required: boolean, similarity = SIMILARITY): Candidate[] {
  interface Cluster { name: string; base: Set<string>; keys: Set<string>; instances: JsonObject[]; paths: Set<string>; samples: Set<number>; variants: number; pathList: Path[] }
  const clusters: Cluster[] = [];
  samples.forEach((sample, index) => {
    for (const leaf of collectLeaves(sample)) {
      const name = lastName(leaf.path);
      const keys = new Set(Object.keys(leaf.value));
      let cluster = clusters.find((c) => c.name === name && jaccard(c.base, keys) >= similarity);
      if (!cluster) {
        cluster = { name, base: keys, keys: new Set(keys), instances: [], paths: new Set(), samples: new Set(), variants: 0, pathList: [] };
        clusters.push(cluster);
      }
      if (jaccard(cluster.base, keys) < 1) cluster.variants++;
      keys.forEach((k) => cluster.keys.add(k));
      cluster.instances.push(leaf.value);
      cluster.samples.add(index);
      if (!cluster.paths.has(pathText(leaf.path))) {
        cluster.paths.add(pathText(leaf.path));
        cluster.pathList.push(leaf.path);
      }
    }
  });
  const taken = new Set<string>();
  return clusters
    .filter((c) => c.samples.size >= 2)
    .sort((a, b) => b.samples.size - a.samples.size || a.name.localeCompare(b.name))
    .map((c) => {
      const name = unique(defName(c.name), taken);
      return {
        // stable across edits: an index would move to another candidate when the order changes, keeping it ticked
        id: `${c.name}|${pathText(c.pathList[0])}|${[...c.base].sort().join(',')}`,
        name,
        keys: [...c.keys],
        paths: c.pathList.map(pathText),
        samples: c.samples.size,
        variants: c.variants,
        part: { name, schema: partSchema(c.instances, required), paths: c.pathList, origin: 'candidate' as const },
      };
    });
}

/**
 * A picked candidate with its definition cut from the message schema the field rules were applied to: the candidate's
 * own schema is merged from raw samples and knows nothing of `minLength` / overridden `required`, so the `$ref` would
 * silently drop them. Kept as is when its first path is not an object in `refined`.
 */
export function refineCandidate(part: CommonPart, refined: JsonObject): CommonPart {
  const schema = part.paths.length > 0 ? sliceAt(refined, part.paths[0]) : null;
  return schema && isObject(schema.properties) ? { ...part, schema } : part;
}

export interface ApplyResult {
  schema: JsonObject;
  warnings: string[];
  /** parts that replaced at least one node, with how many */
  applied: { name: string; count: number }[];
}

const clone = <T extends Json>(value: T): T => JSON.parse(JSON.stringify(value)) as T;
const sameType = (a: Json | undefined, b: Json | undefined): boolean => {
  if (typeof a !== 'string' || typeof b !== 'string') return true; // unknown / union: do not block
  const norm = (t: string) => (t === 'integer' ? 'number' : t);
  return norm(a) === norm(b);
};

/**
 * What `node` has that `part` does not, as a schema fragment: properties the part lacks (whole), and, for properties
 * both have, the same difference one level down - through `properties` and through array `items`. `null` = the node
 * cannot be that part: a shared key changes type, or the node lacks a key the part requires (a `$ref` would then
 * reject the very sample the schema was inferred from). Either way the reason goes to `warnings`.
 */
function residual(node: JsonObject, part: JsonObject, where: string, warnings: string[]): JsonObject | null {
  const nodeProps = isObject(node.properties) ? node.properties : {};
  const partProps = isObject(part.properties) ? part.properties : {};
  const missing = (Array.isArray(part.required) ? part.required : []).filter((k) => typeof k === 'string' && !(k in nodeProps));
  if (missing.length > 0) {
    warnings.push(`${where}: lacks ${missing.join(', ')}, which the common part requires - kept as is (a $ref would reject this sample)`);
    return null;
  }
  const nodeRequired = Array.isArray(node.required) ? node.required : [];
  const properties: JsonObject = {};
  const required: string[] = [];
  for (const [key, mine] of Object.entries(nodeProps)) {
    const theirs = partProps[key];
    if (theirs === undefined || !isObject(mine) || !isObject(theirs)) {
      properties[key] = mine;
      if (nodeRequired.includes(key)) required.push(key);
      continue;
    }
    const inner = difference(mine, theirs, `${where}.${key}`, warnings);
    if (inner === null) return null;
    if (Object.keys(inner).length > 0) properties[key] = inner;
  }
  const result: JsonObject = {};
  if (Object.keys(properties).length > 0) result.properties = properties;
  if (required.length > 0) result.required = required;
  return result;
}

/** One shared property: same type, then what its object (`properties`) or array (`items`) adds. */
function difference(mine: JsonObject, theirs: JsonObject, where: string, warnings: string[]): JsonObject | null {
  if (!sameType(theirs.type, mine.type)) {
    warnings.push(`${where}: type ${JSON.stringify(mine.type)} differs from the common one (${JSON.stringify(theirs.type)}) - kept as is`);
    return null;
  }
  // a constraint the $ref would not carry (or would add): replacing the node would change what validates
  for (const keyword of CONSTRAINTS) {
    if (JSON.stringify(mine[keyword]) !== JSON.stringify(theirs[keyword])) {
      warnings.push(`${where}: ${keyword} ${JSON.stringify(mine[keyword] ?? null)} differs from the common one (${JSON.stringify(theirs[keyword] ?? null)}) - kept as is`);
      return null;
    }
  }
  if (isObject(mine.properties) && isObject(theirs.properties)) return residual(mine, theirs, where, warnings);
  if (isObject(mine.items) && isObject(theirs.items)) {
    // an array of objects in the common part: a field the message adds inside the elements must not vanish
    const inner = difference(mine.items, theirs.items, `${where}[]`, warnings);
    if (inner === null) return null;
    return Object.keys(inner).length > 0 ? { items: inner } : {};
  }
  return {};
}

/** Keywords on a field that a `$ref` must agree with: the field rules write some of them (minLength, pattern). */
const CONSTRAINTS = ['minLength', 'maxLength', 'pattern', 'format', 'enum', 'const', 'minimum', 'maximum'] as const;

const startsWith = (path: Path, prefix: Path): boolean => prefix.every((seg, i) => path[i] === seg);

/**
 * Replaces, in an inferred schema, each node a part describes by a `$ref` to `#/$defs/<name>` (added to `$defs`).
 * - the node has nothing beyond the part -> `{ $ref }`;
 * - it has more (at any depth) -> `{ allOf: [{ $ref }, <the extra properties> ] }`;
 * - a shared key with a different type, or a node that is not an object -> left as it is, with a warning.
 * Outer parts go first. A container's `$defs` entry gets the parts inside it as `$ref`s itself, and those inside an
 * applied container are not looked for again in the message. Nodes already `$ref`/`allOf` are skipped silently.
 */
export function applyCommon(schema: JsonObject, parts: CommonPart[], options: { id?: string } = {}): ApplyResult {
  let root = clone(schema);
  const warnings: string[] = [];
  // Names are made unique across every source (a skeleton CustomerInfo and a candidate CustomerInfo would otherwise
  // share one $defs entry), and counted per part, not per name. A shared part keeps its name: its ref says it.
  const taken = new Set(parts.filter((p) => p.ref).map((p) => p.name));
  const named = parts.map((p) => (p.ref ? p : { ...p, name: unique(p.name, taken) }));
  const counts = new Map<CommonPart, number>();
  const ordered = [...named].sort((a, b) => Math.min(...a.paths.map((p) => p.length)) - Math.min(...b.paths.map((p) => p.length)));

  const transform = (node: JsonObject, part: CommonPart, where: string): JsonObject => {
    if (typeof node.$ref === 'string' || Array.isArray(node.allOf)) return node;
    if (!isObject(node.properties)) {
      warnings.push(`${where}: expected an object for '${part.name}', found ${JSON.stringify(node.type ?? 'something else')} - kept as is`);
      return node;
    }
    const extra = residual(node, part.schema, where, warnings);
    if (extra === null) return node;
    counts.set(part, (counts.get(part) ?? 0) + 1);
    const ref: JsonObject = { $ref: part.ref ?? `#/$defs/${part.name}` };
    return Object.keys(extra).length === 0 ? ref : { allOf: [ref, extra] };
  };

  /** descends one path; `fn` gets the node at its end and returns its replacement */
  const descend = (node: JsonObject, path: Path, fn: (n: JsonObject) => JsonObject): boolean => {
    const [head, ...rest] = path;
    const holder = head === '*' ? node : isObject(node.properties) ? node.properties : null;
    const key = head === '*' ? 'items' : head;
    const child = holder?.[key];
    if (!holder || !isObject(child)) return false;
    if (rest.length === 0) {
      holder[key] = fn(child);
      return true;
    }
    return descend(child, rest, fn);
  };

  const containerPaths: Path[] = [];
  for (const part of ordered) {
    for (const path of part.paths) {
      if (containerPaths.some((c) => startsWith(path, c))) continue; // inside a container: its $defs entry holds it
      const before = counts.get(part) ?? 0;
      let found = true;
      if (path.length === 0) {
        // the whole message: `$schema` / `$id` stay, the rest becomes the $ref (plus what the message adds)
        const { $schema, $id: _id, ...body } = root;
        const replaced = transform(body, part, '(root)');
        root = { ...($schema === undefined ? {} : { $schema }), ...replaced };
      } else {
        found = descend(root, path, (node) => transform(node, part, pathText(path)));
      }
      if (!found && part.origin === 'skeleton') warnings.push(`${pathText(path)} is not in this JSON - '${part.name}' not applied there`);
      if (part.container && (counts.get(part) ?? 0) > before) containerPaths.push(path);
    }
  }

  const defs: JsonObject = isObject(root.$defs) ? root.$defs : {};
  for (const part of ordered) {
    if (!counts.has(part) || part.ref) continue; // a shared part is not copied into this schema
    const def = clone(part.schema);
    if (part.container) {
      const base = part.paths[0];
      for (const inner of ordered) {
        for (const path of inner.paths) {
          if (inner !== part && path.length > base.length && startsWith(path, base)) {
            descend(def, path.slice(base.length), (node) => transform(node, inner, pathText(path)));
          }
        }
      }
    }
    defs[part.name] = def;
  }
  // inner parts count only once their container's entry has been written
  for (const part of ordered) if (counts.has(part) && !part.ref && defs[part.name] === undefined) defs[part.name] = part.schema;
  const applied = named.filter((p) => counts.has(p)).map((p) => ({ name: p.name, count: counts.get(p) ?? 0 }));
  if (Object.keys(defs).length > 0) root.$defs = defs;
  if (options.id && named.some((p) => p.ref && counts.has(p))) {
    const { $schema, ...rest } = root;
    root = { ...($schema === undefined ? {} : { $schema }), $id: options.id, ...rest };
  }
  return { schema: root, warnings: [...new Set(warnings)], applied };
}
