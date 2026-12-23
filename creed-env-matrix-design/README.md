# Env Matrix Viewer

[简体中文](./README.zh-CN.md)

Environment **host / ip / port** mapping matrix — a viewer and editor for the endpoints of the
`CCS` / `MS` / `AliYunTeir` / `TencentTeir` estate across `SIT` / `UAT` / `NFT` / `PROD`.

The point of the tool is **conflict hunting**: seeing at a glance where two endpoints that should be
distinct resolve to the same address.

| | |
|---|---|
| Frontend | React 19 + TypeScript + Vite 8 + Ant Design 5 / Ant Design Pro components |
| Backend | [`creed-resource-env-matrix`](../creed-resource/creed-resource-env-matrix) (Spring Boot 4.1, PostgreSQL) |
| Mock backend | `server/index.js` — same contract, no database required |
| BFF | `server/bff.js` — serves `dist/`, **owns the Splunk broker** (`server/splunk/`), proxies the rest of `/api` |

---

## 1. Quick start

### Option A — mock backend (no database, no JDK)

```bash
npm install
npm run mock       # terminal 1 — mock API on :3001 (Splunk broker included, always mocked)
npm run dev:mock   # terminal 2 — UI on :5173, both proxy targets pointed at :3001
```

(Plain `npm run dev` would not reach the mock — see *Which backend `npm run dev` actually talks to* below.)

### Option B — real backend (PostgreSQL)

```bash
# 1. create the database once
docker exec creed-artifactory-db createdb -U artifactory env_matrix

# 2. start the backend on :3001 (plain HTTP, Flyway migrates + seeds on first run)
cd .. && mvn -pl creed-resource/creed-resource-env-matrix spring-boot:run \
  -Dspring-boot.run.profiles=dev -Dspring-boot.run.workingDirectory="$PWD"

# 3. start the BFF on :3002 — the Splunk page talks to it (audit in memory; SPLUNK_AUDIT_STORE=pg or mysql to persist)
npm run bff

# 4. start the UI, pointed at :3001
VITE_API_TARGET=http://localhost:3001 npm run dev
```

Open <http://localhost:5173/>.

### Option C — what is deployed: the BFF

```bash
npm run build
cp .env.server.example .env.server.local   # fill in secrets; git-ignored
npm run bff                                # :3002 — dist/ + Splunk broker + /api proxy
```

One process on <http://localhost:3002/>: `/api/env-matrix/splunk/*` is answered by the BFF itself,
every other `/api/*` is proxied to `ENV_MATRIX_API_TARGET` (default `https://localhost:18095`,
certificate not verified unless `ENV_MATRIX_API_INSECURE=false`), anything else is `dist/` with
`index.html` for client routes. The audit is in memory unless `SPLUNK_AUDIT_STORE=pg` or `mysql`;
with either it refuses to start if it cannot reach the database.

**Full build → package → run guide (systemd, Docker, reverse proxy, checklist, troubleshooting): [DEPLOY.md](./DEPLOY.md).**

### Which backend `npm run dev` actually talks to

**The committed `.env` points at the HTTPS profile, not the mock:**

```
VITE_API_TARGET=https://localhost:18095
VITE_SPLUNK_TARGET=http://localhost:3002
```

So a plain `npm run dev` proxies `/api` to `creed-resource-env-matrix` on **:18095** (`primary` /
`secondary` / `cloud`; `secure: false` in `vite.config.ts` is what accepts the Creed-CA certificate).
Options A and B above both answer on **:3001**, so they need the target pointed back at it:

```bash
VITE_API_TARGET=http://localhost:3001 npm run dev
```

Worth knowing before debugging a change that "does not work": with the HTTPS backend running, the UI
comes up fully populated whether or not `npm run mock` is running, so a stale backend build looks
exactly like a broken frontend. A shell-exported `VITE_API_TARGET` wins over `.env`; both are read by
`loadEnv` in `vite.config.ts`.

`/api/env-matrix/splunk` is proxied separately, to `VITE_SPLUNK_TARGET`: the Java service no longer
has those routes. The BFF (`npm run bff`, :3002) or the mock (:3001) answers them — `npm run dev:mock`
sets both targets to the mock.

### Scripts

| Script | What it does |
|---|---|
| `npm run dev` | Vite dev server on `:5173`, proxying `/api` → `VITE_API_TARGET` (`.env`: `https://localhost:18095`) |
| `npm run dev:mock` | `npm run dev` with both `VITE_API_TARGET` and `VITE_SPLUNK_TARGET` at the mock (`:3001`) |
| `npm run mock` | Node mock API on `:3001` (`PORT=… ` to change) |
| `npm run bff` | BFF on `:3002` (`BFF_PORT`); loads `.env.server.local` — every variable is in `.env.server.example` |
| `npm run package:bff` | Copy `dist/` + the BFF into `release/env-matrix-bff/` with only `pg` installed — see [DEPLOY.md](./DEPLOY.md) |
| `npm run test:server` | `node --test` for the Splunk broker (`server/**/*.test.js`) |
| `npm run test:json-schema` | `node --test` for the JSON Schema tool (`src/common/jsonSchema`, `src/pages/JsonSchema`) |
| `npm run test:dep-diff` | `node --test` for the dependency diff (`src/pages/DependencyDiff`) |
| `npm run build` | Type-check and produce `dist/` |
| `npm run typecheck` | Types only |

---

## 2. Data model

One **endpoint** is identified by seven dimensions and maps to one `host` / `ip` / `port`.

| Dimension | Example values |
|---|---|
| App system | `CCS`, `MS`, `AliYunTeir`, `TencentTeir` |
| Tier | `SIT`, `UAT`, `NFT`, `PROD` |
| Env instance | `SIT1`–`SIT2`, `UAT1`–`UAT3`, `NFT1`, `PROD1` |
| Country | `CN`, `SG`, `MY`, `HK`, `GD`, `ID` |
| Service | `MS1`–`MS6`, `CCS1`–`CCS6`, `AliYunTeir1`–`AliYunTeir4`, `TencentTeir1`–`TencentTeir3` |
| Instance | `Green`, `Green2` (Active-Standby) |
| Scheme | `http`, `https` |

`scheme` is **part of the identity**: one service legitimately exposes both an http and an https
endpoint, and those are two rows rather than a duplicate.

Dimension values are stored as plain text, not enums. `GET /api/env-matrix/dimensions` derives the
UI's filter options from the values actually present, so inserting a row with a new country or a
`UAT6` extends the dropdowns with no code change.

---

## 3. Conflicts

A conflict is two endpoints resolving to the same address where they ought to be unique. Two keys
are checked independently:

- **`host:port`** — the obvious clash, two logical endpoints pointing at one listener;
- **`ip:port`** — the clash DNS hides, two hostnames resolving to one address.

### Uniqueness scope

"Where they ought to be unique" is explicit and configurable — `env-matrix.conflict.scope`:

| Scope | Meaning |
|---|---|
| `TIER_ENV` *(default)* | unique within one `tier/envInstance`, e.g. `UAT/UAT1` |
| `TIER` | unique across a whole tier, so `UAT1`…`UAT5` must not overlap |
| `GLOBAL` | unique across the entire estate |

The default deliberately does **not** flag the same address reused in two different environments —
that is what separate environments are for. Endpoints differing only by `scheme` *do* collide: one
port cannot serve both http and https.

Detection runs over the **filtered** set, so the highlighting always explains itself from the rows
currently on screen. Narrowing the filter to one side of a clash makes the conflict disappear.

The seeded dataset contains four deliberate conflicts (see the `note` column) so the conflict panel
is not empty on a fresh database.

---

## 4. Health check

Health is **mocked on the backend** by default (`env-matrix.health.mode=mock`): the state is a pure
function of `host:port` and a rotatable seed, and no network traffic is generated. The matrix
describes environments this process generally cannot reach, so a real probe would report a uniform
wall of `DOWN` and tell you nothing.

Mocked states are **stable across calls** on purpose — a state that re-rolled on every render would
make the matrix flicker. The **Re-check** button rotates the seed, which changes them
deterministically.

Set `env-matrix.health.mode=real` for a plain TCP connect to `ip:port`. That proves something is
listening; it says nothing about whether the service behind the port is healthy. The UI always shows
the active mode so mocked green ticks are never mistaken for a real reachability report.

The mock server ports Java's exact `String.hashCode`, so a given `host:port` reports the **same**
state in both backends at the same seed.

---

## 5. Pages

### Matrix (`/`)

`service` rows × `country` columns. Each cell stacks that intersection's endpoints — typically the
Active-Standby pair times the schemes in use — showing scheme, port, instance and a health dot.

