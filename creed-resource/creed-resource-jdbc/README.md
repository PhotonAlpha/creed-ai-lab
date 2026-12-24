# creed-resource-jdbc

用纯 JDBC 做只读查询（Spring `JdbcClient`；唯一的写入是审计事件 `/audit-events`，走单独的可写连接池），**SQL 写在 FreeMarker 模板里**（`src/main/resources/sql/**/*.ftl`）。
FreeMarker 只决定 SQL 的**结构**：加哪些条件、关联哪张表、按哪一列排序；所有的**值**都写成命名参数 `:name`，
交给 JDBC 驱动绑定。思路和 MyBatis 的动态 SQL 一样，只是不引入 ORM。

```
GET /api/jdbc/orders?status=PAID&customer=100%25&sort=amount
   │  OrderSearchRequest（Bean Validation：枚举、白名单、上限，不合法直接 400）
   ▼
OrderQueryService     只把请求里有的值放进 Map（LIKE 模式已转义，分页换算成 limit / offset）
   ▼
SqlTemplates.render("order/search", params)
   │  FreeMarker：<#if status??> 决定加不加条件，<@where> / <@orderBy> 输出结构
   ▼
RenderedSql(sql = "... WHERE o.status = :status AND LOWER(c.name) LIKE LOWER(:customerLike) ESCAPE '\' ...",
            params = 同一个 Map)
   ▼
JdbcClient.sql(sql).params(params).query(OrderRow.class)   →  PostgreSQL / H2
```

运行状态、已知问题和待办见 [`HANDOFF.md`](HANDOFF.md)；改模块前先加载 skill `creed-resource-jdbc`。

## 1. 运行

```bash
docker exec creed-artifactory-db createdb -U artifactory creed_jdbc      # 只需一次
# 仓库根目录
mvn -pl creed-resource/creed-resource-jdbc spring-boot:run -Dspring-boot.run.workingDirectory="$PWD" \
    -Dspring-boot.run.profiles=dev
```

| profile | 作用 |
|---|---|
| （默认） | PostgreSQL `creed_jdbc`，模板从 classpath 读取，解析一次后一直缓存 |
| `h2` | 内存 H2（PostgreSQL 模式），不需要 Docker，执行同样的 Flyway 脚本 |
| `dev` | 模板直接从源码目录读取，每次渲染都检查是否修改：**改了 `.ftl` 再发一次请求就生效，不用重启**；DEBUG 日志输出每条渲染后的 SQL |

HTTP `18114`，context path `/api/jdbc`。示例请求：`.support/http-client/creed-resource-jdbc.http`。

| 环境变量 | 默认值 |
|---|---|
| `CREED_JDBC_PORT` | `18114` |
| `CREED_JDBC_DB_URL` / `_USER` / `_PASSWORD` | `jdbc:postgresql://127.0.0.1:5432/creed_jdbc` / `artifactory` / `artifactory_pw` |
| `CREED_JDBC_QUERY_TIMEOUT` | `10s` |
| `CREED_JDBC_SQL_LOG` | `INFO`（`DEBUG`：SQL + 参数名；`TRACE`：再加上参数值） |

## 2. 接口

| 接口 | 参数 | 模板 |
|---|---|---|
| `GET /orders` | `status`（NEW/PAID/SHIPPED/CANCELLED）、`customer`（客户名的一部分，不区分大小写）、`ids`（`1,2,3`）、`from` / `to`（ISO-8601 带时区，含 / 不含）、`minAmount`、`sort`（`id` / `created` / `amount`）、`direction`（`asc` / `desc`）、`page`、`size`（≤ 200）。全部可选 | `order/count` + `order/search` |
| `GET /orders/{id}` | — ；不存在返回 404 | `order/by-id` |
| `GET /reports/order-stats` | `groupBy`（`STATUS` / `TIER`）、`from`、`to`、`excludeCancelled` | `report/order-stats` |

参数不合法时返回 400 `application/problem+json`，并指出是哪个参数：

```json
{ "title": "Bad Request", "status": 400, "detail": "Invalid query parameters: sort",
  "errors": { "sort": "must match \"id|created|amount\"" } }
```

