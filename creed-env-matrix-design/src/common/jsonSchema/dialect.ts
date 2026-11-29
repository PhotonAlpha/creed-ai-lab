/**
 * The JSON Schema versions this tool knows - one list for the generators, the version converter, the page's dropdowns
 * and the validate API (whose `defaultDialect` names are these, see the backend's JsonSchemaValidationService.DIALECTS).
 */
import { isObject } from './json.ts';

export const DIALECTS = ['draft-04', 'draft-06', 'draft-07', '2019-09', '2020-12'] as const;
export type SchemaDialect = (typeof DIALECTS)[number];

export const SCHEMA_URI: Record<SchemaDialect, string> = {
  'draft-04': 'http://json-schema.org/draft-04/schema#',
  'draft-06': 'http://json-schema.org/draft-06/schema#',
  'draft-07': 'http://json-schema.org/draft-07/schema#',
  '2019-09': 'https://json-schema.org/draft/2019-09/schema',
  '2020-12': 'https://json-schema.org/draft/2020-12/schema',
};

/** Older first: `rank('draft-04') < rank('2020-12')`. */
export const rank = (dialect: SchemaDialect) => DIALECTS.indexOf(dialect);

const normalise = (uri: string) => uri.replace(/#$/, '').replace(/^http:/, 'https:');

/** The dialect a schema declares, or `undefined` when its `$schema` is missing or not a standard one. */
export function declaredDialect(schema: unknown): SchemaDialect | undefined {
  if (!isObject(schema) || typeof schema.$schema !== 'string') return undefined;
  const uri = normalise(schema.$schema);
  return DIALECTS.find((d) => normalise(SCHEMA_URI[d]) === uri);
}
