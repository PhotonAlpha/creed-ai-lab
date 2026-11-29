/** `npm run test:json-schema` */
import { describe, it } from 'node:test';
import assert from 'node:assert/strict';
import { applyCommon, buildBase, findCandidates, partsFromBase, partsFromSkeleton, refineCandidate } from './common.ts';
import { inferSchema } from './infer.ts';
import { applyFieldRules } from './fields.ts';

const skeleton = {
  serviceRequestHeader: { requesterContext: { channelId: 'c', countryCode: 'SG', requestUserId: 'u' } },
  serviceRequestBody: { profile: { customerInfo: { userId: 'u', groupId: 'g', challengeToken: 't' } } },
};
const message = {
  serviceRequestHeader: { requesterContext: { channelId: 'x', countryCode: 'HK', requestUserId: 'y' } },
  serviceRequestBody: { profile: { customerInfo: { userId: 'a', groupId: 'b', challengeToken: 'c' } }, data: { amount: 10, currency: 'SGD' } },
};
const infer = (v: unknown) => inferSchema(v, { required: true, arrayIsSamples: false });
const at = (s: any, ...p: string[]) => p.reduce((n, k) => n[k], s);

describe('skeleton', () => {
  it('extracts leaf objects only, not their containers', () => {
    const parts = partsFromSkeleton(skeleton, true);
    assert.deepEqual(parts.map((p) => p.name), ['RequesterContext', 'CustomerInfo']);
    assert.deepEqual(parts[1].paths, [['serviceRequestBody', 'profile', 'customerInfo']]);
  });
  it('replaces the common nodes by $ref and keeps what the message adds', () => {
    const { schema, warnings, applied } = applyCommon(infer(message), partsFromSkeleton(skeleton, true));
    assert.deepEqual(at(schema, 'properties', 'serviceRequestHeader', 'properties', 'requesterContext'), { $ref: '#/$defs/RequesterContext' });
    const body = at(schema, 'properties', 'serviceRequestBody', 'properties');
    assert.deepEqual(body.profile.properties.customerInfo, { $ref: '#/$defs/CustomerInfo' });
    assert.equal(body.data.type, 'object');
    assert.deepEqual(Object.keys(schema.$defs as object).sort(), ['CustomerInfo', 'RequesterContext']);
    assert.equal((schema.$defs as any).CustomerInfo.required.length, 3);
    assert.deepEqual(warnings, []);
    assert.equal(applied.length, 2);
  });
  it('keeps extra fields of a common node through allOf', () => {
    const m = structuredClone(message) as any;
    m.serviceRequestBody.profile.customerInfo.email = 'e';
    const { schema } = applyCommon(infer(m), partsFromSkeleton(skeleton, true));
    const node = at(schema, 'properties', 'serviceRequestBody', 'properties', 'profile', 'properties', 'customerInfo');
    assert.equal(node.allOf[0].$ref, '#/$defs/CustomerInfo');
    assert.deepEqual(Object.keys(node.allOf[1].properties), ['email']);
  });
  it('warns and keeps the node when a shared key changes type, or the path is absent', () => {
    const m = structuredClone(message) as any;
    m.serviceRequestBody.profile.customerInfo.userId = 7;
    delete m.serviceRequestHeader;
    const { schema, warnings } = applyCommon(infer(m), partsFromSkeleton(skeleton, true));
    assert.equal(at(schema, 'properties', 'serviceRequestBody', 'properties', 'profile', 'properties', 'customerInfo', 'type'), 'object');
    assert.equal(warnings.length, 2);
    assert.equal(schema.$defs, undefined);
  });
  it('reaches into arrays', () => {
    const parts = partsFromSkeleton({ items: [{ owner: { id: '1', name: 'n' } }] }, true);
    assert.deepEqual(parts[0].paths, [['items', '*', 'owner']]);
    const { schema } = applyCommon(infer({ items: [{ owner: { id: '2', name: 'm' }, qty: 1 }] }), parts);
    assert.deepEqual(at(schema, 'properties', 'items', 'items', 'properties', 'owner'), { $ref: '#/$defs/Owner' });
  });
});