示例数据（Flyway `V2__orders_seed.sql`）：10 个客户、40 个订单，每种状态各 10 个。第 9、10 个客户名字里分别带 `%` 和 `_`，
用来验证 LIKE 转义。

## 3. 模板怎么写

### 3.1 唯一的硬规则：值用 `:name` 绑定，绝不插值

| 需要 | 这样写 | 不要这样写 |
|---|---|---|
| 一个值 | `AND o.status = :status` | `'${status}'`（SQL 注入；而且每个值都是一条新语句，执行计划无法复用） |
| 可选条件 | `<#if status??>AND o.status = :status</#if>`，放在 `<@where>` 里 | `WHERE 1=1` |
| 列表 | `AND o.id IN (:ids)`，由 `NamedParameterJdbcTemplate` 展开成 `:ids_1, :ids_2 …` | `<#list ids as i>${i}</#list>` |
| LIKE | service 里调用 `SqlLike.contains(text)`，SQL 写 `LIKE :x ESCAPE '\'` | `'%' \|\| :x \|\| '%'`（用户输入里的 `%` `_` 仍会被当作通配符） |
| 列名、排序、分组 | `<@orderBy>` / `<@column>`，列名写在模板自己的白名单里 | 把列名作为参数传进来 |

**`SqlTemplateLint` 负责把关**：模板里（注释 `<#-- -->` 以外）只要出现 `${`、`#{` 或 `[=`，**应用就无法启动**，
`SqlTemplateLintTest` 也会失败。这条规则没有例外：如果某个模板看起来非得插值不可，说明它需要的是一个白名单指令。

### 3.2 数据模型就是参数

传给 `render(name, params)` 的同一个 Map，既是 FreeMarker 的数据模型，也是绑定参数：

- `<#if status??>`：用它判断要不要加这个条件。值为 `null` 等同于没有这个参数；
- `:status`：渲染后原样留在 SQL 里，执行时由驱动绑定；
- Map 里有、但 SQL 里没用到的参数，`NamedParameterJdbcTemplate` 会直接忽略。

所以 service **只放请求里实际有的值**，并且提前转换成 SQL 需要的形式：LIKE 模式、`limit` / `offset`、去掉空列表。

### 3.3 指令

| 指令 | 示例 | 输出 |
|---|---|---|
| `<@where>…</@where>` | 包住若干 `<#if>AND …</#if>` | 有条件时输出 `WHERE …`，并去掉第一个条件前面的 `AND` / `OR`；没有条件时什么都不输出 |
| `<@column of=… from={…} default=…/>` | `<@column of=groupBy from={"STATUS": "o.status", "TIER": "c.tier"}/>` | `o.status` |
| `<@orderBy of=… from={…} default=… direction=…/>` | `<@orderBy of=sort! from={"amount": "o.amount"} default="amount" direction=direction!/>` | `o.amount DESC` |

`of` 是请求传进来的**键**，真正输出的列名来自模板里写的映射：
- 键不在映射里 → **报错**，不会退回默认值。这样写错了能立刻发现，而不是悄悄按别的列排序；
- 映射的值只能是 `列` 或 `表.列`，即使是模板作者写的，有空格、引号、括号也会被拒绝；
- `direction` 只接受 `asc` / `desc`，不区分大小写，默认 `ASC`；
- 可能不存在的参数要加 `!`（`of=sort!`），否则 FreeMarker 会先报 "undefined"，指令根本执行不到。

### 3.4 复用片段

`order/_filter.ftl`（FROM + `<@where>`）同时被 `order/search.ftl` 和 `order/count.ftl` `<#include>`，所以分页查询和总数
**一定使用同一套过滤条件**。相对路径按当前模板所在目录解析，`/common/page.ftl` 从模板根目录解析。

```sql
<#-- order/search.ftl -->
SELECT o.id, o.customer_id, c.name AS customer_name, o.status, o.amount, o.created_at
<#include "_filter.ftl">
ORDER BY <@orderBy of=sort! from={"id": "o.id", "created": "o.created_at", "amount": "o.amount"} default="created" direction=direction!/>, o.id
<#include "/common/page.ftl">
```

