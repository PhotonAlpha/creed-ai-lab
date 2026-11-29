/**
 * JSON -> JSON Schema, in the browser (genson-js: zero dependencies, merges several samples into one schema).
 *
 * An inferred schema is a draft, not a contract: a sample cannot say which fields are optional, what range a number
 * may take or which strings form an enum. The page says so next to the result.
 */
import { createCompoundSchema, createSchema } from 'genson-js';
import { SCHEMA_URI } from '../../common/jsonSchema/index.ts';
import type { JsonObject } from '../../common/jsonSchema/index.ts';

export interface InferOptions {
  /** every property seen becomes `required` (genson's default); off = nothing is required */
  required: boolean;
  /** a top-level array is a list of samples of the same thing, merged into one schema */
  arrayIsSamples: boolean;
}

export function inferSchema(value: unknown, options: InferOptions): JsonObject {
  const genOptions = { noRequired: !options.required };
  const schema = options.arrayIsSamples && Array.isArray(value) && value.length > 0
    ? createCompoundSchema(value, genOptions)
    : createSchema(value, genOptions);
  return { $schema: SCHEMA_URI['2020-12'], ...(schema as JsonObject) };
}
