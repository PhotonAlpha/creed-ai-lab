/** `npm run test:json-schema` - the shared building blocks under plain node (Node 24 strips the types). */
import { describe, it } from 'node:test';
import assert from 'node:assert/strict';
import {
  convertDialect, declaredDialect, DIALECTS, forEachSchema, joinPointer, mapRefs, mapSchemas, pointerSegments,
  resolvePointer, SCHEMA_URI,
} from './index.ts';

describe('pointer', () => {
  it('splits, unescapes and turns indexes into numbers', () => {
    assert.deepEqual(pointerSegments('/items/0/a~1b~0c'), ['items', 0, 'a/b~c']);
    assert.deepEqual(pointerSegments(''), []);
    assert.equal(joinPointer(['properties', 'a/b', 0]), '/properties/a~1b/0');
  });
  it('resolves an in-document ref, percent-encoding included', () => {
    const doc = { components: { schemas: { 'A B': { type: 'string' } } }, list: [1, 2] };
    assert.deepEqual(resolvePointer(doc, '#/components/schemas/A%20B'), { type: 'string' });
    assert.equal(resolvePointer(doc, '#/list/1'), 2);
    assert.equal(resolvePointer(doc, '#/nope'), undefined);
    assert.equal(resolvePointer(doc, 'other.json#/a'), undefined);
  });
});

describe('walk', () => {
  it('visits every subschema position, dependencies included, and never data', () => {
    const seen: string[] = [];
    forEachSchema({
      properties: { a: { items: [{}, true] } },
      dependencies: { x: ['y'], z: { not: {} } },
      default: { properties: { trap: {} } },
      $defs: { D: { if: {}, then: {} } },
    }, (_node, at) => seen.push(at));
    assert.deepEqual(seen.sort(), ['', '/$defs/D', '/$defs/D/if', '/$defs/D/then', '/dependencies/z', '/dependencies/z/not',
      '/properties/a', '/properties/a/items/0'].sort());
  });
  it('mapSchemas reaches boolean schemas; mapRefs leaves refs inside data alone', () => {
    const out = mapSchemas({ properties: { b: true } }, (n) => (n === true ? {} : n));
    assert.deepEqual(out, { properties: { b: {} } });
    const refs = mapRefs({ $ref: '#/a', default: { $ref: '#/a' } }, (r) => r.toUpperCase());
    assert.deepEqual(refs, { $ref: '#/A', default: { $ref: '#/a' } });
  });
});

describe('dialect', () => {
  it('reads $schema with or without the trailing # and http/https', () => {
    assert.equal(declaredDialect({ $schema: 'http://json-schema.org/draft-07/schema' }), 'draft-07');
    assert.equal(declaredDialect({ $schema: 'https://json-schema.org/draft/2020-12/schema' }), '2020-12');
    assert.equal(declaredDialect({ $schema: 'https://example.com/custom' }), undefined);
    assert.deepEqual([...DIALECTS], ['draft-04', 'draft-06', 'draft-07', '2019-09', '2020-12']);
  });
});

describe('convertDialect', () => {
  const draft4 = {
    $schema: SCHEMA_URI['draft-04'], id: 'https://e.com/o.json', type: 'object', additionalProperties: false,
    properties: {
      qty: { type: 'integer', minimum: 0, exclusiveMinimum: true },
      max: { type: 'number', maximum: 10, exclusiveMaximum: false },
      tuple: { type: 'array', items: [{ type: 'string' }, { type: 'integer' }], additionalItems: false },
      item: { $ref: '#/definitions/Item', description: 'x' },
      pick: { $ref: '#/items/0' },
      shadow: { $ref: '#/definitions/Item', minLength: 3 },
    },
    dependencies: { a: ['b'], c: { required: ['d'] } },
    definitions: { Item: { type: 'string' } },
  };

  it('upgrades draft-04 to 2020-12 keyword by keyword', () => {
    const { schema, warnings } = convertDialect(draft4, 'draft-04', '2020-12');
    const s = schema as any;
    assert.equal(s.$schema, SCHEMA_URI['2020-12']);
    assert.equal(s.$id, 'https://e.com/o.json');
    assert.deepEqual(s.properties.qty, { type: 'integer', exclusiveMinimum: 0 });
    assert.deepEqual(s.properties.max, { type: 'number', maximum: 10 });
    assert.deepEqual(s.properties.tuple, { type: 'array', prefixItems: [{ type: 'string' }, { type: 'integer' }], items: false });
    assert.equal(s.properties.item.$ref, '#/$defs/Item');
    assert.equal(s.properties.pick.$ref, '#/prefixItems/0');
    assert.deepEqual(s.dependentRequired, { a: ['b'] });
    assert.deepEqual(s.dependentSchemas, { c: { required: ['d'] } });
    // draft-04 ignored minLength beside $ref; keeping it in 2020-12 would start enforcing it
    assert.equal(s.properties.shadow.minLength, undefined);
    assert.equal(warnings.length, 1);
    assert.match(warnings[0], /^\/properties\/shadow: minLength next to \$ref/);
  });

  it('a round trip keeps the meaning (no-op keywords aside)', () => {
    const { shadow: _drop, ...properties } = draft4.properties;
    void _drop;
    const clean = { ...draft4, properties };
    const back = convertDialect(convertDialect(clean, 'draft-04', '2020-12').schema, '2020-12', 'draft-04');
    assert.deepEqual(back.warnings, []);
    // exclusiveMaximum: false never did anything, so it does not survive the trip - same meaning, shorter spelling
    assert.deepEqual(back.schema, {
      ...clean,
      properties: { ...clean.properties, max: { type: 'number', maximum: 10 } },
      dependencies: { c: { required: ['d'] }, a: ['b'] },
    });
  });

  it('downgrades lossily with a warning per dropped keyword, never silently', () => {
    const modern = {
      $schema: SCHEMA_URI['2020-12'], type: 'object', const: 1, unevaluatedProperties: false,
      properties: { a: { if: { type: 'string' }, then: { minLength: 1 } }, b: true, c: false, r: { $ref: '#/$defs/X', minimum: 2 } },
      $defs: { X: { type: 'number', exclusiveMinimum: 5, minimum: 1 } },
    };
    const d7 = convertDialect(modern, '2020-12', 'draft-07');
    assert.deepEqual(d7.warnings.map((w) => w.split(':')[0]), ['/']);
    // 2019-09+ applies keywords beside $ref; draft-07 would ignore them, so they move next to an allOf
    assert.deepEqual((d7.schema as any).properties.r, { minimum: 2, allOf: [{ $ref: '#/definitions/X' }] });

    const d4 = convertDialect(modern, '2020-12', 'draft-04');
    const s = d4.schema as any;
    assert.deepEqual(s.enum, [1]);
    assert.deepEqual(s.properties.a, {});
    assert.deepEqual(s.properties.b, {});
    assert.deepEqual(s.properties.c, { not: {} });
    assert.deepEqual(s.definitions.X, { type: 'number', minimum: 5, exclusiveMinimum: true });
    assert.equal(d4.warnings.length, 3); // if, then, unevaluatedProperties
  });
});
