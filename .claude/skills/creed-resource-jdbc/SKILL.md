---
name: creed-resource-jdbc
description: creed-resource-jdbc — read-only JDBC queries (Spring Boot JdbcClient / NamedParameterJdbcTemplate) whose SQL lives in FreeMarker templates (sql/**/*.ftl) on HTTP 18114 /api/jdbc, PostgreSQL (creed_jdbc) or H2. The locked-down FreeMarker Configuration, the <@where> / <@column> / <@orderBy> directives, the startup lint that refuses ${} interpolation, LIKE escaping, read-only datasource + separate Flyway connection, and the orders/customer demo API. Use when adding or changing a SQL template, a query endpoint, a directive, or this module's datasource / Flyway setup.
---

# creed-resource-jdbc

Plain HTTP **18114**, context path `/api/jdbc`. See [[creed-platform]] for build/run; current state and run recipe in
`creed-resource/creed-resource-jdbc/HANDOFF.md`.

## The one rule

FreeMarker decides the **shape** of the SQL; the JDBC driver binds every **value**.

| Need | Write | Never |
|---|---|---|
| a value | `AND o.status = :status` | `'${status}'` |
| an optional condition | `<#if status??>AND o.status = :status</#if>` inside `<@where>` | `WHERE 1=1` |
| a list | `AND o.id IN (:ids)` (service drops an empty list) | `<#list ids as i>${i}</#list>` |
| a LIKE | service: `SqlLike.contains(text)`; SQL: `LIKE :x ESCAPE '\'` | `'%' \|\| :x \|\| '%'` (wildcards stay live) |
| a column / sort / group by | `<@orderBy of=sort! from={"key": "t.col"} default="key" direction=direction!/>`, `<@column of=… from=…/>` | passing the column name in |

`SqlTemplateLint` (startup + `SqlTemplateLintTest`) fails on `${`, `#{`, `[=` outside `<#-- -->`. There is no escape
hatch on purpose: if a template seems to need one, it needs a whitelist directive instead.

## Adding a query

1. `sql/<area>/<name>.ftl` — a header comment saying which endpoint uses it; shared parts as `_<part>.ftl` +
   `<#include>` (relative path; `/common/...` absolute).
2. A record for the row (columns snake_case → record components camelCase, by `JdbcClient.query(Record.class)`).
3. A method in the area's `*Queries` repository: `templates.render(name, params)` → `jdbc.sql(...).params(...)`.
4. The service builds the map: **only present values** (`??` tests presence), already in SQL form (LIKE pattern,
   LIMIT / OFFSET). `@Transactional(readOnly = true)`.
5. Request DTO record with Bean Validation — sort keys / enums / sizes refused with a 400 before the template.
6. Tests: a rendered-SQL snapshot in `SqlTemplatesTest` (no context, no DB) and the endpoint in an API test on H2.
   SQL must run on PostgreSQL **and** H2 `MODE=PostgreSQL`.

## FreeMarker configuration (why each setting)

Own `Configuration` bean `sqlFreemarker`, not Boot's (which is an MVC view setup): `SpringTemplateLoader` on
`creed.jdbc.sql.location`; `RETHROW_HANDLER` (the debug handlers write error text INTO the output = into the SQL);
`ALLOWS_NOTHING_RESOLVER` + `setAPIBuiltinEnabled(false)` + wrapper `EXPOSE_NOTHING` (a template cannot reach Java:
`"freemarker.template.utility.Execute"?new()` is refused - tested); `localizedLookup=false`; `numberFormat=computer`;
template cache forever unless `template-update-delay` (dev: `0s`, location `file:` source tree).

## Gotchas

- **Writes: audit events only**, through `auditWriteDataSource` (`@Bean(defaultCandidate = false)`, injected by
  `@Qualifier`: a plain second `DataSource` bean would switch off Boot's read-only one). Don't drop `read-only: true` for a
  new write - use that pool.
- Directive args that may be absent need `!` (`of=sort!`), or FreeMarker fails with "undefined" first.
- Whitespace: `SqlTemplates.tidy` strips per-line indentation and blank lines — a multi-line string literal would
  lose its indentation; keep literals on one line.
- Hikari `read-only: true` is only enforced by PostgreSQL inside a transaction; Flyway uses `spring.flyway.url` to get
  a writable connection of its own. Removing `spring.flyway.url` makes migrations fail on a read-only connection.
- `spring.jdbc.template.query-timeout` / `max-rows` apply to `JdbcClient` too (it wraps the auto-configured
  `JdbcTemplate`).