describe('containers', () => {
  const parts = () => partsFromSkeleton(skeleton, true, true);
  it('turns serviceRequestHeader / serviceRequestBody into parts that refer to the leaf parts', () => {
    assert.deepEqual(parts().filter((p) => p.container).map((p) => p.name), ['ServiceRequestHeader', 'ServiceRequestBody']);
    const { schema, warnings, applied } = applyCommon(infer(message), parts());
    const props = at(schema, 'properties');
    assert.deepEqual(props.serviceRequestHeader, { $ref: '#/$defs/ServiceRequestHeader' });
    assert.equal(props.serviceRequestBody.allOf[0].$ref, '#/$defs/ServiceRequestBody');
    assert.deepEqual(Object.keys(props.serviceRequestBody.allOf[1].properties), ['data']);
    const defs = schema.$defs as any;
    assert.deepEqual(Object.keys(defs).sort(), ['CustomerInfo', 'RequesterContext', 'ServiceRequestBody', 'ServiceRequestHeader']);
    assert.deepEqual(defs.ServiceRequestHeader.properties.requesterContext, { $ref: '#/$defs/RequesterContext' });
    assert.deepEqual(defs.ServiceRequestBody.properties.profile.properties.customerInfo, { $ref: '#/$defs/CustomerInfo' });
    assert.deepEqual(warnings, []);
    assert.equal(applied.length, 4);
  });
  it('keeps an extra field added deep inside a container', () => {
    const m = structuredClone(message) as any;
    m.serviceRequestBody.profile.nickname = 'n';
    const { schema } = applyCommon(infer(m), parts());
    const extra = at(schema, 'properties', 'serviceRequestBody', 'allOf')[1];
    assert.deepEqual(Object.keys(extra.properties).sort(), ['data', 'profile']);
    assert.deepEqual(Object.keys(extra.properties.profile.properties), ['nickname']);
  });
});

describe('shared base file', () => {
  const ID = 'https://schema.creed.local/common/base.json';
  const base = () => buildBase(skeleton, true, ID);
  it('is built from the skeleton: a root Envelope referring to the outer and leaf parts', () => {
    const defs = base().$defs as any;
    assert.deepEqual(Object.keys(defs).sort(), ['CustomerInfo', 'Envelope', 'RequesterContext', 'ServiceRequestBody', 'ServiceRequestHeader']);
    assert.deepEqual(defs.Envelope.properties.serviceRequestHeader, { $ref: '#/$defs/ServiceRequestHeader' });
    assert.deepEqual(defs.ServiceRequestHeader.properties.requesterContext, { $ref: '#/$defs/RequesterContext' });
  });
  it('is read back: every def with the place it sits at, the root at []', () => {
    const parts = partsFromBase(base(), 'common/base.json');
    const where = Object.fromEntries(parts.map((p) => [p.name, p.paths.map((q) => q.join('.'))]));
    assert.deepEqual(where.Envelope, ['']);
    assert.deepEqual(where.CustomerInfo, ['serviceRequestBody.profile.customerInfo']);
    assert.equal(parts.find((p) => p.name === 'Envelope')?.ref, 'common/base.json#/$defs/Envelope');
  });
  it('generates allOf [$ref base, what the message adds] with no $defs of its own', () => {
    const inferred = infer(message);
    const parts = partsFromBase(base(), 'common/base.json', inferred);
    const { schema, warnings, applied } = applyCommon(inferred, parts, { id: 'https://schema.creed.local/message.json' });
    assert.deepEqual(Object.keys(schema), ['$schema', '$id', 'allOf']);
    const all = schema.allOf as any[];
    assert.deepEqual(all[0], { $ref: 'common/base.json#/$defs/Envelope' });
    assert.deepEqual(Object.keys(all[1].properties.serviceRequestBody.properties), ['data']);
    assert.deepEqual(all[1].properties.serviceRequestBody.required, ['data']);
    assert.equal(schema.$defs, undefined);
    assert.deepEqual(warnings, []);
    assert.deepEqual(applied.map((a) => a.name), ['Envelope']);
  });
  it('a message that is exactly the envelope is only the $ref', () => {
    const inferred = infer(skeleton);
    const { schema } = applyCommon(inferred, partsFromBase(base(), 'common/base.json', inferred), { id: 'x:y' });
    assert.deepEqual(Object.keys(schema), ['$schema', '$id', '$ref']);
  });
  it('uses no root when the message shares nothing with it, and falls back to the parts', () => {
    const inferred = infer({ other: { channelId: 'c', countryCode: 'SG', requesterReferenceNumber: 'r', requestDateTime: 't', requestUserId: 'u', requestGroupId: 'g' } });
    assert.equal(partsFromBase(base(), 'common/base.json', inferred).some((p) => p.name === 'Envelope'), false);
  });
});

