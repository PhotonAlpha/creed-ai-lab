/**
 * Monaco from the bundle, not from a CDN: @monaco-editor/react's default loader fetches the editor from jsdelivr at
 * runtime, which an internal tool on a closed network cannot reach (and which would tell a third party every time
 * someone opens the page). Only the editor core and the JSON / YAML languages are imported - `monaco-editor`'s main
 * entry pulls in every language and the TypeScript worker.
 *
 * Imported only by the lazily loaded JSON Schema page, so the other pages do not carry it.
 */
import { loader } from '@monaco-editor/react';
import * as monaco from 'monaco-editor/editor/editor.api';
// The JSON language (and its `jsonDefaults`) and the YAML tokenizer; the paths with type declarations.
import { jsonDefaults } from 'monaco-editor/languages/features/json/register';
import 'monaco-editor/languages/definitions/yaml/register';
import EditorWorker from 'monaco-editor/editor/editor.worker?worker';
import JsonWorker from 'monaco-editor/language/json/json.worker?worker';

self.MonacoEnvironment = {
  getWorker: (_workerId: string, label: string) => (label === 'json' ? new JsonWorker() : new EditorWorker()),
};

// Syntax checking only. Monaco's JSON service can also validate against a schema, but it would be a second judge
// with its own draft support; the backend's answer is the one that counts.
jsonDefaults.setDiagnosticsOptions({ validate: true, allowComments: false, schemas: [], enableSchemaRequest: false });

loader.config({ monaco });

export { monaco };
