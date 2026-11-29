/// <reference types="vite/client" />

interface ImportMetaEnv {
  /** CCRG pages: path prefix of the backend calls (default `/api/ccrg`); the dev proxy strips it. */
  readonly VITE_CCRG_API_BASE?: string;
  /** CCRG pages: the "Comparison Tool Guideline" wiki page; unset hides the banner. */
  readonly VITE_CCRG_GUIDELINE_URL?: string;
  /** CCRG GenReport: Confluence base URL a report's `_links.tinyui` is appended to. */
  readonly VITE_CCRG_CONFLUENCE_BASE?: string;
  /** Splunk RUM (src/rum.ts): the ingest-only RUM token; unset = RUM off. Build time, so `.env.local`. */
  readonly VITE_SPLUNK_RUM_TOKEN?: string;
  /** Splunk RUM: the Observability Cloud realm (`us0`, `eu0`, `jp0`...). */
  readonly VITE_SPLUNK_RUM_REALM?: string;
  /** Splunk RUM: explicit beacon URL, instead of the realm's (a collector, or a proxied same-origin path). */
  readonly VITE_SPLUNK_RUM_BEACON?: string;
  /** Splunk RUM: `app` in Splunk (default `creed-env-matrix-design`). */
  readonly VITE_SPLUNK_RUM_APP?: string;
  /** Splunk RUM: `environment` in Splunk (default the Vite mode). */
  readonly VITE_SPLUNK_RUM_ENV?: string;
  /** Splunk RUM: `true` = the SDK's debug logging in the console. */
  readonly VITE_SPLUNK_RUM_DEBUG?: string;
}

/** package.json's version, inlined by vite.config.ts - `app.version` on RUM spans. */
declare const __APP_VERSION__: string;

interface ImportMeta {
  readonly env: ImportMetaEnv;
}
