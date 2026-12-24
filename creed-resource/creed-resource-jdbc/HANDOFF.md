# creed-resource-jdbc — handoff

**Purpose** Read-only queries over plain JDBC (`JdbcClient` / `NamedParameterJdbcTemplate`), the SQL kept in
FreeMarker templates under `src/main/resources/sql/`. FreeMarker decides the statement's **shape** (which conditions,
which joins, which sort column); every **value** is a bind parameter `:name`. MyBatis' dynamic SQL, without MyBatis.
**Skill** `creed-resource-jdbc` · shared: `creed-platform`

## Run

```bash
docker exec creed-artifactory-db createdb -U artifactory creed_jdbc      # once
mvn -pl creed-resource/creed-resource-jdbc spring-boot:run -Dspring-boot.run.workingDirectory="$PWD" \
    -Dspring-boot.run.profiles=dev        # or h2,dev without Docker
```

HTTP `18114`, context path `/api/jdbc`. Requests: `.support/http-client/creed-resource-jdbc.http`. Profile `dev` reads
the templates from the source tree and re-checks them on every render (edit a `.ftl`, send again), and logs each
rendered statement at DEBUG. Profile `h2`: in-memory H2 in PostgreSQL mode, same Flyway scripts.

## Current state

- **Audit events** (2026-12-24, the only writes; asked for by creed-simple-metrics, which has no database): `POST
  /audit-events` (batch ≤ 500, a known `eventId` is skipped), `GET /audit-events/pending?limit=`, `POST
  /audit-events/sent`. `V3__audit_event.sql`, `sql/audit/*.ftl`, `AuditEvents`. Writes go through their own pool,
  `auditWriteDataSource` (`creed.jdbc.audit.db-user` / `db-password`, default = `spring.datasource`'s); every query keeps
  the read-only one. Tests: `AuditEventApiTest`; run on PostgreSQL too.
- **API**: `GET /orders` (status, customer, ids, from, to, minAmount, sort, direction, page, size — all optional,
  validated in `OrderSearchRequest`; 400 problem+json names the parameter), `GET /orders/{id}` (404),
  `GET /reports/order-stats?groupBy=STATUS|TIER&from&to&excludeCancelled`.
- **Templates** (`sql/`): `order/_filter.ftl` (FROM + `<@where>`, included by `order/search` and `order/count` so both
  filter the same way), `order/by-id`, `report/order-stats`, `common/page.ftl` (`LIMIT :limit OFFSET :offset`).
- **Engine** (`sql/`, `config/SqlTemplateConfiguration`): its own FreeMarker `Configuration` (not Boot's MVC one) via
  `SpringTemplateLoader` (`creed.jdbc.sql.location`); no `?new` / `?api`, object wrapper exposes no methods, errors
  rethrown; cached forever unless `creed.jdbc.sql.template-update-delay`. Directives: `<@where>` (adds WHERE, drops
  the first AND/OR), `<@column of from default>` and `<@orderBy … direction>` (key → the template's own identifier;
  an unknown key is an error, not a fallback). `SqlTemplates.render(name, params)` → `RenderedSql`; `SqlLike` escapes
  `%` `_` `\` for `LIKE … ESCAPE '\'`.
- **`SqlTemplateLint`**: `${…}`, `#{…}`, `[=…]` outside comments fail **startup** (and `SqlTemplateLintTest`).
- **Read-only**: Hikari `read-only: true`, services `@Transactional(readOnly = true)` (PostgreSQL: `BEGIN READ ONLY`);
  Flyway writes through its own DataSource (`spring.flyway.url`). `spring.jdbc.template` query-timeout 10s,
  max-rows 1000.
- **Data**: Flyway `V1__orders_schema.sql` (customer, orders), `V2__orders_seed.sql` (10 customers, 40 orders,
  10 per status; customers 9 / 10 named with `%` and `_`). Runs on PostgreSQL and H2.
- **Tests** (22, no Docker): `SqlTemplatesTest` (9: rendered SQL snapshots, whitelist / direction refusals, `?new`
  blocked, LIKE escaping), `SqlTemplateLintTest` (4), `OrderApiTest` (9: MockMvc → H2 with the real migrations).
- Verified by hand on PostgreSQL (`creed_jdbc`): every request of the `.http` file, and the `dev` hot reload.

## Landmines

- **Never `${…}` in a template** — the value would be pasted into the SQL. Values: `:name`. Identifiers: a
  `<@column>` / `<@orderBy>` whitelist written in the template. The lint is the guard; don't weaken its pattern.
- **`IN (:ids)` with an empty list is a syntax error** — the service only puts a non-empty list in the map.
- **Optional parameters in a directive need `!`**: `of=sort!`. Without it an absent `sort` is a FreeMarker "undefined"
  error before the directive runs.
- **Hikari `read-only` alone is not enforced by PostgreSQL in autocommit** (pgjdbc's `readOnlyMode=transaction`):
  the read-only transaction is what makes it real; for production use a database user with `SELECT` only.
- **Not `spring-boot-starter-freemarker`**: it would set FreeMarker up as an MVC view engine. Plain `freemarker` +
  `spring-context-support` (for `SpringTemplateLoader`).
- Every mapped column must match `[table.]column` — the whitelist refuses anything else even from the template author.

## Open

- **The audit API has no authentication** (nor has the rest of the module): anyone who reaches the port can read, add and
  mark events. Restrict it (NetworkPolicy) or add a token before production.
- `audit_event` grows by a row per API request: no retention job yet.
- A SELECT-only PostgreSQL role (`CREATE ROLE creed_jdbc_reader … GRANT SELECT`) and a separate Flyway user.
- No actuator / creed-common-metrics yet (no OTel, no `/actuator`).
