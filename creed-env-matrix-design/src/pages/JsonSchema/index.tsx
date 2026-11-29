import { useDeferredValue, useEffect, useMemo, useRef, useState } from 'react';
import type { ReactNode } from 'react';
import { PageContainer, ProCard } from '@ant-design/pro-components';
import { Alert, App, Button, Checkbox, Col, Flex, Input, Modal, Row, Segmented, Select, Space, Switch, Table, Tabs, Tag, Tooltip, Typography, Upload } from 'antd';
import type { TableColumnsType } from 'antd';
import { CheckCircleOutlined, DownloadOutlined, FileAddOutlined, SafetyCertificateOutlined, UploadOutlined } from '@ant-design/icons';
import { parse as parseYaml } from 'yaml';
import { sample } from 'openapi-sampler';
import { useI18n } from '../../locales';
import { ApiError } from '../../api/client';
import { jsonSchemaApi } from '../../api/jsonSchema';
import type { JsonSchemaDialect, JsonSchemaIssue, JsonSchemaValidateResult } from '../../api/jsonSchema';
import { CodeEditor } from './CodeEditor';
import type { CodeEditorHandle, EditorMarker } from './CodeEditor';
import { EXAMPLE_OPENAPI } from './example';
import { convertDialect, mapRefs, DIALECTS as SCHEMA_DIALECTS } from '../../common/jsonSchema';
import type { SchemaDialect } from '../../common/jsonSchema';
import { inferSchema } from './infer';
import { applyCommon, buildBase, findCandidates, partsFromBase, partsFromSkeleton, refineCandidate } from './common';
import type { Candidate, CommonPart } from './common';
import { applyFieldRules, listFields, parseFieldList } from './fields';
import type { Field, FieldOverride, FieldRules } from './fields';
import { listBodies, listComponents, OpenApiError, readOpenApi, toJsonSchema } from './openapi';
import type { Direction, OpenApiDocument } from './openapi';

type TabKey = 'openapi' | 'infer' | 'validate';
type T = ReturnType<typeof useI18n>['t'];

const STORAGE = 'env-matrix.json-schema';
/** Newest first in the validate tab's dropdown. */
const DIALECTS: JsonSchemaDialect[] = [...SCHEMA_DIALECTS].reverse();
const pretty = (value: unknown) => JSON.stringify(value, null, 2);
/** "Load example" of the common-JSON box: the envelope shared by every message. */
const EXAMPLE_COMMON = {
  serviceRequestHeader: { requesterContext: { channelId: 'channelId', countryCode: 'countryCode', requesterReferenceNumber: 'ref', requestDateTime: 'time', requestUserId: 'user', requestGroupId: 'group' } },
  serviceRequestBody: { profile: { customerInfo: { userId: 'userId', groupId: 'groupId', challengeToken: 'token' } } },
};
/** "Load example" of the sample box: one message on that envelope, plus what this interface adds (`data`). */
const EXAMPLE_MESSAGE = {
  serviceRequestHeader: { requesterContext: { channelId: 'MBK', countryCode: 'SG', requesterReferenceNumber: 'REF-20261128-0001', requestDateTime: '2026-11-28T10:15:30+08:00', requestUserId: 'u1001', requestGroupId: 'g01' } },
  serviceRequestBody: {
    profile: { customerInfo: { userId: 'u1001', groupId: 'g01', challengeToken: 'tok-abc' } },
    data: { accountNo: '0123456789', amount: 150.5, currency: 'SGD', remark: null, items: [{ sku: 'A-1', quantity: 2 }] },
  },
};

/**
 * Editor contents survive a reload (sessionStorage, per tab): an OpenAPI document pasted in is the expensive part
 * of using the page. Quota errors are ignored - a multi-megabyte spec simply is not kept.
 */
function useStored(key: string, initial: string): [string, (value: string) => void] {
  const [value, setValue] = useState(() => sessionStorage.getItem(`${STORAGE}.${key}`) ?? initial);
  useEffect(() => {
    const handle = window.setTimeout(() => {
      try {
        sessionStorage.setItem(`${STORAGE}.${key}`, value);
      } catch {
        // over quota: not kept
      }
    }, 400);
    return () => window.clearTimeout(handle);
  }, [key, value]);
  return [value, setValue];
}

/** A switch kept like the editors (sessionStorage): `'1'` / `'0'`. */
function useStoredFlag(key: string, initial: boolean): [boolean, (value: boolean) => void] {
  const [text, setText] = useStored(key, initial ? '1' : '0');
  return [text === '1', (value: boolean) => setText(value ? '1' : '0')];
}

