/**
 * Splunk RUM (Real User Monitoring, Splunk Observability Cloud): page loads, route changes, Web Vitals,
 * every fetch / XHR, and JS errors of real browsers, as OpenTelemetry spans.
 *
 * Off unless configured: with no `VITE_SPLUNK_RUM_TOKEN`, or neither a realm nor a beacon endpoint,
 * nothing is loaded - the SDK is a separate chunk fetched only when RUM is on, so a build without RUM
 * pays nothing for it. Values are BUILD-time (Vite inlines `import.meta.env`): set them before
 * `npm run build`, e.g. in `.env.local` (git-ignored), not in the committed `.env`.
 *
 * Leave `persistence` at the SDK's default ('cookie'): creed-tracker reads the `_splunk_rum_sid` cookie so that a
 * journey's `sid` in the server logs is this RUM session's id. With 'localStorage' the server never sees it.
 *
 * The RUM token is a publicly visible ingest-only token by design (it ships in the bundle) - never put
 * an API / org access token here.
 */
const env = import.meta.env;

/** Query string and fragment: a filter value or an id in a URL is the user's data, not a metric. */
const URL_ATTRIBUTES = ['http.url', 'http.target', 'location.href'] as const;

function stripQuery(value: unknown): unknown {
  return typeof value === 'string' ? value.replace(/[?#].*$/, '') : value;
}

export async function startRum(): Promise<void> {
  const token = env.VITE_SPLUNK_RUM_TOKEN?.trim();
  const realm = env.VITE_SPLUNK_RUM_REALM?.trim();
  const beaconEndpoint = env.VITE_SPLUNK_RUM_BEACON?.trim();
  if (!token || !(realm || beaconEndpoint)) {
    return;
  }
  try {
    const { default: SplunkRum } = await import('@splunk/otel-web');
    if (SplunkRum.inited) {
      return; // Vite HMR re-runs main.tsx; a second init throws
    }
    SplunkRum.init({
      realm: realm || undefined,
      // An explicit endpoint (a collector, or a same-origin path a proxy forwards) wins over the realm's.
      beaconEndpoint: beaconEndpoint || undefined,
      // The SDK refuses an http:// beacon unless told; only an explicitly configured one (a local collector) can be.
      allowInsecureBeacon: beaconEndpoint?.startsWith('http://') ?? false,
      rumAccessToken: token,
      applicationName: env.VITE_SPLUNK_RUM_APP?.trim() || 'creed-env-matrix-design',
      deploymentEnvironment: env.VITE_SPLUNK_RUM_ENV?.trim() || env.MODE,
      version: __APP_VERSION__,
      debug: env.VITE_SPLUNK_RUM_DEBUG === 'true',
      exporter: {
        onAttributesSerializing: (attributes) => {
          const out = { ...attributes };
          for (const key of URL_ATTRIBUTES) {
            if (key in out) {
              out[key] = stripQuery(out[key]) as typeof out[string];
            }
          }
          return out;
        },
      },
    });
  } catch (error) {
    // Monitoring must never take the application down with it.
    console.warn('[rum] Splunk RUM did not start', error);
  }
}
