# creed-env-matrix-design — handoff

**Purpose** The Env Matrix Viewer frontend — **the only frontend in this repo**.
**Skill** `creed-env-matrix` · requirements outline: `CLAUDE.md` · user docs: `README.md` / `README.zh-CN.md`

## Run

```bash
npm install

# A — no database, no JDK
npm run mock                                        # mock API on :3001
VITE_API_TARGET=http://localhost:3001 npm run dev   # UI on :5173

# B — real backend on :3001: creed-resource-env-matrix with -Dspring-boot.run.profiles=dev, then
VITE_API_TARGET=http://localhost:3001 npm run dev

# C — the module's normal HTTPS profile on :18095 (what the committed .env points at)
npm run dev
```

All three serve the identical contract, so no frontend change is needed to switch.

**`npm run dev` with no override is C, not A.** The committed `.env` holds
`VITE_API_TARGET=https://localhost:18095`, so the UI comes up fully populated from whatever HTTPS
backend happens to be running — with or without `npm run mock` — and a backend that has not been
restarted since a contract change looks exactly like a broken frontend. This cost real debugging
time; check the proxy target first. A shell-exported value wins over `.env`, and both are read by
`loadEnv` in `vite.config.ts`.

## Current state

- **Splunk RUM (2026-11-29)**: `src/rum.ts`, `@splunk/otel-web` 3.2.0, off unless `VITE_SPLUNK_RUM_TOKEN` + realm/beacon
  are set at build time (README §10). Lazy chunk; query strings stripped; `traceparent` on `/api`. Verified in Chrome
  against a local beacon stub with the mock + the real veracode backend: spans carry `app` / `environment` /
  `app.version` / `splunk.rumSessionId`, the backend trace continues the browser's trace id, and the Jira
  connection test started a creed-tracker journey whose `sid` was the RUM session id (`from=rum`).

Complete and verified in a browser against the real backend.