`ORDER BY` 最后再加 `o.id`：排序列的值相同时，分页结果仍然稳定。

## 4. 模板引擎的配置

`config/SqlTemplateConfiguration` 自己创建一个 FreeMarker `Configuration`（bean `sqlFreemarker`）。**没有使用
`spring-boot-starter-freemarker`**：那个 starter 会把 FreeMarker 配置成 MVC 视图引擎（`templates/` 目录、ViewResolver），
和这里的用途不同。依赖只有 `org.freemarker:freemarker`（版本由 Boot BOM 管理）和 `spring-context-support`
（提供 `SpringTemplateLoader`）。

模板本身就是一段带着数据库凭据运行的代码，所以配置是收紧过的：

| 设置 | 原因 |
|---|---|
| `SpringTemplateLoader(creed.jdbc.sql.location)` | 任意 Spring 资源位置：生产环境 `classpath:/sql/`，dev 用源码目录的 `file:` |
| `TemplateExceptionHandler.RETHROW_HANDLER` | 调试用的 handler 会把错误信息**写进输出**，也就是写进 SQL |
| `setNewBuiltinClassResolver(ALLOWS_NOTHING_RESOLVER)`、`setAPIBuiltinEnabled(false)`、object wrapper `EXPOSE_NOTHING` | 模板只能读到参数 Map 里的值，不能调用 Java：`"freemarker.template.utility.Execute"?new()` 会被拒绝（有测试） |
| `localizedLookup = false` | 不会去尝试 `search_zh_CN.ftl` 这类本地化文件 |
| `numberFormat = computer` | 万一输出了数字，也是 `1000` 而不是 `1,000` |
| `templateUpdateDelay` | 默认永久缓存；dev 设为 `0s`，每次渲染都检查文件 |

`SqlTemplates.render` 渲染完会去掉每行首尾的空白和空行（`<#if>` 不成立时留下的），日志里的 SQL 因此比较整齐。
行内的内容不做任何改动；只有跨行的字符串字面量会丢失缩进，所以字符串字面量保持写在一行内。

## 5. `JdbcClient` 是怎么来的

模块里**没有手写 `JdbcClient` 的 `@Bean`**，它由 Spring Boot 自动配置创建（`spring-boot-jdbc` 模块；类名和条件已核对过 jar）：

```
DataSourceAutoConfiguration           spring.datasource.*  →  HikariDataSource（只读连接池）
        │
JdbcTemplateAutoConfiguration         @ConditionalOnSingleCandidate(DataSource)
  ├─ JdbcTemplateConfiguration        jdbcTemplate(DataSource, JdbcProperties, SQLExceptionTranslator)
  │                                   @ConditionalOnMissingBean(JdbcOperations)
  │                                   spring.jdbc.template.* → query-timeout / max-rows / fetch-size
  └─ NamedParameterJdbcTemplateConfiguration
                                      namedParameterJdbcTemplate(JdbcTemplate)
                                      @ConditionalOnMissingBean(NamedParameterJdbcOperations)
        │
JdbcClientAutoConfiguration           @AutoConfiguration(after = JdbcTemplateAutoConfiguration)
                                      @ConditionalOnSingleCandidate(NamedParameterJdbcTemplate)
                                      @ConditionalOnMissingBean(JdbcClient)
                                      jdbcClient(NamedParameterJdbcTemplate) → JdbcClient.create(npjt)
```

`OrderQueries` 通过构造器注入的就是最后这个 bean。由此带来四个效果：

1. **`spring.jdbc.template.*` 对 `JdbcClient` 同样生效**：它包着 `NamedParameterJdbcTemplate`，后者又包着 Boot 创建的
   `JdbcTemplate`。`query-timeout: 10s`、`max-rows: 1000`、`fetch-size: 200` 作用于每一条查询。
