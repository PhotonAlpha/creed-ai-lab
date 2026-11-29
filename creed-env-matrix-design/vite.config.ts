import { defineConfig, loadEnv } from 'vite';
import react from '@vitejs/plugin-react';
import { readFileSync } from 'node:fs';

/**
 * The UI always calls a same-origin `/api/...`, and this proxy decides who answers:
 *
 *   npm run mock   -> the node mock server on :3001   (server/index.js, no database needed)
 *   backend `dev`  -> creed-resource-env-matrix on :3001 (plain HTTP, real Postgres)
 *
 * Both speak the same contract on the same port, so switching between them needs no frontend change.
 * The target comes from VITE_API_TARGET in `.env` (currently https://localhost:18095, the module's
 * normal HTTPS profile); `secure: false` is what lets that work with the Creed-CA self-signed
 * certificate. Config files run before Vite loads `.env`, so `process.env` is empty here and the
 * value has to be read explicitly with `loadEnv` — a shell-exported VITE_API_TARGET still wins.
 *
 * `/api/env-matrix/splunk` is split off to VITE_SPLUNK_TARGET (`.env`: creed-gateway-proxy on :8088,
 * which owns the Splunk broker since 2026-10-09; the Node BFF on :3002 still answers the same contract
 * without the block window). The mock serves it too, which is why
 * `npm run dev:mock` points both targets at :3001. The more specific key must come first — Vite
 * takes the first matching prefix.
 *
 * `xfwd: true` on both: http-proxy adds X-Forwarded-For/-Port/-Proto/-Host only when asked. Without
 * it the Splunk audit's `forwardedFor` was always null in dev — every request arrives from Vite's own
 * socket (127.0.0.1), so the header is the only trace of the browser's address.
 */
export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), 'VITE_');
  // RUM's app.version (src/rum.ts). Read here, not imported in src: package.json is outside the app
  // project's `include`, and importing it would put the whole file (dependency list too) in the bundle.
  const { version } = JSON.parse(readFileSync(new URL('./package.json', import.meta.url), 'utf8'));
  // Same prefix src/api/ccrg.ts calls; escaped for the rewrite below.
  const ccrgBase = (env.VITE_CCRG_API_BASE || '/api/ccrg').replace(/\/+$/, '');
  const ccrgBasePattern = new RegExp('^' + ccrgBase.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'));

  return {
    plugins: [react()],
    define: {
      __APP_VERSION__: JSON.stringify(version),
    },
    server: {
      port: 5173,
      proxy: {
        '/api/env-matrix/splunk': {
          target: env.VITE_SPLUNK_TARGET ?? 'http://localhost:8088',
          changeOrigin: true,
          xfwd: true,
        },
        // creed-resource-veracode: a different service, plain HTTP, no PKI. Before `/api` for the
        // same first-match reason as the Splunk entry.
        '/api/veracode': {
          target: env.VITE_VERACODE_TARGET ?? 'http://localhost:18097',
          changeOrigin: true,
          xfwd: true,
        },
        // creed-resource-migration-risk: also its own service (plain HTTP, :18098), same first-match rule.
        '/api/migration-risk': {
          target: env.VITE_MIGRATION_RISK_TARGET ?? 'http://localhost:18098',
          changeOrigin: true,
          xfwd: true,
        },
        // ccrg-tool-starter (the old ccrg-tool-ui's backend, :8600) serves `/api/admin`, `/api/prompt`,
        // `/api/system/...` — names the catch-all below would send to env-matrix. The UI calls
        // `/api/ccrg/...` and the prefix is stripped here. Same first-match rule as above.
        [ccrgBase]: {
          target: env.VITE_CCRG_TARGET ?? 'http://localhost:8600',
          changeOrigin: true,
          xfwd: true,
          rewrite: (path) => path.replace(ccrgBasePattern, '/api'),
        },
        '/api': {
          target: env.VITE_API_TARGET ?? 'http://localhost:3001',
          changeOrigin: true,
          secure: false,
          xfwd: true,
        },
      },
    },
    build: {
      outDir: 'dist',
      sourcemap: true,
    },
  };
});
