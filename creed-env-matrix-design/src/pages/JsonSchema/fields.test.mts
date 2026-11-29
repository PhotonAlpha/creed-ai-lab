/** `npm run test:json-schema` */
import { describe, it } from 'node:test';
import assert from 'node:assert/strict';
import { applyFieldRules, listFields, NO_BLANK, parseFieldList } from './fields.ts';
import { inferSchema } from './infer.ts';

const sample = { header: { channelId: 'c', remark: 'r', count: 1 }, items: [{ sku: 'a' }] };
const inferred = () => inferSchema(sample, { required: true, arrayIsSamples: false });
const base = { overrides: {}, nonEmptyRequired: true, noBlank: false };
const props = (s: any) => s.properties.header.properties;

describe('field rules', () => {
  it('required strings get minLength 1, numbers nothing, arrays reached through items', () => {
    const s = applyFieldRules(inferred(), base) as any;
    assert.equal(props(s).channelId.minLength, 1);
    assert.equal(props(s).count.minLength, undefined);
    assert.equal(s.properties.items.items.properties.sku.minLength, 1);
  });
  it('an optional string may be empty; it can still be marked not empty', () => {
    const s = applyFieldRules(inferred(), { ...base, overrides: { 'header.remark': { required: false }, 'header.count': { required: false } } }) as any;
    assert.deepEqual(s.properties.header.required, ['channelId']);
    assert.equal(props(s).remark.minLength, undefined);
    const t = applyFieldRules(inferred(), { ...base, overrides: { 'header.remark': { required: false, nonEmpty: true } } }) as any;
    assert.equal(props(t).remark.minLength, 1);
  });
  it('noBlank uses a pattern; the switch off adds nothing', () => {
    assert.equal(props(applyFieldRules(inferred(), { ...base, noBlank: true }) as any).channelId.pattern, NO_BLANK);
    assert.equal(props(applyFieldRules(inferred(), { ...base, nonEmptyRequired: false }) as any).channelId.minLength, undefined);
  });
  it('nullable adds or removes null in the type; required can be turned on', () => {
    const notRequired = inferSchema(sample, { required: false, arrayIsSamples: false });
    const s = applyFieldRules(notRequired, { ...base, overrides: { 'header.channelId': { required: true, nullable: true } } }) as any;
    assert.deepEqual(s.properties.header.required, ['channelId']);
    assert.deepEqual(props(s).channelId.type, ['string', 'null']);
    const fields = listFields(s, { 'header.channelId': {} });
    const f = fields.find((x) => x.path === 'header.channelId')!;
    assert.deepEqual([f.required, f.nonEmpty, f.nullable, f.type, f.overridden], [true, true, true, 'string', true]);
    assert.deepEqual(fields.map((x) => x.path), ['header', 'header.channelId', 'header.remark', 'header.count', 'items', 'items[].sku']);
  });
  it('is idempotent', () => {
    const once = applyFieldRules(inferred(), { ...base, noBlank: true });
    assert.deepEqual(applyFieldRules(once, { ...base, noBlank: true }), once);
    assert.equal((props(applyFieldRules(once, base)) as any).channelId.pattern, undefined);
  });
});

describe('null-only fields', () => {
  const nulls = () => inferSchema({ remark: null, name: 'n' }, { required: true, arrayIsSamples: false });
  it('show as null and can be given a type, staying nullable; not empty then applies', () => {
    const f = listFields(applyFieldRules(nulls(), base)).find((x) => x.path === 'remark')!;
    assert.deepEqual([f.type, f.retypable, f.isString], ['null', true, false]);
    const s = applyFieldRules(nulls(), { ...base, overrides: { remark: { type: 'string' } } }) as any;
    assert.deepEqual(s.properties.remark.type, ['string', 'null']);
    assert.equal(s.properties.remark.minLength, 1);
    const g = listFields(s, { remark: { type: 'string' } }).find((x) => x.path === 'remark')!;
    assert.deepEqual([g.type, g.retypable, g.nullable], ['string', true, true]);
    const t = applyFieldRules(nulls(), { ...base, overrides: { remark: { type: 'integer', nullable: false } } }) as any;
    assert.equal(t.properties.remark.type, 'integer');
  });
});

describe('field list', () => {
  it('reads Excel (tabs), CSV, Chinese and M/O flags, JSON-path-ish paths; skips the header', () => {
    const { required, skipped } = parseFieldList([
      '字段\t说明\t是否必填',
      'header.channelId\t渠道\tY',
      'header.remark,备注,N',
      '$.items[0].sku\tSKU\t必填',
      '/header/count;O',
      '',
      'garbage line',
    ].join('\n'));
    assert.deepEqual(required, { 'header.channelId': true, 'header.remark': false, 'items[].sku': true, 'header.count': false });
    assert.deepEqual(skipped, ['garbage line']);
  });
});