2. **`:name` 和 `IN (:ids)` 的展开**由 `NamedParameterJdbcTemplate` 完成；`JdbcClient` 只是在外面加了一层链式 API。
3. **会等 Flyway 迁移完再使用**：两个自动配置都 import 了 `DatabaseInitializationDependencyConfigurer`，让依赖数据库的 bean
   排在数据库初始化之后。
4. **结果映射**：`.query(OrderRow.class)` 使用 `SimplePropertyRowMapper`，`customer_name` → record 的 `customerName`，
   不需要写 `RowMapper`。

**以下情况需要自己定义 bean**：

- **有多个 `DataSource`**：`@ConditionalOnSingleCandidate` 不满足，三个 bean 都不会创建。可以把其中一个标为 `@Primary`，
  或者为每个数据源手写一套。手写时 `spring.jdbc.template.*` **不会自动应用**：
  ```java
  @Bean JdbcClient reportJdbcClient(@Qualifier("reportDataSource") DataSource ds) {
      JdbcTemplate t = new JdbcTemplate(ds);
      t.setQueryTimeout(10); t.setMaxRows(1000);
      return JdbcClient.create(new NamedParameterJdbcTemplate(t));
  }
  ```
- **自己定义了 `JdbcOperations`、`NamedParameterJdbcOperations` 或 `JdbcClient` 中的任何一个**：Boot 对应的那一层就不再创建，
  下游各层会用你定义的那个。

Flyway 不走这条链：设置了 `spring.flyway.url` 后，`FlywayAutoConfiguration` 会用它单独建一个可写的 DataSource。

## 6. 只读和查询代价的限制

| 措施 | 作用 |
|---|---|
| `spring.datasource.hikari.read-only: true` | 连接池里每个连接都是只读的 |
| service 上的 `@Transactional(readOnly = true)` | PostgreSQL 上以 `BEGIN READ ONLY` 开启事务，写语句会失败；分页查询和总数在同一个快照里读取。**pgjdbc 默认只在事务内执行只读限制，autocommit 下仅靠上一条并不生效** |
| `spring.flyway.url` | Flyway 用自己的连接，不受只读连接池限制 |
| `query-timeout` / `max-rows` / DTO 中的 `size ≤ 200` | 慢查询会被取消，忘了写 LIMIT 也不会拉回整张表 |
| （待办）只有 SELECT 权限的数据库账号 | 真正的保证；当前用的是 `artifactory` 账号 |

## 7. 新增一个查询

1. 写 `sql/<领域>/<名字>.ftl`，开头用注释写明是哪个接口在用；共用的片段写成 `_<片段>.ftl`，再 `<#include>`。
2. 为结果行定义一个 record（列名 snake_case 对应 record 组件的 camelCase）。
3. 在该领域的 `*Queries` 里加一个方法：`templates.render(name, params)` → `jdbc.sql(...).params(...).query(...)`。
4. service 组装参数 Map：只放存在的值，并提前转换成 SQL 需要的形式；加 `@Transactional(readOnly = true)`。
5. 请求 DTO 用 Bean Validation 校验：排序键、枚举、数量上限在进入模板之前就返回 400。
6. 测试：在 `SqlTemplatesTest` 里加一个渲染快照（不需要 Spring 容器和数据库），在 API 测试里用 H2 覆盖这个接口。
   SQL 要同时能在 PostgreSQL 和 H2 `MODE=PostgreSQL` 上运行。

## 8. 测试

`mvn -pl creed-resource/creed-resource-jdbc test`，共 22 个，不依赖 Docker：

| 测试 | 内容 |
|---|---|
| `SqlTemplatesTest`（9） | 用模块真实的 FreeMarker 配置渲染真实模板，比对 SQL 快照；未知排序键、非法排序方向、非 `[表.]列` 的映射都被拒绝；`?new` 被拒绝；LIKE 转义 |
| `SqlTemplateLintTest`（4） | 已有模板都能通过检查；三种插值语法都能报出行号；注释不检查；出现违规时列出所有问题 |
| `OrderApiTest`（9） | MockMvc → H2，执行真实的 Flyway 脚本：分页、组合过滤、`IN`、`%` 和 `_` 按字面匹配、注入文本只被当作普通值、400 / 404、分组统计 |
