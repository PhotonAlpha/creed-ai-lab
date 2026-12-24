# creed-simple-metrics — handoff

**Purpose** Camel-on-Spring-Boot servlet gateway aggregating the catalog / order / payment resource
servers.
**Skill** `creed-simple-metrics` · shared: `creed-platform` · deep notes: `README.md`,
`docs/camel-http-loadbalancer.md`, `docs/camel-observation-baggage-loss.md`,
`docs/producertemplate-stream-cache-cleanup.md`, `docs/connection-pool-tuning.md`

## Run

```bash
mvn -pl creed-simple-metrics spring-boot:run -Dspring-boot.run.workingDirectory="$PWD"
curl -k https://localhost:8096/simple/api/...          # direct
curl -k https://localhost:9443/simple/api/...          # via the httpd balancer (.support/httpd)
# register with that httpd: add the modcluster profile (application-modcluster.yml)
mvn -pl creed-simple-metrics spring-boot:run -Dspring-boot.run.profiles=local,modcluster -Dspring-boot.run.workingDirectory="$PWD"
```

HTTPS `8096`, context path **`/simple`**, Camel REST under `/simple/api/*`. Requests: `.support/http-client/creed-simple-metrics.http` (through httpd by default). Needs the downstream resource servers up to aggregate.

## Current state

- 2026-12-24: **Audit events** (`audit/`, `creed.audit-event.*`; capture and sync both **off by default**). Per request
  that reaches a Camel route (`AuditEventRoutePolicyFactory`; not 404 / 405 / `OPTIONS`) one event (ip, `X-Forwarded-For`, method, path, status, duration, traceId, headers with `Authorization` / `Cookie`
  masked; no body, no query string) → in-memory queue → batches to creed-resource-jdbc `POST /audit-events` (this module has
  no database). Job `audit-sync` (`resources/camel/scheduled-routes.xml`, Quartz, every minute) posts the unsent ones to
  `CREED_AUDIT_EVENT_DOWNSTREAM_URL` as a JSON array and marks them sent. **One instance runs it**:
  `LeaderElectionConfiguration`, `CREED_LEADER_ELECTION_MODE` `kubernetes` (Lease;
  `openshift-learning/manifests/simple-metrics/leader-election-rbac.yaml`) or `file` (default, one machine).
  Verified: two instances + creed-resource-jdbc on PostgreSQL + a stub downstream, 130 requests, leader killed with -9:
  all 130 arrived once. The Lease mode against fabric8's mock API server only - **not on a real cluster**.
  **Open**: the real downstream's contract (URL, authentication, format); creed-resource-jdbc's API has no
  authentication; sent rows are never deleted; events in the queue are lost when a process is killed.
- 2026-12-24: **Camel servlet mapped at `/*`** (`camel.servlet.mapping.context-path`, was `/camel/*`): the APIs are at
  `/simple/api/*`, `/simple/camel/api/*` is a 404. `MvcForwardFilterConfiguration` (only active for `/*`) hands
  `/actuator`, `/admin`, `/mock`, `/openapi`, Swagger UI and `/error` to the `DispatcherServlet` - same port and URLs as
  before; a new MVC path must be added to `MVC_PATTERNS`. The cookie / header / legacy audit filters, the tutorial's
  upload filter and the metric `uri` tag now take their path from the mapping (`web/CamelPaths`: `<mapping>/api/*`)
  instead of a hard-coded `/camel/*`; entries below that say `/camel/*` mean that path. Verified on a running node
  (actuator, admin, mock, Swagger UI, Boot's error body, cookie expiry, audit lines, metric tags); all module tests pass.
  **Open**: `/camel/api` is still in `tutorial/openapi.yaml` (Swagger UI "try it out"), `docs/`, `k6TestRun/`,
  `.support/http-client/creed-simple-metrics.http`, `.support/httpd/README.md` and one Grafana dashboard.
- 2026-12-16: **`LoadBalancerRoutePlanner` scheme = `LoadBalancerUriTools.reconstructURI`'s rule** (asked for): endpoint
  scheme, http→https for a secure instance, never downgraded (was: instance wins, so an `https://` endpoint on an
  `http://`-registered instance went out in plaintext). Verified first with the real auto-configuration + a
  `@LoadBalanced` RestClient against a plain-HTTP server: it sent TLS (`https://127.0.0.1:<port>`), so the old "same as
  Spring Cloud LB" note was wrong. `LoadBalancerRoutePlannerTest` (+2, 1 changed). Breaking for any route that relied on
  the downgrade: give it an `http://` endpoint.
- 2026-12-17: **unknown hosts fall through to DNS - kept, by decision** (asked for). `a490485` (2026-12-04) had restored
  the `DefaultRoutePlanner` fall-through despite its title, leaving two tests red; they now pin it
  (`unknownHostFallsThroughToADirectRoute`, `serviceIdIsMatchedExactlySoADifferentCaseGoesDirect`), and the unused
  case-insensitive `registeredServiceId` is gone. `LoadBalancerRoutePlannerTest` 11/11.
- 2026-12-15: **API-7's `listUser` relays the inbound Bearer token** (asked for: via the servlet request, listUser
  only). `ArtisanHeaders` is a `HttpRequestValues.Processor` on the proxy factory again (was a RestClient interceptor
  from the Framework 6.2 days); it relays `Authorization` from `RequestContextHolder` (Boot's `RequestContextFilter`
  covers the Camel servlet too), `Bearer` only, for methods marked `@RelayBearerToken` (= `listUser`). Not from the
  Exchange: `inbound-denied` keeps it out (echo protection). Request thread only - a pool-thread call sends no token.
  `Authorization` added to the optional `creed.header-whitelist.request` list. `ArtisanHeadersTest`. Not run live yet.
