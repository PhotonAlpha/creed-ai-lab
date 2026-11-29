import { request } from './client';
import type { SchemaDialect } from '../common/jsonSchema';

/** One validator finding; `line` / `column` only for a `syntax` error (the JSON is not JSON). */
export interface JsonSchemaIssue {
  /** JSON Pointer into the validated JSON, `""` = the root */
  path: string;
  keyword: string;
  message: string;
  schemaPath?: string;
  schemaLocation?: string;
  line?: number;
  column?: number;
}

export interface JsonSchemaValidateResult {
  valid: boolean;
  dialect: string;
  formatAssertions: boolean;
  errors: JsonSchemaIssue[];
}

/** The backend's `defaultDialect` names - the shared list, not a copy of it. */
export type JsonSchemaDialect = SchemaDialect;

export interface JsonSchemaValidateRequest {
  schema: string;
  json: string;
  formatAssertions?: boolean;
  /** used only when the schema has no `$schema` */
  defaultDialect?: JsonSchemaDialect;
  /** other documents the schema `$ref`s, by absolute IRI (their `$id`): a generated `base.json`. Nothing else is loaded */
  resources?: Record<string, string>;
}

/**
 * JSON Schema page. The backend is the only judge: everything else (OpenAPI parsing, conversion, samples,
 * inference) runs in the browser. 422 `invalid_schema` = the schema itself is unusable.
 */
export const jsonSchemaApi = {
  validate: (body: JsonSchemaValidateRequest) =>
    request<JsonSchemaValidateResult>('/json-schema/validate', { method: 'POST', body: JSON.stringify(body) }),
};