/** A small JSON value kept like the editors; unreadable storage falls back to `initial`. */
function useStoredJson<T>(key: string, initial: T): [T, (value: T) => void] {
  const [text, setText] = useStored(key, JSON.stringify(initial));
  const value = useMemo<T>(() => {
    try {
      return JSON.parse(text) as T;
    } catch {
      return initial;
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps -- `initial` is a literal at every call site
  }, [text]);
  return [value, (next: T) => setText(JSON.stringify(next))];
}

function download(name: string, text: string) {
  const url = URL.createObjectURL(new Blob([text], { type: 'application/json' }));
  const link = document.createElement('a');
  link.href = url;
  link.download = name;
  link.click();
  URL.revokeObjectURL(url);
}

/** Copy + download for a generated document. Typography's copy falls back to execCommand, so it works on HTTP. */
function OutputActions({ text, file, t }: { text: string; file: string; t: T }) {
  return (
    <Space size={4}>
      <Typography.Text copyable={{ text, tooltips: [t('jsonSchema.copy'), t('jsonSchema.copied')] }} />
      <Tooltip title={t('jsonSchema.download')}>
        <Button type="text" size="small" icon={<DownloadOutlined />} disabled={!text} onClick={() => download(file, text)} />
      </Tooltip>
    </Space>
  );
}

type Target = 'source' | SchemaDialect;

/**
 * The output's JSON Schema version: as generated, or converted keyword by keyword (`dialects.ts`). Older targets
 * lose what they cannot express; those losses come back as warnings, never silently.
 */
function TargetSelect({ value, onChange, source, t }: { value: Target; onChange: (v: Target) => void; source: SchemaDialect; t: T }) {
  return (
    <Space size={4}>
      <Tooltip title={t('jsonSchema.target.hint')}>
        <Typography.Text type="secondary">{t('jsonSchema.target.label')}</Typography.Text>
      </Tooltip>
      <Select<Target>
        size="small"
        style={{ width: 170 }}
        value={value}
        onChange={onChange}
        popupMatchSelectWidth={false}
        options={[
          { value: 'source', label: t('jsonSchema.target.source', { dialect: source }) },
          ...SCHEMA_DIALECTS.filter((d) => d !== source).map((d) => ({ value: d, label: d })),
        ]}
      />
    </Space>
  );
}

/** Applies the target version to a generated schema; `source` = what the generator produced. */
function retarget(schema: Record<string, unknown>, source: SchemaDialect, target: Target) {
  if (target === 'source' || target === source) return { schema, dialect: source, warnings: [] as string[] };
  const converted = convertDialect(schema as never, source, target);
  return { schema: converted.schema as Record<string, unknown>, dialect: target, warnings: converted.warnings };
}

function parseOpenApi(text: string): { doc?: OpenApiDocument; error?: string } {
  if (!text.trim()) return {};
  try {
    return { doc: readOpenApi(parseYaml(text, { maxAliasCount: 1000 })) };
  } catch (e) {
    return { error: e instanceof OpenApiError ? e.message : (e as Error).message };
  }
}

export function JsonSchemaPage() {
  const { t } = useI18n();
  const { message } = App.useApp();
  const [tab, setTab] = useState<TabKey>(() => (sessionStorage.getItem(`${STORAGE}.tab`) as TabKey) || 'openapi');
  useEffect(() => sessionStorage.setItem(`${STORAGE}.tab`, tab), [tab]);

  // ---- validate tab (the other two hand their output over to it) ----
  const [schemaText, setSchemaText] = useStored('schema', '');
  const [jsonText, setJsonText] = useStored('json', '');
  /** documents the schema $refs (a generated base.json), by IRI - handed over with the schema, sent with every run */
  const [resourcesText, setResourcesText] = useStored('resources', '{}');
  const resources = useMemo<Record<string, string>>(() => {
    try {
      return JSON.parse(resourcesText) as Record<string, string>;
    } catch {
      return {};
    }
  }, [resourcesText]);
  /** several samples handed over at once ("top-level array = samples"): each is validated on its own */
  const [samplesText, setSamplesText] = useStored('samples', '[]');
  const samples = useMemo<string[]>(() => {
    try {
      const list: unknown = JSON.parse(samplesText);
      return Array.isArray(list) ? list.filter((x): x is string => typeof x === 'string') : [];
    } catch {
      return [];
    }
  }, [samplesText]);
  const [current, setCurrent] = useState(0);
  const [batch, setBatch] = useState<JsonSchemaValidateResult[]>([]);
  const setResources = (next: Record<string, string>) => {
    setResourcesText(JSON.stringify(next));
    clearVerdict();
  };
  const [formatAssertions, setFormatAssertions] = useState(true);
  const [defaultDialect, setDefaultDialect] = useState<JsonSchemaDialect>('2020-12');
  const [result, setResult] = useState<JsonSchemaValidateResult | null>(null);
  const [schemaError, setSchemaError] = useState<string | null>(null);
  const [validating, setValidating] = useState(false);
  const jsonEditor = useRef<CodeEditorHandle>(null);
  const latest = useRef(0);

  const clearVerdict = () => {
    setResult(null);
    setBatch([]);
    setSchemaError(null);
  };

  const validate = async (schema = schemaText, json = jsonText, extra = resources, list = samples, index = current) => {
    if (!schema.trim()) {
      message.warning(t('jsonSchema.validate.needSchema'));
      return;
    }
    const id = ++latest.current;
    setValidating(true);
    clearVerdict();
    const call = (text: string) => jsonSchemaApi.validate({
      schema, json: text, formatAssertions, defaultDialect, resources: Object.keys(extra).length > 0 ? extra : undefined,
    });
    try {
      if (list.length > 0) {
        // one request per sample, in order: a 422 (the schema itself) stops at the first
        const answers: JsonSchemaValidateResult[] = [];
        for (const text of list) answers.push(await call(text));
        if (id === latest.current) {
          setBatch(answers);
          setResult(answers[index] ?? null);
        }
      } else {
        const answer = await call(json);
        if (id === latest.current) setResult(answer);
      }
    } catch (e) {
      if (id !== latest.current) return;
      if (e instanceof ApiError && e.status === 422) setSchemaError(e.message);
      else message.error(e instanceof Error ? e.message : String(e));
    } finally {
      if (id === latest.current) setValidating(false);
    }
  };

  /** From the other tabs: fill both editors, switch over and validate right away. */
  const handOver = (schema: string, json: string, extra: Record<string, string> = {}, list: string[] = []) => {
    setSchemaText(schema);
    setJsonText(list[0] ?? json);
    setResourcesText(JSON.stringify(extra));
    setSamplesText(JSON.stringify(list));
    setCurrent(0);
    setTab('validate');
    void validate(schema, list[0] ?? json, extra, list, 0);
  };

  /** Another sample of the batch into the editor (its own errors with it); edits are kept per sample. */
  const showSample = (index: number) => {
    setCurrent(index);
    setJsonText(samples[index] ?? '');
    setResult(batch[index] ?? null);
  };
  const editJson = (text: string) => {
    setJsonText(text);
    setResult(null);
    setBatch([]);
    if (samples.length > 0) setSamplesText(JSON.stringify(samples.map((s, i) => (i === current ? text : s))));
  };

  const markers = useMemo<EditorMarker[]>(() => (result?.errors ?? []).map((issue) => ({
    pointer: issue.path, line: issue.line, column: issue.column, message: `${issue.keyword}: ${issue.message}`,
  })), [result]);

  // ---- OpenAPI tab ----
  const [openApiText, setOpenApiText] = useStored('openapi', '');
  const deferredOpenApi = useDeferredValue(openApiText);
  const parsed = useMemo(() => parseOpenApi(deferredOpenApi), [deferredOpenApi]);
  const bodies = useMemo(() => (parsed.doc ? listBodies(parsed.doc) : []), [parsed.doc]);
  const components = useMemo(() => (parsed.doc ? listComponents(parsed.doc) : []), [parsed.doc]);
  const [targetKey, setTargetKey] = useState<string | undefined>(() => sessionStorage.getItem(`${STORAGE}.target`) ?? undefined);
  const [componentDirection, setComponentDirection] = useState<Direction | 'both'>('request');
  const [requiredOnly, setRequiredOnly] = useState(false);
  const [openApiTarget, setOpenApiTarget] = useState<Target>('source');
  useEffect(() => {
    if (targetKey) sessionStorage.setItem(`${STORAGE}.target`, targetKey);
  }, [targetKey]);

  const body = bodies.find((b) => b.key === targetKey);
  const component = components.find((c) => c.key === targetKey);
  // a new document: keep the choice if it still exists, else take the first body
  useEffect(() => {
    if (!parsed.doc) return;
    if (!bodies.some((b) => b.key === targetKey) && !components.some((c) => c.key === targetKey)) {
      setTargetKey(bodies[0]?.key ?? components[0]?.key);
    }
  }, [parsed.doc, bodies, components, targetKey]);

  const generated = useMemo(() => {
    if (!parsed.doc || (!body && !component)) return null;
    const direction = body ? body.direction : componentDirection;
    try {
      const conversion = toJsonSchema(parsed.doc, body ? body.schema : component!.schema, direction);
      const output = retarget(conversion.schema, conversion.dialect, openApiTarget);
      // the sample is version-independent: drawn from the schema as generated, which the sampler reads best
      const sampled = sample(conversion.schema as never, {
        skipReadOnly: direction === 'request',
        skipWriteOnly: direction === 'response',
        skipNonRequired: requiredOnly,
        quiet: true,
      }, conversion.schema);
      return {
        direction,
        source: conversion.dialect,
        dialect: output.dialect,
        warnings: conversion.warnings,
        versionWarnings: output.warnings,
        schemaText: pretty(output.schema),
        sampleText: pretty(sampled ?? null),
        error: null,
      };
    } catch (e) {
      return {
        error: (e as Error).message, schemaText: '', sampleText: '', warnings: [], versionWarnings: [],
        source: parsed.doc.dialect, dialect: parsed.doc.dialect, direction,
      };
    }
  }, [parsed.doc, body, component, componentDirection, requiredOnly, openApiTarget]);

  const targetOptions = useMemo(() => {
    const label = (text: string, extra?: ReactNode) => (
      <Flex justify="space-between" gap={8}><span>{text}</span>{extra}</Flex>
    );
    const requests = bodies.filter((b) => b.direction === 'request');
    const responses = bodies.filter((b) => b.direction === 'response');
    return [
      {
        label: t('jsonSchema.openapi.requests'),
        options: requests.map((b) => ({
          value: b.key,
          search: `${b.key} ${b.operationId ?? ''} ${b.summary ?? ''}`,
          label: label(`${b.method} ${b.path}`, <Typography.Text type="secondary">{b.contentType}</Typography.Text>),
        })),
      },
      {
        label: t('jsonSchema.openapi.responses'),
        options: responses.map((b) => ({
          value: b.key,
          search: `${b.key} ${b.operationId ?? ''} ${b.summary ?? ''}`,
          label: label(`${b.method} ${b.path} → ${b.status}`, <Typography.Text type="secondary">{b.contentType}</Typography.Text>),
        })),
      },
      {
        label: t('jsonSchema.openapi.components'),
        options: components.map((c) => ({ value: c.key, search: c.key, label: label(c.name) })),
      },
    ].filter((group) => group.options.length > 0);
  }, [bodies, components, t]);

  // ---- JSON -> schema tab ----
  const [inferText, setInferText] = useStored('infer', '');
  const [inferRequired, setInferRequired] = useStoredFlag('infer.required', true);
  const [arrayIsSamples, setArrayIsSamples] = useStoredFlag('infer.arrayIsSamples', false);
  const [inferTarget, setInferTarget] = useStoredJson<Target>('infer.target', 'source');
  const [commonText, setCommonText] = useStored('infer.common', '');
  const [commonContainers, setCommonContainers] = useStoredFlag('infer.commonContainers', true);
  /** `defs`: the common parts go under the schema's own `$defs`; `file`: into a separate base.json the schema `$ref`s */
  const [commonMode, setCommonMode] = useStored('infer.commonMode', 'defs');
  /** placeholders: the user edits them to the real location before using the schemas in production */
  const [schemaId, setSchemaId] = useStored('infer.schemaId', 'https://schema.example.com/message.json');
  const [basePath, setBasePath] = useStored('infer.basePath', 'common/base.json');
  const external = commonMode === 'file';
  const [pickedIds, setPickedIds] = useStoredJson<string[]>('infer.pickedIds', []);
  // ---- field rules: required / not empty / nullable, per path (a sample cannot tell; the spec can) ----
  const [nonEmptyRequired, setNonEmptyRequired] = useStoredFlag('infer.nonEmptyRequired', true);
  const [noBlank, setNoBlank] = useStoredFlag('infer.noBlank', false);
  const [overrides, setOverrides] = useStoredJson<Record<string, FieldOverride>>('infer.fieldOverrides', {});
  const rules = useMemo<FieldRules>(() => ({ overrides, nonEmptyRequired, noBlank }), [overrides, nonEmptyRequired, noBlank]);
  const setOverride = (path: string, change: FieldOverride) => setOverrides({ ...overrides, [path]: { ...overrides[path], ...change } });
  const [sideTab, setSideTab] = useStored('infer.sideTab', 'common');
  const [fieldFilter, setFieldFilter] = useState('');
  const [listOpen, setListOpen] = useState(false);
  const [listText, setListText] = useState('');
  const [listResult, setListResult] = useState<{ count: number; unknown: string[]; skipped: string[] } | null>(null);
  const closeList = () => {
    setListOpen(false);
    setListResult(null);
  };
  const deferredInfer = useDeferredValue(inferText);
  const deferredCommon = useDeferredValue(commonText);

  /** Candidates only exist across several samples: a top-level array of messages (switch "array = samples" on). */
  const candidates = useMemo<Candidate[]>(() => {
    if (!arrayIsSamples) return [];
    try {
      const value: unknown = JSON.parse(deferredInfer);
      return Array.isArray(value) && value.length > 1 ? findCandidates(value as never[], inferRequired) : [];
    } catch {
      return [];
    }
  }, [deferredInfer, arrayIsSamples, inferRequired]);

  const inferred = useMemo(() => {
    if (!deferredInfer.trim()) return null;
    let commonError: string | null = null;
    try {
      const value: unknown = JSON.parse(deferredInfer);
      const refine = (raw: Record<string, unknown>) => applyFieldRules(raw as never, rules);
      let schema = refine(inferSchema(value, { required: inferRequired, arrayIsSamples }));
      const fields = listFields(schema, overrides);
      const parts: CommonPart[] = [];
      let baseDoc: { iri: string; doc: Record<string, unknown> } | null = null;
      let idError: string | null = null;
      let baseIri = '';
      if (external) {
        // checked apart from the common JSON: a bad $id is not "invalid JSON"
        try {
          if (!/^[a-z][a-z0-9+.-]*:/i.test(schemaId)) throw new Error(t('jsonSchema.infer.idAbsolute'));
          baseIri = new URL(basePath, new URL(schemaId)).href;
          if (baseIri.includes('#')) throw new Error(t('jsonSchema.infer.idFragment'));
        } catch (e) {
          idError = (e as Error).message;
        }
      }
      if (deferredCommon.trim()) {
        try {
          const skeleton: unknown = JSON.parse(deferredCommon);
          if (external) {
            // the message becomes allOf [$ref <basePath>#/$defs/Envelope, what it adds]; base.json is the second output
            if (!idError) {
              const doc = buildBase(skeleton as never, inferRequired, baseIri, 'Envelope', refine);
              baseDoc = { iri: baseIri, doc };
              parts.push(...partsFromBase(doc, basePath, schema));
            }
          } else {
            parts.push(...partsFromSkeleton(skeleton as never, inferRequired, commonContainers, refine));
          }
        } catch (e) {
          commonError = (e as Error).message;
        }
      }
      // cut from the refined message schema: a raw candidate would drop minLength / required overrides
      parts.push(...candidates.filter((c) => pickedIds.includes(c.id)).map((c) => refineCandidate(c.part, schema)));
      const commonWarnings: string[] = [];
      let applied: { name: string; count: number }[] = [];
      if (parts.length > 0) {
        const result = applyCommon(schema, parts, { id: external ? schemaId : undefined });
        schema = { ...result.schema };
        commonWarnings.push(...result.warnings);
        applied = result.applied;
      }
      const output = retarget(schema, '2020-12', inferTarget);
      // base.json only counts once the schema actually refers to it
      const refPrefix = `${basePath}#/$defs/`;
      const usesBase = baseDoc !== null && JSON.stringify(output.schema).includes(JSON.stringify(refPrefix).slice(1, -1));
      if (baseDoc && !usesBase) commonWarnings.push(t('jsonSchema.infer.baseNoMatch'));
      let base: { iri: string; text: string; dialect: SchemaDialect } | null = null;
      if (usesBase && baseDoc) {
        // both documents in the target version: a draft-07 validator in production reads neither $defs nor 2020-12
        const converted = retarget(baseDoc.doc, '2020-12', inferTarget);
        output.warnings.push(...converted.warnings.map((w) => `${basePath}: ${w}`));
        if (!('$defs' in converted.schema) && 'definitions' in converted.schema) {
          output.schema = mapRefs(output.schema as never, (ref) => (ref.startsWith(refPrefix)
            ? `${basePath}#/definitions/${ref.slice(refPrefix.length)}` : ref)) as Record<string, unknown>;
        }
        base = { iri: baseDoc.iri, text: pretty(converted.schema), dialect: converted.dialect };
      }
      return { text: pretty(output.schema), dialect: output.dialect, warnings: output.warnings, error: null, commonError, commonWarnings, applied, base, fields, idError };
    } catch (e) {
      return { text: '', dialect: '2020-12' as SchemaDialect, warnings: [] as string[], error: (e as Error).message, commonError, commonWarnings: [] as string[], applied: [] as { name: string; count: number }[], base: null, fields: [] as Field[], idError: null };
    }
  }, [deferredInfer, deferredCommon, commonContainers, external, schemaId, basePath, inferRequired, rules, overrides, arrayIsSamples, inferTarget, candidates, pickedIds, t]);

  const versionAlert = (warnings: string[], dialect: SchemaDialect) => warnings.length > 0 && (
    <Alert
      type="warning"
      showIcon
      message={t('jsonSchema.target.lost', { dialect, count: warnings.length })}
      description={<ul style={{ margin: 0, paddingInlineStart: 18 }}>{warnings.map((w) => <li key={w}>{w}</li>)}</ul>}
      style={{ marginBottom: 12 }}
    />
  );

  const directionTag = (direction: Direction | 'both') => (
    <Tag color={direction === 'request' ? 'blue' : direction === 'response' ? 'green' : 'default'}>
      {t(`jsonSchema.direction.${direction}`)}
    </Tag>
  );

  const openApiTab = (
    <Row gutter={[16, 16]}>
      <Col xs={24} xl={10}>
        <ProCard
          bordered
          title={t('jsonSchema.openapi.document')}
          extra={(
            <Space>
              <Upload
                accept=".yaml,.yml,.json"
                showUploadList={false}
                beforeUpload={(file) => {
                  void file.text().then(setOpenApiText);
                  return false;
                }}
              >
                <Button size="small" icon={<UploadOutlined />}>{t('jsonSchema.openapi.upload')}</Button>
              </Upload>
              <Button size="small" icon={<FileAddOutlined />} onClick={() => setOpenApiText(EXAMPLE_OPENAPI)}>
                {t('jsonSchema.loadExample')}
              </Button>
            </Space>
          )}
        >
          {parsed.error && <Alert type="error" showIcon message={t('jsonSchema.openapi.parseError')} description={parsed.error} style={{ marginBottom: 12 }} />}
          {parsed.doc && (
            <Typography.Paragraph type="secondary" style={{ marginBottom: 8 }}>
              {t('jsonSchema.openapi.summary', {
                title: parsed.doc.title, version: parsed.doc.version, dialect: parsed.doc.dialect,
                bodies: bodies.length, components: components.length,
              })}
            </Typography.Paragraph>
          )}
          <CodeEditor language="yaml" value={openApiText} onChange={setOpenApiText} height={640} />
        </ProCard>
      </Col>
      <Col xs={24} xl={14}>
        <Flex vertical gap={16}>
          <ProCard bordered title={t('jsonSchema.openapi.target')}>
            <Flex vertical gap={12}>
              <Select
                showSearch
                style={{ width: '100%' }}
                placeholder={t('jsonSchema.openapi.targetPlaceholder')}
                options={targetOptions}
                value={targetKey && (body || component) ? targetKey : undefined}
                onChange={setTargetKey}
                optionFilterProp="search"
                disabled={!parsed.doc}
                notFoundContent={t('jsonSchema.openapi.noBodies')}
              />
              <Flex wrap gap={16} align="center">
                {component ? (
                  <Space>
                    <Typography.Text>{t('jsonSchema.openapi.direction')}</Typography.Text>
                    <Segmented<Direction | 'both'>
                      size="small"
                      value={componentDirection}
                      onChange={setComponentDirection}
                      options={(['request', 'response', 'both'] as const).map((d) => ({ value: d, label: t(`jsonSchema.direction.${d}`) }))}
                    />
                  </Space>
                ) : body && (
                  <Space>
                    <Typography.Text>{t('jsonSchema.openapi.direction')}</Typography.Text>
                    {directionTag(body.direction)}
                  </Space>
                )}
                <Space>
                  <Switch size="small" checked={requiredOnly} onChange={setRequiredOnly} />
                  <Typography.Text>{t('jsonSchema.openapi.requiredOnly')}</Typography.Text>
                </Space>
              </Flex>
              <Typography.Text type="secondary">{t('jsonSchema.openapi.directionHint')}</Typography.Text>
            </Flex>
          </ProCard>
          {generated?.error && <Alert type="error" showIcon message={generated.error} />}
          {generated && !generated.error && generated.warnings.length > 0 && (
            <Alert type="warning" showIcon message={t('jsonSchema.openapi.warnings')} description={(
              <ul style={{ margin: 0, paddingInlineStart: 18 }}>{generated.warnings.map((w) => <li key={w}>{w}</li>)}</ul>
            )} />
          )}
          <Row gutter={[16, 16]}>
            <Col xs={24} xxl={12}>
              <ProCard
                bordered
                title={<Space>{t('jsonSchema.schema')}{generated && <Tag color={generated.dialect !== generated.source ? 'orange' : undefined}>{generated.dialect}</Tag>}</Space>}
                extra={(
                  <Space>
                    <TargetSelect value={openApiTarget} onChange={setOpenApiTarget} source={generated?.source ?? parsed.doc?.dialect ?? '2020-12'} t={t} />
                    <OutputActions text={generated?.schemaText ?? ''} file="schema.json" t={t} />
                  </Space>
                )}
              >
                {generated && !generated.error && versionAlert(generated.versionWarnings, generated.dialect)}
                <CodeEditor language="json" value={generated?.schemaText ?? ''} readOnly height={460} />
              </ProCard>
            </Col>
            <Col xs={24} xxl={12}>
              <ProCard
                bordered
                title={t('jsonSchema.openapi.sample')}
                extra={<OutputActions text={generated?.sampleText ?? ''} file="sample.json" t={t} />}
              >
                <CodeEditor language="json" value={generated?.sampleText ?? ''} readOnly height={460} />
              </ProCard>
            </Col>
          </Row>
          <Flex justify="flex-end">
            <Button
              type="primary"
              icon={<SafetyCertificateOutlined />}
              disabled={!generated || !!generated.error}
              onClick={() => generated && handOver(generated.schemaText, generated.sampleText)}
            >
              {t('jsonSchema.openapi.toValidate')}
            </Button>
          </Flex>
        </Flex>
      </Col>
    </Row>
  );

  const inferTab = (
    <Row gutter={[16, 16]}>
      <Col xs={24} xl={12}>
        <ProCard
          bordered
          title={t('jsonSchema.infer.input')}
          extra={(
            <Button size="small" icon={<FileAddOutlined />} onClick={() => {
              // the pair: a message and the envelope it shares, so the common-part features show at once
              setInferText(pretty(EXAMPLE_MESSAGE));
              if (!commonText.trim()) setCommonText(pretty(EXAMPLE_COMMON));
            }}>
              {t('jsonSchema.loadExample')}
            </Button>
          )}
        >
          <Flex wrap gap={16} style={{ marginBottom: 12 }}>
            <Space>
              <Switch size="small" checked={inferRequired} onChange={setInferRequired} />
              <Typography.Text>{t('jsonSchema.infer.required')}</Typography.Text>
            </Space>
            <Space>
              <Switch size="small" checked={arrayIsSamples} onChange={setArrayIsSamples} />
              <Tooltip title={t('jsonSchema.infer.arrayIsSamplesHint')}>
                <Typography.Text>{t('jsonSchema.infer.arrayIsSamples')}</Typography.Text>
              </Tooltip>
            </Space>
          </Flex>
          {inferred?.error && <Alert type="error" showIcon message={t('jsonSchema.infer.parseError')} description={inferred.error} style={{ marginBottom: 12 }} />}
          <CodeEditor language="json" value={inferText} onChange={setInferText} height={420} />
        </ProCard>
        <ProCard bordered style={{ marginTop: 16 }} bodyStyle={{ paddingTop: 0 }}>
          {/* one card, three tabs: the sample stays in view while the generated schema sits on the right */}
          <Tabs
            activeKey={sideTab}
            onChange={setSideTab}
            items={[
              {
                key: 'common',
                label: <Space size={4}>{t('jsonSchema.infer.common')}{commonText.trim() && <Tag color="blue">{t(external ? 'jsonSchema.infer.mode.file' : 'jsonSchema.infer.mode.defs')}</Tag>}</Space>,
                children: (
                  <>
                    <Flex justify="flex-end" style={{ marginBottom: 8 }}>
                      <Button size="small" icon={<FileAddOutlined />} onClick={() => setCommonText(pretty(EXAMPLE_COMMON))}>
                        {t('jsonSchema.loadExample')}
                      </Button>
                    </Flex>
                    <Typography.Paragraph type="secondary">{t('jsonSchema.infer.commonHint')}</Typography.Paragraph>
                    <Flex vertical gap={12} style={{ marginBottom: 12 }}>
                      <Segmented<string>
                        value={commonMode}
                        onChange={setCommonMode}
                        options={[
                          { value: 'defs', label: t('jsonSchema.infer.mode.defs') },
                          { value: 'file', label: t('jsonSchema.infer.mode.file') },
                        ]}
                      />
                      {external ? (
                        <>
                          <Typography.Text type="secondary">{t('jsonSchema.infer.mode.fileHint')}</Typography.Text>
                          <Space.Compact block>
                        <Space.Addon>$id</Space.Addon>
                        <Input status={inferred?.idError ? 'error' : undefined} value={schemaId} onChange={(e) => setSchemaId(e.target.value)} />
                      </Space.Compact>
                          <Space.Compact block>
                        <Space.Addon style={{ whiteSpace: 'nowrap' }}>{t('jsonSchema.infer.basePath')}</Space.Addon>
                        <Input status={inferred?.idError ? 'error' : undefined} value={basePath} onChange={(e) => setBasePath(e.target.value)} />
                      </Space.Compact>
                          {inferred?.idError && <Typography.Text type="danger">{inferred.idError}</Typography.Text>}
                        </>
                      ) : (
                        <Space>
                          <Switch size="small" checked={commonContainers} onChange={setCommonContainers} />
                          <Typography.Text>{t('jsonSchema.infer.commonContainers')}</Typography.Text>
                        </Space>
                      )}
                    </Flex>
                    {inferred?.commonError && <Alert type="error" showIcon message={t('jsonSchema.infer.parseError')} description={inferred.commonError} style={{ marginBottom: 12 }} />}
                    <CodeEditor language="json" value={commonText} onChange={setCommonText} height={220} />
                  </>
                ),
              },
              {
                key: 'fields',
                label: <Space size={4}>{t('jsonSchema.infer.fields')}{Object.keys(overrides).length > 0 && <Tag color="gold">{Object.keys(overrides).length}</Tag>}</Space>,
                children: (
                  <>
                    <Flex justify="flex-end" style={{ marginBottom: 8 }}>
                      <Space>
                        <Button size="small" onClick={() => setListOpen(true)}>{t('jsonSchema.infer.fieldList')}</Button>
                        <Button size="small" disabled={Object.keys(overrides).length === 0} onClick={() => setOverrides({})}>
                          {t('jsonSchema.infer.fieldReset', { count: Object.keys(overrides).length })}
                        </Button>
                      </Space>
                    </Flex>
                    <Flex wrap gap={16} style={{ marginBottom: 12 }}>
                      <Space>
                        <Switch size="small" checked={nonEmptyRequired} onChange={setNonEmptyRequired} />
                        <Tooltip title={t('jsonSchema.infer.nonEmptyHint')}>
                          <Typography.Text>{t('jsonSchema.infer.nonEmpty')}</Typography.Text>
                        </Tooltip>
                      </Space>
                      <Space>
                        <Switch size="small" checked={noBlank} onChange={setNoBlank} />
                        <Tooltip title={t('jsonSchema.infer.noBlankHint')}>
                          <Typography.Text>{t('jsonSchema.infer.noBlank')}</Typography.Text>
                        </Tooltip>
                      </Space>
                      <Input.Search size="small" allowClear style={{ width: 220 }} placeholder={t('jsonSchema.infer.fieldFilter')} onChange={(e) => setFieldFilter(e.target.value)} />
                    </Flex>
                    <Table<Field>
                      size="small"
                      rowKey="path"
                      dataSource={(inferred?.fields ?? []).filter((f) => f.path.toLowerCase().includes(fieldFilter.toLowerCase()))}
                      pagination={{ pageSize: 50, hideOnSinglePage: true, size: 'small' }}
                      scroll={{ y: 360 }}
                      columns={[
                        {
                          title: t('jsonSchema.infer.field.path'),
                          dataIndex: 'path',
                          render: (path: string, f) => <Typography.Text code type={f.overridden ? 'warning' : undefined}>{path}</Typography.Text>,
                        },
                        {
                          title: t('jsonSchema.infer.field.type'), dataIndex: 'type', width: 120,
                          render: (type: string, f) => (f.retypable ? (
                            // the sample only says null: pick what the field really is
                            <Select
                              size="small"
                              style={{ width: 110 }}
                              allowClear
                              placeholder="null"
                              value={overrides[f.path]?.type}
                              onChange={(value?: string) => setOverride(f.path, { type: value })}
                              options={['string', 'integer', 'number', 'boolean', 'object', 'array'].map((v) => ({ value: v, label: v }))}
                            />
                          ) : type),
                        },
                        {
                          title: t('jsonSchema.infer.field.required'), width: 90, align: 'center',
                          render: (_: unknown, f) => <Checkbox checked={f.required} onChange={(e) => setOverride(f.path, { required: e.target.checked })} />,
                        },
                        {
                          title: t('jsonSchema.infer.field.nonEmpty'), width: 90, align: 'center',
                          render: (_: unknown, f) => f.isString
                            ? <Checkbox checked={f.nonEmpty} onChange={(e) => setOverride(f.path, { nonEmpty: e.target.checked })} />
                            : null,
                        },
                        {
                          title: t('jsonSchema.infer.field.nullable'), width: 90, align: 'center',
                          render: (_: unknown, f) => (
                            <Checkbox
                              checked={f.nullable}
                              disabled={f.type === 'any' || f.type === '$ref' || (f.type === 'null' && !overrides[f.path]?.type)}
                              onChange={(e) => setOverride(f.path, { nullable: e.target.checked })}
                            />
                          ),
                        },
                      ]}
                    />
                    <Modal
                      open={listOpen}
                      title={t('jsonSchema.infer.fieldList')}
                      onCancel={closeList}
                      okText={listResult ? t('jsonSchema.infer.fieldListClose') : undefined}
                      okButtonProps={{ disabled: !listResult && !listText.trim() }}
                      onOk={() => {
                        if (listResult) {
                          closeList();
                          return;
                        }
                        const { required, skipped } = parseFieldList(listText);
                        const known = new Set((inferred?.fields ?? []).map((f) => f.path));
                        const next = { ...overrides };
                        for (const [path, value] of Object.entries(required)) next[path] = { ...next[path], required: value };
                        setOverrides(next);
                        const unknown = Object.keys(required).filter((path) => !known.has(path));
                        const count = Object.keys(required).length;
                        if (unknown.length === 0 && skipped.length === 0) {
                          message.success(t('jsonSchema.infer.fieldListDone', { count, unknown: 0, skipped: 0 }));
                          closeList();
                        } else {
                          // a path not in the sample is usually a typo: list them, do not just count them
                          setListResult({ count, unknown, skipped });
                        }
                      }}
                    >
                      {listResult && (
                        <Alert
                          type="warning"
                          showIcon
                          style={{ marginBottom: 12 }}
                          message={t('jsonSchema.infer.fieldListDone', { count: listResult.count, unknown: listResult.unknown.length, skipped: listResult.skipped.length })}
                          description={(
                            <Flex vertical gap={4} style={{ maxHeight: 200, overflow: 'auto' }}>
                              {listResult.unknown.length > 0 && <Typography.Text strong>{t('jsonSchema.infer.fieldListUnknown')}</Typography.Text>}
                              {listResult.unknown.map((path) => <Typography.Text key={`u${path}`} code>{path}</Typography.Text>)}
                              {listResult.skipped.length > 0 && <Typography.Text strong>{t('jsonSchema.infer.fieldListSkipped')}</Typography.Text>}
                              {listResult.skipped.map((line, i) => <Typography.Text key={`s${i}`} type="secondary">{line}</Typography.Text>)}
                            </Flex>
                          )}
                        />
                      )}
                      <Typography.Paragraph type="secondary">{t('jsonSchema.infer.fieldListHint')}</Typography.Paragraph>
                      <Input.TextArea
                        rows={12}
                        value={listText}
                        onChange={(e) => setListText(e.target.value)}
                        placeholder={'serviceRequestHeader.requesterContext.channelId\tY\nserviceRequestBody.data.remark\tN'}
                      />
                    </Modal>
                  </>
                ),
              },
              {
                key: 'candidates',
                label: <Space size={4}>{t('jsonSchema.infer.candidates')}{candidates.length > 0 && <Tag color={pickedIds.length > 0 ? 'blue' : undefined}>{pickedIds.length}/{candidates.length}</Tag>}</Space>,
                children: (
                  <>
                    {candidates.length === 0 ? (
                      <Typography.Text type="secondary">{t('jsonSchema.infer.candidatesNone')}</Typography.Text>
                    ) : (
                      <Table<Candidate>
                        size="small"
                        rowKey="id"
                        pagination={false}
                        dataSource={candidates}
                        rowSelection={{ selectedRowKeys: pickedIds, onChange: (keys) => setPickedIds(keys as string[]) }}
                        columns={[
                          { title: t('jsonSchema.infer.candidate.name'), dataIndex: 'name', render: (name: string) => <Typography.Text code>{name}</Typography.Text> },
                          { title: t('jsonSchema.infer.candidate.paths'), dataIndex: 'paths', render: (paths: string[]) => paths.join(', ') },
                          { title: t('jsonSchema.infer.candidate.samples'), dataIndex: 'samples', width: 90 },
                          { title: t('jsonSchema.infer.candidate.keys'), dataIndex: 'keys', render: (keys: string[]) => keys.join(', ') },
                          { title: t('jsonSchema.infer.candidate.variants'), dataIndex: 'variants', width: 90 },
                        ]}
                      />
                    )}
                  </>
                ),
              },
            ]}
          />
        </ProCard>
      </Col>
      <Col xs={24} xl={12}>
        <ProCard
          bordered
          title={<Space>{t('jsonSchema.schema')}<Tag color={inferred && inferred.dialect !== '2020-12' ? 'orange' : undefined}>{inferred?.dialect ?? '2020-12'}</Tag></Space>}
          extra={(
            <Space>
              <TargetSelect value={inferTarget} onChange={setInferTarget} source="2020-12" t={t} />
              <OutputActions text={inferred?.text ?? ''} file="schema.json" t={t} />
            </Space>
          )}
        >
          <Alert type="info" showIcon message={t('jsonSchema.infer.draftHint')} style={{ marginBottom: 12 }} />
          {inferred && !inferred.error && inferred.applied.length > 0 && (
            <Alert
              type="success"
              showIcon
              message={t('jsonSchema.infer.commonApplied', { parts: inferred.applied.map((a) => `${a.name} ×${a.count}`).join(', ') })}
              style={{ marginBottom: 12 }}
            />
          )}
          {inferred && !inferred.error && inferred.commonWarnings.length > 0 && (
            <Alert
              type="warning"
              showIcon
              message={t('jsonSchema.infer.commonWarnings', { count: inferred.commonWarnings.length })}
              description={<ul style={{ margin: 0, paddingInlineStart: 18 }}>{inferred.commonWarnings.map((w) => <li key={w}>{w}</li>)}</ul>}
              style={{ marginBottom: 12 }}
            />
          )}
          {inferred && !inferred.error && versionAlert(inferred.warnings, inferred.dialect)}
          <CodeEditor language="json" value={inferred?.text ?? ''} readOnly height={520} />
        </ProCard>
        {inferred?.base && (
          <ProCard
            bordered
            style={{ marginTop: 16 }}
            title={<Space>{basePath}<Tag color={inferred.base.dialect !== '2020-12' ? 'orange' : undefined}>{inferred.base.dialect}</Tag></Space>}
            extra={<OutputActions text={inferred.base.text} file={basePath.split('/').pop() || 'base.json'} t={t} />}
          >
            <Typography.Paragraph type="secondary">{t('jsonSchema.infer.baseOutput', { iri: inferred.base.iri })}</Typography.Paragraph>
            <CodeEditor language="json" value={inferred.base.text} readOnly height={360} />
          </ProCard>
        )}
        <Flex justify="flex-end" style={{ marginTop: 16 }}>
          <Button
            type="primary"
            icon={<SafetyCertificateOutlined />}
            disabled={!inferred?.text}
            onClick={() => {
              if (!inferred?.text) return;
              // several samples: the schema describes ONE of them, so each is validated on its own
              let list: string[] = [];
              try {
                const value: unknown = JSON.parse(inferText);
                if (arrayIsSamples && Array.isArray(value) && value.length > 0) list = value.map((v) => pretty(v));
              } catch {
                // the editor shows the parse error already
              }
              handOver(inferred.text, inferText, inferred.base ? { [inferred.base.iri]: inferred.base.text } : {}, list);
            }}
          >
            {t('jsonSchema.infer.toValidate')}
          </Button>
        </Flex>
      </Col>
    </Row>
  );

  const columns: TableColumnsType<JsonSchemaIssue & { index: number }> = [
    {
      title: t('jsonSchema.validate.path'),
      dataIndex: 'path',
      width: 220,
      render: (path: string, issue) => (
        <Typography.Text code>{issue.line ? t('jsonSchema.validate.lineColumn', { line: issue.line, column: issue.column ?? 1 }) : path || '/'}</Typography.Text>
      ),
    },
    { title: t('jsonSchema.validate.keyword'), dataIndex: 'keyword', width: 140, render: (keyword: string) => <Tag color="red">{keyword}</Tag> },
    { title: t('jsonSchema.validate.message'), dataIndex: 'message' },
    {
      title: t('jsonSchema.validate.schemaLocation'),
      dataIndex: 'schemaLocation',
      width: 300,
      ellipsis: { showTitle: true },
      render: (location?: string) => location && <Typography.Text type="secondary" code>{location}</Typography.Text>,
    },
  ];

  const validateTab = (
    <Flex vertical gap={16}>
      <ProCard bordered>
        <Flex wrap gap={16} align="center">
          <Button type="primary" icon={<CheckCircleOutlined />} loading={validating} onClick={() => void validate()}>
            {t('jsonSchema.validate.run')}
          </Button>
          <Space>
            <Switch size="small" checked={formatAssertions} onChange={(on) => { setFormatAssertions(on); clearVerdict(); }} />
            <Tooltip title={t('jsonSchema.validate.formatHint')}>
              <Typography.Text>{t('jsonSchema.validate.format')}</Typography.Text>
            </Tooltip>
          </Space>
          <Space>
            <Tooltip title={t('jsonSchema.validate.dialectHint')}>
              <Typography.Text>{t('jsonSchema.validate.defaultDialect')}</Typography.Text>
            </Tooltip>
            <Select<JsonSchemaDialect>
              size="small"
              style={{ width: 120 }}
              value={defaultDialect}
              onChange={(value) => { setDefaultDialect(value); clearVerdict(); }}
              options={DIALECTS.map((d) => ({ value: d, label: d }))}
            />
          </Space>
          <Button
            onClick={() => {
              for (const [text, set] of [[schemaText, setSchemaText], [jsonText, setJsonText]] as const) {
                try {
                  set(pretty(JSON.parse(text)));
                } catch {
                  // not JSON yet: leave it as typed
                }
              }
            }}
          >
            {t('jsonSchema.validate.formatJson')}
          </Button>
        </Flex>
      </ProCard>
      <ProCard
        bordered
        collapsible
        defaultCollapsed
        title={<Space>{t('jsonSchema.validate.resources')}<Tag color={Object.keys(resources).length > 0 ? 'blue' : undefined}>{Object.keys(resources).length}</Tag></Space>}
        subTitle={t('jsonSchema.validate.resourcesHint')}
        extra={(
          <Button
            size="small"
            onClick={(e) => {
              e.stopPropagation();
              let n = Object.keys(resources).length + 1;
              while (resources[`https://schema.example.com/doc${n}.json`] !== undefined) n++;
              setResources({ ...resources, [`https://schema.example.com/doc${n}.json`]: '{}' });
            }}
          >
            {t('jsonSchema.validate.resourcesAdd')}
          </Button>
        )}
      >
        <Flex vertical gap={12}>
          {Object.keys(resources).length === 0 && <Typography.Text type="secondary">{t('jsonSchema.validate.resourcesNone')}</Typography.Text>}
          {Object.entries(resources).map(([iri, text], index) => (
            // keyed by position: the IRI itself is being edited
            <Flex key={index} vertical gap={4}>
              <Space.Compact block>
                <Space.Addon>$id</Space.Addon>
                <Input
                  value={iri}
                  onChange={(e) => setResources(Object.fromEntries(Object.entries(resources).map(([k, v]) => (k === iri ? [e.target.value, v] : [k, v]))))}
                />
                <Button danger onClick={() => setResources(Object.fromEntries(Object.entries(resources).filter(([k]) => k !== iri)))}>
                  {t('jsonSchema.validate.resourcesRemove')}
                </Button>
              </Space.Compact>
              <CodeEditor language="json" value={text} onChange={(v) => setResources({ ...resources, [iri]: v })} height={240} />
            </Flex>
          ))}
        </Flex>
      </ProCard>
      {schemaError && <Alert type="error" showIcon message={t('jsonSchema.validate.invalidSchema')} description={schemaError} />}
      {batch.length > 1 && (
        <Alert
          type={batch.every((b) => b.valid) ? 'success' : 'warning'}
          showIcon
          message={t('jsonSchema.validate.samplesSummary', { total: batch.length, valid: batch.filter((b) => b.valid).length })}
        />
      )}
      {result && (result.valid ? (
        <Alert type="success" showIcon message={t('jsonSchema.validate.valid', { dialect: result.dialect })} />
      ) : (
        <Alert type="error" showIcon message={t('jsonSchema.validate.invalid', { count: result.errors.length, dialect: result.dialect })} />
      ))}
      <Row gutter={[16, 16]}>
        <Col xs={24} xl={12}>
          <ProCard bordered title={t('jsonSchema.schema')}>
            <CodeEditor language="json" value={schemaText} onChange={(v) => { setSchemaText(v); clearVerdict(); }} height={520} />
          </ProCard>
        </Col>
        <Col xs={24} xl={12}>
          <ProCard
            bordered
            title={t('jsonSchema.validate.json')}
            extra={samples.length > 0 && (
              <Button size="small" onClick={() => { setSamplesText('[]'); setBatch([]); }}>{t('jsonSchema.validate.samplesExit')}</Button>
            )}
          >
            {samples.length > 0 && (
              <Flex wrap gap={4} style={{ marginBottom: 8 }}>
                {samples.map((_, i) => {
                  const verdict = batch[i];
                  return (
                    <Button
                      key={i}
                      size="small"
                      type={i === current ? 'primary' : 'default'}
                      danger={verdict ? !verdict.valid : false}
                      onClick={() => showSample(i)}
                    >
                      {`#${i + 1}`}{verdict && (verdict.valid ? ' ✓' : ` ✗ ${verdict.errors.length}`)}
                    </Button>
                  );
                })}
              </Flex>
            )}
            <CodeEditor ref={jsonEditor} language="json" value={jsonText} onChange={editJson} height={520} markers={markers} />
          </ProCard>
        </Col>
      </Row>
      {result && !result.valid && (
        <ProCard bordered title={t('jsonSchema.validate.errors')} subTitle={t('jsonSchema.validate.errorsHint')}>
          <Table
            size="small"
            rowKey="index"
            columns={columns}
            dataSource={result.errors.map((issue, index) => ({ ...issue, index }))}
            pagination={result.errors.length > 50 ? { pageSize: 50 } : false}
            onRow={(issue) => ({
              onClick: () => jsonEditor.current?.reveal({ pointer: issue.path, line: issue.line, column: issue.column, message: issue.message }),
              style: { cursor: 'pointer' },
            })}
          />
        </ProCard>
      )}
    </Flex>
  );

  return (
    <PageContainer title={t('jsonSchema.title')} subTitle={t('jsonSchema.subtitle')}>
      <Tabs
        activeKey={tab}
        onChange={(key) => setTab(key as TabKey)}
        items={[
          { key: 'openapi', label: t('jsonSchema.tab.openapi'), children: openApiTab },
          { key: 'infer', label: t('jsonSchema.tab.infer'), children: inferTab },
          { key: 'validate', label: t('jsonSchema.tab.validate'), children: validateTab },
        ]}
      />
    </PageContainer>
  );
}

export default JsonSchemaPage;