describe('candidates', () => {
  const a = { header: { ctx: { channelId: '1', country: 'SG' } }, body: { x: { p: 1, q: 2 } } };
  const b = { header: { ctx: { channelId: '2', country: 'HK', extra: 'e' } }, body: { x: { r: 'z', s: 'y' } } };
  const c = { header: { ctx: { channelId: '3', country: 'MY' } }, body: { other: { k: 1, l: 2 } } };
  it('finds same-name, similar-key objects in two or more samples', () => {
    const found = findCandidates([a, b, c], true);
    assert.deepEqual(found.map((f) => [f.name, f.samples]), [['Ctx', 3]]);
    assert.equal(found[0].variants, 1);
    assert.deepEqual(found[0].paths, ['header.ctx']);
  });
  it('does not merge same-named objects with different keys (x)', () => {
    assert.equal(findCandidates([a, b], true).some((f) => f.name === 'X'), false);
  });
  it('makes keys missing from some instances optional and applies to every message', () => {
    const [ctx] = findCandidates([a, b, c], true);
    assert.deepEqual((ctx.part.schema.required as string[]).sort(), ['channelId', 'country']);
    const { schema } = applyCommon(infer(a), [ctx.part]);
    assert.deepEqual(at(schema, 'properties', 'header', 'properties', 'ctx'), { $ref: '#/$defs/Ctx' });
  });
});

describe('review fixes', () => {
  it('keeps a field the message adds inside an array of the common part', () => {
    const skA = { h: { list: [{ id: '1', n: 'x' }], k: { a: '1', b: '2' } } };
    const mA = { h: { list: [{ id: '1', n: 'x', extra: true }], k: { a: '1', b: '2' } } };
    const inferred = infer(mA);
    const { schema } = applyCommon(inferred, partsFromBase(buildBase(skA, true, 'x:b'), 'common/base.json', inferred), { id: 'x:m' });
    const extra = (schema.allOf as any[])[1];
    assert.deepEqual(Object.keys(extra.properties.h.properties.list.items.properties), ['extra']);
  });
  it('a type change inside the array elements keeps the node inline', () => {
    const { schema, warnings } = applyCommon(infer({ list: [{ id: 1, n: 'x' }] }),
      partsFromSkeleton({ list: [{ id: '1', n: 'x' }] }, true).map((p) => ({ ...p, paths: [['list', '*']] })));
    assert.equal(at(schema, 'properties', 'list', 'items', 'type'), 'object');
    assert.equal(warnings.length, 1);
  });
  it('a node lacking a required common field is kept inline, so the schema still accepts its own sample', () => {
    const m = structuredClone(message) as any;
    delete m.serviceRequestBody.profile.customerInfo.challengeToken;
    const { schema, warnings } = applyCommon(infer(m), partsFromSkeleton(skeleton, true));
    assert.equal(at(schema, 'properties', 'serviceRequestBody', 'properties', 'profile', 'properties', 'customerInfo', 'type'), 'object');
    assert.match(warnings[0], /challengeToken/);
  });
  it('two parts of the same name from different sources get two $defs entries, counted apart', () => {
    const s1 = { a: { customerInfo: { userId: 'u', groupId: 'g' } }, b: { customerInfo: { userId: 'u', email: 'e', phone: 'p' } } };
    const sk = partsFromSkeleton({ a: { customerInfo: { userId: 'u', groupId: 'g' } } }, true);
    const cand = findCandidates([{ b: s1.b }, { b: s1.b }], true);
    const { schema, applied } = applyCommon(infer(s1), [...sk, ...cand.map((c) => c.part)]);
    assert.deepEqual(Object.keys(schema.$defs as object).sort(), ['CustomerInfo', 'CustomerInfo2']);
    assert.deepEqual(at(schema, 'properties', 'b', 'properties', 'customerInfo'), { $ref: '#/$defs/CustomerInfo2' });
    assert.deepEqual(applied, [{ name: 'CustomerInfo', count: 1 }, { name: 'CustomerInfo2', count: 1 }]);
  });
  it('a candidate keeps its id when the samples are reordered', () => {
    const a = { h: { ctx: { c: '1', d: '2' } }, z: { info: { p: 1, q: 2 } } };
    const b = { h: { ctx: { c: '3', d: '4' } }, z: { info: { p: 3, q: 4 } } };
    const c = { h: { ctx: { c: '5', d: '6' } } };
    const ids = (samples: unknown[]) => findCandidates(samples as never[], true).map((f) => f.id).sort();
    assert.deepEqual(ids([a, b, c]), ids([c, b, a]));
    // the ticked candidate is still the same one when another candidate drops out of the list
    const ctx = findCandidates([a, b, c], true).find((f) => f.name === 'Ctx')!.id;
    assert.ok(findCandidates([a, b], true).some((f) => f.id === ctx));
  });
});