- 2026-12-09: **Brave actually runs now; `creed-common-metrics` removed** (asked for: `asyncRequestBody` logged no
  traceId). Root cause: Boot 4 keeps `BraveAutoConfiguration` in `spring-boot-micrometer-tracing-brave`, which was
  missing - with only the bridge the tracer was noop, `TracingConfig` / `MyMDCScopeDecorator` did nothing and the MDC
  traceId was `TracingFilter`'s hand-written `MDC.put` on the request thread only. Now `correlationTraceId` reaches every
  thread's MDC (request, ProducerTemplate pool, `agg-poolA`, `notify-poolB`; measured on a running node) and Brave's
  traceId / spanId are real. The custom correlation layer stays (asked for). Removed: the `otel:` block,
  `application-prometheus.yml` (an exclusion of a Boot 3 class name), the `metrics: actuator` profile group;
  `ConnectionPoolMetrics` moved to `lb/`. `ProducerTemplateTracePropagationTest`.
- 2026-12-01: **camel-http pools are Spring beans, shared with a transitional RestTemplate** (asked for; replaces the
  2026-11-27 "registrar for everything, component owns its pool" design). `CamelConfig.ManualHttpComponents` hand-writes
  three beans per component: a `ManagedHttpClientPool` (`camelHttpClientPool` / `catalogBulkClientPool`: mTLS pool, idle
  sweep, gauges, `destroyMethod close`; tags still `camelHttpPool` / `camelHttpPool-catalog-bulk`), the
  `PooledHttpComponent` on it (`http` alias `https` / `catalog-bulk`) and a RestTemplate on the same pool
  (`camelHttpRestTemplate` / `catalogBulkRestTemplate`: LB + audit interceptors, observation; nothing calls them yet).
  `PooledHttpComponent` is now only the `name://` refusal — no evictor, no gauges, no `doStop()` guard.
  - **Accepted**: Camel's stop closes the shared pool (`HttpComponent.doStop()`) just before Spring's close, which is a
    no-op (hc5 `closed.compareAndSet`). Only at shutdown here: components stop only on `CamelContext.stop()` /
    `removeComponent` (camel-base-engine 4.23.0), there's no `camel-management`, no code calls either, route
    stop/suspend and endpoint stop don't stop components. Cost: a RestTemplate call in flight during shutdown gets
    "Connection pool shut down". If the RestTemplates become permanent, restore the guard (null the manager around
    `super.doStop()` **and put it back** — an `HttpEndpoint` stopped later closes a pool that isn't the component's).
  - Keep-alive differs per client (component: HttpClient default; RestTemplate: the pool's `keep-alive` cap).
  - A `creed.camel.http-components.<name>` without hand-written beans is WARNed at startup (`WIRED` set).
  - `NamedHttpComponentRegistrar`: `@Deprecated`, opt-in `creed.camel.http-components-registrar.enabled=true` (the
    hand-written beans switch off; never both). Same shape — pool bean `camelHttpClientPool` / `<name>ClientPool` +
    component `dependsOn` it — but no RestTemplate.
  - Tests: `CamelConfigHttpComponentsTest` (7), `NamedHttpComponentRegistrarTest` (7), `CamelHttpComponentsTest`;
    `ManagedHttpClientPoolLifecycleTest` (clusterPool vs healthCheckPool: separate, both swept, both closed with the
    context). Module 222/222 (`clean test`, JDK 25). **Not run** against live downstreams since 2026-11-27.
  - Open: the LB health-check child contexts get `healthCheckRestClient` by `getBean` from the parent (no recorded
    dependency), so Spring doesn't guarantee they stop before `healthCheckPool` closes — worst case one
    "Connection pool shut down" line at shutdown. Fix if seen: make `loadBalancerClientFactory` depend on it.
  - Docs: `docs/camel-http-per-endpoint-pools.md` §7, §8, §10 rewritten.
- 2026-11-30: **Outbound TLS is strict unless profile `sit`, one replaceable `ClientTlsPolicy`** (asked for; it was
  three separately pluggable parts for a few hours, merged back). Every pool (`clusterPool`, `healthCheckPool`,
  `creed.partner.rest-clients.*`, every camel-http pool) builds its TLS strategy from
  `ClientTlsPolicy.resolve(ObjectProvider)`: the registered `ClientTlsPolicy` bean, else `STRICT` (the
  bundle's own `createSslContext()` + `DefaultHostnameVerifier`). `SitRelaxedTlsConfiguration`,
  `@Profile("sit & !prod")`, registers the only bean, `sitRelaxedTlsPolicy`: bundle key managers + trust managers
  wrapped by `TrustSelfSignedStrategy` (`TrustStrategyTrustManager`) + `NoopHostnameVerifier`, WARN at startup.
  **SIT vs the old hard-coded context**: chains longer than one certificate are checked against the bundle's truststore
  (Creed CA), not the JVM cacerts, and the key alias must exist (it does not pin the client certificate: Spring's alias
  key manager forces it only server-side). `ClientTlsPolicyTest` (8). Not run with `sit`.
  - 2026-12-16: a second, hc5-`SSLContexts` policy (`sitRelaxedTlsPolicy2`) was compared by real handshakes and left
    commented out: identical for self-signed / mutually-imported JKS, but JVM cacerts fallback, no alias check, and an
    unset key password breaks it. `ClientTlsPolicy.resolve(BeanFactory)` removed; `resolve(ObjectProvider)` only.
- 2026-12-23: **Logbook `splunk` style: `duration=317 ms` + `splunk_rum_sid=`** — `CreedSplunkHttpLogFormatter` replaces
  Logbook's under `logbook.format.style: splunk` (the unit after the response duration; Splunk's key=value extraction
  still reads the number). `creed.logbook.splunk-rum.enabled` (`CREED_SPLUNK_RUM_ENABLED`, default on) registers
  `SplunkRumSidExtractor`, a Logbook `AttributeExtractor`: the request's `_splunk_rum_sid` cookie value, `NA` without
  it (or when it is not `[A-Za-z0-9_-]{1,64}` - no field forging), printed right after `correlation=` on the request
  and the response line. No filter, no MDC, no cookie handed out (a mock `_splunk_mock_sid` was tried the same day and
  dropped, asked for). Outbound (hc5) lines show `NA` unless that call carries the cookie. Verified on a running node.
- 2026-12-23: **resilience4j-spring-boot3 → resilience4j-spring-boot4** — Spring Cloud 2026.0.0 manages resilience4j
  2.4.0, whose spring-boot3 module fails start-up on Boot 4 (`SpringBoot3Verifier`: "Module
  'io.github.resilience4j:resilience4j-spring-boot3' is only compatible with Spring Boot 3.x"). Auto-configuration
  packages are `io.github.resilience4j.springboot.*` now. Its metrics auto-config orders after Boot 4's
  `MetricsAutoConfiguration` and publishes the breakers' meters itself, so our `CircuitBreakerMetricsConfiguration`
  and the test pinning its reason are deleted (`CircuitBreakerMetricsTest` now checks resilience4j's own publisher).
  Started locally with `primary`: up, `/actuator/circuitbreakers` answers.
- 2026-11-29: **Circuit breaker on every camel-http component** — `CircuitBreakerExecHandler` before RETRY, one
  resilience4j breaker per component x cluster (`<component>-<service-id>`, e.g. `http-catalog-resource`), failure =
  exception or 5xx, open = `CallNotPermittedException` before anything is sent (route answers 500 like any connection
  failure). `creed.camel.http[-components.<name>].circuit-breaker.enabled` (default on), tuning under
  `resilience4j.circuitbreaker.configs.default` / `instances.<name>`. Meters `resilience4j_circuitbreaker_*{name=…}`
  bound by our own `CircuitBreakerMetricsConfiguration` (gone since 2026-12-23, see above). Verified on a running node (catalog down, health check toggled
  off): OPEN after 20 failures, 6 rejected, all meters in `/actuator/prometheus`. No bulkhead yet (per cluster, later).
  Design: `docs/camel-http-circuit-breaker.md`.
- 2026-11-15: **Pool metric names by rule + batch load-balanced RestClients** — `PoolMetricNames` names every
  pool (`<base>` for a default pool, `<base>-<name>` for a batch-declared one); the three base names are unchanged,
  so dashboards are too. `creed.partner.rest-clients.<name>` registers `<name>Pool` + `<name>RestClient`
  (`NamedRestClientRegistrar`, metrics `loadBalancedPool-<name>`); `clusterRestClient` now clones the shared
  `@LoadBalanced` builder. `HttpPoolProperties.layered` is the named-over-defaults binding both registrars use.
  Docs: `docs/lb-rest-client-named-pools.md`, and a source walkthrough of `NamedHttpComponentRegistrar` in
  `docs/camel-http-per-endpoint-pools.md` §10. Verified by `NamedRestClientRegistrarTest`; no `rest-clients` is
  declared in `application.yml`, so a running app is unchanged.
- 2026-11-14: **REST header filter** — `RestHeaderFilterStrategy` on the servlet component: response headers only
  from `creed.camel.rest.headers.outbound-allowed` (+ Content-Type), request headers in
  `inbound-denied` (Authorization, Proxy-Authorization, hop-by-hop) never enter the exchange. Before, every request
  header (credentials included), every internal route header and the downstream's own response headers went back to
  the client. Verified live: tutorial API-1/API-7 unchanged (API-7 still gets `X-Channel`), echo gone, the header-size
  500 gone even with an 8KB response limit.
- 2026-11-14: **HTTP header limits** — reproduced Tomcat's `HeadersTooLargeException` ("no room available in the
  buffer"): the Camel REST routes echo request headers into the response, so an 8,000 B request header passed the 8KB
  request limit and overflowed the 8KB response limit → 500. Now `server.max-http-request-header-size` 8KB and
  `server.tomcat.max-http-response-header-size` 16KB (env `CREED_SIMPLE_MAX_{REQUEST,RESPONSE}_HEADER_SIZE`),
  `HttpHeaderSizeCheck` warns when response < request + 2KB, `HttpHeaderSizeTest`, repro script
  `docs/scripts/header-size-repro.sh`, write-up `docs/http-header-size.md`.
- 2026-11-27 (superseded 2026-12-01, see above): **one wiring for every camel-http component** — the default `http` (alias `https`) is registered by
  `NamedHttpComponentRegistrar` like the named ones; `CamelConfig`'s four `@Bean`s (`camelHttpConnectionManager`,
  `camelHttpPoolEvictor`, `camelHttpPoolMetrics`, `httpComponent`) are gone, and the two copies no longer read
  `creed.partner.client-bundle` / `creed.audit.pool-stats.*` differently. Each component is one bean,
  `CamelHttpComponents.PooledHttpComponent`, which owns its pool (closed by `doStop()`), its `IdleConnectionEvictor`
  (started in `doStart()`, so a component no route resolves has no sweep thread) and its gauges (it is the `MeterBinder`;
  tags unchanged: `camelHttpPool`, `camelHttpPool-<name>`). No `<name>ConnectionManager` / `PoolEvictor` / `PoolMetrics`
  beans any more. `CamelConfigHttpPoolTest` folded into `NamedHttpComponentRegistrarTest` (6). Verified live: both
  gauges in Prometheus, pools closed on SIGTERM. Two pre-existing test errors untouched
  (`RestClientSuppliersTest.connectionManagerWithBundleInstallsBundleTlsMaterial`,
  `LoadBalancedRestClientConfigurationTest.clusterPoolUsesTheResolvedMtlsBundle`: the mocked `SslBundle` has no key → NPE).
- 2026-11-11: **per-endpoint camel-http pools** — `creed.camel.http-components.<name>` registers a named component
  (`NamedHttpComponentRegistrar`; since 2026-11-27 one `PooledHttpComponent` bean per component, see below), all
  components built by one factory `CamelHttpComponents` (the default `http`/`https` too); routes opt in with
  `<name>:https://<service-id>/...` (`<name>://` is refused — camel-http would send it as plain HTTP). Unset keys inherit
  `creed.camel.http.*`. No route switched yet, none declared. `CamelHttpComponentsTest` (5) +
  `NamedHttpComponentRegistrarTest` (3). Comparison with per-service-id pools / endpoint options:
  `docs/camel-http-per-endpoint-pools.md`. **Run end to end** (catalog + order primary, `catalog-bulk` max-total 4 /
  per-route 2 via run arguments, `fetch-catalog` temporarily on `catalog-bulk:https://`, reverted): `GET /catalog` 200
  ×3, audit line `pool[route 1/2 …; total 1/4 …]`, gauges `camelHttpPool-catalog-bulk` total.max 4 / 1 connection vs
  `camelHttpPool` 0, `http_client_request_seconds` still on `catalog-resource`; `/fulfillment` bulk fetches logged by
  `LoadBalancerAuditInterceptor` (RestClient), camel-http pools untouched; SIGTERM closes both pools, no exception.
- 2026-12-03: **`originalMessage(exchange)`** — `OriginalRequestRoutePolicyFactory` now also snapshots the In headers
  (every `servlet:` request; body still JSON only) and returns a fresh `DefaultMessage` per call: the stand-in for
  `getUnitOfWork().getOriginalInMessage()` that works in multicast / wireTap copies. Headers are the bound ones (after both
  header filters), not raw HTTP; no `HttpServletRequest`. `OriginalRequestRoutePolicyFactoryTest` (10);
  `docs/camel-original-request-property.md` §2.
- 2026-11-08: **the original request is read-only** — `OriginalRequestRoutePolicyFactory` stores it as a safe-copy
  property (private key, immutable record); route code reads `originalRequest(exchange)` (the six fulfillment
  processors switched), `carryOver(from, to)` for a `ProducerTemplate` exchange. `setProperty` / `removeProperties("*")`
  cannot reach it, multicast / wireTap copies still carry it: `OriginalRequestRoutePolicyFactoryTest` (6). Module
  tests 172, 2 errors that fail without this change too (`LoadBalancedRestClientConfigurationTest`,
  `RestClientSuppliersTest`: the partner CLI keystore is missing). Build with JDK 25 (javac 21.0.11 crashes on this repo).
- 2026-11-06: **original REST request in every processor** — `config/OriginalRequestRoutePolicyFactory` puts the
  inbound JSON body into the exchange property `originalRequest` before REST binding (once per `servlet:` exchange,
  JSON only, body put back as a String). The fulfillment processors log it. Verified on :8096 against the live
  catalog/order servers: success and failure paths, every step (servlet thread, `agg-poolA` for both multicasts,
  `notify-poolB` wireTap) logged its own request; `/api/hello` and the API-8 multipart upload unaffected.
  `getUnitOfWork().getOriginalInMessage()` was tried first and does not work; where the property does and does not
  reach (ProducerTemplate, `wireTap copy="false"` …): `docs/camel-original-request-property.md`.
  Kept on request in `camel-context.xml`: `allowUseOriginalMessage="true"` (not needed by the property; costs a copy of
  the In message per exchange / branch / wireTap copy) and the `<streamCaching … spoolEnabled="true" …>` line commented
  out (Camel defaults: no spooling to disk — large bodies stay in memory; the ProducerTemplate temp-file repro needs it
  back). Pre-existing, unrelated:
  `LoadBalancedRestClientConfigurationTest` / `RestClientSuppliersTest` each error on clean HEAD (`SslBundle.getKey()`
  null in a mock).
- **Routes live in `src/main/resources/camel-context.xml`** — the classic `<camelContext>` Spring XML
  DSL, loaded via `@ImportResource`, not the modern IO DSL.
- **Two coexisting downstream-call patterns**: camel-http + a custom `LoadBalancerRoutePlanner`
  (`fetch-catalog` / `fetch-order` / `fetch-payment`), and a `@LoadBalanced RestClient`
  (`RemoteClusterProcessor`, used by the `fulfillment` bulk fetches). Both resolve
  `https://<service-id>/...` against one shared `SimpleDiscoveryClient` registry.
- **`LoadBalancerRoutePlanner` fails closed** (2026-12-03): a camel-http host that is not a registry service-id is
  **refused** — no allowlist, no config: an unknown host is a configuration error and the `HttpException` names it. It
  used to go to DNS with the mTLS client certificate. Host matching ignores case. **Superseded 2026-12-17: unknown hosts
  go to DNS again, matching is exact** (see the 12-16 entry).
  TLS still follows the registered instance (as Spring Cloud LB does). No alive instance throws
  `NoAvailableInstanceException` (an `HttpException`; camel-http sees it wrapped in `ClientProtocolException`). The per-request
  `[LB-ROUTE]` line is DEBUG and logs `instanceId` only (the instance's `toString()` carried payment's `stickyId`).
  Quoted cookie values (`stickyId="…"`) are unquoted before sticky selection.
- **`PoolingHttpClientConnectionManagerAuditExecHandler` samples its pool stats** (2026-10-15): the
  instance/status/latency line is still logged for every call (the only per-call record of the
  LB-chosen instance), but the `pool[route …; total …]` suffix (two pool-lock acquisitions + a walk of the
  pending queue) is added to 1-in-`creed.audit.pool-stats.every` calls (default 100), calls ≥
  `slow-threshold` (1s), and every failure. `every: 1` restores the old behaviour. Unit-tested.
- **Connection lifecycle on all three HttpClient pools** (2026-10-15): `loadBalancedPool`,
  `healthCheckPool` and `camelHttpPool` now carry a TTL (5m) and an owned `IdleConnectionEvictor`
  (`closeIdle` 30s, every 5s); the two RestClient pools also cap keep-alive at 30s (Tomcat sends no
  `Keep-Alive` header, so HttpClient assumed 3m vs Tomcat's 60s close). The camel-http client keeps
  `DefaultConnectionKeepAliveStrategy.INSTANCE` — its idle bound is the evictor alone. Five new `HttpPoolProperties` fields
  (`time-to-live`, `validate-after-inactivity`, `keep-alive`, `max-idle-time`, `eviction-interval`) under
  `creed.partner.http`, `creed.partner.health-check.http`, and the newly bound `creed.camel.http`
  (was scattered `@Value`s, same defaults). Verified live: three evictor threads; an idle
  `loadBalancedPool` connection closed between 30s and 36s. Write-up: `docs/connection-pool-tuning.md` §7.
- **`POST /camel/api/reserve/http-component` vs `/reserve/rest-client`** (2026-10-14): one downstream
  POST (catalog `/api/catalog/reserve`) through the default camel-http component and through
  `clusterRestClient`, same envelope `{client, downstream, status, elapsedMs, body}`, both mapping a
  downstream 4xx through and 5xx to 502 (`ReserveComparisonProcessor`). Verified live against two
  catalog instances (200 / 409 / 400 / 404 identical; logs show `[LB-ROUTE]` vs `LB resolved ->`) and
  by `ReserveComparisonProcessorTest`. Requests in `.support/http-client/creed-simple-metrics.http`.
- **Camel tutorial migrated in** (2026-10-14, from `mvn_space/camel-session-0to1`, Boot 4 → this
  module's Boot 4.1). Eight teaching APIs at `/camel/api/v1/*` + mocks at `/mock/*` + Swagger UI with
  six OpenAPI groups; `com.creed.simple.tutorial`, `camel/tutorial/*.xml` (wired by ref in
  `camel-context.xml`), `tutorial/tutorial.yml` (via `spring.config.import`), docs/decks/diagrams/http/
  script under `docs/camel-tutorial/` (its README lists every migration change and why).
  - Verified: the 14-case regression; the original jar run side by side, 15 JSON cases + upload +
    invalid Base64 compared field by field (equal except volatile ids/timestamps); trace id carried
    onto `tutorial-pool-*`; 14 unit tests (`com.creed.simple.tutorial`).
  - New deps: camel-jsonpath, camel-freemarker, springdoc 2.8.17 (pinned here). New global effects:
    `server.tomcat.max-http-form-post-size: 10MB` and multipart limits (needed by API-8).
- **`cookieRelayRestClient` strips `JSESSIONID` from response `Set-Cookie`** (2026-10-13,
  `JsessionIdStrippingInterceptor`, other cookies kept). `POST /camel/api/cookie-relay` therefore
  forwards WSASID only. Unit-tested; not re-run against a live downstream.
- **Cookie blacklist on `/camel/*`** (2026-12-08, was a whitelist since 2026-12-02; `creed.cookie-blacklist.*`, **off by
  default**, `CREED_COOKIE_BLACKLIST_ENABLED=true`): `CookieSanitizingFilter` (+ `CookieBlacklist`, glob names `*` / `?`,
  case-insensitive by default - `ignore-case`) drops listed cookies from the request (`getCookies()` and the `Cookie`
  header), answers each with `name=; Max-Age=0` on every `expire-paths` + the context path (+ `expire-domains`, host-only
  always) so the browser deletes it, and keeps listed `Set-Cookie`s the application writes out of the response; every
  other name passes. **The expiries respect the proxy's 30-header limit**: written at the response's commit point (first
  body byte, `flushBuffer`, `sendError` / `sendRedirect`, end of chain) after counting the headers already there - budget
  `min(max-expiries-per-response 10, max-response-headers 30 - reserved-headers 5 - present)` - whole cookies only, from
  a rotating start; the rest are expired by later requests (the browser keeps sending them, they stay blocked
  meanwhile). No room at all = WARN. Nothing else in the module counts response headers (`HttpHeaderSizeCheck` /
  Tomcat check bytes only). `JSESSIONID` is never touched (`CookieBlacklist.SESSION_COOKIE`, even when a
  glob matches it). Default names: none. RFC 6265 checks unchanged. Tests: `CookieBlacklistTest`,
  `CookieBlacklistFilterTest` (incl. a simulated browser over several requests), `CookieBlacklistTomcatTest` (embedded
  Tomcat, over the wire). Not run against httpd / a browser. Doc: `docs/cookie-blacklist.md`.
- **Header whitelist on `/camel/*`** (2026-12-02, `creed.header-whitelist.*`, **off by default**,
  `CREED_HEADER_WHITELIST_ENABLED=true`): `HeaderWhitelistFilter` (+ `HeaderWhitelist`; globs via `NamePatterns`, shared
  with the cookie blacklist; always case-insensitive), order `+11` just inside the cookie filter. Request: a
  non-whitelisted header does not exist for business code (`getHeader*` / `getHeaderNames`, so not in the Camel exchange
  either; query parameters untouched). Response: a non-whitelisted header written through the API is dropped. Always
  kept: framing headers, `Host`, `Cookie` / `Set-Cookie`. Stacks with `RestHeaderFilterStrategy`: response = the
  intersection of both lists. Tests incl. `HeaderWhitelistCamelTest` (embedded Tomcat + real `CamelHttpTransportServlet`).
  Not run with the full app's routes. Doc: `docs/header-whitelist.md`.
- **Cookie-based sticky routing for `payment-resource`** only: the `stickyId` cookie rides the
  outgoing request → `LoadBalancerRoutePlanner`'s three-arg `determineRoute` turns it into a
  `RequestDataContext` → an instance-list supplier that filters on `metadata.stickyId`.
- **Runtime-toggleable health checks**: `GET/PUT /admin/lb/health-check`.
- **mod_cluster node registration** (`modcluster/`, `creed.mod-cluster.*`, OFF by default): the
  upstream `mod_cluster-container-tomcat-11.0` listener (the library JWS 6.x ships and wires with
  `<Listener>` in `server.xml`) attached to the embedded Tomcat `Server`. The library owns the MCMP
  handshake, dynamic load metrics, context discovery, re-registration and shutdown removal;
  `ModClusterListenerStatusReporter` adds the one thing it does not report — a startup banner saying
  whether each proxy actually holds this node (MCMP `INFO` → look for `Name: <JVMRoute>`), with
  optional `fail-fast`. Design + httpd config + gotchas: `docs/mod-cluster-registration.md`.
- **Context path `/simple`** (2026-09-27): `server.servlet.context-path`, so mod_cluster registers
  `/simple` and httpd forwards `/simple/*`. Verified end to end on a second instance (8097):
  hello/time/echo/admin/actuator all 200 via `https://localhost:9443/simple/...`.
  `CamelRestObservationConvention` now tags with the path **within** the context, so metric `uri` tags
  stay `/camel/api/...`; Prometheus scrapes `/simple/actuator/prometheus`.
- **HTTPS registration against a real httpd** (`.support/httpd`, 2026-09-26): Apache 2.4.68 +
  mod_proxy_cluster built from source in Docker; MCMP on 6666 over **mutual TLS**, traffic on 9443.
  `manager-scheme` now defaults to `https` and `creed.mod-cluster.ssl.*` supplies the client identity
  (`creed-gateway-partner-CLI`) + truststore. Verified end to end: node `Status: OK`, context `/`
  ENABLED, `https://localhost:9443/...` → 200 via `https://192.168.65.254:8096`, automatic
  re-registration after an httpd restart. Re-verified with `spring-boot:run` once the module compiled
  again (2026-09-27, context path `/simple`).
- **`PaymentStickyProcessor` reads the order response via `send(endpoint, InOut, req, resultProcessor)`**
  (2026-10-02): it needs both response headers and body, and a body read *after* `send()` returns fails
  with `NoSuchFileException` once spooled (send's own UnitOfWork deletes the temp file before returning).
  The resultProcessor converts the body to `String` before that. It also rethrows
  `result.getException()` (send never throws). Verified end to end with a 242 KB response, spool on:
  500 → 200. Write-up: `docs/producertemplate-stream-cache-cleanup.md`.
- Metrics are **pull-mode**: this module exposes `/actuator/prometheus` itself and Prometheus scrapes
  it directly, unlike every other module (which pushes via OTLP).

## Landmines

- **On Boot 4 `micrometer-tracing-bridge-brave` alone gives the noop tracer** - declare
  `spring-boot-micrometer-tracing-brave`. Symptom: `[app,,]` in every log line, `tracer.currentSpan()` traceId empty.
- **A wide cookie-blacklist glob deletes other apps' cookies in the browser.** Cookies are not isolated by port: on
  `localhost` Grafana's (3000), the frontend's (5173) and every other local app's `Path=/` cookies reach `/simple/camel/*`.
  The blacklist only expires what it lists, so keep globs like `*` / `_*` out of it (the whitelist it replaced expired
  all of them - why that was off by default).

- **Strict TLS checks the resolved instance's host name against the SAN**: `LoadBalancerRoutePlanner` builds the route
  from the chosen instance, so it is `localhost` here, not the service-id. `CA-Generation.sh` signs
  `DNS:<name>,DNS:localhost` only - an environment whose instances register by IP or another host name fails the
  handshake outside `sit`. Fix the certificate (or the registry), not the policy. Don't add a `@Profile("!sit")` strict
  bean either: strict is the `ObjectProvider` fallback on purpose, so a missing/typo'd profile can never go relaxed.
- **resilience4j on Boot 4 = `resilience4j-spring-boot4`** (2.4.0+, packages `io.github.resilience4j.springboot.*`).
  The spring-boot3 module refuses to start on Boot 4 since 2.4.0; on 2.3.0 it started but bound no meters. The
  boot4 module publishes the meters itself - no binder of ours (a bulkhead's included).
- **A camel-http target host that is not a registered service-id (exact match) goes direct, via DNS** (since
  2026-12-17; 12-03..12-04 it was refused with an `HttpException`). A typo'd service-id is therefore not reported - it
  fails, if at all, as a DNS / connect error. Tests that point
  camel-http at a local stub server use a `LoadBalancerRoutePlanner` subclass that returns `new HttpRoute(target)`
  (`CircuitBreakerExecHandlerTest.DirectPlanner`).
- **The breaker never sees "No alive instances"** (`NoAvailableInstanceException`): the route planner throws it from `InternalHttpClient.doExecute`
  before the exec chain. A whole cluster down per the health check is a 0 ms failure the breaker does not count — by
  design (docs §4); to trip a breaker locally, `PUT /simple/admin/lb/health-check?enabled=false` first.
- **`PoolingHttpClientConnectionManagerAuditExecHandler` never sees a pool lease timeout**:
  `addExecInterceptorLast` puts it just before `MAIN_TRANSPORT`, after `ConnectExec` has already leased the
  connection, so `ConnectionRequestTimeoutException` is thrown before it runs and its elapsed time excludes
  queueing. For lease waits, use the `pool.total.pending` gauge or the manager's DEBUG lease lines.
- **`HttpClientBuilder.evictIdleConnections()` is a silent no-op on a shared pool** — `build()` only starts
  its evictor `if (!connManagerShared)`, and every client here is shared. Evictors are owned by
  `ManagedHttpClientPool` / each camel-http `PooledHttpComponent` (started with the component) instead.
- **Keep-alive is per client, not per pool**: any new `HttpClients.custom()` on `clusterPool`'s manager
  must call `.setKeepAliveStrategy(clusterPool.keepAliveStrategy())` (as `artisanRestClient` and
  `cookieRelayRequestFactory` do), or its connections fall back to the 3-minute default. camel-http's
  `connectionTimeToLive` option does nothing here (it only applies to a pool camel-http builds itself).
- **A Camel servlet REST consumer never turns multipart parts into attachments** — it always gets
  `ServletRestHttpBinding`; `camel.component.servlet.attachment-multipart-binding` only switches plain
  `servlet:` endpoints. API-8 therefore has `multipartAttachmentProcessor` as its first step (platform-http,
  the tutorial's original transport, did it while binding).
- **`<routeContextRef>`/`<restContextRef>` must come before `<restConfiguration>`** in `<camelContext>`
  (schema order); the tutorial fragments' bean ids are all `tutorial*Context`.
- Two `ProducerTemplate` beans exist (`CamelConfig.producerTemplate` and the `template` the XML
  `<camelContext>` registers): inject with `@Qualifier("producerTemplate")`.

- **Registered but every call 503 = the node registered as `127.0.0.1`** (started without `node.host`).
  httpd logs `All workers are in error state` — it looks like a missing balancer, but `mycluster` is
  created by registration itself; the only worker is just unreachable from the container. Start with
  the `modcluster` profile, which sets `node.host=192.168.65.254` along with enabled/proxy/https.
- **mod_cluster over HTTPS** (details: `.support/httpd/README.md`):
  `node.host` is resolved **on the node** — `host.docker.internal` fails on a Mac and the library then
  NPEs on every `CONFIG` (proxy answers INFO/STATUS, never holds the node); use `192.168.65.254`.
  `ssl=true` always loads a keystore (default `~/.keystore`), relative paths resolve against
  `catalina.base` — both handled in `ModClusterListenerConfiguration`. On the httpd side
  `SSLProxyEngine` must be server-level, not in a VirtualHost, or every request is a 503.

- **`restConfiguration inlineRoutes="false"` is required.** The default `true` merges each REST
  route's `<to uri="direct:x"/>` into the same-named `direct:x` route and eats any other consumer —
  which breaks the multicast branches that reuse `direct:catalog`.
- **`spring.main.allow-circular-references: true` is required** — the inline `<threadPool>` beans
  cycle with camel-spring-boot's health-check registry auto-config.
- **The camel-http path is `choose(...)`, not `execute(...)`** — so no `LoadBalancerLifecycle`
  callbacks (no `loadbalancer.requests.*` metrics), no `spring.cloud.loadbalancer.hint.*`, no
  instance failover on retry, and the `Host` header keeps the logical service name. Full comparison
  against `LoadBalancerInterceptor` and the risk list:
  `docs/camel-http-loadbalancer.md` → 「与 `LoadBalancerInterceptor` 的区别与风险」.
- **`fetch-payment` deliberately does NOT set `skipRequestHeaders=true`** (unlike `fetch-catalog` /
  `fetch-order`): the sticky cookie has to reach the outgoing HTTP request, since that request is what
  the route planner hands to the load balancer. `<removeHeaders pattern="*" excludePattern="Cookie"/>`
  plus the processor's narrowing of the Cookie header is the equivalent whitelist.
- **Turning health checks OFF must `destroy()` the inner supplier** — its `afterPropertiesSet()` holds
  a permanent subscription that keeps the probe loop running regardless of traffic. `choose()` only
  sees a flip after the LB cache TTL (35 s default).
- **`camel-observation-starter` was removed deliberately.** It broke local (non-header) baggage
  propagation because it looks up the parent span through its own mechanism rather than Brave's
  ambient context. The documented cost is losing route-level Prometheus timers. Do not add it back
  without reading `docs/camel-observation-baggage-loss.md`.
- **Never read the body of an `Exchange` returned by `producerTemplate.send(...)` afterwards.** `send()`
  creates its own exchange and finishes that exchange's UnitOfWork before returning, which deletes any
  spooled `FileInputStreamCache` temp file → `NoSuchFileException`. Convert inside the call: a `Class<T>`
  `request*` overload, or `send(endpoint, pattern, processor, resultProcessor)` when response headers are
  needed too (what `PaymentStickyProcessor` does). Masked locally: Camel 4 `spoolEnabled` defaults to
  false, and Logbook de-streams JSON responses. `docs/producertemplate-stream-cache-cleanup.md`.
- **mod_cluster: the listener must go on the `Server`, before it initialises.**
  `TomcatEventHandlerAdapter` only reacts to `Server`-sourced lifecycle events — on a Context or Host it
  silently registers nothing. A `TomcatContextCustomizer` is the right window in Boot (parent chain
  wired, server not yet started). `JVMRoute` comes from the Engine, and `STATUS` cadence is
  `Engine.backgroundProcessorDelay × status-frequency`, not a timer of ours.
- **mod_cluster: `setProxyList(String)` resolves DNS at bean-creation time and throws** — from a
  `@Bean` method that is a failed context, contradicting `fail-fast: false`. The proxies are parsed into
  `InetSocketAddress`es by hand, unresolvable ones logged and skipped.
- **mod_cluster registers the Tomcat context, i.e. `server.servlet.context-path` — `/simple` since
  2026-09-27** (before that it was ROOT `/`; `/camel/*` is only the Camel servlet mapping and never
  registers). httpd routes on it: `/simple/*` reaches the node, anything else is a 404 from httpd — or
  a 503 while a stale node registered with `/` is still in the table. And registration success is not visible in
  the library's own logs: the banner's verdict comes from an MCMP `INFO` per proxy.
- **Prometheus must scrape this module directly** with its own job: `scheme: https`,
  `tls_config.insecure_skip_verify: true`, target `host.docker.internal:8096`, path
  `/simple/actuator/prometheus` (under the Tomcat context path, not under the `/camel/*` servlet mapping). After editing
  `monitoring/prometheus.yml` you must **restart** Prometheus — the container has no
  `--web.enable-lifecycle`, so `/-/reload` is unavailable.

## Open items

- **An open breaker answers 500, not 503** (2026-11-29): `fetch-*` routes have no `doCatch`, so `CallNotPermittedException`
  surfaces like a connection failure. A context-level `onException` → 503 + `Retry-After` needs checking against the
  multicast routes that reuse `direct:fetch-*`. Bulkhead (only for some clusters) is not built: docs §7.
- **LB health check hands out partial lists** (2026-11-14, `docs/lb-health-check-partial-list.md`): default
  `update-results-list: true` + `.withCaching()` in `PartnerLoadBalancerConfiguration.healthCheckedSupplier` → `get()`
  misses healthy instances (cache: up to 35 s), and payment's sticky filter falls back off a healthy pinned instance.
  Not fixed yet: set `update-results-list: false` (per cluster under `spring.cloud.loadbalancer.clients.<id>` must repeat
  `interval: 1m` - that block does not inherit), drop the cache, `subscribeOn(boundedElastic())` on the blocking probe.
  `HealthCheckPartialListTest` pins the CURRENT (broken) behaviour - flip it with the fix.

- **Repro leftovers from 2026-10-02, still in the tree — decide what to keep:**
  `camel-context.xml` has `spoolEnabled="true"` (originally absent; this module does not need spooling —
  JSON is unmarshalled into memory anyway and Logbook already buffers it), and `PaymentStickyProcessor`
  calls `order-resource /api/order/large?kb=256&contentType=text/plain` (originally `/items`) and logs the
  ~240 KB body at INFO on every `/camel/api/payment` call. The doc's repro section describes these as
  temporary repro settings.
- **`rest/RestConfig.java` is staged for deletion** (it imported the never-committed
  `com.creed.simple.pipeline.*`). With it gone the module compiles again (2026-09-27); `creed.camel.enabled=false`
  (the Spring MVC variant of `/camel/api/*`) presumably has nothing behind it now — not checked.
- Route-level Prometheus timers are gone with `camel-observation-starter` — an accepted, documented
  tradeoff, not a bug, but still an observability gap if anyone wants per-route latency.
- The static discovery registry here duplicates the ones in `creed-gateway-partner` and
  `creed-config-server`; three copies will drift.
