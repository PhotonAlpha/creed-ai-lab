/** `npm run test:json-schema` - the page's generators and error locating, on the example document. */
import { describe, it } from 'node:test';
import assert from 'node:assert/strict';
import { parse } from 'yaml';
import { sample } from 'openapi-sampler';
import { EXAMPLE_OPENAPI } from './example.ts';
import { listBodies, listComponents, readOpenApi, toJsonSchema } from './openapi.ts';
import { inferSchema } from './infer.ts';
import { pointerRange } from './pointer.ts';

const doc30 = readOpenApi(parse(EXAMPLE_OPENAPI));
const doc31 = readOpenApi(parse(EXAMPLE_OPENAPI
  .replace('3.0.3', '3.1.0')
  .replace('type: string\n          nullable: true          # 3.0 nullable -> type: [string, "null"]', "type: [string, 'null']")
  .replace('minimum: 0, exclusiveMinimum: true', 'exclusiveMinimum: 0')));

describe('OpenAPI -> JSON Schema', () => {
  it('lists every body, following refs to requestBodies and responses', () => {
    assert.deepEqual(listBodies(doc30).map((b) => b.key), [
      'POST /orders request application/json',
      'POST /orders 201 application/json',
      'POST /orders 400 application/problem+json',
      'GET /orders/{id} 200 application/json',
    ]);
    assert.deepEqual(listComponents(doc30).map((c) => c.name), ['Order', 'OrderItem']);
  });

  it('3.0 becomes draft-04: nullable, examples, OpenAPI formats, boolean exclusiveMinimum kept', () => {
    const { schema, dialect } = toJsonSchema(doc30, listBodies(doc30)[0].schema, 'request');
    const order = (schema.definitions as any).Order;
    assert.equal(dialect, 'draft-04');
    assert.deepEqual(schema.allOf, [{ $ref: '#/definitions/Order' }]);
    assert.deepEqual(order.properties.note.type, ['string', 'null']);
    assert.equal((schema.definitions as any).OrderItem.properties.quantity.exclusiveMinimum, true);
    assert.equal((schema.definitions as any).OrderItem.properties.quantity.format, undefined);
    assert.deepEqual(order.properties.customerEmail.examples, ['alice@example.com']);
  });

  it('projects the direction: readOnly out of a request, writeOnly out of a response, required included', () => {
    const req = (toJsonSchema(doc30, listBodies(doc30)[0].schema, 'request').schema.definitions as any).Order;
    assert.ok(!('id' in req.properties) && !('createdAt' in req.properties) && 'couponCode' in req.properties);
    assert.deepEqual(req.required, ['customerEmail', 'items']);
    const res = (toJsonSchema(doc30, listBodies(doc30)[1].schema, 'response').schema.definitions as any).Order;
    assert.ok('id' in res.properties && !('couponCode' in res.properties));
  });

  it('3.1 is copied as 2020-12, and 3.0 idioms in a 3.1 document are flagged', () => {
    const { schema, warnings } = toJsonSchema(doc31, listBodies(doc31)[0].schema, 'request');
    assert.equal(schema.$ref, '#/$defs/Order');
    assert.deepEqual(warnings, []);
    const naive = readOpenApi(parse(EXAMPLE_OPENAPI.replace('3.0.3', '3.1.0')));
    assert.equal(toJsonSchema(naive, listBodies(naive)[0].schema, 'request').warnings.length, 2);
  });

  it('samples leave the hidden direction out', () => {
    const { schema } = toJsonSchema(doc30, listBodies(doc30)[0].schema, 'request');
    const value = sample(schema as never, { skipReadOnly: true, quiet: true }, schema) as Record<string, unknown>;
    assert.ok(!('id' in value) && 'customerEmail' in value);
  });

  it('refuses Swagger 2.0 and unknown versions with a message', () => {
    assert.throws(() => readOpenApi({ swagger: '2.0' }), /Swagger 2.0/);
    assert.throws(() => readOpenApi({ openapi: '4.0.0' }), /unsupported/);
  });
});

describe('JSON -> JSON Schema', () => {
  it('merges a top-level array of samples; properties missing from one become optional', () => {
    const schema = inferSchema([{ a: 1, b: 'x' }, { a: 2.5 }], { required: true, arrayIsSamples: true });
    assert.equal(schema.$schema, 'https://json-schema.org/draft/2020-12/schema');
    assert.deepEqual(schema.required, ['a']);
  });
});

describe('error locating', () => {
  const text = '{\n  "items": [\n    {"sku": "A", "price": -1}\n  ]\n}';
  it('maps a pointer onto "key": value', () => {
    const r = pointerRange(text, '/items/0/price')!;
    assert.equal(text.slice(r.offset, r.offset + r.length), '"price": -1');
  });
  it('falls back to the deepest ancestor that exists', () => {
    const r = pointerRange(text, '/items/0/missing')!;
    assert.ok(text.slice(r.offset, r.offset + r.length).startsWith('{"sku"'));
  });
});