describe('field rules reach the common parts', () => {
  const rules = { overrides: { 'serviceRequestHeader.requesterContext.requestUserId': { required: false } }, nonEmptyRequired: true, noBlank: false };
  const refine = (sch: any) => applyFieldRules(sch, rules);
  it('base.json defs carry minLength and the optional field', () => {
    const defs = buildBase(skeleton, true, 'x:b', 'Envelope', refine).$defs as any;
    assert.equal(defs.RequesterContext.properties.channelId.minLength, 1);
    assert.equal(defs.RequesterContext.properties.requestUserId.minLength, undefined);
    assert.deepEqual(defs.RequesterContext.required, ['channelId', 'countryCode']);
  });
  it('a message without the field made optional still gets the $ref', () => {
    const m = structuredClone(message) as any;
    delete m.serviceRequestHeader.requesterContext.requestUserId;
    const inferred = refine(infer(m));
    const doc = buildBase(skeleton, true, 'x:b', 'Envelope', refine);
    const { schema, warnings } = applyCommon(inferred, partsFromBase(doc, 'common/base.json', inferred), { id: 'x:m' });
    assert.deepEqual(warnings, []);
    assert.equal((schema.allOf as any[])[0].$ref, 'common/base.json#/$defs/Envelope');
  });
  it('skeleton parts are cut from the refined schema', () => {
    const [ctx] = partsFromSkeleton(skeleton, true, false, refine);
    assert.equal((ctx.schema as any).properties.channelId.minLength, 1);
  });
});

describe('candidates keep the field rules', () => {
  const samples: any[] = [{ h: { ctx: { channelId: 'a', country: 'SG' } }, x: 1 }, { h: { ctx: { channelId: 'b', country: 'HK' } }, y: 2 }];
  const rules = { overrides: {}, nonEmptyRequired: true, noBlank: false };
  const refined = () => applyFieldRules(inferSchema(samples, { required: true, arrayIsSamples: true }), rules);
  it('a raw candidate no longer replaces a node whose constraints it lacks', () => {
    const { schema, warnings } = applyCommon(refined(), findCandidates(samples, true).map((c) => c.part));
    assert.equal(at(schema, 'properties', 'h', 'properties', 'ctx', 'properties', 'channelId', 'minLength'), 1);
    assert.match(warnings[0], /minLength/);
  });
  it('a refined candidate carries minLength into $defs', () => {
    const r = refined();
    const { schema, warnings } = applyCommon(r, findCandidates(samples, true).map((c) => refineCandidate(c.part, r)));
    assert.deepEqual(warnings, []);
    assert.equal((schema.$defs as any).Ctx.properties.channelId.minLength, 1);
  });
});

