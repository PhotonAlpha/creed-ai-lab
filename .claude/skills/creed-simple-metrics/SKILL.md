---
name: creed-simple-metrics
description: The creed-simple-metrics module — a Camel-on-Spring-Boot servlet gateway on HTTPS 8096 (Tomcat context path /simple, Camel servlet /camel/*), routes defined in the classic <camelContext> Spring XML DSL, aggregating creed-resource-catalog/order/payment via camel-http + a custom Spring Cloud LoadBalancer route planner (plus a @LoadBalanced RestClient path for bulk/legacy calls), cookie-based sticky routing for payment, a three-layer audit/timing/observability design, local-baggage (non-header) trace correlation, and mod_cluster node registration with an Apache HTTP Server balancer via the upstream JBoss listener. Use when working on camel-context.xml routes, the LB route planner / sticky LB, the audit-and-timing layers, MDC/baggage tracing, or the mod_cluster registration in this module.
---

# creed-simple-metrics

Camel-on-Spring-Boot servlet gateway. HTTPS `8096`, Tomcat context path **`/simple`**, Camel REST under
`https://host:8096/simple/api/*` (`camel.servlet.mapping.context-path=/*` is relative to it; `/camel/*` until 2026-12-24). See [[creed-platform]] for ports/mTLS/SSL-bundle
conventions shared across the mesh, and [[creed-resource-catalog]]/[[creed-resource-order]]/
[[creed-resource-payment]] for the three downstream resource servers it aggregates.

## Camel servlet at `/*` (2026-12-24)

`/*` beats the `DispatcherServlet`'s `/`, so `web/config/MvcForwardFilterConfiguration` hands the MVC paths
(`MVC_PATTERNS`: actuator, admin, mock, openapi, Swagger UI, `/error`) to it. Rules:
- **A new `@RestController` path must be added to `MVC_PATTERNS`**, or it is a Camel 404.
- It calls `dispatcherServlet.service(..)`. Not `getNamedDispatcher().forward()`: Tomcat closes the response after a
  forward, so Logbook / audit's buffered body is lost, and `/error` recursed to a stack overflow. Not an extra
  `/actuator/*` servlet mapping either: Spring strips the prefix (404). `setLoadOnStartup(1)` is needed - the container
  never sees a request for the servlet, so a lazy one is never `init()`ed (NPE). Logbook's filter is moved to
  `LOWEST_PRECEDENCE - 1`: on a tie it ran after this one, i.e. never, and `/admin` / `/mock` went unlogged.
- **Never spell out `/camel/*` in a filter**: `web/CamelPaths` derives `<mapping>/api/*` for the cookie / header / audit /
  upload filters and the metric `uri` tag. Hard-coded, they silently stopped matching when the mapping moved. "On
  `/camel/*`" below means that path. A `<rest>` outside `/api` would bypass all of them.

## Route DSL: classic `<camelContext>` Spring XML

All routes/rests/threadPools live in `src/main/resources/camel-context.xml`, loaded via
`@ImportResource`, **not** the modern `<routes>`/`<rests>` IO DSL. Dependency is
`camel-spring-xml`; `camel.main.routes-collector-enabled: false` (routes are inline, not
file-collected). `restConfiguration inlineRoutes="false"` (default `true` merges each REST route's
`<to uri="direct:x"/>` into the same-named `direct:x` route and eats any other consumer of it — breaks
multicast branches reusing `direct:catalog` etc). `spring.main.allow-circular-references: true` (the
inline `<threadPool>` beans cycle with camel-spring-boot's health-check registry auto-config). Full
gotcha writeup (including the three schema/attribute-name traps under Camel 4's unified route model):
`README.md`'s `<camelContext>` section.

## Scheduled jobs and leader election (`camel/scheduled-routes.xml`, 2026-12-24)

One `<route>` per job in `scheduledRouteContext`, from `master:<job>:quartz:scheduled/<job>?cron=...`; the endpoint options
are explained in the file. `master:` + the `CamelClusterService` bean (`LeaderElectionConfiguration`) give the trigger to one
instance: a Kubernetes Lease, or a file lock on one machine. **No database in this module** (asked for): no Quartz JDBC
store, no ShedLock.
- Camel 4.24's starters auto-configure no cluster service (`camel.cluster.*` does not exist): it has to be a bean.
- Lease candidates are **Ready** pods with the `app` label; RBAC = leases get/create/update + pods list. The lease is
  `creed-simple-metrics-<job>`. `KubernetesClusterService.setMasterUrl` alone was ignored - fabric8's auto-configuration
  (in-cluster, or `kubernetes.master`) decides.
- `mode=file` in a pod fails startup on purpose: every pod would be the leader.
- A leader change can overlap briefly, and a crash between "sent" and "marked" repeats a batch: **jobs must stand a
  repeat**, the audit downstream dedupes by `eventId`.
- No servlet request, so no correlation traceId in a job's log lines - search by `exchangeId`.

## Audit events (`audit/`)

`AuditEventRoutePolicyFactory` (a Camel route policy + completion, **not a servlet filter - asked for**; the completion runs
after camel-servlet wrote the response, so the servlet response has the real status; it unwraps the request to get past the
cookie / header filters; no exchange = no event: 404, 405, `OPTIONS`) → `AuditEventRecorder`
(bounded queue, one flusher thread; a 4xx from the store drops the batch, anything else retries) → creed-resource-jdbc.
`AuditEventSync` = pending → downstream → mark sent. `AuditEventClient` is not the Logbook'd client on purpose, and buffers
its requests: the bare JDK factory sends chunked, without a `Content-Length`. Never store a credential header unmasked
(`masked-headers`).

## Two downstream-call patterns coexist

- **camel-http + `LoadBalancerRoutePlanner`** (`fetch-catalog`/`fetch-order`/`fetch-payment`): routes
  keep plain `https://<service-id>/...` endpoint URIs; the default camel-http component's
  `HttpClientConfigurer` (`CamelHttpComponents.configure`) installs the route planner, which resolves the service-id via
  `DiscoveryClient`/`LoadBalancerClient.choose()` at connect time — the replacement for the removed
  `ServiceCall` EIP. `choose(...)` is only half of what the `@LoadBalanced` path's `execute(...)` does,
  so this path has **no `LoadBalancerLifecycle` callbacks** (no `loadbalancer.requests.*` metrics), no
  `hint` properties, no failover on hc5 retry, and it keeps the logical name in the `Host` header
  (redirects/vhost routing/`server.address` all see the service-id). Full design plus the side-by-side
  comparison and risk list: `docs/camel-http-loadbalancer.md` → 「与 `LoadBalancerInterceptor` 的区别与风险」.
  **Design rules of the planner** (don't regress them):
  - **Unknown hosts fall through to a direct route** (`DefaultRoutePlanner`, DNS) - decided 2026-12-17 (asked for),
    replacing the 12-03 "fail closed" rule. Service-id match is exact (`getServices().contains`, case-sensitive). Accepted
    cost: a typo'd/removed service-id or an injected `CamelHttpUri` is not reported - it connects to whatever the name
    resolves to *with the gateway's mTLS client cert*. Don't reintroduce the refusal or case-insensitive matching
    (`registeredServiceId` was removed) without asking.
  - **Scheme = `LoadBalancerUriTools.reconstructURI`'s rule, exactly** (`LoadBalancerRoutePlanner.scheme`, 2026-12-16,
    asked for): the instance's `getScheme()` if set (never, for `DefaultServiceInstance` / `SimpleDiscoveryClient`), else
    the endpoint's scheme, upgraded http→https for a secure instance, **never downgraded**. A registry `uri: http://…` +
    an `https://` endpoint = TLS to a plain port = handshake failure, as on the `@LoadBalanced` RestClient. The old note
    here ("the instance's scheme wins, like Spring Cloud LB") was wrong - measured against commons 5.1.0 with a real
    call: RestClient kept https; only the planner downgraded. A plain-http downstream needs an `http://` endpoint.
  - **Never log the `ServiceInstance` itself** — its `toString()` includes metadata (payment's `stickyId`). DEBUG,
    `instanceId` only; lbAudit already logs the chosen instance per attempt.
  - `getServices()` per request is fine for `SimpleDiscoveryClient` (copy of an in-memory key set) — no cache; one would
    only delay ids added by `/actuator/refresh`. Cache it only if a remote registry ever comes. No alive instance →
    `NoAvailableInstanceException(serviceId)`, thrown before the exec chain.
  - Cookie values in DQUOTEs are unquoted (RFC 6265), or a quoted `stickyId` never matches.
- **`@LoadBalanced RestClient`** (`RemoteClusterProcessor`, used by the `fulfillment` pipeline's bulk
  fetches): same `https://<service-id>` trick, resolved by the Spring Cloud LB interceptor.
  `LoadBalancerAuditInterceptor` (added after the LB post-processor, so it's innermost / sees the
  resolved `host:port`) logs the chosen instance — see [[creed-platform]] "RestClient interceptor
  ordering" for why insertion order (not `@Order`) controls this.

Both paths share one `SimpleDiscoveryClient` registry (`application.yml`
`spring.cloud.discovery.client.simple.instances.{catalog-resource,order-resource,payment-resource}`)
and one health-check chain (`PartnerLoadBalancerConfiguration`: discovery → logging health check
(overrides `isAlive` to log what Spring Cloud's stock probe swallows in `catch (Exception ignored)`) →
caching). The health-check layer is runtime-toggleable (`ToggleableHealthCheckServiceInstanceListSupplier`
+ main-context `HealthCheckToggle`, API `GET/PUT /admin/lb/health-check`, initial state
`creed.lb.health-check.enabled`): OFF must `destroy()` the inner supplier — its `afterPropertiesSet()`
holds a permanent `aliveInstancesReplay.subscribe()` that keeps the `replay(1).refCount(1)` probe loop
running regardless of traffic; `choose()` sees a flip only after the LB cache TTL (35s default). Design
notes: `docs/camel-http-loadbalancer.md` 运行时开关 section.

## Per-endpoint camel-http pools (`creed.camel.http-components.<name>`)

Isolation is **one `HttpComponent` bean per pool** (2026-11-11, asked for: a cluster's bulk vs real-time calls), not a
pool swapped per endpoint: camel-http treats only the *component's* pool as shared — an endpoint holding any other pool
closes it in `doStop()` (`HttpEndpoint`, reference compare), so a removed route or an evicted `toD` endpoint would kill
its siblings' pool. Since 2026-11-30 every component is **hand-written** in `CamelConfig.ManualHttpComponents`:
a Spring-owned `ManagedHttpClientPool` (`<x>ClientPool`: pool, sweep, gauges, closed by Spring) + the component on it
(`http` alias `https`, `catalog-bulk`) + a RestTemplate on the same pool (`<x>RestTemplate`) — native camel-http and
RestTemplate calls **share** the pool. A new name in `creed.camel.http-components` needs those beans (unwired names are
WARNed). **Spring manages the pool; Camel's stop still closes it — accepted** (2026-12-01): `HttpComponent.doStop()`
closes whatever pool it holds, so at shutdown (the only time the component stops here: no `camel-management`, no
`removeComponent`; route stop/suspend and endpoint stop don't stop it) the pool closes just before Spring's `close()`,
which is then a no-op (`closed.compareAndSet`). Cost: a RestTemplate call in flight during shutdown gets "Connection pool
shut down". Taken because the RestTemplates are a transition — everything moves to camel-http. A `doStop()` override
that hid the pool existed for a day and was removed; if the RestTemplates turn permanent, it goes back (null the manager
around `super.doStop()` **and restore it** — an `HttpEndpoint` stopped later closes a pool that is not the component's
reference). Don't add evictor / `ConnectionPoolMetrics` beans: `ManagedHttpClientPool` is the sweep and the
`MeterBinder`, the component binds nothing. The deprecated `NamedHttpComponentRegistrar` is opt-in (`creed.camel.http-components-registrar.enabled=true`,
hand-written beans then off) and registers the same shape — `ManagedHttpClientPool` bean (`camelHttpClientPool` /
`<name>ClientPool`) + component `dependsOn` it — without a RestTemplate. Since 2026-12-01 there is **no owning mode**:
don't give `PooledHttpComponent` an evictor or gauges again; the pool's lifecycle is Spring's. Never run both paths at once — they register the same names. All components
share `CamelHttpComponents.configure` so none misses the route planner / Logbook / observation / lbAudit.
Endpoint URI is `<name>:https://<service-id>/...`: TLS is `uri.startsWith("https")`, so `<name>://` would go out as
plain HTTP — a named `PooledHttpComponent` refuses it. The `name:https://` form is source behaviour, not documented:
`CamelHttpComponentsTest` locks it. Comparison: `docs/camel-http-per-endpoint-pools.md`.

## Circuit breaker on camel-http (`CircuitBreakerExecHandler`, 2026-11-29)

One resilience4j breaker per **component x cluster**, `<component>-<service-id>` (`http-catalog-resource`,
`catalog-bulk-catalog-resource`), from the `CircuitBreakerRegistry` (resilience4j-spring-boot4), added by
`CamelHttpComponents.configure` with `addExecInterceptorBefore(RETRY)`: per OPERATION, retries included (hc5 retries a
503 once — measured 8 server hits for 4 calls, 4 breaker failures). Failure = exception or 5xx (recorded as
`DownstreamServerErrorException`, never thrown); 4xx = success. Open = `CallNotPermittedException` before anything is
sent, no Logbook line, no `http.client.request`. Switch: `creed.camel.http.circuit-breaker.enabled`, per component
`creed.camel.http-components.<name>.circuit-breaker.enabled`; a disabled component has no handler at all.
- **Meters are resilience4j-spring-boot4's own** (`TaggedCircuitBreakerMetricsPublisher`, `CircuitBreakerMetricsTest`).
  Never `resilience4j-spring-boot3` on Boot 4: since 2.4.0 its `SpringBoot3Verifier` fails start-up ("only compatible
  with Spring Boot 3.x"); 2.3.0 started but bound no meters. Only the `name` tag — `instances.*` breakers are created without extra tags
  and Prometheus rejects one meter name with two tag sets.
- **"No alive instances" (`NoAvailableInstanceException`) bypasses it**: thrown by the route planner before the exec
  chain; deliberate (docs §4).
- Bulkhead: not built; when it comes it is per cluster only, same handler, `Bulkhead(CircuitBreaker(call))`, released on
  entity close. Doc: `docs/camel-http-circuit-breaker.md`.

## Pool metric names and batch-declared pools

Every pool's `httpclient` tag comes from `lb/PoolMetricNames` — never a string at the call site: a family's
base name for its default pool (`loadBalancedPool`, `healthCheckPool`, `camelHttpPool` — what the dashboards
filter on), `<base>-<name>` for a pool declared in a batch block. Two batch blocks, same shape: a
`static @Bean` `BeanDefinitionRegistryPostProcessor` reads the names off the `Environment`, binds each block over
its defaults (`HttpPoolProperties.layered`), resolves collaborators lazily in suppliers.
- `creed.camel.http-components.<name>` → a hand-written pool + `PooledHttpComponent` pair in `CamelConfig`
  (deprecated alternative: `NamedHttpComponentRegistrar`, opt-in). Usage + source walkthrough: `docs/camel-http-per-endpoint-pools.md` §6–§10.
- `creed.partner.rest-clients.<name>` → `NamedRestClientRegistrar` (`<name>Pool` + `<name>RestClient`, a clone of
  the `@LoadBalanced` `clusterRestClientBuilder` with the audit interceptor innermost). Doc:
  `docs/lb-rest-client-named-pools.md`. **Always `clone()` that builder** — `clusterRestClient` used to append the
  audit interceptor to the shared instance, which would hand every cloned client a second one.

## HttpClient pool lifecycle (`HttpPoolProperties`, all three pools)

`loadBalancedPool`, `healthCheckPool` (`creed.partner[.health-check].http.*`) and `camelHttpPool`
(`creed.camel.http.*`, bound via `Binder` in `CamelHttpComponents.defaults`) share one property shape: sizing, four timeouts,
plus `time-to-live` / `validate-after-inactivity` / `keep-alive` / `max-idle-time` / `eviction-interval`.
Required order: validate (2s) < max-idle ≈ keep-alive (30s) < downstream idle close (Tomcat 60s, or a
shorter LB/NAT) < TTL (5m). Three traps, all from httpclient5 5.5.2 source (still true in 5.6.4):
- `HttpClientBuilder.evictIdleConnections()` does nothing with `setConnectionManagerShared(true)` (every
  client here), so `ManagedHttpClientPool` owns and stops its `IdleConnectionEvictor` — camel-http components
  included: they ride a `ManagedHttpClientPool` (since 2026-12-01 no component has its own evictor).
- The keep-alive strategy lives on each client, not the pool — any bespoke `HttpClients.custom()` on
  `clusterPool` must set `clusterPool.keepAliveStrategy()`. The camel-http client deliberately uses
  `DefaultConnectionKeepAliveStrategy.INSTANCE` (3m for header-less Tomcat), so `creed.camel.http` has no
  `keep-alive` key and its idle bound (≤ max-idle-time + one sweep) depends on the evictor staying alive.
- camel-http's `connectionTimeToLive` only applies to a pool it builds itself; ours is handed in.
Full rationale + live measurement: `docs/connection-pool-tuning.md` §7.

## Sticky routing for `payment-resource`

Request carries `Cookie: stickyId=<value>` → `PaymentStickyProcessor` (first step of `fetch-payment`)
narrows the `Cookie` header to that one cookie and lets it ride the outgoing request (so `fetch-payment`,
unlike `fetch-catalog`/`fetch-order`, must NOT use `skipRequestHeaders=true`; it uses
`<removeHeaders pattern="*" excludePattern="Cookie"/>` instead) → `LoadBalancerRoutePlanner` overrides
hc5's **three-arg** `determineRoute(target, request, context)` — the overload `InternalHttpClient`
actually calls — adapts that request into the same `RequestData`/`RequestDataContext` that
`BlockingLoadBalancerClient.execute(...)` builds, and calls `choose(serviceId, request)`. Selection is
therefore request-scoped, not thread-scoped: multicast branches and the async `ProducerTemplate` need no
context propagation. (Bare `choose(serviceId)` would pass `new DefaultRequest<>()`, whose no-arg
constructor discards its context — `getContext()` returns `null` and every `instanceof
RequestDataContext` supplier silently no-ops. Don't parse cookies with Spring's
`RequestData(HttpRequest)` either: it splits the whole Cookie header on `=` and sees only the first
cookie.) `payment-resource` alone gets
`PaymentStickyLoadBalancerConfiguration` (via `@LoadBalancerClient(name="payment-resource")`; every
other service keeps `PartnerLoadBalancerConfiguration` as `defaultConfiguration`); it stacks
`StickyMetadataServiceInstanceListSupplier` **outside the cache** on the same
discovery→health-check→cache chain, filtering the alive list by `metadata.stickyId` (registered per
instance in `application.yml`). Contract: no cookie → full alive list; match → pinned instance(s); no
match (unknown id, or the pinned instance just failed health check) → WARN + fall back to the full alive
list (availability beats stickiness). **A partial alive list breaks this too** (2026-11-14): the health check's default
`update-results-list: true` + the cache under the sticky layer can hand it a list without the pinned (healthy) instance →
fallback. Per-cluster `spring.cloud.loadbalancer.clients.payment-resource.health-check.update-results-list: false` fixes it
for payment, but that block does not inherit the global `interval` (1m) - repeat it. `HealthCheckPartialListTest`,
`PerClusterHealthCheckPropertiesTest`, `docs/lb-health-check-partial-list.md`.

## ProducerTemplate results: the body dies with `send()`'s UnitOfWork

`producerTemplate.send(...)` builds a new exchange, and `ProducerCache`'s `UnitOfWorkProcessorAdvice`
creates **and completes** its UoW before `send()` returns. Completion fires the stream cache's `onDone`,
which deletes a spooled `FileInputStreamCache` temp file, so `result.getMessage().getBody(String.class)`
afterwards throws `NoSuchFileException`. The `resultProcessor` runs *before* that `doneUow`
(`SharedCamelInternalProcessor.InternalCallback.done`), so materialise the body there:
`send(endpoint, InOut, reqProcessor, e -> e.getMessage().setBody(e.getMessage().getBody(String.class)))`
keeps the response headers too; `request*(…, Class<T>)` does the same internally. `send()` also doesn't
throw: check `result.getException()`. Two things hide this locally: Camel 4 `spoolEnabled` defaults to
**false** (a `spoolThreshold` alone never writes a file), and the Logbook hc5 handler replaces any body it
buffers (`allowed-content-types`, i.e. JSON) with a non-streaming `ByteArrayEntity`, which camel-http
never stream-caches. Repro + full source chain: `docs/producertemplate-stream-cache-cleanup.md`.

## Three-layer audit/timing design

See `docs/camel-audit-observability.md` for the full writeup (Zalando Logbook config, three real
pitfalls, hc5 entity-is-a-one-shot-stream lesson). Summary:

| Layer | Mechanism | Class | Output |
|---|---|---|---|
| REST request overall | `SynchronizationAdapter` + `RoutePolicyFactory` | `RestApiAuditRoutePolicyFactory`/`RestApiAuditSynchronization` — attaches once per inbound `servlet:` exchange (idempotent via exchange property), captures method/URI *before* `fetch-*` routes strip `CamelHttp*` headers | `CAMEL-AUDIT GET /camel/api/x status=200 in 27ms` |
| Every send (`<to>`, multicast/wireTap branch, ProducerTemplate) | `EventNotifier` on `ExchangeSentEvent` | `CamelSendTimingEventNotifier` — skips `direct:` (in-JVM glue, already counted in the outer send) | `*-metrics.log` single-line `camel-send endpoint=... timeMs=...` |
| Every HTTP network round-trip | hc5 `ExecChainHandler` ×3 via `CamelHttpComponents.configure` | `LogbookHttpExecHandler` (full audit, outermost) → `ObservationExecChainHandler` (Micrometer timer + trace propagation) → `CamelLoadBalancerAuditExecHandler` (innermost — logs the LB-resolved instance, the one thing Logbook/Observation can't see) | Logbook block + `httpcomponents.httpclient.request` + `LB resolved -> instance=...` |

### The original REST request in every processor (`config/OriginalRequestRoutePolicyFactory`)

`originalRequest(exchange)` = the inbound JSON body as received, set once per `servlet:`
exchange in a route policy's `onExchangeBegin` — which runs **before** the REST binding advice
(`RouteReifier` adds the policy advice first), so the body is still raw, not the `bindingMode="json"` Map. It is a
one-shot stream: read it, then put it back as a String (binding unmarshals that the same). JSON content types only:
a multipart upload (tutorial API-8) must keep its stream. **Read-only (2026-11-08)**: stored as a *safe-copy
property* (`ExchangeExtension.setSafeCopyProperty`, private key, immutable record) — `setProperty` /
`removeProperty` / `removeProperties("*")` never touch that map, and `Exchange.copy()` carries it into multicast
branches and wireTap copies, so every processor on every pool sees it. Don't turn it back into an ordinary property:
those are a plain map and `DefaultExchange` is `final`, so nothing can guard one. Simple's
`${exchangeProperty.originalRequest}` cannot see it. `originalMessage(exchange)` = the whole original `Message` (header snapshot of every `servlet:` request + the JSON body; fresh copy per call, no `HttpServletRequest`). **Don't use
`getUnitOfWork().getOriginalInMessage()`** instead: it throws `IllegalStateException` while
`allowUseOriginalMessage` is off (Camel 4 default), and when on, each multicast branch / wireTap copy has its own
UoW whose "original" is the body at the split; on the main exchange a second read of the cached stream is empty.
**Not reached**: `wireTap copy="false"` (new empty exchange), anything sent with `ProducerTemplate` (new exchange —
`carryOver(from, to)`), an `AggregationStrategy` that builds its own result exchange, anything off-JVM.
Shallow copy: the record is immutable, so copies share it. Full table + verification: `docs/camel-original-request-property.md`.
Both `RoutePolicyFactory`s: discovered by `AbstractCamelContextFactoryBean` (`findByTypeWithName`), one policy on
**every** route, `onExchangeBegin` fires on each route an exchange (or its multicast / wireTap copy) enters — hence the
`servlet:` + "already done" property guard; exceptions thrown there are swallowed as a WARN, so a policy cannot reject a
request. Mechanism, the two factories side by side, performance: same doc §3–5.

Both `EventNotifier`/`RoutePolicyFactory` need no manual wiring — the classic `<camelContext>` factory
bean auto-discovers every such bean in the Spring registry.

### Logbook production tuning (`web/logbook/LogbookAuditConfiguration` + `ContentAwareBodyStrategy`)

The shared Logbook instance (inbound servlet filter + both hc5 exec handlers) is tuned for production via
this module's own `creed.logbook.*` props - bound to the `CreedLogbookProperties` record (2026-12-08, asked for: no
`@Value`; not `LogbookProperties`, that name is Logbook's own; the two `*.enabled` switches are also read by
`@ConditionalOnProperty`, which runs before any properties bean exists) - because Logbook's native property surface can't express any of
it (its `logbook.predicate.*` only has path/method fields). Two extension beans hook Logbook's
`@ConditionalOnMissingBean` points:
- `requestCondition` (a `Predicate<HttpRequest>` — must keep that exact bean name) is the top-level
  `Logbook.condition()`: `creed.logbook.allowed-content-types` (default `application/json`) gates the
  **request** before any body buffering — a non-matching request drops the whole audit. Dropping a path
  entirely is Logbook's own `logbook.predicate.exclude`.
- `logbookStrategy` (`ContentAwareBodyStrategy`) gates the **response body** in `process(request,response)`
  — the only place the response content-type is visible (`condition` runs pre-request). Same
  `allowed-content-types` list, but a non-matching response only drops its body (metadata line stays,
  since the request was already emitted). `creed.logbook.skip-paths` (Ant) drops only the response body by
  **request path** - request and response status/headers still logged (2026-12-08, asked for: it used to drop the
  whole exchange in `requestCondition`; a separate `skip-response-body-paths` was merged into it the same day). Paths are Logbook's `getPath()`: inbound = full URI incl. `/simple`, outbound = downstream path.
  `SkipResponseBodyLogbookFilterTest` runs the real `LogbookFilter` + formatter. Optional `creed.logbook.body-on-error.*` adds a status gate; the
  decision is in `process(...)` so it's a genuine buffering skip, not a suppressed log line (unlike every
  built-in Logbook strategy, which only overrides `write()` after both bodies are already buffered).
- **One `Logbook` bean, both directions**: `logbook.predicate.exclude` applies inbound and outbound, each request on its
  OWN path - excluding an inbound `/simple/camel/api/x/**` does not silence the camel-http calls it triggers
  (`/api/catalog/...`). One side only: `logbook.server.predicate.*` (Origin `REMOTE` = servlet `RemoteRequest`) /
  `logbook.client.predicate.*` (Origin `LOCAL` = hc5 `LocalRequest`), Logbook 4.2.0
  `mergeWithOriginSpecificPredicates`. Doc: `docs/logbook-production-tuning.md` 「入站 / 出站分开排除」.
- **`splunk` style is ours** (`CreedSplunkHttpLogFormatter`, bean `creedSplunkHttpLogFormatter` under
  `logbook.format.style: splunk`, so Logbook's `splunkHttpLogFormatter` backs off): `duration=317 ms`, and
  `splunk_rum_sid=` after `correlation=`, moved out of the line's `attributes`. It comes from `SplunkRumSidExtractor`
  (`AttributeExtractor` bean, `creed.logbook.splunk-rum.enabled`; replaces Logbook's `attributeExtractor`, so
  `logbook.attribute-extractors` stops applying): cookie `_splunk_rum_sid`, else `NA`. An extractor, not a filter + MDC:
  `extract(request, response)` gets the request for the response line, where a formatter has only `Correlation`.
  It cannot write a `Set-Cookie` (called after the response is flushed; Logbook's response is read-only) - a cookie to
  hand out would need a servlet filter again. Outbound lines: `NA` unless the call carries the cookie.
  `SplunkRumSidLogbookTest` runs the real `LogbookFilter` (assert on ` splunk_rum_sid=` with the space: the printed
  Cookie header contains `_splunk_rum_sid=` too).

Output goes to a dedicated `${appName}-logbook.log` behind an `AsyncAppender` (`neverBlock=true`,
`discardingThreshold=0`) so audit I/O never blocks the synchronous hc5 call thread. Full knob list,
verification steps, and the request-vs-response asymmetry rationale: `docs/logbook-production-tuning.md`.

## Tracing: Brave underneath, `correlationTraceId` in the MDC (2026-12-09)

`spring-boot-micrometer-tracing-brave` (Boot 4's home of `BraveAutoConfiguration`) + `micrometer-tracing-bridge-brave`;
**no `creed-common-metrics`** (it brought the OTel bridge + `opentelemetry-spring-boot-starter` next to Brave;
`ConnectionPoolMetrics` was copied to `lb/`). **The bridge alone is not enough on Boot 4**: before this the module had
only the bridge, Boot fell back to the noop tracer, `TracingConfig`'s customizers went nowhere, and the MDC traceId was
only `TracingFilter`'s hand-written `MDC.put` on the request thread - an `asyncRequestBody` pool thread logged none.

**The custom layer is wanted - keep it** (2026-12-09, asked for after it was briefly deleted): `TracingFilter` sets a
UUID `correlationTraceId` (`MyMDCScopeDecorator.CORRELATION_FIELD`, Brave `SingleBaggageField.local`: in the span
context's extra, never on a header) and returns it as the `traceId` response header; `TracingConfig` replaces Boot's
`mdcCorrelationScopeDecoratorBuilder` (`@ConditionalOnMissingBean`) with `MyMDCScopeDecorator`, whose
`MDCContext.getValue` writes that id into the MDC `traceId` whenever a scope opens. So logs show the per-request UUID in
the traceId slot and Brave's spanId; Brave's own traceId (continued from an incoming `traceparent`, sent on outbound hc5
calls) is what `TracingFilter` logs as `traceId: [...]`. `ProducerTemplateTracePropagationTest` pins Brave (not noop) and
the pool thread's MDC traceId = the correlation id, sampled and unsampled (Boot's default decorator would fail it).

- Off-thread: every hop must reopen the Brave scope - `CamelConfig.producerTemplate` (`ContextExecutorService`),
  `aggregatePoolA` / `notificationPoolB` / `@Async` (`TaskDecorator` = `SpanTaskDecorator` + `ContextPropagatingTaskDecorator`;
  `getThreadPoolExecutor()` keeps the decorator: Spring overrides its `execute`). Measured on a running node: a multicast
  + wireTap request logs the same correlation id on exec, agg-poolA and notify-poolB threads. A new raw `ExecutorService`
  needs the same wrapping.
- `MDCContext.getValue()` falls back to the stale MDC when the baggage is blank - it can make a broken hop *look*
  connected; when debugging, read `CORRELATION_FIELD.getValue()`, not `MDC.get("traceId")`.
- Sampling (`management.tracing.sampling.probability`, `CREED_TRACING_SAMPLE_RATE`) does not affect the MDC; nothing is
  exported (no Zipkin / OTLP reporter).
- **`camel-observation-starter` stays out**: its producer span's parent lookup bypasses Brave's `CurrentTraceContext`, so
  the baggage extra is lost (`docs/camel-observation-baggage-loss.md`). Async mechanism:
  `docs/camel-producertemplate-context-propagation.md`.

## Fulfillment pipeline (`POST /api/fulfillment`)

Multi-stage orchestration example: (0) `FulfillmentRequestProcessor` lifts optional
`{"failCatalog":bool,"failOrder":bool}` fault-injection flags from the body into headers → (1)
`multicast parallelProcessing="true"` (pool `aggregatePoolA`) bulk-fetches catalog + order via
`RemoteClusterProcessor` (`resilient=true` captures downstream error status into
`branchError`/`branchStatus` instead of throwing; `?fail=` query param triggers it) → (2) any branch
error short-circuits to `FailureResponseProcessor`; otherwise `FulfillmentFilterProcessor` keeps only
orders with status∈{NEW,PAID} *and* sufficient catalog stock → (3) a second `multicast` enriches via
internal `direct:` routers (`fulfillmentEnricher` bean, no downstream HTTP) → (4) success wireTaps
`direct:fulfillment-notification` fire-and-forget on pool `notificationPoolB`.

## Cookie-header corruption repro (`POST /camel/api/cookie-relay?cluster=order|catalog`)

`CookieRelayProcessor` reproduces a real prod bug end-to-end against a live downstream: `HttpCookie.parse()`
guesses cookie **version 1** for a `Max-Age`-without-`Expires` `Set-Cookie` (RFC 2965), and
`HttpCookie.toString()` on a version-1 cookie serializes as `name="value";$Path="/";$Domain="..."` — the
buggy `Cookie` header. Compares that against the fix (plain `name=value` join) by forwarding both to the
same downstream `/echo` and showing what the server-side actually parsed. Uses a dedicated
`cookieRelayRestClient` (`CookieRelayRestClientConfiguration`) with cookie management disabled — the
business client would silently absorb/mask the bug.
Its builder also carries `JsessionIdStrippingInterceptor` (by request, 2026-10-13): every response's
`Set-Cookie: JSESSIONID=…` is removed, other cookies kept in order. So the demo's parsed cookies, and
both forwarded `Cookie` headers, no longer contain JSESSIONID — only WSASID shows the corruption. The
response is wrapped, not edited (`ClientHttpResponse.getHeaders()` may be read-only); Logbook sits in the
HttpClient underneath and still logs the downstream's original `Set-Cookie`.

## Camel tutorial (`com.creed.simple.tutorial`, migrated from camel-session-0to1)

Eight teaching APIs (`/camel/api/v1/orders/*`, `/camel/api/v1/files/upload`), one `<routeContext>`/
`<restContext>` fragment per API in `src/main/resources/camel/tutorial/`, imported at the top of
`camel-context.xml` and wired by `tutorial*Context` refs (schema: refs before `<restConfiguration>`).
Own config file `tutorial/tutorial.yml` (pulled in by `spring.config.import`; imported files outrank
the importer, so it only ADDS keys), own pool `tutorialTaskPool`, own docs `docs/camel-tutorial/`
(README = the guide + the migration change table; decks regenerated by `generators/`, output to
`decks/`). Mocks the APIs call are Spring MVC at `/mock/*` on this same server over HTTPS (base URL
`creed.tutorial.remote.base-url`); API-3 goes through the default camel-http component, API-7's
`@HttpExchange` client rides `clusterPool` with Logbook + observation. Hand-written
`tutorial/openapi.yaml` (springdoc cannot see REST DSL) filtered into groups by `x-groups`, served at
`/openapi/<g>.yaml` and in Swagger UI.
- **Servlet REST binding ignores multipart** → API-8's `multipartAttachmentProcessor` step (see HANDOFF).
- **`ArtisanHeaders` is a `HttpRequestValues.Processor`** on the proxy factory (2026-12-15; a RestClient interceptor
  while on Framework 6.2): it sees the interface `Method`, so per-method headers need no URL matching.
- **Bearer relay: `@RelayBearerToken` methods only (`listUser`), the request's EFFECTIVE token**
  (`ArtisanHeaders.effectiveBearer`, 2026-12-21): the exchange's safe-copy property (`BearerTokenRoutePolicyFactory`,
  any thread) → the request attribute of `BearerRefreshFilter` → the request's own header (`RequestContextHolder`, request
  thread). Never from the Exchange's headers: `inbound-denied` strips `Authorization` on purpose (echo). Keep
  `Authorization` in `creed.header-whitelist.request` for the header fallback. See "Bearer refresh + relay".
- Trace: the module's local-baggage trace id, not the original's camel-observation/W3C one — the mock
  sees a new trace id (by design); pool threads keep it via the TaskDecorator.
- Parity check method worth reusing: run the original jar on another port and diff JSON field by field
  with volatile keys masked (`docs/camel-tutorial/scripts/parity-check.py`).

## Bearer refresh + relay (`BearerRefreshFilter` → `BearerTokenRoutePolicyFactory` → `bearerRelay`, 2026-12-21)

Asked for: every downstream call of a request sends the refreshed token. **Rule: refresh once, outermost; one copy of
the effective token; `Authorization` written only by the outbound step** - don't put it in an exchange header, a request
wrapper or `RequestContextHolder`-only code (each was discussed and rejected: echo into the response, sent to every
`<to>`, lost on `removeHeaders`, invisible to pool threads / to the holder, which `RequestContextFilter` binds at -105).
- `BearerRefreshFilter` (`/camel/*`, `HIGHEST_PRECEDENCE + 5`, `creed.bearer-refresh.enabled`): `JwtRefresher.verify(
  ACCESS)`; due → fresh token + `X-Refreshed-Access-Token` / `-Expires-In` **before the chain** (a committed response
  drops headers silently - `isCommitted()` WARN stays as the guard). Effective token → request attribute. Foreign /
  invalid tokens pass unchanged: it refreshes, it does not authenticate - don't make it reject without asking.
  Outside the header whitelist on purpose: its response wrapper would drop the refresh headers.
- `BearerTokenRoutePolicyFactory`: safe-copy property from the `HttpMessage`'s request (not the holder, not a
  thread-local), `servlet:` + "already stored" guard like `OriginalRequestRoutePolicyFactory`, masked `toString`.
  Separate factory on purpose: the original request is what the client sent; this value may be replaced.
- `bearerRelay` before a camel-http `<to>` (with `removeHeaders pattern="*" excludePattern=...`, not
  `skipRequestHeaders=true`), `removeHeader Authorization` after. Only for targets that trust this module's key - the
  `fetch-*` routes do NOT use it (catalog / order / payment trust `creed-author-server` → 401).
- Logbook's servlet filter is `LOWEST_PRECEDENCE` (inside): `X-Refreshed-Access-Token` is in `logbook.obfuscate.headers`.
- Tests: `jwt/TestJwts` (generated key, fixed clock - reuse it), `BearerRefreshCamelTest` (embedded Tomcat + CamelServlet
  + whitelist: multicast branches, `<threads>`, `httpexchange:listUser` all off the Tomcat thread).

## mod_cluster node registration (`modcluster/`, `creed.mod-cluster.*`, OFF by default)

Registers this process as a node of an Apache HTTP Server `mod_cluster` balancer using the **upstream
container integration** `org.jboss.mod_cluster:mod_cluster-container-tomcat-11.0` (2.1.1.Final; was `-tomcat-10.1` on Boot 3 — the artifact must match the embedded Tomcat) — the library JBoss
Web Server 6.x ships in `$JWS_HOME/tomcat/lib` and wires with `<Listener
className="org.jboss.modcluster.container.tomcat.ModClusterListener" .../>` in `server.xml`. There is no
`server.xml` here, so `ModClusterListenerConfiguration` does that element's three jobs in code. The
library owns the protocol (MCMP `CONFIG`→`ENABLE-APP`→`STATUS`, dynamic `LoadMetric` load factor,
context discovery, re-registration, session draining, shutdown removal); this module only adds the
verdict. Full design, httpd config and verification recipe: `docs/mod-cluster-registration.md`.

- **The listener must be added to the `Server`, before the Server initialises.**
  `TomcatEventHandlerAdapter` only handles `Server`-sourced `AFTER_INIT`/`START`/`AFTER_START`/
  `BEFORE_STOP`/`STOP`; on a Context or Host it receives nothing and registers nothing, silently. In
  Boot the window is a `TomcatContextCustomizer` (the Context→Host→Engine→Service→Server chain is wired
  by then, and `tomcat.start()` has not run).
- **`JVMRoute` comes from `Engine.getJvmRoute()`** (else a generated UUID), so the customizer sets it —
  `<app-name>-<port>` by default. **`STATUS` cadence is
  `Engine.backgroundProcessorDelay × org.jboss.modcluster.container.catalina.status-frequency`**
  (system property, default 1), so `status-interval` maps onto the Engine delay, not a timer of ours.
- **`setProxyList(String)` resolves DNS at bean-creation time and throws** — from a `@Bean` method that
  is a failed context, contradicting `fail-fast: false`. `parseProxies` builds `InetSocketAddress`es by
  hand and skips (loudly) the ones that cannot resolve.
- **The registered context is the Tomcat context path — `/simple`** (`server.servlet.context-path`;
  it was ROOT `/` before) — contexts come from what the container has deployed; `/camel/*` is only the
  `CamelHttpTransportServlet` mapping and never registers. httpd forwards `/simple/*`, needs no
  `ProxyPass`. Anything matching on `getRequestURI()` must strip `getContextPath()` first
  (`CamelRestObservationConvention` does, so metric `uri` tags stay `/camel/api/...`). `excluded-contexts` is the
  only lever. Likewise the sticky-session cookie/path come from Tomcat's session config, not from
  `creed.mod-cluster.balancer.*`.
- **Registration success is not in the library's logs** (MCMP traffic is DEBUG; refused and unreachable
  look alike). `ModClusterListenerStatusReporter` asks each proxy with MCMP `INFO`
  (`ModClusterServiceMBean#getProxyInfo()`) and looks for `Name: <JVMRoute>`; it polls up to
  `startup-timeout` because registration happens asynchronously on the Server's `AFTER_START`. The
  banner's **log level is the verdict** (INFO all / WARN partial / ERROR none, plus one INFO line when
  disabled), and `fail-fast` turns "none" into a startup failure.
- **The banner prints the address the proxy reports, not the locally computed one** — mod_cluster picks
  the advertised address from the Tomcat connector, and the two really do differ on a multi-homed host
  (measured: local `192.168.5.9` vs advertised `127.0.0.1`). `node.host`/`node.port` only override what
  is published (`externalConnector*`), they do not select the connector.

### HTTPS registration (`.support/httpd`, `creed.mod-cluster.ssl.*`)

A real balancer: `docker compose -f .support/httpd/docker-compose.yml up -d --build` (Apache 2.4.68 +
mod_proxy_cluster compiled from a pinned upstream commit — no release tags exist). MCMP on 6666 is
**mutual TLS**; traffic on 9443; the browser status page is **16666** (`/mod_cluster_manager`, no
client cert, loopback-only). Browsers **refuse 6665–6669 outright** (IRC "unsafe ports",
`ERR_UNSAFE_PORT`, no TCP connection — httpd logs nothing), which is why neither 6666 nor a first
attempt at 6667 opened in Chrome. The conf is mounted as a directory: a single-file bind mount breaks
on `sed -i`/editor saves (new inode → "Could not open configuration file" on reload).
Inspection recipes (`-X INFO` / `-X DUMP`): `.support/httpd/README.md`. `manager-scheme` defaults to `https`. Verified end to end; the
three traps, all found by running it:

- **`ssl=true` always loads a keystore** (library default `~/.keystore`, JKS) and resolves relative
  paths against `catalina.base` (a temp dir in embedded Tomcat) — so `ModClusterListenerConfiguration`
  always sets both stores as absolute paths and logs a missing file by name.
- **`node.host` is resolved on the NODE** (`TomcatConnector.getAddress`). `host.docker.internal` does
  not resolve on a Mac → `null` → NPE in `DefaultMCMPRequestFactory.createConfigRequest` on every
  `CONFIG`; the proxy still answers INFO/STATUS (`MEM: Can't read node ... JVMRoute`). Use the
  host-gateway IP `192.168.65.254`. A startup ERROR now flags an unresolvable value.
- **httpd's `SSLProxyEngine` must be server-level**: mod_proxy_cluster builds node workers on the main
  server; inside a VirtualHost the node registers but shows `Status: NOTOK` and every request is a 503.

Run against it with the **`modcluster` profile** (`-Dspring-boot.run.profiles=local,modcluster`,
`application-modcluster.yml`): enabled + proxy + https + `node.host=192.168.65.254`. Without it the
node registers as `127.0.0.1` → banner green, context ENABLED, every request 503 with `All workers are
in error state` — which reads like a missing balancer, but `mycluster` is created by registration.

Every `ModClusterListener` attribute (meaning, our value, library default, httpd default) is in
`docs/mod-cluster-registration.md` §4.1. Two things there that surprise people: `CONFIG` only carries
parameters that differ from httpd's defaults (so a short packet is not a missing config), and
`stickySessionForce=true` (our default) means a request whose `JSESSIONID` names a dead node gets a
**503 even while other nodes are healthy** — measured, not assumed.

New httpd server cert: `.support/httpd/issue-cert.sh` signs `creed-httpd` with the EXISTING CA —
never rerun `CA-Generation.sh` just for it (that mints a new CA and breaks every other keystore).

## Cookie blacklist (`CookieSanitizingFilter` + `CookieBlacklist`, `creed.cookie-blacklist.*`, 2026-12-08)

Was a whitelist (2026-12-02); a blacklist since 2026-12-08, asked for - the whitelist expired every sibling app's cookie
on the host. On `/camel/*`, just inside `AuditLoggingFilter` (which still logs the raw cookies). Listed names (glob `*`/`?`,
case-INsensitive by default, asked for - RFC 6265 names are case-sensitive, `ignore-case: false` matches exactly): dropped from the request (`getCookies()` AND a rebuilt `Cookie` header - camel-servlet
and `PaymentStickyProcessor` read the header), expired in the browser, kept out of the response; everything else passes.
Off by default. Traps, each found the hard way:
- **Expiry budget = the headers the response leaves free** (2026-12-08, asked for: a proxy limits a response to 30
  headers; a fixed cap still overflowed a response with 22 of its own). One cookie costs (expire-paths + context path) x
  (1 + expire-domains) headers. The expiries are written at the **commit point** - the wrapper's first body byte
  (stream AND writer), `flushBuffer`, `sendError`, all four `sendRedirect`s (Servlet 6.1's wrapper overrides each, so
  each must be overridden), or the end of the chain - after counting the present header lines (every value; Tomcat's
  `getHeaderNames` repeats names): `min(max-expiries-per-response, max-response-headers - reserved-headers - present)`.
  Reserved (5) = what Tomcat adds only while committing (measured: Content-Length + Date, Content-Type when set). Whole
  cookies only (a cheaper `__Host-` one may fill the gap), from a **rotating** start so a cookie whose expiry never takes
  cannot starve the rest. Leftovers are not lost: the browser sends them again, they stay blocked, a later request
  expires the next batch. Writing them up front (before the chain) is what this replaced - don't move them back, the
  count would miss every business header. Nothing else counts response headers (`HttpHeaderSizeCheck` = bytes).
- **The browser deletes a cookie only on an exact name + path + domain match**, and a `Cookie:` header carries none of
  that: expire on every `expire-paths` entry + the context path, host-only + each `expire-domains`. `__Host-` only
  `Path=/`, no Domain, `Secure`; `__Secure-` needs `Secure` - otherwise the browser ignores the expiry.
- **Expiry headers go onto the raw response**: through the wrapper they would be dropped (their names are
  blacklisted). Written at commit, so an earlier `setHeader("Set-Cookie", ..)` / `reset()` cannot wipe them.
- **`JSESSIONID` is exempt** (`CookieBlacklist.SESSION_COOKIE`, 2026-12-02, asked for): never stripped, expired or
  dropped, even when a blacklist glob matches it. Before that the filter had to scrub the container's response after `getSession()` / `changeSessionId()` and
  around the chain, because Tomcat adds the session cookie past every wrapper and REPLACES a same-named `Set-Cookie`
  (`addSessionCookieInternal` swallowed a `JSESSIONID=; Max-Age=0`) - only an embedded-Tomcat test showed it. All of
  that is gone; don't bring it back for other container-made cookies without that test.
- `ResponseCookie` renders `Expires=Thu, 1 Jan 1970 ...` (one-digit day) - valid, RFC 6265 parses 1-2 digits.

## Header whitelist (`HeaderWhitelistFilter` + `HeaderWhitelist`, `creed.header-whitelist.*`, 2026-12-02)

`/camel/*`, order `+11` (audit `+0` sees raw, cookie `+10` owns `Cookie`/`Set-Cookie`). Request: non-listed headers
vanish from `getHeader*`/`getHeaderNames` - camel-servlet copies headers that way, so the exchange never gets them; query
params are not headers and pass. Response: dropped as written through the header API. Always kept: framing
(`Content-Type/-Length/-Encoding`, `Transfer-Encoding`), `Host`, cookies. Case-insensitive always (RFC 9110), no switch.
- **Two layers now**: servlet-level whitelist here + Camel-level `RestHeaderFilterStrategy` (request DENYlist because it
  also filters query params; response allowlist). Response headers that leave = intersection of both lists.
- Out of reach: `setContentType`/`sendRedirect` (no header API), outer filters' headers, container commit headers (`Date`).
- A missing request header reads as `null`, no error - list every header business code relies on (`X-Channel` for the
  tutorial's `ArtisanHeaders`).
- `HeaderWhitelistCamelTest` runs a real `CamelHttpTransportServlet` in embedded Tomcat (route from
  `servlet:/api/echo?servletName=CamelServlet`) - the pattern for any servlet-filter-vs-Camel question.

## HTTP header size limits (`HttpHeaderSizeCheck`, `docs/http-header-size.md`)

**The Camel REST routes echo every request header into the response** (servlet binding writes the exchange's headers;
measured: `Cookie`, `Authorization`, `Proxy-Authorization`, `X-Api-Key` all come back). So a request just inside the
request limit overflows the response limit → `HeadersTooLargeException` ("no room available in the buffer. Increase
maxHttpHeaderSize") → HTTP 500 with a 5-byte body, after the request was processed. Boot 4 has **two** properties:
`server.max-http-request-header-size` (8KB) and `server.tomcat.max-http-response-header-size` (16KB here, 2026-11-14,
asked for; env `CREED_SIMPLE_MAX_{REQUEST,RESPONSE}_HEADER_SIZE`). Raising only the request one turns clean 400s into
500s (measured). Keep response ≥ request + 2KB (`HttpHeaderSizeCheck` WARNs at startup; `HttpHeaderSizeTest` runs a
real Tomcat with an echoing servlet, no PKI/Camel). Repro against a running node: `docs/scripts/header-size-repro.sh`.
**The echo is filtered since 2026-11-14 (asked for): `config/RestHeaderFilterStrategy`** on the servlet component
(`camel.component.servlet.header-filter-strategy: "#restHeaderFilterStrategy"`, lists `creed.camel.rest.headers.*`).
Out = **allowlist** (`Cache-Control, Content-Disposition, Location, Retry-After, ETag, Last-Modified`; Content-Type is
set by the binding apart from the headers) - a listed name bypasses Camel's own outbound list (`cache-control`, `date`
... would otherwise be dropped), so never list Content-Length/Transfer-Encoding. In = **denylist** (Authorization,
Proxy-Authorization, hop-by-hop): query parameters go through the same `applyFilterToExternalHeaders`, an allowlist
would drop them; `Cookie` must stay (payment sticky), `X-Channel` too (API-7). `Camel*` blocked both ways (base class).
`RestHeaderFilterStrategyTest` drives Camel's real `DefaultHttpBinding` with Spring's mock request/response. An API
that must return a header of its own: add it to `outbound-allowed`.

## SSL / mTLS

Same two-bundle pattern as `creed-gateway-partner` (inbound `creed-partner-server` strict/fail-fast,
outbound `creed-partner-client` tolerant/degrades-to-plain-HTTP), registered **programmatically** in
`SslBundleConfiguration` rather than `spring.ssl.bundle.jks.*` — forces keystore/truststore load and key
recovery at startup instead of on first handshake. See [[creed-platform]] for the shared PKI/bundle
conventions and the `TomcatHttpsConfiguration` pattern (present here too).

**Outbound trust is `lb/ClientTlsPolicy`, one replaceable unit, strict by default** (2026-11-30): a functional
interface `SslBundle -> TlsSocketStrategy`; `STRICT` = the bundle's `createSslContext()` + `DefaultHostnameVerifier`;
every policy builds through `ClientTlsPolicy.tlsStrategy(SSLContext, HostnameVerifier)` (host-verification policy
`CLIENT`, so a relaxed verifier is not overruled by JSSE; pass hc5's verifier objects, not lambdas, or the SAN-mismatch
message is lost). Callers use `ClientTlsPolicy.resolve(ObjectProvider)` (2026-12-16: the `BeanFactory` overload is gone - registrars pass
`beanFactory.getBeanProvider(ClientTlsPolicy.class)`) - the bean, absent = strict. Only
`SitRelaxedTlsConfiguration` (`@Profile("sit & !prod")`) registers one: bundle key managers + trust managers wrapped by
`TrustSelfSignedStrategy` (`TrustStrategyTrustManager`: keeps the Creed CA truststore and key alias, unlike
`SSLContexts.custom().loadTrustMaterial(strategy)`, which falls back to JVM cacerts) + `NoopHostnameVerifier`. It was
three pluggable parts for a few hours; merged back because trust and host name only ever change together. Keep strict
as the *fallback*, not as a `!sit` bean: absence must mean strict. Two policy beans fail startup - on purpose.

**JWT with the server key** (`jwt/`, `creed.jwt.*`, 2026-12-12): two token types, `TokenType.ACCESS` (`typ: at+jwt`,
aud `creed-partner`, 5m, requires `sub` + `scope`) and `SERVICE` (`typ: service+jwt`, aud `creed-services`, 60s, `sub`),
each under `creed.jwt.types.<type>` - all must be configured (`JwtProperties` fails binding otherwise). Key =
`SslBundleConfiguration#jwkSource` (`creed-partner-server`, RSA 2048, kid = alias). Layers:
- `JwtEncoder` bean = plain `NimbusJwtEncoder` (signs anything; low level). Issue through `JwtIssuer` (interface, one
  impl per type on `AbstractJwtIssuer`): `AccessTokenIssuer.issue(sub, scopes[, extra])`, `ServiceTokenIssuer.issue(
  callingService)` - typed, so required claims are parameters. The base's final `issue(Consumer)` writes iss / aud / iat
  / nbf / exp = iat + ttl / jti UUID, then the caller's claims, refuses another iss, exp past iat + ttl, a missing
  required claim; header RS256 + the type's `typ`. Inject the impl, not `JwtIssuer` (two beans).
- `JwtDecoder` bean = checks common to all types: RS256 only, `exp`/`nbf` **required** (`setAllowEmpty*Claim(false)`: by
  default a token without exp passes and never expires) ± leeway, iss, `typ` one of ours (`JwtTypeValidator`;
  `validateType(false)` because Nimbus' own check refuses `at+jwt`). It does NOT tell access from service tokens.
- `JwtVerifier.verify(expectedType, token)` = `decoder.decode(token)` + plain checks on the `Jwt` (no
  `OAuth2TokenValidator`, asked for): its `typ`, aud ∩ its audiences, its required claims -> one `BadJwtException`
  listing every problem. Authorization code calls this; a resource-server starter would pick up the bare `JwtDecoder` and
  accept service tokens too.
- `JwtVerifier.isAboutToExpire(type, jwt)` = `exp - refresh-window <= now < exp`; `isExpiredWithinLeeway(jwt)` =
  `exp <= now <= exp + leeway` (expired "on or after" exp, RFC 7519); `refreshDue` = either, refresh window > 0 only.
- `JwtRefresher.verify(type, token)` = verify + sliding expiry: `exp - refresh-window <= now <= exp + leeway` -> valid
  **and** a fresh token (`Result.refreshedToken()`; new iat / nbf / exp / jti, every other claim carried over, issued by
  the type's `JwtIssuer`); past `exp + leeway` -> the decoder's "Jwt expired". `creed.jwt.types.<type>.refresh-window`:
  access 60s, service 0 = never (ttl 60s, caller mints per call); must be < ttl. No absolute session cap, the old token
  is not revoked.
Check claims by name, not `getIssuer()` (converts to `URL`). `JwtConfigurationTest`: generated key, no PKI.

## Spring Boot 4 note

Runs on Camel **4.23.0** (built against Boot 4.1.1) — the classic `<camelContext>` Spring XML DSL still works (31 routes, 11 rest-dsl, verified starting on Boot 4). Camel's BOM manages no `org.springframework.*` artifact, so Boot's BOM wins on Spring versions.

Two module-specific Boot 4 requirements:
- **Logbook 4.2.0** (was 3.9.0). Logbook 3.x auto-configuration injects a Jackson **2** `com.fasterxml.jackson.databind.ObjectMapper` bean, which Boot 4 no longer defines — the context fails at startup. The 4.x line targets Boot 4 and Jackson 3.
- **`spring-boot-micrometer-tracing`** must be declared: Boot 4's actuator starter no longer brings tracing auto-configuration, and this module injects `io.micrometer.tracing.Tracer` (`TracingFilter`, `SpanTaskDecorator`, both thread-pool configs).

`ContentCachingRequestWrapper` lost its single-argument constructor in Spring Framework 7; a cache limit is now mandatory.

## hc5 pool metrics / observation deprecation

The camel-http pools' gauges (`PooledHttpComponent.bindTo`) now come from **`com.creed.simple.lb.ConnectionPoolMetrics`** (copied from creed-common-metrics, 2026-12-09), not Micrometer's `PoolingHttpClientConnectionManagerMetricsBinder` — the whole `io.micrometer…httpcomponents.hc5` package is deprecated from Micrometer 1.17 / Boot 4.1, and Apache's replacement emits different meters and only binds via an `HttpClientBuilder`. See [[creed-platform]] for the full reasoning; meter names and tags are unchanged, so the dashboards were not touched.

The request observation is migrated too: `ObservationExecChainHandler` → **`new ObservationClassicExecInterceptor(observationRegistry, ObservingOptions.DEFAULT)`** from `httpclient5-observation` (needs `httpclient5` 5.6.4, pinned in the root pom).

**Constructed directly, deliberately not via `HttpClientObservationSupport.enable(builder, …)`.** That helper installs everything with `addExecInterceptorFirst`, which would break this module's exec chain in two ways: it moves the observation *outside* RETRY — silently changing it from per-attempt to per-operation timing, and decoupling it from what `CamelLoadBalancerAuditExecHandler` logs per attempt — and it also binds its own `ConnPoolMeters`, duplicating pool gauges under Apache names alongside the `ConnectionPoolMetrics` ones the dashboards use. Constructing the interceptor keeps the documented ordering: Logbook outermost, observation right inside RETRY, `lbAudit` innermost.

**Meter/span rename**: the Observation is now `http.client.request` (was `httpcomponents.httpclient.request`), so Prometheus shows `http_client_request_seconds*`. Nothing in `monitoring/` queried the old name — checked before the change. Do not confuse it with Spring's RestClient `http.client.requests` (plural), which this module also emits.

Verified end to end against a live `creed-resource-catalog`: `http_client_request_seconds_count{error="none",http_method="GET",http_status_code="200",net_peer_name="catalog-resource"}`, with pool gauges unduplicated and the chain order intact.
