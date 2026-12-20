# creed-resource-security — handoff

**Purpose** Plain Spring Security, **JWT only**: a request is authenticated by its `Authorization: Bearer` access token
(`at+jwt`, RS256) and nothing else — no user store, no password, no login. Every API and the actuator are protected
this way, with sliding refresh. The JWT core is creed-simple-metrics' `com.creed.simple.jwt` design (copied, ACCESS
type only). No `spring-security-oauth2-resource-server`: the bearer filter and its 401/403 handlers are this module's.
**Skill** — (none yet) · shared: `creed-platform`

## Run

```bash
mvn -pl creed-resource/creed-resource-security spring-boot:run -Dspring-boot.run.workingDirectory="$PWD" \
    -Dspring-boot.run.profiles=dev-token
```

HTTP `18113`, context path `/api/security`. Requests: `.support/http-client/creed-resource-security.http` (run top to
bottom; section 1 mints the tokens). Profile **`dev-token`** adds `POST /dev/token` (any `subject` / `scope`, no
credentials) — the only way to get a token by hand, since this service verifies but authenticates nobody; 404 without
the profile, WARN at startup with it. `CREED_SECURITY_ACCESS_TTL=90s` makes the refresh observable by hand.

**OpenShift**: profile `ocp` (`application-ocp.yml`: configtree `/etc/creed/secrets/`, key `/etc/creed/pki/jwt-keystore.p12`,
issuer required) + `openshift-learning/manifests/resource-security/` (Dockerfile, kustomize base: ConfigMap generated from
`base/application-ocp.yml`, Deployment, Service, edge Route; overlays `sit` / `uat` / `prod` replace that whole file and
patch host / replicas — chapter 08 practice 1; the two Secrets are created per namespace with `oc`, never committed). Steps and the ConfigMap / Secret mechanics:
`docs/ocp-deployment.md`. `package` makes the executable jar (`repackage` bound).

## Current state

- **Dependencies**: `spring-boot-starter-security` + `spring-security-oauth2-jose` (Nimbus, `NimbusJwtEncoder` /
  `NimbusJwtDecoder`, as simple-metrics), `spring-boot-starter-restclient` (`client/`). No resource-server module on the
  classpath.
- **Signing key**: SSL bundle `creed-security-jwt` = the PKI's `creed-gateway-partner` keystore (the same key
  creed-simple-metrics signs with; its tokens still fail here on `iss` / `aud`). `key.password` must be set — without
  it `JWK.load` gets no private key (`JwtConfiguration#jwkSource` fails startup then). Tests use a throwaway
  `src/test/resources/jwt-test-keystore.p12` (password `test-only`), never the PKI.
- `jwt/`: `AccessTokenIssuer` (iss / aud / iat / nbf / exp / jti / typ), `JwtVerifier` (decoder + typ / aud / required
  claims, `isAboutToExpire`, `isExpiredWithinLeeway`), `JwtRefresher.refreshIfDue`. One `Clock` bean for all of them.
- `web/`: `AccessTokenAuthenticationFilter` (Bearer header → `JwtVerifier.verify(ACCESS)` → `AccessTokenAuthentication`
  with `SCOPE_<scope>` authorities; due → `X-Refreshed-Access-Token` + `-Expires-In`), `BearerTokenAuthenticationEntryPoint`
  (401, RFC 6750 challenge), `BearerTokenAccessDeniedHandler` (403 `insufficient_scope`, or `{"error":"csrf"}`).
  The filter refreshes BEFORE it builds the Authentication: `AccessTokenAuthentication(token, refreshed)` -
  authorities / name / audit from the incoming token, `currentToken()` = the fresh one if this request issued it.
