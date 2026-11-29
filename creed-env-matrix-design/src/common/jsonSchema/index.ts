/**
 * Shared JSON Schema building blocks, used by every generator (OpenAPI conversion, inference, version conversion) and
 * by validation (dialect names for the API, JSON Pointers for locating errors). Pure TypeScript, no React, no DOM:
 * `npm run test:json-schema` runs it under plain node.
 */
export * from './json.ts';
export * from './pointer.ts';
export * from './dialect.ts';
export * from './walk.ts';
export * from './convert.ts';