- **Migration sync risk (`/migration-risk`, 2026-10-25)** — page and menu entry, backend
  `creed-resource-migration-risk` on :18098 via `/api/migration-risk` (`VITE_MIGRATION_RISK_TARGET`; not in the
  node mock). Split into `index.tsx` (settings, saved runs, stats, tabs), `AnalysisForm.tsx` (Git / folder mode,
  per-repo branch pickers from `GET /refs?path=`, release AutoComplete), `ItemsTable.tsx` (review column, batch
  review, one page-level note modal, diff link) and `constants.ts`. Backend
  `fields[]` errors land on their input (`/refs`' `path`/`head` renamed to the repo asked for). The diff links
  open the backend's Thymeleaf page `/api/migration-risk/view/diff` (same proxy prefix) with commit ids.
  Analyses run as backend jobs followed over SSE (`useAnalysisJob` + `JobProgressCard`: stage steps, progress
  bar, current file, elapsed time, cancel); the items table has a *Details* column (first 3 lines, coloured).
  2026-10-26: optional repo2B (path + branch picker; folder too) and a *Skip tests* switch in the form; module
  select + main/test filter, module / test tags and a `repo2A`/`repo2B` tag on the target in the table; diff buttons
  named "Upstream change" / "repo1 vs repo2"; stat boxes coloured (HIGH / ATTENTION red, MEDIUM yellow, SAFE green).
  The demo now runs with repo2B. 2026-10-27: the table is one row per file (`items[].parts` = the findings in
  it): category column = riskiest + `+N`, details = one line per finding, expanded row = every finding with its
  data lines. `npm run typecheck` / `build` pass; not seen in a browser.
  2026-10-27 (later): pagination fixed (literal `pageSize` props made the size changer a no-op; the items table is now
  controlled, filters + page in the URL); module summary; SYNCED status, delta filter, *Resolved* tab, review memory
  ("was SAFE before it changed · N findings"), Jira per file, ignore-rule panel + per-row "ignore", Excel / Markdown
  export, three-way button, git URL hints.
  2026-10-28: **no baseline** (backend compares repo1 HEAD with repo2 directly): the form lost the baseline /
  baseline-folder fields and the merge-base suggestion; one diff button "repo1 vs repo2" (`diffUrl(source, file,
  target?)`; a repo2-only row opens repo2's path) — side A and the three-way button are gone; one refactorings tab
  (`analysis.refactorings`); new categories `CONTENT_DIFFERS` / `ONLY_IN_REPO2`, target state `EXTRA`, change labels
  "only repo1 / differs / only repo2"; old categories kept as `LEGACY_CATEGORIES` so saved runs render. Job stages:
  `REFACTORINGS` replaces `UPSTREAM` / `MIGRATION`. typecheck + build pass; not seen in a browser.
  `npm run typecheck` and `npm run build` pass; the API (refs, suggestion, save, review, reload, diff HTML) was
  verified through the Vite proxy on a real pair. **Not yet checked in a browser** — the extension could not
  attach to any page this session either.

- **Veracode analysis — Veracode XML (2026-11-05)** — the source is now only an uploaded Veracode detailed
  report (XML, `.xml`); the Confluence page mode, page id and `.html/.csv/.xlsx` uploads are gone. Toolbar:
  Affects-version override (sent with the upload), *Sample report* (mock only, `POST /analysis/sample`),
  *Re-check Jira*, *Jira token*. Every follow-up names `analysis.report.id` (the upload id). Typechecks and
  builds; not seen in a browser (the extension could not attach to the dev server).
- **Veracode analysis (`/veracode`, 2026-10-16)** — new page, backend `creed-resource-veracode` on
  :18097 via the `/api/veracode` proxy entry (`VITE_VERACODE_TARGET`; not served by the node mock).
  Source is a Confluence page id **or an uploaded file** (Dragger; `.html/.csv/.xlsx/.xls`); create and
  export follow the analysis on screen via `sourceOf()` (page id or upload id). `upload_expired` is shown
  as "upload it again".
  Typechecks; **not yet checked in a browser** (the extension could not attach to any page that
  session). The API itself was verified over HTTP through the Vite proxy.

- **Matrix (`/`)** — `service × country` grid, per-dimension filters, three-way scheme filter,
  conflict highlighting with a badge, conflicts-only toggle, health summary + re-check, conflict
  panel listing each colliding address.
- **Topology (`/topology`)** — the same filtered slice as a graph (`@antv/g6`): one card per
  endpoint, boxed by **participant** (an environment slice: app system + country + env instance),
  those boxes boxed again **by app system**, with **declared** arrows between participants and
  derived lines for same-host / same-IP / conflicting addresses. **A release is the required scope**,
  not a tier. Two layouts, four flow directions (`→ ← ↓ ↑`), a **Layers & order** dialog that writes
  `env_release_node.layer` / `.sort_order` back into the release, click for details, hover to
  highlight.
  Verified in a browser against `npm run mock` **and** against the HTTPS backend on real PostgreSQL:
  pin + reorder → save → the two changed rows (and only those) updated in `env_release_node` → full
  reload draws the stored layout → **Reset all** + save returns every row to `null` / `0`.
  **The derivation from endpoints to graph is documented in `README.md` → "How the graph is derived
  from the endpoints"** (and the same section in `README.zh-CN.md`) — keep it in step with
  `pages/Topology/buildGraph.ts`, which is the only place that join lives.
- **Config (`/config`)** — two tabs. *Endpoints*: the full table, add/edit/copy/delete via one
  page-level modal (*Copy* = that modal in add mode pre-filled from the row, `copyFrom`; it alone blocks a
  host + IP already in the table — save/add/edit keep the seven-dimension rule, since http+https rows
  share a host + IP), save-back-to-database. *Release topology*: a release list, its participants and
  its connections, saved with one authoritative batch write per release.
- **Splunk session (`/splunk`)** — rotating TOTP display with a server-clock countdown, a 6-digit
  `Input.OTP`, the returned `document.cookie` script (copyable), and the audit table. The input is
  cleared once a code is spent (success, `otp_replayed`, any `splunk_*` error) — the stale code left
  in the box is what produced the first reported "replayed".
- **Splunk login targets (2026-10-06).** The page's *Login target* is a dropdown over
  `SPLUNK_TARGETS` (each `SPLUNK_TARGET_<ID>_LOGIN_URL` / `_USERNAME` / `_PASSWORD[_FILE]` / `_LABEL` /
  `_SESSION_COOKIE`; no fallback to the global credentials; unset → one `default` target from the old
  variables, so existing environments are unchanged). `/splunk/totp` lists targets with URL, username,
  `passwordSet` and `configured` — never the password; `/splunk/session` takes `{code, target?}` and
  resolves the target **before** verifying the code (unknown 400 / unconfigured 503 keep the code).
  The audit detail names the target (`as <user> on <ID>`). Also removed two debug `console.log`s that
  had shipped in `broker.js` / `login-client.js` — the first printed the whole Splunk config,
  **password included**, on every session request. Verified: `test:server` 43 (33 broker), typecheck, and the real
  BFF (`SPLUNK_ENABLED=true`) against two loopback Splunk stand-ins that each accept only their own
  account, driven from headless Chromium (switch target → username follows, each stub received only
  its own credentials, PROD without a password marked and blocked, choice survives reload).
- **Splunk cookie names per target + tunnel (2026-10-06).** `SPLUNK_TARGET_<ID>_SCRIPT_COOKIE_NAME` /
  `_SCRIPT_COOKIE_PATH` join `_SESSION_COOKIE` (globals are the default; names validated against
  `COOKIE_NAME` at startup, since the script name lands inside a JS string). The page shows both names
  as editable fields seeded from the target, and `/splunk/session` takes optional
  `sessionCookie` / `scriptCookieName` overrides. `SPLUNK_TARGET_<ID>_TUNNEL=host:port` (`SPLUNK_TUNNEL`
  for `default`) adds a *Via tunnel* switch (`_TUNNEL_DEFAULT`, default **off** — direct): the login client opens its
  socket to the tunnel but keeps the URL's `Host` and SNI (curl `--connect-to`). `viaTunnel` on a
  target without a tunnel is 400 `no_tunnel`; a bad cookie name is 400 — both before the OTP is
  verified. Audit detail now reads `as <user> on <ID>[ via tunnel h:p], <session> -> <script>`.
- **UI hides credentials (2026-10-06, by request):** the Splunk page no longer shows the password
  row, the session/script cookie name fields, or the issued session's `source → cookie` row; the
  username is shown with its first 3 characters masked (`maskUsername`), and so is the audit detail
  (`displayDetail` masks the user and drops the `, <session> -> <script>` suffix — the stored row is
  unchanged). The cookie names still go with `/splunk/session`, preset from the selected target; the
  per-request override fields are gone from the UI, though the API still accepts them.
  Verified: `test:server` 51, typecheck + build, and the real BFF through a loopback "tunnel" to a stub
  (stub saw `Host: uat-host.invalid:3000` on both requests). The page itself was not browser-tested.
- **Splunk broker = Node BFF (`server/bff.js` + `server/splunk/`), moved out of the Java service on
  2026-10-02.** Same contract, same env-var names. The BFF serves `dist/`, answers
  `/api/env-matrix/splunk/*` itself and proxies the rest of `/api` to `ENV_MATRIX_API_TARGET`. The
  mock imports the very same broker, with Splunk forced to mock and a memory audit store.
  - Secrets: env vars, or `NAME_FILE` for `ENV_MATRIX_TOTP_SECRET` / `SPLUNK_PASSWORD` /
    `SPLUNK_DB_PASSWORD`; `npm run bff` loads `.env.server.local` (`.env.server.example` lists all).
  - **Splunk TLS is not verified by default (`SPLUNK_TLS_INSECURE=true`), by request** — the
    equivalent of a trust-all context plus `NoopHostnameVerifier`. Scoped to the login agent only;
    never `NODE_TLS_REJECT_UNAUTHORIZED`, which would also switch it off for the backend proxy and pg.
  - Audit: **`SPLUNK_AUDIT_STORE=memory` by default** (newest 500 rows, lost on restart — the BFF
    warns at startup); `pg` writes `splunk_broker.splunk_audit` (own schema — see the README for why),
    one-time copy of `public.splunk_audit` under an advisory lock, and refuses to start without the
    database. `mysql` (`mysql2`, lazily imported) writes `splunk_audit` in the URL's database —
    `datetime(3)` written as UTC by the store with pool `timezone: 'Z'`, verified against a MySQL 8.4
    container running `--default-time-zone=+08:00` (times stayed UTC, rows survived a restart, a
    wrong password stopped startup). Either way fail-closed: no audit row, no session.
  - Verified: `npm run test:server` (24 tests incl. RFC 6238 vectors and a self-signed HTTPS stub,
    both with verification off and on); curl through the BFF against a local self-signed HTTPS Splunk
    stub (cval echoed, 303 not followed, replay 401, path traversal → `index.html`); pg store on the
    live `env_matrix` DB (25 legacy rows copied, ids continue at 26, no re-copy on restart).
    **Never run against a real Splunk** — by request, that test is the user's.
  - Deployment: `npm run build && npm run package:bff` → `release/env-matrix-bff/` (runtime
    `package.json` with `"type": "module"` + `pg` only). Verified by `npm start` from the packaged
    copy (UI, SPA fallback, `/api` proxy, Splunk routes, pg audit). Step-by-step in `DEPLOY.md` /
    `DEPLOY.zh-CN.md`; the systemd/Docker/nginx templates there were not run.
- **Splunk broker moved to creed-gateway-proxy (2026-10-09, by request)** — Java port with the
  same contract, plus block window (22:00-09:00 default), `Secure` only for https login URLs, TOTP
  60 s, passwords at startup only. The page: block banner, button disabled, auto-refresh when the
  window flips (`info.block.changesAtMillis`), countdown default 60. `.env` / `vite.config.ts` send
  `/api/env-matrix/splunk` to :8088. The Node broker keeps working for the mock and `npm run bff`
  (`Secure` fix + 60 s default applied, no block window; `test:server` 56). Deploy: `npm run build`,
  copy `dist/` into `creed-gateway-proxy/src/main/resources/static/`, package the jar — see that
  module's README.
- **AES encryption (`/aes`)** — design `creed-resource-env-matrix/docs/design.png`. Keys + values form,
  server list (distinct `host:ip` from the endpoints, app-system filter, "saved" tag for the property
  key in the form), result list (`Table` with row selection: decrypt selected per row, delete, load
  into form). Cipher `SHA-256(secret + randomkey)` → AES-256-CBC/PKCS5, 16-byte UTF-8 IV, Base64 —
  identical in `server/aes.js` and the Java `AesCryptoService`, both pinned to
  `EFZDc/Ok6Ib89heJb1OkHw==` (also produced by `openssl enc`). The Secret Key and IV are never stored
  or put in a URL; the randomkey is saved per row (V8) and shown in the result list, and *Load*
  restores it into the form (which also clears the decrypted column — `setFieldsValue` does not fire
  `onValuesChange`). The randomkey form field is a plain `Input` now, since the table shows it anyway.
  - Verified: typecheck, `antd lint`, `test:server` (30), headless-Chrome CDP drive against the mock
    (IV byte check, encrypt/decrypt, save to 2 servers, decrypt rows, key change clears + per-row
    failure, delete), and the same flow by curl against the Java `dev` profile on real Postgres.
  - **Keys and values is an array** (`Form.List` rows + "Edit as JSON" dialog —
    not a clipboard button, since `navigator.clipboard` needs a secure context and the BFF is HTTP).
    Encrypt/decrypt all use `/aes/{encrypt,decrypt}/batch`; a row failing client validation is
    marked and skipped, the rest go through. Save uses `/aes/records/batch` (all rows × servers, one
    transaction, repeated property key marked client-side first). Decrypt selected sends a per-record
    IV: from the form row with the same property key, or the only row. "Decrypted" sits right after
    "Property key" so the result is never behind the table's horizontal scroll.
  - Verified (multi-row): `tmp/aes-rows-e2e.mjs` (CDP) — JSON typo rejected, mixed per-row keys,
    bad row skipped, 2 values × 2 servers = 4 rows, per-record decrypt, duplicate key marked; and
    `tmp/aes-parity.mjs` gives byte-identical output from the mock and the Java `dev` profile.
  - **Rule change (2026-10-04): Secret Key = randomkey + host + ip, key = SHA-256(Secret Key)** — the
    real config files' rule; there is no Secret Key input any more. The form previews against one
    ticked **preview server** (card header; Load switches it to the record's server); *Save* sends plain
    values and the backend encrypts once per server. Result list shows each record's Secret Key (with
    its randomkey) beside the plaintext for checking against config files. Plain value is required only
    at save (no form rule — it would flag "Required" while decrypting into it). Load reuses a row with
    no values (keeps its IV). Vector `jD7BgEr6wW5uZCYJi4j5Rw==` (r4nd0m / ms1.cn.uat1 / 10.1.1.11 /
    0123456789abcdef / db-p@ss 密码) matches openssl; `tmp/aes-rows-e2e.mjs` checks every derived value
    against node crypto; `tmp/aes-parity.mjs` mock vs Java on Postgres: identical. Records saved under
    the old rule no longer decrypt.
  - **Salt (2026-10-05): key = PBKDF2WithHmacSHA256(Secret Key, UTF-8(salt), 65536, 256)**, replacing
    `SHA-256(Secret Key)`. Salt is **required** (400 naming `salt`; `PBEKeySpec` rejects an empty one)
    and **never stored** — same handling as the IV, including per-record decrypt (salt of the form row
    with the same property key). Each form row is now two lines: IV + salt, then the rest — with **per-field labels** (vertical
    form layout): a shared two-line header put line 2's labels above the IV/salt inputs. IV and salt
    are plain `Input`s (visible, by request), not `Input.Password`. Batch paths
    derive once per (Secret Key, salt) (`KeyCache` / `keyCache()`), since 65 536 iterations cost tens
    of ms. Vector `H24JNkxfMPSBHI3vtO41cQ==` (salt `s4lt 盐`, rest as before) — openssl kdf+enc, node
    and Java agree. Records saved without a salt no longer decrypt.
    - Verified: Java module 86 tests, `test:server` 35, typecheck, and a headless-Chromium drive against
      the mock (missing salt marked Required, encrypt equals an independent node computation, save,
      per-record decrypt, wrong salt → decrypt_failed). The "There may be circular references" console
      warning after a successful *Encrypt all* predates this change (reproduced on the previous commit).
  - **IV and salt are stored per record (V9, 2026-10-06, by request).** Decrypt selected sends just
    `{id}` for records that have them (the record's own win over any supplied); only pre-V9 rows fall
    back to the form row with the same property key. The Secret Key cell lists randomkey / IV / salt;
    Load restores IV and salt into the form. Consequence, stated in the README and V9: **a copy of
    `env_aes_record` decrypts every value in it.** Verified: `tmp/aes-ivsalt-e2e.mjs` (save, clear the
    form to one empty row, decrypt all four records with nothing typed), V9 applied on Postgres.
  - **Filters (2026-10-06):** both lists have an app-system + env-instance (multi) `ScopeFilter`,
    independent of each other. Servers and records are fetched once, unfiltered, and narrowed in the
    browser: a record's env instance only exists on its server's endpoint rows (`envOf`), so the full
    server list is needed anyway. Hidden ticks / hidden selected rows are dropped. The env-instance tag
    now always shows (it was behind the old `showAppSystem` gate, so an app filter hid it). The
    "saved" tags read **all** records — reading the filtered ones let the result list's filter leak
    into the server list. Servers de-duplicated by `serverKey` (3 fields) although `/aes/servers` is
    DISTINCT over 5 (+ envInstance, instance); no such duplicates exist in either dataset today.
    Verified by `tmp/aes-filter-e2e.mjs`.
  - `ServerList` is `memo`'d: unfiltered it is ~717 checkboxes, and re-rendering them per keystroke
    cost 114 ms/char in dev (now 16 ms). Ticking one box still re-renders the group (~200 ms dev,
    all apps listed) — virtualise it if that ever matters.
  - **Host filter + layout (2026-10-08):** the result list's `ScopeFilter` gains a host multi-select
    (searchable; `Scope.hosts`, the server list keeps it empty). Options are the hosts under the
    list's current app-system / env choices, and picks those choices no longer offer are pruned
    (they would keep filtering while invisible). Server list and result list are now **one full row
    each** (were 8/16 columns): server checkboxes flow into an `auto-fill, minmax(440px)` grid, the
    table's Server column is 360 px and its body 600 px high. Verified by `tmp/aes-host-e2e.mjs`
    (24 records → 2 hosts → 4 rows; env change prunes the hidden host) + screenshot.
  - **Result list paged on the backend (2026-10-09, by request):** at most 100 per page (sizes
    20/50/100), filters / sort / paging all server-side via `GET /aes/records/page`, options from
    `GET /aes/records/filters`, "saved" tags from `GET /aes/records/saved-servers` — the page no
    longer downloads every record. Property-key column filter and the Server / Property key /
    Updated sorts are controlled (`filteredValue` / `sortOrder`) and go to the backend. Old
    `GET /aes/records` kept for scripts. Verified: Java 91 tests (4 new), `test:server` 55 (4 new
    route tests on the same fixture), `tmp/aes-paging-e2e.mjs` on the mock with 260 records (pages
    100/100/60, env → host → key narrowing, sort, page size 20, saved tags from the backend), and
    the Java `dev` profile on Postgres (every new route + a 400 for `size=500`).
  - **antd locale was never applied (fixed 2026-10-09):** `antd/locale/en_US` came through Vite's
    pre-bundle as the CJS wrapper, so ConfigProvider got a locale without component keys — Table
    filter buttons blank, antd strings never Chinese. Now `antd/es/locale/*`.
  - Claude-in-Chrome could not screenshot any page in this session (even a JSON URL); headless
    Chrome over CDP (`--remote-debugging-port`) was used instead.
- **i18n** en / zh-CN throughout, including the antd locale bundle; persisted in `localStorage`.
- **Page style setting (2026-11-08):** Pro's `SettingDrawer` (gear handle, right edge) —
  light/dark, theme colour, nav mode, content width, fixed header/sider, split menus, regional
  hide switches, colour weak. State in `src/layoutSettings.tsx` (`env-matrix.layout-settings`),
  read by the root ConfigProvider (algorithm + `colorPrimary`) and spread onto ProLayout. Checked
  in headless Chrome: default/zh, dark + side + purple/en, top + fixed width, and hiding the menu
  survives a reload. No reset button (open item if wanted).
- `antd lint src` → 0 issues. `tsc -b` and `vite build` clean.

## Landmines

Twelve bugs were found and fixed here in browser testing. **Don't reintroduce them:**

1. **Stale-response race** — StrictMode's double mount fires an unfiltered request that can resolve
   *after* a filtered one and overwrite the grid. `pages/Matrix/index.tsx` guards with a request-id
   ref; keep that guard on any new filter-driven fetch.
2. **Per-row modals** — a `ModalForm` with a `trigger` inside a table cell loses its open state when
   the cell re-renders, so the first click does nothing. Use **one page-level controlled modal**.
3. **`scroll={{x:'max-content'}}` + a `fixed:'right'` column** collapses the last scrolling column to
   a few pixels. Use an explicit numeric width.
4. **`sticky` together with `scroll.y`** renders a second, offset header. `scroll.y` alone is enough.

G6-specific, all four from `pages/Topology/TopologyGraph.tsx`:

5. **Stale closures in G6 event handlers** — the canvas is built once and its handlers outlive every
   render, so hover/click callbacks must go through refs. Reading `model` directly froze the first
   render's *empty* model and hovering did nothing at all.
6. **Overlapping renders leave both datasets on the canvas** — `graph.render()` is async, and calling
   `setData` while one is in flight left the previous environment's cards beside the new ones.
   Renders are chained onto a promise ref so only one runs at a time.
7. **`animation: false` is deliberate** — `setElementState` applied during the enter tween froze
   nodes at partial opacity and the graph came up looking permanently dimmed.
8. **Fit-to-view must wait a frame** — on first paint ProCard is still sizing its body, so a fit
   measured then leaves the graph translated half out of view. A `requestAnimationFrame` plus a
   `ResizeObserver` re-fit covers it.

9. **Clearing a G6 state with `[]` does not repaint.** `setElementState(id, [])` writes the empty
   array into G6 5.1.1's data and resolves *successfully*, but the state-stage draw never puts the
   element back to its base style — so once the pointer touched a node and left, the graph stayed
   dimmed and no later hover could highlight anything. Every state map now sets the **same**
   properties in every branch and an explicit `normal` state restores them; nothing is left for G6
   to revert. A corollary: a state may only touch properties whose base value is the same for every
   element, which is why selection is a shadow rather than a thicker border (`lineWidth` and
   `stroke` differ on a conflicting endpoint).
10. **`npm run typecheck` used to check nothing.** The root `tsconfig.json` is solution-style
   (`files: []` + project references) and `tsc --noEmit` does not follow references — it exited 0 on
   a file full of type errors. The script is now `tsc -b --force`; use that, never bare `--noEmit`.
11. **A hidden tab panel is still in the accessibility tree.** The endpoints editor is kept mounted
    behind `display: none` (unmounting would refetch 1200+ rows and discard unsaved edits), which
    left the page exposing two "Save to database" buttons. `inert` on the hidden subtree fixes it.
12. **ProComponents does not read antd's `locale`.** Its built-in strings (form placeholders,
    pagination, column settings) stayed Chinese with the UI in English until `main.tsx` wrapped the
    tree in `ProConfigProvider` with the matching `enUSIntl` / `zhCNIntl`.

Other constraints:

- **Saving writes the whole table** (`deleteMissing: true`), so the page must always load the
  complete, unfiltered set and filter client-side. Do not add server-side filtering to this page.
- **Dependency pins are deliberate** — antd 5 (not 6), the React-19 patch, the `path-to-regexp`
  override, and `react-router-dom` 7.18.1. See `README.md` §9 before changing any of them.
- **`@antv/g6` on its own, not `@ant-design/graphs`** — the React wrapper drags in
  `styled-components@6` and `@antv/graphin`, and this app already carries one React-19 compat patch.
  G6 has no React peer dependency at all.
- **The topology graph runs no G6 layout.** `pages/Topology/buildGraph.ts` positions every node.
  `combo-combined` overlaps the group boxes, and no built-in layout knows the declared ranking.
- **Participant ranks come from the links, not from a constant.** `rankParticipants` is a
  longest-path layering over the stored `source -> target` orientation, ignoring an edge that closes
  a cycle. `direction` never enters the ranking: counting a `BIDIRECTIONAL` link both ways makes
  every such pair a two-cycle.
- **The topology page requires a release and fetches `/releases/{id}/topology` by id alone.**
  Narrowing by country filters the *endpoints*, never the wiring — a connection must not disappear
  because of a country filter.
- **An endpoint is claimed by the first participant whose slice matches, specific before wildcard.**
  A release may declare both `CCS/SG/SIT3` and `CCS/'*'/SIT3`; without the specific-first sort the
  wildcard swallows every region and the specific box renders empty.
- **The app-system box is presentation only, and in the layered view it is per _(app system, layer)_.**
  A topology node is still a slice — CCS can appear twice in one chain — so one box per app system
  across the whole graph would have to stretch over every column in between and overlap them.
- **Combo gutters are measured card to card and must clear the boxes.** `GROUP_GAP` has to fit two
  18px paddings plus the next participant's label; `APP_GROUP_GAP` two more paddings plus the
  cluster's own label. Under those numbers the boxes touch and each label is drawn on its neighbour's
  border. Both are in `pages/Topology/topology.config.ts` with the arithmetic written out.
- **A nested combo must share its parent's `fillOpacity`/`strokeOpacity`.** The hover states set both
  to fixed values, so a box whose base value differs can never be restored (landmine 9). App-system
  boxes are told apart by a solid stroke and a bigger label, not by a different opacity.
- **The cluster layout shelf-packs app systems, and the shelf width counts the gutters.** Measuring
  only the cards makes a sheet of one-participant systems look like almost no area at all, the target
  width comes out narrower than a single row, every cluster lands on its own shelf and fit-to-view
  shrinks a 1300px column of cards to nothing.
- **Layer pins and ordering live on the release** (`env_release_node.layer` / `.sort_order`, added by
  `V5`), not in the browser: a pinned layer is a claim about the estate, so the next person to open
  the release sees the same graph. `layer` is **nullable** — `null` is "derive it from the links" and
  cannot be spelt `0`, which means column 0. A pin replaces that one participant's layer and leaves
  its downstream alone. Only orientation / layout / grouping stay in `localStorage`.
- **Every writer of `PUT /releases/{id}/topology` must resend `layer` and `sortOrder`.** The save
  replaces the release's whole topology, so the configuration page carries both fields through
  untouched (`ParticipantRow`) even though it cannot edit them — omitting them clears the layering.
- **The layer editor stages its edits and saves once.** One request per keystroke would rewrite the
  whole release on every digit, and a rejection would leave half the table applied.
- **The editor's `_key` becomes the payload's `ref`.** A participant added in the browser has no id,
  and the connection rows have to name it before the save assigns one — `toTopologyRequest` is the
  only place that translation happens, and it is the easiest thing here to break.
- `server/mock.json` is **rewritten in place** when the config page saves in mock mode; expect a git
  diff after using the UI that way.
- The mock server ports Java's exact `String.hashCode` so mocked health matches the Spring backend.
  Keep both sides in step when the contract changes.

## Open items

- **Splunk RUM was never sent to a real realm** — no token here. First real run: set `VITE_SPLUNK_RUM_TOKEN` /
  `VITE_SPLUNK_RUM_REALM` in `.env.local`, build, and check the app appears in RUM with its sessions; with a CSP ever
  added to `creed-gateway-proxy`, `connect-src` needs the realm's `rum-ingest` host.

- **CCRG pages (`/ccrg/*`, 2026-11-07) are verified only against a throwaway stub.** They were migrated
  from `ccrg-tool-ui` (Vue) and typecheck/build clean; rendering was checked in headless Chrome against a
  stand-in for :8600, but no cascade was clicked through and the real backend was never reached:
  `creed-resource/ccrg-tool-starter` does not build yet (`${mapstruct.version}` undefined in its pom).
  First real run: check the `path-walk` cascades, the SSE progress (`/api/ccrg/sse/{id}` through the
  Vite proxy) and both report downloads.
- **`creed-gateway-proxy` does not route `/api/ccrg/**`.** It serves the built frontend and sends `/api/**`
  to env-matrix, so in the deployed shape the CCRG pages have no backend until it gets a route that
  strips `/ccrg` and targets ccrg-tool-starter (same rewrite as `vite.config.ts`).

- **The arrows are participant level, by design.** A release declares which slices talk; nothing
  records which *endpoint* calls which, and drawing an endpoint-to-endpoint arrow would assert
  something the data cannot support. If per-endpoint call edges are ever wanted they need their own
  table — `buildGraph` would gain one more edge kind and nothing else here would change.
- **Cross-release occupancy conflicts are not implemented.** Two ACTIVE releases both claiming SIT3
  is a scheduling clash and arguably the strongest argument for this model, but it was deliberately
  left for a later round.
- **A circular layout was tried and dropped.** Nodes are 196px cards, so a ring of one environment's
  forty endpoints is ~3000px across and fit-to-view shrinks the labels out of legibility. It would
  need a second, dot-sized node type to be worth having.

- **`grafana/` contains notes only, not dashboards.** The target layout in `CLAUDE.md` lists a
  `grafana/` directory; since the repo already has a provisioned stack under `monitoring/`, this
  holds a document explaining how the module's metrics reach it. If actual dashboards were wanted,
  they are not built.
- **`npm audit` reports one high** (`GHSA-qwww-vcr4-c8h2`, react-router RSC-mode CSRF). Not reachable
  in a plain `BrowserRouter` SPA and there is no fixed 7.x. Re-check when 7.19+ ships.
- Bundle is ~2.1 MB (650 kB gzipped) in a single chunk — no code splitting. Fine for an internal
  tool; revisit if it is ever exposed more widely.
- No frontend tests. Verification so far has been type-checking, `antd lint`, and manual browser
  testing.