- `client/`: token relay. `BearerRelayInterceptor` sets (replaces) `Authorization: Bearer <currentToken()>` from the
  SecurityContext - never from the request header, which still holds the old token. `downstreamRestClient` only when
  `creed.downstream.base-url` / `CREED_DOWNSTREAM_BASE_URL` is set (no empty fallback in yml: `@ConditionalOnProperty`
  counts it as set). Per client, never a global customizer (it would hand the user's token to any host); the target
  must accept `aud: creed-resource-security`. Off the request thread the SecurityContext needs propagating
  (`DelegatingSecurityContextAsyncTaskExecutor`), else no token goes out. `BearerRelayInterceptorTest` (standalone).
- `config/SecurityConfiguration`: two stateless chains, the same filter / handlers:
  1. actuator (`EndpointRequest.toAnyEndpoint()`): `health` + probes open, details `when-authorized` with
     `SCOPE_actuator`; every other endpoint `SCOPE_actuator`.
  2. the rest: `/me` any token; `/notes` GET `notes.read`, POST / DELETE `notes.write` (+ owner or `notes.admin` via
     `@PreAuthorize` in `NoteService`); `/admin/**` `notes.admin`; `POST /dev/token` open; anything else `denyAll`.
- Tests: `SecurityApiTest` (30, MockMvc on the full context, tokens from `AccessTokenIssuer`, movable clock),
  `DevTokenControllerTest` (2, profile `dev-token`), `OcpProfileTest` (11: profile `ocp` on the manifests' own `application-ocp.yml` of base and
  each overlay, a configtree password and a temp key dir; Deployment / Route consistency; every overlay repeats every
  base key, every environment has its own issuer).

## Landmines

- **`UserDetailsServiceAutoConfiguration` is excluded on `@SpringBootApplication`**, not in yml: without a
  `UserDetailsService` bean Boot creates a default user with a generated password. `spring.autoconfigure.exclude`
  would not work — creed-common-metrics' `application-actuator.yml` sets that list and a profile file replaces lists.
- **A bad token is a 401, never "anonymous"** — even on an open endpoint (`/actuator/health`). The filter commits
  the 401 itself and stops the chain.
- **CSRF is on** (Sonar S4502), exempting requests with a Bearer header (`BearerTokens::present` — a browser never adds
  it, and nothing here reads a cookie) and `POST /dev/token`. A state-changing request without a Bearer header is
  therefore a CSRF 403, not a 401. Don't add `csrf.disable()` back to "fix" that. Sonar S4502 flags every narrowing
  (`ignoringRequestMatchers` included) and accepts only a stateless `oauth2ResourceServer` chain, so it is suppressed
  (`@SuppressWarnings("java:S4502")`) on both chains as a reviewed hotspot — reason in `SecurityConfiguration`'s Javadoc.
- `application-actuator.yml` (creed-common-metrics) sets `show-details: always`; the overrides live in
  `application-actuator-security.yml`, included **after** `actuator`. Don't name a file `application-actuator.yml`
  here: it would shadow the shared one entirely.
- `AccessTokenAuthenticationFilter` must not be a `@Bean`: Boot would register it in the servlet container too, outside
  the security chain.
- **An unresolvable `${…}` is bound as literal text**, not an error: with no password the keystore is opened with the
  string `${CREED_SECURITY_JWT_KEYSTORE_PASSWORD}`. `JwtConfiguration#jwkSource` turns the store failure into a message
  naming the property and Secrets; the Deployment lists the Secret key in `items`, so a missing key stops the pod at
  mount time already.
- A static nested `@TestConfiguration` is not picked up for `@Nested` test classes — `SecurityApiTest` `@Import`s it.

## Open items

- Tokens in a real deployment come from whoever holds the signing key; `/dev/token` must never run there. A shared
  verifier-only setup (public key / JWKS, no private key) would make that structural — today the module holds the
  private key because refresh re-signs.
- JWT core is a copy of creed-simple-metrics' — extract a shared `creed-framework` library if a third user appears.
- No revocation: a token lives until `exp + leeway`, and sliding refresh has no absolute end.
- Prometheus is not configured to scrape it (needs a bearer token: `authorization.credentials_file`).