- Filter by any dimension; `scheme` is a three-way All / http / https control.
- Conflicting cells are highlighted with a badge, and the colliding port is red.
- **Conflicting cell** toggle hides every clean row.
- The conflict panel lists each colliding address with the endpoints that claim it.

On load the view defaults to the first environment instance. Unfiltered, every cell would stack the
endpoints of all environments and the grid would be unreadable. The default is a visible, clearable
filter value rather than a hidden query parameter.

### Topology (`/topology`)

The same filtered slice as a graph. One card per endpoint — service name, `ip:port`, instance,
scheme, and a health stripe down the left edge — boxed by participant, and those boxes boxed again
by app system.

Four kinds of line, each toggleable from the toolbar:

| Line | Meaning | Source |
|---|---|---|
| Solid arrow | declared dependency, participant → participant | one `env_release_link` row |
| Grey dashes | two endpoints answer on the same `host` | derived from `/endpoints` |
| Blue dots | two hostnames resolve to the same `ip` | derived from `/endpoints` |
| Red dashes | the same `host:port` or `ip:port` is claimed twice | `/conflicts` |

**Full page** (toolbar, beside *Fit*) lays the graph and its detail panel over the whole window and asks the browser for
full screen; Esc or the same button leaves (an open dialog takes the first Esc).

**The arrows are declared data, not observed.** `env_endpoint` records addresses; no column anywhere
says "A calls B". The wiring lives in its own tables, edited on the **Configuration → Release
topology** tab.

A **release** is a named set of environment slices and the connections between them:

| Table | What it holds |
|---|---|
| `env_release` | name, tier (a label), status (`DRAFT`/`ACTIVE`/`ARCHIVED`) |
| `env_release_node` | a **participant** — `(appSystem, country, envInstance)`, plus where to draw it (`layer`, `sort_order`) |
| `env_release_link` | a connection between two participants, plus `direction` |

**A release is the required scope on this page.** The reason a connection cannot simply name two app
systems is that one app system can appear twice in a single chain:

```
SG CCS SIT3  →  Global-CCS SIT2  →  CN CCS SIT5
```

So a topology node is a *slice*, and a release is what says which slices belong together. That is
also what keeps the other dimensions orthogonal — country, envInstance, service and instance stay
plain data, tied together only by a release.

Each participant collects the endpoints matching its slice; `country = '*'` means "not
country-specific" and matches every region. A participant with no matching endpoints is drawn as a
**dashed placeholder** — that gap between "wired into the topology" and "recorded in the matrix" is
exactly what this viewer is for. Endpoints in view that no participant claims are counted in a
banner rather than drawn.

Narrowing by country or environment instance filters the *endpoints inside the boxes*, never the
wiring — a connection must not vanish because of a country filter.

Column order comes from the connections themselves: `rankParticipants` is a longest-path layering
over the stored `source -> target` orientation, so the flow axis *is* the hierarchy. `direction`
never enters the ranking — counting a two-way link both ways would make every such pair a cycle. Two
layouts: **Layered** and **By app system**, both positioned by `pages/Topology/buildGraph.ts` rather
than by a G6 layout.

#### How the graph is derived from the endpoints

The two halves of this module record two different kinds of fact, and the graph is the join of them.
`env_endpoint` says **where something answers**; nothing in it, and nothing computable from a host or
a port, says that one thing calls another. `env_release_node` / `env_release_link` say **who talks to
whom**, and know nothing about addresses. Neither table has a foreign key to the other, deliberately.

Everything on screen comes from one of the two, or from a rule over one of them:

| On screen | Comes from | Rule |
|---|---|---|
| Endpoint card | one `env_endpoint` row in the filtered set | drawn only if some participant claims it |
| Dashed placeholder | one `env_release_node` row | the participant matched no endpoint |
| Participant box | one `env_release_node` row | always drawn, empty or not |
| Where a box sits | `env_release_node.layer` / `.sort_order` | overrides the derived layer for that participant |
| App-system box | the participant boxes | grouping by `appSystem` — presentation only |
| Solid arrow | one `env_release_link` row | box → box, never card → card |
| Grey dashes | endpoints | same `host`, chained in port order |
| Blue dots | endpoints | same `ip`, different `host`, one card per hostname |
| Red dashes | `GET /conflicts` | the backend decided the collision; the graph only draws it |
| Layer (column / row) | the links | longest path over `source -> target`, see below |
| Endpoint counter, "unclaimed" banner | endpoints | claimed by nobody |

**The claim rule** is the whole join, and it runs one way — endpoints into participants:

```
participant(appSystem, country, envInstance)  ⟕  endpoint(appSystem, country, envInstance)

country = '*' on the participant matches every country
the first matching participant wins, specific slices sorted before wildcards
```

Three consequences worth knowing before reading a graph:

- **An endpoint no participant claims is not on the canvas.** It is counted in a banner instead —
  the release does not cover it, which is a fact about the release, not about the endpoint.
- **A participant nothing matches is still on the canvas**, as a dashed placeholder. That gap between
  "wired into the topology" and "recorded in the matrix" is the thing this viewer exists to surface.
- **The endpoint filters never touch the wiring.** They change which cards sit inside a box; the
  boxes, the arrows and the layering are fetched by release id alone.

**Layering** is derived from the links and nothing else:

```
layer(p) = 0                                   if no declared link points at p
         = max(layer(source)) + 1              over every link source -> p
         (an edge that closes back onto the current path is skipped, so a
          user-declared cycle cannot hang the walk)
```

`direction` is not consulted: it decides arrowheads, and counting a `BIDIRECTIONAL` link both ways
would make every such pair a two-cycle with no defined layering.

A participant may then be **pinned**: `env_release_node.layer` replaces that participant's number and
leaves everything downstream where the links put it. `null` — the state every participant starts in —
means "derive it", and cannot be spelt `0`, which means "column 0". `sort_order` does the same for
position along the other axis, with app systems moving as blocks (a cluster takes the lowest sort
order of its members). Both are edited from the graph's **Layers & order** dialog.

Nothing here runs the other way. Adding an endpoint never creates a participant or an arrow; adding a
link never creates an endpoint. Whatever the graph shows about who calls whom was typed by somebody
on the **Configuration → Release topology** tab.

#### Reading controls

| Control | What it does | Stored |
|---|---|---|
| **Layered / By app system** | hierarchy along one axis, or one block per app system | this browser |
| **→ ← ↓ ↑** | which way the layered hierarchy runs; layer 0 sits at the tail of the arrow | this browser |
| **Group by app system** | draw (and pack together) a box around every participant of one app system | this browser |
| **Layers & order** | pin a participant to a layer, or reorder app systems along the cross axis | the release |

The split is between how someone reads a picture and what the picture says. Orientation and the
app-system boxes are reading habits, kept in `localStorage` so they survive picking another release.
A pinned layer is a claim about the estate — "this slice is a step of its own, whatever the links
imply" — so it belongs to the release, in `env_release_node.layer` / `.sort_order`, where the next
person to open it sees the same graph.

**Layers & order** stages its edits and writes them with one **Save**; the graph does not move until
that lands. The write is the same authoritative `PUT /releases/{id}/topology` the configuration page
uses, so it resends the release's whole topology with only those two fields changed. Clearing a cell
(`auto`) hands that participant back to the derived layering, and **Reset all** hands back the whole
release — both still need saving.

Because an app system can legitimately appear in several layers, the app-system box in the layered
view is per *(app system, layer)*: `SG CCS SIT3` in column 0 and `CN CCS SIT5` in column 2 are two
boxes, not one box stretched across everything between them.

### Configuration (`/config`)

Two tabs.

**Endpoints** — the full endpoint table with add / edit / copy / delete, then **Save to database**.
A row's **Copy** opens the add dialog pre-filled with that row; nothing is added until you confirm.
The copy cannot be confirmed while its **host + IP** matches a row already in the table — change one
of the two. That check belongs to the copy dialog only: the save still enforces the seven-dimension
identity, and add/edit are unaffected, because one service's http and https listeners legitimately
share a host + IP.

Saving writes the **whole table**: rows removed in the UI are deleted in the database. The page
therefore always loads the complete, unfiltered set and narrows client-side — sending a filtered
subset would delete everything the filter hid. Rows that did not actually change are neither counted
nor written, so a one-field edit reports "1 updated", not "1235 updated".

Validation failures come back as `422` with per-row issues and **nothing is written** — the whole
save is one transaction.

**Release topology** — a release list on the left, the selected release's participants and
connections on the right, one save. Saving is authoritative for that release only: rows removed here
are deleted, and other releases are never touched.

Participants are edited with free-text fields (a slice with no endpoints yet is legal and shows as a
placeholder); connections pick both ends from the release's own participants, so a participant has
to exist before it can be connected. `layer` and `sort_order` are not editable here — a layer only
means something next to the boxes around it, so it is set on the graph — but they travel with every
row this page saves, because the save is authoritative and a payload that omitted them would clear
the layering somebody arranged. A participant added but not yet saved is still selectable —
the editor sends it as a `ref` that the save resolves to the new row's id. Declaring both `A → B`
and `B → A` is rejected; that is what `BIDIRECTIONAL` is for.

### Splunk session (`/splunk`)

A credential broker: the shared Splunk account lives with the **Node BFF** (`server/bff.js`, code in
`server/splunk/`), and a user gets a working Splunk Web session without ever seeing the password.
It used to live in `creed-resource-env-matrix`; the Java service no longer has these routes.

1. **One-time code.** Standard TOTP (RFC 6238, HMAC-SHA1, 6 digits, 30-second step, one step of
   drift accepted either side). The left card counts down on the **server's** clock and, because
   `ENV_MATRIX_TOTP_EXPOSE_CODE` is on, shows the current code on rotation — anyone who can open
   this page can therefore pass the check. Turn it off to make the code come from an authenticator
   app enrolled with `ENV_MATRIX_TOTP_SECRET` instead. A code is accepted **once**; five wrong codes
   from one address within a minute answer `429` for a minute.
2. **Splunk login.** The **login target** dropdown lists the Splunk instances the BFF is configured
   for (`SPLUNK_TARGETS=SIT,UAT` with `SPLUNK_TARGET_<ID>_LOGIN_URL` / `_USERNAME` / `_PASSWORD`;
   without it, one `default` target from `SPLUNK_LOGIN_URL` / `SPLUNK_USERNAME` / `SPLUNK_PASSWORD`).
   Picking one shows its login URL and its username **with the first three characters masked**
   (`admin` → `***in`) and switches the account the BFF logs in with. The password never leaves the
   server, and the page shows neither the password nor the session / script cookie names (the target's
   names are still sent with the request; the audit detail is shown with the username masked and
   the cookie names dropped). The choice is remembered
   per browser. A target with a missing URL, username or password is marked and cannot be submitted.
   Checked **before** the code: an unknown target is a `400` and an unconfigured one a `503`, and in
   both cases the code is not used up. Once the code is accepted the BFF `GET`s the login page for its
   `cval` cookie, then `POST`s `username=…&password=…&cval=…` as a form to the target's login URL
   **without following redirects** (the cookie is on the 303), and reads `splunkd_8000` from
   `Set-Cookie`. **Splunk's TLS certificate is not verified by default** (`SPLUNK_TLS_INSECURE=true`:
   neither the chain nor the hostname); set it to `false`, plus `SPLUNK_CA_FILE` for a private CA,
   to verify.
3. **Script.** The value comes back as a script to paste into the Splunk tab's devtools console:
   `document.cookie = "splunkd_8089=<value>; path=/; Secure; SameSite=Lax";` The name read and the
   name written are separate settings (`SPLUNK_SESSION_COOKIE` / `SPLUNK_SCRIPT_COOKIE_NAME`), each
   overridable per target (`SPLUNK_TARGET_<ID>_…`) and editable on the page for one login.
   **Tunnel:** a target with `SPLUNK_TARGET_<ID>_TUNNEL=<server-host>:3000` gets a *Via tunnel* switch —
   the BFF then opens its socket to the tunnel while the request still addresses the login URL's host
   (`Host` header and TLS SNI), like curl `--connect-to`.
4. **Audit.** Every code check and every Splunk call is an audit row —
   outcome, reason, client address, `X-Forwarded-For`, user agent, time steps, Splunk status,
   duration. The two rows of one request share a correlation id. The cookie is **never** stored —
   only the first 16 hex characters of its SHA-256, enough to match a session in Splunk's own logs.
   The audit is mandatory: if a row cannot be written the request fails rather than issue an
   unrecorded session. **Where it goes is `SPLUNK_AUDIT_STORE`:** `memory` (default — newest 500
   rows, gone on restart), `pg` (`splunk_broker.splunk_audit` in PostgreSQL) or `mysql` (`splunk_audit`
   in the database named by `SPLUNK_DB_URL`, MySQL 8 / MariaDB 10.5+); both read `SPLUNK_DB_*`.

**Secrets** come from environment variables, or from `NAME_FILE` (a file holding the value — Docker /
Kubernetes secrets, a Vault agent sink) for `ENV_MATRIX_TOTP_SECRET`, `SPLUNK_PASSWORD` and
`SPLUNK_DB_PASSWORD`. `npm run bff` also loads `.env.server.local`; `.env.server.example` lists every
variable.

**The real call is behind a switch.** `SPLUNK_ENABLED` defaults to `false`: the client returns a
fabricated `mock-…` value and sends nothing. The node mock always fabricates and keeps its audit in
memory. The page labels a mock value as such.

**Why its own schema** (pg only). The audit table is `splunk_broker.splunk_audit`, not `public.splunk_audit`:
the latter is Flyway V6 of the Java module, which cannot be deleted from it, and creating it from
Node first would make V6 fail on a fresh database. On its first start the BFF copies any rows already
in `public.splunk_audit` across once and leaves that table alone — drop it by hand when done with it.

A code is spent the moment it is verified, so after a replay or a Splunk failure the page clears the
input and says to wait for the next code.

**Served by `creed-gateway-proxy`** (API: `creed-gateway-proxy/docs/splunk-api.md`), the page also:
- shows the selected target's own block windows (`targets[].block`; daily windows and date ranges such
  as `2026-11-16 20:00:00 - 2026-11-20 00:00:00`), tags currently unavailable targets in the dropdown,
  and puts the date on "available again at" when that is not today;
- when a target is outside its allowed windows (`reason = not_available`), says so and when it opens —
  **never the allowed windows themselves**. They are changed only through the token-guarded admin API;
  the page has no entry point for it;
- shows "Your machine" under the target: the IP the server sees and its reverse-DNS name; the audit
  table's Client column shows the host name too.

The Node BFF and the mock send none of these fields; the page then behaves as before.

### AES encryption (`/aes`)

Encrypts or decrypts configuration values and keeps the ciphertext **per server**, so a real config
file can be checked against what it should contain. Layout follows
`creed-resource-env-matrix/docs/design.png`: keys and values on top, the server list bottom-left,
the saved results bottom-right.

**The cipher** — the real config files' rule, the same in the Java service (`AesCryptoService`) and
the node mock (`server/aes.js`), pinned by one shared test vector that `openssl kdf PBKDF2` +
`openssl enc` reproduce:

```
Secret Key = randomkey + host + ip                          plain concatenation, no separator
key        = PBKDF2WithHmacSHA256( UTF-8(Secret Key),
                                   UTF-8(salt), 65536, 256 ) 32 bytes -> AES-256
iv         = UTF-8(Initialization Vector)                   exactly 16 bytes
ciphertext = Base64( AES/CBC/PKCS5Padding(key, iv, UTF-8(plain value)) )
```

- **The Secret Key is not an input.** It is derived per server, so **the same value has a different
  ciphertext on every server**. Plain concatenation means `("ab", "c…")` and `("a", "bc…")` as
  (randomkey, host) give the same key.
- **The IV is counted in UTF-8 bytes**, not characters: the field shows `n / 16`, and a Chinese
  character counts as 3.
- **The salt is required** (any non-empty text, used as UTF-8 bytes); a missing one is a 400 naming
  `salt`, like a bad IV.
- **What is stored:** the ciphertext, the randomkey, **the IV and the salt**, per record (V9, by
  request), so the result list decrypts a record with nothing typed in. Neither is logged or put in a
  URL. Note what that means: the Secret Key is built from stored or public data (randomkey, host, ip)
  and the IV and salt are stored too, so **a copy of `env_aes_record` — or any backup of it — decrypts
  every value in it**. Treat the table as holding the plaintexts. Records saved before V9 have no IV
  or salt; decrypting them takes the ones in the form.
- CBC has no integrity check: a wrong key is almost always reported (bad padding, or output that is
  not UTF-8), but rarely decrypts to short garbage instead.

**Keys and values is an array** of rows. Each row takes two lines: **IV and salt** on the first;
randomkey, a read-only **Secret Key (preview)**, property key, plain value and an encrypted value
**preview** on the second. Every field carries its own label, and the IV and salt are shown in clear
(not masked) so they can be compared with the configuration being checked. Add, duplicate and remove
rows, or use *Edit as JSON*:

```json
[
  { "iv": "0123456789abcdef", "salt": "s4lt", "randomKey": "r4nd0m",
    "propertyKey": "db.password", "plainValue": "db-p@ss", "encryptedValue": "" }
]
```

The dialog replaces or appends rows; an unknown field name is rejected rather than silently dropped,
and an old `secretKey` field is rejected with a note that it is now derived. At most 200 rows.

**Flow.**
1. Tick servers in the **server list** — every distinct `host:ip` in the configuration, each tagged
   with its env instance (and app system when the list spans several), narrowed by an **app-system**
   and an **env-instance** filter (several env instances at once). Ticks on servers a filter hides
   are dropped, so a hidden server is never saved to.
2. The **preview server** (card header; the first ticked one unless you pick another) is what the
   form previews against: the Secret Key column shows its `randomkey + host + ip`, and *Encrypt all*
   / *Decrypt all* use it. Rows with an unusable IV or no salt are marked and skipped; the rest go
   through.
3. *Save to selected servers* sends the **plain values**; the backend encrypts every row once per
   ticked server — each with that server's Secret Key — and stores the results in one transaction.
   Saving the same property for a server again replaces its value; the same property key on two rows
   is rejected. A server that already holds any property key in the form is tagged *saved*.

The **result list** has its own app-system and env-instance filters (independent of the server
list's; a record's env instance is its server's in the configuration, and selected rows a filter
hides are deselected) and shows each record's **Secret Key** (with its randomkey underneath) next to the
decrypted value — the two things a check against the real config file compares; the IV and salt
are listed under it too. *Decrypt selected* needs no input: each record decrypts with its own Secret
Key, IV and salt. Only records saved before V9 (no IV/salt) take them from the form row with **the same
property key** (with a single form row, that row's). Results are per row. *Load* puts a record —
randomkey, IV and salt included — into the row with its property key (else into a row with no values
yet; else a new row) and makes its server the preview server; *Delete* removes rows.

Records saved under the earlier rules (`SHA-256(Secret Key + randomkey)` with a typed Secret Key, and
`SHA-256(randomkey + host + ip)` without a salt) do not decrypt under this one.

---

### Veracode analysis (`/veracode`)

Backed by a **different service**, `creed-resource/creed-resource-veracode` (plain HTTP :18097, no
database), reached through Vite's `/api/veracode` proxy entry (`VITE_VERACODE_TARGET`). There is no
node mock for it: the Java module mocks Jira in-process and bundles a sample Veracode XML, so run it for this page.

- **Upload a report**: drop the **Detailed Report (XML)** downloaded from the Veracode platform; only its SCA
  (software composition analysis) section is read — one record per vulnerability of every vulnerable component.
  The component shows as "library version", the title is the vulnerability summary's first sentence, an advisory
  without a CVE (`SRCCLR-SID-…`) is titled by its id. Mitigated vulnerabilities are skipped with a notice.
  Limit 50 MB. In mock mode, *Sample report* analyses the bundled one.
- **Affects version**: Jira's Affects Version defaults to the report root's `version` (scan / build name); when
  that is not a release number, enter *Affects version* before uploading.
- **Analyse** looks every finding up in Jira by **CVE (or advisory id) + affects version**, matching issue titles
  loosely. Each row shows *In Jira* with key, status, priority and assignee, or *Missing*. A version the Jira
  project does not have is tagged *Version not in Jira*: nothing is searched for it and it cannot be created.
- **Jira token**: issues are created with your own access token (*Jira token*, with *Test connection*).
- **Create** per row, *Create selected* or *Create all missing*; the title is `<Veracode app> <component> <CVE>`.
  The backend re-reads the upload and re-checks Jira first, so a second click answers "already in Jira" instead
  of filing a duplicate. *Create missing Jira issues automatically* does it as part of the analysis (with a confirm).
- The backend keeps the parsed report in memory for 2 h; create / export / *Re-check Jira* work on that upload,
  and after a restart it has to be uploaded again.
- **Filters**: Jira status / priority / assignee / affects version; the search box fuzzy-matches CVE, title,
  component, Jira key and Jira title.
- **SCA statistics** under the reports table, one row per report (a *Total* row with several): third-party
  components, vulnerable components, policy violation (+ how many components violate it), blacklisted components,
  vulnerabilities, the count per severity (Very High … Informational), max CVSS, mitigated (skipped). Counted as
  the report lists them — one CVE listed twice for a jar counts twice here and once in the findings table. A count
  the report does not state shows "—", not 0.
- **SAST** (static-analysis flaws) — the **SAST tab** (`?tab=sast`) next to the SCA one, same upload and token:
  - **Jira**: open flaws (not fixed, not mitigated) are grouped by **CWE + flaw category** (`categoryname`) across files,
    lines and applications — one Jira issue each, summary `{project} - CWE-89 - {category}`, **found and created by that
    summary** (no version in the search). Its own project, issue type and labels: `veracode.jira.sast` in
    `application.yml` (`IDB VERACODE STSA`); the tab has its own affects-version choice (required when the issue type
    requires it) and field bar. Labels as for SCA: a created issue carries the label of every application with
    open flaws in it; an existing issue lacking an application's label shows *Label missing* and gets it with
    **Sync label & description** / **Sync all** (orange) instead of a second issue: the label is added and the
    description rewritten for the applications the issue now covers (the *Jira summary* blocks, flaws, sources); an
    application not in this analysis keeps its blocks, rows and source line. On the SCA tab the same button
    is **Add label & finding**: the label, and the description rewritten as one *Veracode SCA finding* table per
    application: this analysis' applications get new tables, others (filed from an earlier analysis) keep theirs; any
    other text in it goes. On both tabs a finding that already has issues and
    shows no create / label button gets a red **Re-create**, whatever the issues' status: a dialog lists them with their
    status and asks the user to make sure it is a regression, not a duplicate; one row at a time, never in bulk. Rows expand to the flaws (application, file:line, module). A SAST project Jira refuses
    is reported in the tab; SCA keeps working.
- **Country** (a multi-select under *Jira settings*): only issues (SCA and SAST) whose Country is one of those chosen are looked up
  (JQL `cf[<id>] in (...)`); none = any. The options are the create screen's Country field (backend
  `veracode.jira.country-field`); without that field the select is disabled and says so. A created issue takes its Country from the
  field bar, not from here.
- **Auto-create** asks first when ticked: the next analysis files an issue for every missing finding in one go. While on,
  an orange tag says so.
- **Report templates** (menu *Report templates*, `/veracode-templates`): upload the company's Excel template (`.xlsx`
  or macro-enabled `.xlsm` - the export keeps the macros and the extension), click cells and bind them to SCA / SAST
  fields, SCA / SAST statistics (one row per report, as the page's statistics tables) or summary values (a row made a
  data row repeats once per item at export), save, then *Export with template* on the Veracode page - the main export:
  a large gradient button joined to an arrow button, one gradient running across both (antd's *Gradient Button* demo,
  `Space.Compact`), first in the findings card's toolbar; the gradient one exports with the template used last (named
  on it), the arrow picks a template (the backend
  writes JXLS markup and fills it; unbound sheets stay as uploaded).
  When a finding (or SAST issue) matched more than one Jira issue, the export first asks which one each such row
  shows (*Choose one Jira issue per row*: rows that matched the same issues share one choice; preselected with the last
  choice for this upload, else the oldest issue that is not closed) - a row never gets all of them. Jira cells hold the
  issue key (ID), not its link.
  A vertical table - one value per cell next to a label merged across rows (e.g. `数量` down A2:A5 beside Very High /
  High / Medium / Low) - cannot be a data row (the page disables it there and says why): bind its cells to the summary
  fields *SCA statistics, all reports: …* / *SAST statistics, all reports: …* - each report's statistics added up
  (Highest CVSS: the highest). *SCA Very High* etc. count the analysis' findings instead.
- **The Jira version to create under** is the first field of the *Jira fields* bar (required), apart from the lookup's
  *Jira versions*, which are optional and may name several or none. One lookup version is carried over.
- **The findings card's toolbar** sits under its title, not in it: row one the exports (template, Excel, Confluence)
  on the left and the create / label buttons on the right, row two the status / application / search filters.
- **Token dialogs** (Jira / Confluence): a *No token yet?* box says where to create one and links to that page in a new
  tab; create it there, come back and paste.
- **Cards**: the three cards on top cast a shadow on hover; *Reports* folds and unfolds. Those three and the SCA *Findings* and SAST Jira table cards carry a beam of light running along their border (Border Beam: the theme's primary colour into purple, staggered per card; off when the system asks for reduced motion).
- **Guided tour**: the first visit to the Veracode page plays a tour (report source → Jira token → lookup conditions → create fields); the first analysis plays a second one over the results (summary → export with template → create / label → filters → SAST). Each plays once per browser (localStorage); *Guide* at the top right replays them.
- **Token file**: *Token file* → *Save tokens to a file* at the top right downloads the Jira and Confluence sign-ins (deployment, e-mail, token, issue type) as a JSON file - the user chooses *Encrypt with a password* (recommended, the default; the password entered twice) - encrypted in the browser with AES-256-GCM under a PBKDF2-SHA256 key - or *Do not encrypt*, plain text with a warning. After the browser data is cleared, *Import token file* (also offered in the "set up a Jira token" alert) restores and tests both. The file never reaches the server; encryption needs HTTPS or localhost.
  - *SAST statistics* under the SCA ones: rating, score, the report's stated total / not-mitigated counts, then
    flaws listed / open / mitigated / fixed / open affecting policy, and open flaws per severity (*Total* row with
    several reports).
  - Below the Jira table, the *SAST flaws* card lists every flaw: open flaws by default (Open / All / Mitigated / Fixed), filters for severity
    and application, search over CWE, file, category and issue ID; CWE links to MITRE, the file shows `name:line`
    with the full path in its tooltip. *Mitigated* = an accepted mitigation, *Fixed* = `remediation_status="Fixed"`.
- **Export to Confluence** (shown when Confluence is configured): a new child page under the page you name (id or
  link), in its space, with your Confluence token — laid out as `sample/confluence-template.png`: *SCA Issues
  Summary* (SCA findings and open SAST flaws per severity), *SCA Issues* (Jira, Jira summary, severity, Veracode
  application(s), Jira status, empty Remarks — one row per Jira issue: repositories sharing it are listed one per line) and *SAST Issues* (one row per CWE + category, with its flaw count).
  Title `{project} - {version} - Reports (SAST,SCA) - {yyyy-MM-dd HH-mm-ss}`: project and version default to the
  reports' application and version and can be changed in the dialog. Jira is read fresh, as for the Excel export.
  The report file(s) analysed (as uploaded, or as taken from Confluence) are attached to the new page and linked from
  its last line, *Veracode report(s)*.
- **Export Excel** downloads a fresh analysis (sheets *Findings*, *SCA summary* — the same statistics —,
  *SAST flaws* — with each flaw's Jira issue —, *SAST summary* and *Source*).
- **Application aliases** (2026-11-10; since 2026-11-13 edited on the report-templates page's *Application aliases* tab and
  kept in the database - the backend's `veracode.applications` is retired): an `app_name` under an alias and a repository
  link (`GBT-T1-Creed-CCS` → `Creed-CCS`, `https://…/browse`). Tables on the page, the Jira description (*Veracode
  application*) and the Confluence export (*Repository*) show the name, linked; it is also the application's Jira label
  (replacing the `application-label` regex). Without an entry the `app_name` itself is used.
- **Confluence report page**: with `veracode.confluence.parent-page-id` configured (`CREED_CONFLUENCE_PARENT_PAGE`)
  the source tab lists that page's child pages once (newest edit first); typing in the select filters them by title in
  the browser. Picking one fills the page id; *List attachments* then works as before. Listing shows a full-screen
  spinner.
- **Confluence attachments** are listed newest first, at most 50 by default (50 / 100 / 200 / all), filtered by default
  to names with a report date `dd_MMM_yyyy` (`09_Nov_2026`) and to `.zip` — the page usually holds PDFs of the same
  scans. Both filters can be turned off. When the page keeps every run (`03_Nov_2026`, `09_Nov_2026`, …) a *report
  date* dropdown lists the dates found in the names (newest first, with counts) and preselects the newest after
  listing; *Any date* goes back to "has a date". A *keyword* box filters the listed attachments in the browser (no
  new query): every space-separated word must occur, any case, in the name, media type or uploader.
- **While an upload (or a Confluence download) is processed** the page is covered by a full-screen spinner: upload
  percentage first, then "parsing and looking up in Jira".
- **Source of a created issue**: an uploaded file is attached to the Jira issue itself, and the description's
  *Source* line says so; a report downloaded from Confluence is linked there by its attachment URL instead,
  followed by the page holding it (`on page [title|url]`).
- **SAST Jira summary column** shows the issue per application (display only — the issue is still found and filed by
  its summary, in the cell tooltip): `Creed-CCS: IDB VERACODE STSA - CRLF Injection` / `CWE 117 <CWE name>` /
  `CWE 117 (Flaw IDs: 257, 258)`; the *Open flaws* column is merged into it. The Confluence export's SAST *Details*
  is the same, and both of its tables are sorted by repository. A created SAST issue's description starts with the
  same three lines per application (its summary stays one line: it is what the issue is found by).

### Migration sync risk (`/migration-risk`)

Backed by another **separate service**, `creed-resource/creed-resource-migration-risk` (plain HTTP :18098;
PostgreSQL, MySQL or H2 for saved runs), through Vite's `/api/migration-risk` proxy entry
(`VITE_MIGRATION_RISK_TARGET`). No node mock: the Java module generates **demo repositories** at startup.

The situation it serves: repo2 is a migration of repo1 (Boot 4 / Jackson 3 / Camel 4), and another team keeps
committing to repo1. Give it repo1 and repo2 (paths on the backend host under `migration-risk.allowed-roots`, or
https git URLs from `remotes.allowed-hosts`), each with a branch, and optionally **repo2B** when the migration split
repo1 in two. There is **no baseline**: repo1 HEAD is compared with repo2 (repo2A + repo2B as one code base) directly.

One RefactoringMiner run repo1 → repo2 finds what repo2 moved, renamed or split; Java classes are compared member by
member (formatting, Javadoc and imports do not count), config key by key across all properties / yml files, `pom.xml`
dependency by dependency, Camel XML routes by route id across all route files (step by step — `from`, `to`,
`filter` ...; a route moved to another file is still found), Velocity templates through a drafted FreeMarker
conversion, every other file line by line. The result is one row per differing **file**:

| Risk | Category | Meaning |
|---|---|---|
| High | Missing in repo2 / Split in repo2 | repo1 has it, repo2 has it nowhere / only extracted or split |
| High | Config differs / Dependencies differ | a key with another value (or none) in repo2; the poms differ |
| Medium | Content differs | both have the method / fields / class, with different content |
| Medium | Moved / renamed | repo2 has it under another name or place, and it differs |
| Medium | Migrated API used | repo1-only lines use Jackson 2, `javax.*`, Boot 3 classes ... (only next to another difference) |
| Medium | Template converted / Other file differs | `.vm` vs repo2's `.ftl`; any other file, with the line diff |
| Low | Only in repo2 / Same in repo2 / Config in sync | repo2's own additions; moved but identical; renamed key, same value |

Without a baseline a difference does not say who made it — the migration's rewrite and the other team's new code
both read as *Content differs*; the diff shows which. *Details* read like `git diff repo1 repo2`: red `-` is repo1's
line, green `+` repo2's. Runs saved before the change still open, with their old categories.

**Folders, releases, review, diff.** *Plain folders* mode takes repo1 / repo2 / repo2B directories, no git (files as on
disk; `target`, `build`, `node_modules`, `.idea` ... skipped). With a **release** name the result is saved: each file
gets a review — *safe*, *needs attention* (with a note), *synced* — singly or for selected rows; re-running a release
keeps unchanged verdicts, marks NEW / CHANGED / SAME, sets *synced* automatically where repo2 already matches, and the
*Resolved* tab lists what disappeared. One button, **repo1 vs repo2**, opens the backend's side-by-side diff
(RefactoringMiner's Monaco viewer): repo1 left, repo2 right.

**Progress for large projects.** *Analyse* runs as a backend job followed over Server-Sent Events: stages open →
compare → export → RefactoringMiner → Java → other files → save, with a progress bar and *Cancel*. The RefactoringMiner
run reports nothing until it ends — without a baseline it covers every differing Java file, minutes on a big project.

### CCRG comparator (`/ccrg/*`)

The old Vue app `ccrg-tool-ui` (Element Plus), migrated page for page onto this shell. Its backend is
**`creed-resource/ccrg-tool-starter`** (plain HTTP :8600), reached through Vite's `/api/ccrg` proxy entry
(`VITE_CCRG_TARGET`), which strips `/ccrg` again — the backend serves `/api/admin`, `/api/prompt`,
`/api/system/...`, names the catch-all `/api` entry would otherwise send to env-matrix. Every answer is the
`R<T>` envelope `{code, data, msg}`; success is `code = 0`.

The prefix itself is `VITE_CCRG_API_BASE` in `.env` (default `/api/ccrg`): `src/api/ccrg.ts` calls it and
the dev proxy registers the same value and rewrites it to `/api`, so changing it in `.env` moves both
(restart `npm run dev` — Vite reads `.env` at startup). In a deployed build the value is baked in at
`npm run build`; whatever serves the page must route that prefix to ccrg-tool-starter.

| Page | Route | What it does |
|---|---|---|
| Pull config | `/ccrg/install` | Installed releases as one tree per project; install project → release → build from Artifactory; uninstall a row, a project, or the selection |
| GenReport | `/ccrg/report` | Compare two releases of one project / country / app, publish xlsx or HTML to Confluence (progress over SSE; *Generate HTML report* then shows the page link in a popup, as on Crossover); *Download HTML (zip)* downloads the same combinations instead (`POST /api/prompt/generative/download`, nothing published); list, open, delete the generated pages |
| Batch export | `/ccrg/batch` | Combinations of two sources of the **same** project → one xlsx / HTML download |
| Crossover | `/ccrg/crossover` | The same form with no cross-source restrictions: each source picks **its own** project, release folder, country and app (SG vs CN on one release works) — nothing is copied or locked between sources. *Generate HTML report* publishes a Confluence page like GenReport (`POST /api/prompt/generative/crossover`, listed on `/ccrg/report`; each side's own country / app / environment shown when they differ); *Download HTML (zip)* keeps the old download |
| Generate YAML | `/ccrg/yaml` | One or more sources (Batch export's source shape, or copied from it) → their effective configuration merged top to bottom into one `.yml` — a key several sources set takes the lowest source's value, and every such disagreement is listed — shown and downloadable (`POST /api/prompt/generate-yaml/merge`; one source: `/generate-yaml`) |
| ShortcutGO | `/ccrg/shortcut` | project → branch → release → Artifactory builds; GO copies the name and opens the build |
| Secure management | `/ccrg/secure` | Decrypt a value with its hex symmetric key |
| Dict management | `/ccrg/dict` | The config-folder tree the cascades walk: CRUD, copy, JSON export / import, `data.sql` dump |

- **Batch vs Crossover** is one component (`pages/Ccrg/Comparison`, `mode`); `model.ts` documents the
  difference. Within a combination, a country / app picked while both sources sit on the same release is
  copied to the other source and locked.
- **Generate YAML** renders the *effective* view: one value per key, the highest-precedence property source
  wins, placeholders resolved; keys sorted. Sources loaded through a `classpath:` location are dropped — that
  classpath is ccrg-tool's own, not the inspected app's. Values with an unresolved `${...}` are listed above the
  text. The `.yml` loads back in Spring to exactly the same properties (`PropertySourcesTranslateUtilTest`).
- Saved forms ("Save configuration") are per page in `localStorage` (`ccrg.batch`, `ccrg.crossover`,
  `ccrg.prompt`, `ccrg.shortcut`, `ccrg.yaml`). The old pages shared one key between Batch and Crossover.
- "Create from template" is the form as JSON — copy out to share, paste in to replace.
- Left as in the old UI: *Merge Confluence pages* is disabled. Made to work: *Reload release folder*
  (was a no-op), Pull config's search (client-side, was a stub), the Confluence "view" link
  (`VITE_CCRG_CONFLUENCE_BASE`; the old URL was two hosts pasted together). The guideline banner shows only
  when `VITE_CCRG_GUIDELINE_URL` is set. Dropped: Batch's unreachable zip-upload dialog.

### JSON Schema tool (`/json-schema`)

A development aid. Three tabs; everything except the last step runs in the browser, and **the backend is the only
judge** of validity (`POST /api/env-matrix/json-schema/validate`, networknt `json-schema-validator` 3.x).

| Tab | Input → output | Library |
|---|---|---|
| OpenAPI → Schema & sample | an `openapi.yaml` (YAML or JSON, opened or pasted) → pick a request body, a response (per status and content type) or a component schema → a standalone JSON Schema + a sample JSON | `yaml`, own converter (`openapi.ts`), `openapi-sampler` |
| JSON → Schema | a JSON sample → an inferred 2020-12 schema (optionally: a top-level array = several samples merged) | `genson-js` |
| Validate | schema + JSON → valid, or a table of errors (JSON Pointer, keyword, message, schema location); clicking a row selects the spot in the editor | backend |

Both generator tabs have a **Target version** dropdown (draft-04 / 06 / 07, 2019-09, 2020-12; default: as
generated). Changing it converts keyword by keyword — `definitions` ↔ `$defs`, boolean ↔ numeric
`exclusiveMinimum`, tuple `items` ↔ `prefixItems`, `dependencies` ↔ `dependentRequired` / `dependentSchemas`,
`id` ↔ `$id`, `const` ↔ `enum`, keywords beside `$ref` (ignored up to draft-07, applied from 2019-09) — not just
`$schema`. Up is lossless; down drops what the older version cannot express (`unevaluatedProperties`,
`if`/`then`/`else` before draft-07, `contains` / `propertyNames` before draft-06 …) and lists every such loss, with its
location, above the schema. The sample is always drawn from the schema as generated (it does not depend on the version).
Verified against the backend: every body of the example document, in all five versions, gives the same verdict for a
correct and a broken sample.

The first two tabs hand their output to the third ("Validate the sample with this schema"). Editors are Monaco,
bundled (no CDN) and loaded only with this page; their contents survive a reload (sessionStorage).

**Common parts (JSON → Schema tab).** Messages of one platform share an envelope (`serviceRequestHeader.requesterContext`,
`serviceRequestBody.profile.customerInfo`) and differ in the rest (`serviceRequestBody.data`). Instead of repeating the
envelope in every schema, the generator can refer to it. A *part* is an object whose fields are all plain values
(≥ 2 fields); with "outer objects" on (always, for base.json), the objects directly under the root are parts too. Sources:
- **Common JSON** — paste the envelope. Two ways to use it:
  - *Into this schema's `$defs`*: its parts become `$defs` entries of the generated schema.
  - *Into a separate base.json*: it becomes a second document, `base.json`, shown under the schema, and the schema becomes
    `{ "$schema", "$id": "https://schema.example.com/message.json", "allOf": [ { "$ref": "common/base.json#/$defs/Envelope" }, { "properties": <what the message adds>, "required": [...] } ] }`
    with no `$defs` of its own. **`$id` and the path are placeholders** — edit them to where the files will live in
    production; base.json's own `$id` is the path resolved against the schema's `$id`. Nothing is fetched from or stored
    on the backend.
- **Detected candidates** — with "Top-level array = several samples" on, same-named objects with similar fields (Jaccard ≥ 0.6)
  in ≥ 2 messages are listed to tick.
A message node with more than the part becomes `allOf: [{$ref}, <extra properties>]` (extras at any depth are kept, inside
array elements too); a node with a shared key of another type, or lacking a field the part requires, is left inline with a
warning (a `$ref` would reject the sample it came from). Parts of the same name from different sources get distinct
`$defs` names (`CustomerInfo2`). A part inferred from one sample has every field `required` — edit it.

"Validate the JSON with this schema" sends base.json along (`resources: { <its $id>: <text> }` on `POST /validate`),
so the `$ref` resolves; the validate tab lists the documents sent and can stop sending them.

**Field rules (JSON → Schema tab).** `required` only checks that a key is present — `"channelId": ""` passes. With
"Required strings may not be empty" (on by default) every required string gets `minLength: 1`; "Not blank either" uses
`pattern: "\\S"` instead (rejects `"  "`). **Optional fields that are present may be empty.** Whether a field is required
cannot be read from a sample, so the "Field rules" table lists every field (path, type) with Required / Not empty /
Nullable checkboxes, starting from the inferred values; changes are kept per path (sessionStorage) and survive editing
the sample. "Paste field list" takes lines copied from a spec (`path<Tab>Y`, also `,` / `;`, `M`/`O`, `必填`/`可选`;
`a.b`, `list[].x`, `$.a.b`, `/a/b`). The rules apply to the common JSON too, before its parts are cut out, so the
constraints land in `$defs` / base.json as well. Detected candidates are not affected (they are merged from several samples).

**Details worth knowing.** A field the sample only shows as `null` gets a type picker in the field table (it stays
nullable). Detected candidates are cut from the rule-applied message schema, so their `$defs` keep `minLength`; a node
whose constraints (`minLength`, `pattern`, `enum` …) differ from the common part's is kept inline with a warning. With
"Top-level array = several samples", "Validate" checks **each sample on its own** (the schema describes one message) and
lists them `#1 ✓ #2 ✗ 3`. With a target version other than 2020-12, **base.json is converted too** and the schema's
`$ref` follows (`#/definitions/…` up to draft-07). A bad `$id` / path is reported at the inputs; a common JSON that shares
no top-level key with the sample says so. The validate tab's "Referenced documents" panel shows the documents sent with
the schema, editable (IRI and content), and can add or remove them. Switches and choices on the tab survive a reload.

**Shared code** lives in `src/common/jsonSchema/` and is used by every generator and by validation: the dialect list
and `$schema` URIs (also the API's `defaultDialect` type), JSON Pointer parsing / resolving, the one walker over every
subschema position of all five drafts, and the version converter. Pure TypeScript — `npm run test:json-schema` runs it
and the page's generators under plain node.

**How an OpenAPI schema becomes a JSON Schema** (`src/pages/JsonSchema/openapi.ts`):
- The body's schema is the root; every `components/schemas` entry it reaches is copied under `$defs`
  (`definitions` for draft-04) and the refs rewritten. Refs stay refs, so recursive models work. Refs to
  `requestBodies` / `responses` / path items are followed when listing the bodies.
- **3.1** schemas are JSON Schema 2020-12 and are copied as they are; a 3.1 document still written the 3.0 way
  (boolean `exclusiveMinimum`, `nullable`) gets a warning.
- **3.0** schemas are a draft-04 dialect, so they are converted and labelled **draft-04** (not 2020-12 — that would
  change what `exclusiveMinimum: true` means): `nullable` → a `"null"` type (and `null` in `enum`), `example` →
  `examples`, `discriminator` / `xml` / `externalDocs` / `deprecated` dropped, OpenAPI-only formats (`int32`, `byte`,
  …) dropped. Swagger 2.0 is refused with a message.
- **Direction**: in a request, `readOnly` properties are removed from `properties` *and* `required`; in a response,
  `writeOnly` ones. Done here, not by the validator: its readOnly mode only flags presence, leaves `required`
  alone and does not exist before draft-07. A component schema can be converted for either direction or both.
- Samples come from the generated schema (`example` / `default` / `enum` first, then type defaults), skipping the
  hidden direction; "required properties only" is `skipNonRequired`.

**Validation** (backend): the dialect comes from `$schema`, else the page's "Dialect without `$schema`" (default
2020-12). "Assert format" is on by default — since 2019-09 `format` is otherwise an annotation and a wrong date
passes. JSON that is not JSON is an invalid verdict with a line and column (a duplicate key counts). A schema that
cannot be used — not JSON, a `$ref` that does not resolve *anywhere in it* (checked up front, not only where the
instance goes), an unknown `$schema` — is a 422 shown above the editors. No `$ref` to another document is ever
fetched, over the network or off the classpath. The mock answers `501`: validation needs the Java backend.

### Dependency diff (`/dependency-diff`)

Resolved Maven dependencies of a project before and after an upgrade (JDK 11 branch vs JDK 21 branch), side by
side. Purely in the browser: no backend, the files are never uploaded.

1. One report per side with `.support/legacy-upgrade/dep-report.sh` (repo root) — `mvn dependency:list` turned into
   JSON (`format: creed-dep-report`, `version: 1`). It reads what Maven **resolved** (BOMs, mediation, exclusions),
   so a BOM bump that moves twenty transitive jars shows up here and nowhere in a pom diff. The old branch usually
   needs its own JDK: `--java-home tools/jdk/jdk-11`. Options in the script's header (`--scope`, `--pl`, `--phase
   compile` when sibling modules are not installed, `--mvn-arg`).
2. Drop the two files on the *Before* / *After* cards (kept in `localStorage`; ⇄ swaps them).
3. The table puts the old coordinate + version on the left and the new on the right, one row per
   `groupId:artifactId[:classifier]`:

| Status | Meaning |
|---|---|
| Suspected rename | removed on the left and added on the right, and the two look like one library: javax → jakarta, a moved group (`org.apache.camel` → `org.apache.camel.springboot`), a glued version (`camel-http4` → `camel-http`, `httpclient` → `httpclient5`), or a known rename (`mysql-connector-java` → `mysql-connector-j`, Boot 4's `starter-web` → `starter-webmvc`, …). Score = weighted token similarity of artifactId (70 %) and groupId (30 %), threshold 60 %; pairs taken best first, each side once |
| Downgraded / Upgraded / Changed | same coordinate, other version(s); *changed* = same highest version but another set (two versions in two modules) |
| Removed / Added | no counterpart |
| Unchanged | same versions |

The part of a suspected pair that differs is drawn in the warning colour. **Resolved** marks a row reviewed;
**Not a match** splits a suspected pair into a removed and an added library (the left one may then pair with its
next candidate). Both marks are stored per pair of reports — project name + label of each side, so re-running the
script after another fix keeps them. *Export result* downloads the whole comparison with the marks
(`format: creed-dep-diff`). The logic is `src/pages/DependencyDiff/diff.ts`, tested by `npm run test:dep-diff`.

## 6. API

Base path `/api/env-matrix`. Filters are repeated query parameters —
`?tier=UAT&tier=SIT&scheme=https` — optional, and ANDed across dimensions.

| Method | Path | Purpose |
|---|---|---|
| `GET` | `/ping` | Liveness + active health-probe mode |
| `GET` | `/dimensions` | Distinct values per dimension, for the filter dropdowns |
| `GET` | `/endpoints` | Flat list (filterable) |
| `GET` | `/endpoints/{id}` | One endpoint |
| `POST` | `/endpoints` | Create → `201`, `409` on duplicate identity |
| `PUT` | `/endpoints/{id}` | Update |
| `DELETE` | `/endpoints/{id}` | Delete → `204` |
| `PUT` | `/endpoints` | Batch save the whole table → `200`, or `422` with issues |
| `GET` | `/releases` | Releases; `?tier=` and `?status=` scope them |
| `GET` | `/releases/{id}` | One release |
| `POST` | `/releases` | Create → `201`, `409` on a duplicate name |
| `PUT` | `/releases/{id}` | Update |
| `DELETE` | `/releases/{id}` | Delete → `204`, taking its participants and connections |
| `GET` | `/releases/{id}/topology` | `{release, nodes[], links[]}` — the graph's data source |
| `PUT` | `/releases/{id}/topology` | Replace one release's topology → `200`, or `422` with issues |
| `GET` | `/matrix` | `service × country` grid + conflicts |
| `GET` | `/conflicts` | Conflict groups only |
| `GET` | `/health` | Per-endpoint states + summary + probe mode |
| `POST` | `/health/recheck` | Re-run the probe (rotates the mock seed) |
| `GET` | `/splunk/totp` | TOTP period/digits/drift + server time, Splunk mode — **`/splunk/*` is served by the BFF / mock, not the Java service** |
| `GET` | `/splunk/totp/current` | Current code (only with `expose-current-code`; else `404`) |
| `POST` | `/splunk/session` | `{code, target?}` → cookie script (`target` = a login target id, the default when omitted); `400` unknown target, `401` bad/replayed code, `429` locked out, `502` Splunk failed, `503` not configured |
| `GET` | `/splunk/audit` | Audit rows, newest first (`?limit=`, default 50) |
| `GET` | `/aes/servers` | Distinct `(appSystem, host, ip)` from the endpoints; `?appSystem=` narrows |
| `POST` | `/aes/encrypt` | `{iv, randomKey, host, ip, plainValue}` → `{encryptedValue}`; Secret Key = randomKey + host + ip; `400` naming `iv` if not 16 bytes |
| `POST` | `/aes/decrypt` | `{iv, randomKey, host, ip, encryptedValue}` → `{plainValue}`; `422 decrypt_failed` |
| `POST` | `/aes/encrypt/batch` | `{items: [{iv, randomKey, host, ip, value}]}` → per-row `{index, value \| error, field, message}` |
| `POST` | `/aes/decrypt/batch` | Same shape, `value` = ciphertext; per-row results, `no-store` |
| `GET` | `/aes/records` | Saved ciphertexts with derived `secretKey`; `?appSystem=`, `?propertyKey=` |
| `POST` | `/aes/records` | `{propertyKey, plainValue, iv, randomKey?, note?, servers[]}` → encrypted per server, upserted |
| `POST` | `/aes/records/batch` | `{items: [{propertyKey, plainValue, iv, randomKey?, note?}], servers[]}` → every item encrypted for every server, one transaction; repeated property key or bad IV → `400` |
| `PUT` | `/aes/records/{id}` | Update → `409 duplicate_aes_record` if the identity collides |
| `DELETE` | `/aes/records?ids=…` | Delete several → `204`; unknown ids ignored |
| `POST` | `/aes/records/decrypt` | `{items: [{id, iv}]}` (Secret Key from the record) → per-row `{id, plainValue \| error, message}` |
| `POST` | `/json-schema/validate` | `{schema, json, formatAssertions?, defaultDialect?}` (both as text) → `200 {valid, dialect, formatAssertions, errors[]}`; `422 invalid_schema`; `400` too large / unknown dialect; mock: `501` |

Errors use one envelope: `{error, message, fields?, time}`.

Recording a conflict is **allowed** — discovering and documenting a clash is the point of the tool,
so conflicts are reported, never rejected. Only duplicate *identities* are rejected (`409`).

---

## 7. Layout

```
.
├── src/
│   ├── api/            # typed client + DTOs mirroring the backend
│   ├── components/     # FilterBar, health tag/dot
│   ├── hooks/          # useDimensions
│   ├── locales/        # en-US / zh-CN + provider
│   └── pages/
│       ├── Matrix/     # matrix view (/)
│       ├── Topology/   # topology graph (/topology)
│       │                # buildGraph.ts is pure: endpoints + conflicts + links -> nodes/edges
│       ├── Config/     # CRUD editor (/config)
│       └── Aes/        # AES encryption (/aes)
├── server/
│   ├── index.js        # mock API — same contract, no dependencies
│   ├── aes.js          # mock's /aes/* routes + the shared cipher (pinned vector in aes.test.js)
│   ├── mock.json       # mock data source, rewritten on save
│   ├── bff.js          # deployable server: dist/ + Splunk broker + /api proxy
│   └── splunk/         # the Splunk broker (TOTP, login client, pg/memory audit), shared by both
└── vite.config.ts      # /api/env-matrix/splunk → VITE_SPLUNK_TARGET, /api → VITE_API_TARGET
```

`server/mock.json` is committed on purpose: it is the mock API's source of truth. The mock server
rewrites it in place when the config page saves, so expect a diff after using the UI in mock mode.

---

## 8. i18n

English and 简体中文, switched from the header. The choice persists in `localStorage`; the initial
language follows the browser. antd's own locale bundle is switched at the same time, so built-in
strings (pagination, empty states) follow too.

`zh-CN.ts` is typed as `Record<keyof typeof enUS, string>` — a missing translation is a compile
error, not a silent fallback. **When you change UI copy, update both files.**

---

## 8a. Page style setting

Ant Design Pro's settings drawer — the gear handle on the right edge of every page:

- **Page style**: light or dark (the dark one switches antd's algorithm for the whole app, not
  just the menu).
- **Theme colour**, **navigation mode** (side / top / mix), content width, fixed header, fixed
  sidebar, split menus (mix only).
- **Regional settings**: hide the header, footer, menu or menu header.
- **Colour weak** mode.

The default is Pro's own: mix layout, light, `#1677FF`. Choices persist in `localStorage`
(`env-matrix.layout-settings`), never in the URL — the drawer's default of writing every setting
into the query string is turned off. The drawer's labels follow the language toggle. It has no
"reset" button: clear that key to get the defaults back.

---

## 9. Notes on dependencies

- **antd 5, not 6.** `@ant-design/pro-components@2.8.10` declares `antd: ^4.24.15 || ^5.11.2` and
  does not support antd 6. The antd-6-compatible Pro release (`3.1.14-5`) is still a pre-release.
- **`@ant-design/v5-patch-for-react-19`** is required and imported first in `main.tsx`: antd 5
  targets React 16–18, and without the shim it logs a compatibility warning and Modal/message
  misbehave on React 19.
- **`path-to-regexp` override.** `@ant-design/pro-layout` pins it to exactly `8.2.0`, which carries
  two high-severity ReDoS advisories; the `overrides` entry moves it to the fixed `8.4.2` without
  downgrading Pro.
- **`npm run typecheck` runs `tsc -b`, not `tsc --noEmit`.** The root `tsconfig.json` is
  solution-style, and `--noEmit` does not follow project references — it exits 0 on a codebase full
  of type errors.
- **`@antv/g6` alone, not `@ant-design/graphs`.** The React wrapper pulls in `styled-components@6`
  and `@antv/graphin` to save a thin `Graph` wrapper; this app already carries one React-19 compat
  shim and does not need another moving part. G6 itself declares no React peer dependency.
- **JSON Schema page: `yaml`, `openapi-sampler`, `genson-js`, `jsonc-parser`, `monaco-editor` + `@monaco-editor/react`.**
  Not `@openapi-contrib/openapi-schema-to-json-schema`: its runtime dependencies include `yargs`, `@types/node` and
  `openapi-typescript`, and the 3.0 → draft-04 rules are a few dozen lines (`openapi.ts`). Monaco is imported from
  `monaco-editor/editor/editor.api` + the JSON / YAML registrations (not the main entry, which carries every
  language) and handed to the React wrapper with `loader.config({ monaco })` — the wrapper's default fetches the
  editor from a CDN. The page is `lazy()`-loaded so the ~2.8 MB editor chunk stays off every other page.
- **`react-router-dom` 7.18.1** still trips `GHSA-qwww-vcr4-c8h2` (RSC-mode CSRF) in `npm audit`.
  This is a plain `BrowserRouter` SPA with no RSC mode and no server actions, so the path is not
  reachable, and there is no fixed 7.x yet. Do **not** downgrade: 7.11.0 and earlier carry 14
  advisories that 7.18.0 fixed.
- **`@splunk/otel-web` 3.2.0** (Splunk RUM, `src/rum.ts`) is loaded with a dynamic `import()` only when RUM is
  configured, so it is its own ~140 KB (gzip) chunk that a build without RUM never fetches (not even preloaded).

## 10. Splunk RUM (real user monitoring)

`src/rum.ts` starts the Splunk RUM browser SDK (Splunk Observability Cloud): page loads, route changes, Web Vitals,
every fetch / XHR and JS errors of real browsers, as OpenTelemetry spans. **Off unless configured**: without a token
and a realm (or beacon), nothing is loaded.

The values are **build-time** (Vite inlines `import.meta.env`): set them before `npm run dev` / `npm run build`, in
`.env.local` (git-ignored) or the shell — never in the committed `.env`.

| Variable | Default | Meaning |
|---|---|---|
| `VITE_SPLUNK_RUM_TOKEN` | — | RUM access token. Ingest-only and publicly visible by design (it ships in the bundle): **never** an API / org token |
| `VITE_SPLUNK_RUM_REALM` | — | Observability realm (`us0`, `eu0`, `jp0`…) |
| `VITE_SPLUNK_RUM_BEACON` | — | Explicit beacon URL instead of the realm's (a collector); an `http://` one is allowed |
| `VITE_SPLUNK_RUM_APP` | `creed-env-matrix-design` | `app` in Splunk |
| `VITE_SPLUNK_RUM_ENV` | the Vite mode | `environment` in Splunk |
| `VITE_SPLUNK_RUM_DEBUG` | — | `true` = the SDK's debug log in the console |

`app.version` is `package.json`'s version (`__APP_VERSION__`, defined in `vite.config.ts`).

- **Started before the first render** (`await startRum()` in `main.tsx`), so the pages' first API calls are traced;
  a failure only logs a warning — monitoring never takes the app down.
- **Query strings and fragments are stripped** from `http.url` / `http.target` / `location.href` before export: a
  filter value or an id in a URL is the user's data, not a metric.
- **Front end ↔ back end**: the SDK adds `traceparent` to same-origin `/api` calls, so the backend's trace continues
  the browser's — one trace id from the click to the database.
- **`sid` = the RUM session**: the SDK keeps its session in the cookie `_splunk_rum_sid` (`path=/`, readable by JS,
  sent with every same-origin call). When a journey starts (e.g. the Veracode page's Jira connection test),
  `creed-tracker` takes that session's id as the new `sid`, so `sid=<id>` in the server logs finds the same user's
  session in Splunk RUM (`splunk.rumSessionId`). Without the cookie it falls back to a random id. Keep the SDK's
  default `persistence: 'cookie'` — with `'localStorage'` the server never sees it.
- No CSP is set by `creed-gateway-proxy` today; if one is added, `connect-src` must allow
  `https://rum-ingest.<realm>.observability.splunkcloud.com`.
- Session Replay is a separate package (`@splunk/otel-web-session-recorder`) and is **not** included.
