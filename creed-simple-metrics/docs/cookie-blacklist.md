# Cookie 黑名单（`/camel/*`）

> 2026-12-08 · `CookieSanitizingFilter` + `CookieBlacklist` · 配置 `creed.cookie-blacklist.*` · **默认关闭**
> （2026-12-02 起是白名单，2026-12-08 按要求改成黑名单，见 §8）

名字在黑名单里的 Cookie 一律拦下，其余照常放行：

| 方向 | 处理 |
|---|---|
| **请求** | 从 `request.getCookies()` **和**原始 `Cookie` 头里都去掉——业务代码（Camel 路由、`PaymentStickyProcessor`……）看不到 |
| **浏览器** | 回 `Set-Cookie: name=; Path=..; Max-Age=0; Expires=1970` 让浏览器删掉；**只用响应头个数上限（30）剩下的空位，删不完的留给后面的请求**（§4） |
| **响应** | 业务写出的同名 `Set-Cookie`（`addCookie`、`addHeader` / `setHeader("Set-Cookie", ..)`）丢弃 |

**`JSESSIONID` 永远不管**（`CookieBlacklist.SESSION_COOKIE`）：即使写进名单、或被 `*` 之类的 glob 匹配到，也不删、不过期、不拦。
会话 Cookie 由 Tomcat 创建、续期、失效，过滤器不插手。

原有的 RFC 6265 校验不变、始终开启：名字或值不合法的 Cookie 照样丢弃（WARN），黑名单只是在它之上多一层。

## 1. 开启与配置

```yaml
creed:
  cookie-blacklist:
    enabled: ${CREED_COOKIE_BLACKLIST_ENABLED:false}   # 打开：CREED_COOKIE_BLACKLIST_ENABLED=true
    names: [ ab_test, "_ga*", tracking ]   # 要拦的名字，glob
    ignore-case: true      # 默认不区分大小写；false = 精确匹配（RFC 6265：ab_test 和 AB_TEST 是两个 Cookie）
    expire-in-browser: true
    expire-paths: [ / ]    # 在哪些 Path 上发过期；context path（/simple）总会自动加上
    expire-domains: []     # 另外在哪些 Domain 上发过期（例如 .example.com）；host-only 总会发
    max-expiries-per-response: ${CREED_COOKIE_BLACKLIST_MAX_EXPIRIES:10}   # 一个响应最多几条过期 Set-Cookie
    max-response-headers: ${CREED_MAX_RESPONSE_HEADERS:30}   # 代理允许一个响应带的头数（§4）
    reserved-headers: 5    # Tomcat 提交时才加的头，留出来
```

启动日志会打出当前生效的配置：

```
cookie sanitizing on /camel/*: RFC 6265 + CookieBlacklist[ab_test, _ga*, tracking] ignore-case expire[/][] max 10/response within 30 headers (5 reserved)
```

- `enabled: true` 但 `names` 为空时打 WARN：什么都不拦。
- 一个 Cookie 需要的过期头条数（见 §3）**大于**一个空响应能放下的额度（§4）时打 WARN：这个 Cookie 只能发出前几条，在其余 path / domain
  上可能永远删不掉。

> 不要把 `stickyId` 写进名单：payment 的粘性路由靠它（请求里看不到就失效）。

## 2. 名字匹配（glob）

| 写法 | 含义 | 例子 |
|---|---|---|
| `*` | 任意长度（含 0 个）的任意字符 | `_ga*` 匹配 `_ga`、`_ga_ABC` |
| `?` | 恰好一个字符 | `lang?` 匹配 `lang1`，不匹配 `lang`、`lang12` |
| 其他字符 | 一律按字面 | `a.b` 只匹配 `a.b`（`.` 不是正则通配）；`x[1]`、`p+q` 同理 |

整串匹配（不是"包含"）；**默认不区分大小写**（`ignore-case: true`）。注意 RFC 6265 和浏览器是区分大小写的，默认配置会把
`ab_test` 和 `AB_TEST` 两个都拦下；要精确匹配就设 `ignore-case: false`。`JSESSIONID` 的豁免只认这个精确名字。

## 3. 浏览器里是怎么删掉的

过滤器**不是**在服务端把 Cookie "设成过期"——浏览器的 Cookie 只存在浏览器里。它做的是在响应里放一条删除指令：
`response.addHeader("Set-Cookie", "ab_test=; Path=/; Max-Age=0; Expires=...")`，挂在 Tomcat 的**原始** response 上
（走 wrapper 会被黑名单自己丢掉）。

```
业务：  处理请求、setHeader ...                         ← 头在 Tomcat 的缓冲里
业务：  写第一个 body 字节 → wrapper 先数头、写过期头     ← §4，还没提交，加得上
提交：  状态行 + 全部响应头（含这几条）+ body → 浏览器
浏览器：name + path + domain 对上的那个 Cookie 被覆盖成"已过期" → 删除
```

Tomcat 在响应**提交**之前不会发出任何头。过期头必须在提交前加上（提交后再加无效），又要尽量晚、好数清业务已经写了几个头
（§4），所以挂在 wrapper 的提交点上。`Max-Age=0`（RFC 6265 §5.2.2：≤ 0 即立即过期）给现代浏览器，
`Expires=1970` 给只认 `Expires` 的老客户端。

### 为什么一个 Cookie 要发好几条

浏览器只会删除 **name + path + domain 全都对上** 的那个 Cookie，而请求里的 `Cookie:` 头只有 `name=value`，看不出它当初是
用哪个 Path / Domain 设的。所以对每个要删的名字，在下面每个组合上都发一条：

- Path：`expire-paths` 里的每一个 + 请求的 context path（`/simple`）；
- Domain：host-only（不带 Domain）+ `expire-domains` 里的每一个。

即**一个 Cookie = (expire-paths + 1) × (1 + expire-domains) 条**。默认配置是 2 条：

```
Set-Cookie: ab_test=; Path=/; Max-Age=0; Expires=Thu, 1 Jan 1970 00:00:00 GMT
Set-Cookie: ab_test=; Path=/simple; Max-Age=0; Expires=Thu, 1 Jan 1970 00:00:00 GMT
```

Cookie 名前缀有浏览器强制的规则，过期也必须遵守，否则浏览器会忽略：

| 前缀 | 规则 | 过期怎么发 |
|---|---|---|
| `__Host-` | 只能 host-only、`Path=/`、`Secure` | 只发 `Path=/`、不带 Domain、带 `Secure` 的一条 |
| `__Secure-` | 必须 `Secure` | 每条都带 `Secure` |
| 其他 | — | HTTPS 请求时带 `Secure` |

删不掉的情况：Cookie 当初设在一个没配置的 Path（比如 `/simple/camel/api`）或 Domain 上。需要时把它加进
`expire-paths` / `expire-domains`。

## 4. 响应头个数上限：数完已有的头再写，写不下的分批删

前面的代理限制一个响应最多 **30 个头**（`max-response-headers`）。光给过期头定一个固定上限不够：业务的响应本身已经有 22 个头时，
再加 10 条过期头就是 32 个，照样超限。**原来没有任何地方检查响应头的个数**——`HttpHeaderSizeCheck` 和 Tomcat 的
`max-http-response-header-size` 管的都是字节数；Tomcat 的 `maxHeaderCount` 只管请求头。

所以过期头**不在业务执行前写**，而是推迟到**响应提交前的最后一刻**，先数一遍已有的头：

```
额度 = min(max-expiries-per-response, max-response-headers - reserved-headers - 已有头数)
       默认  min(10,                    30                  - 5                - 已有)
```

- **"最后一刻"** = 下面几种情况里最先发生的那个：业务写出第一个 body 字节（`getOutputStream()` / `getWriter()` 的 write / flush / close），
  `flushBuffer()`，`sendError()`，`sendRedirect()`，或者过滤器链返回。这些都经过本过滤器的 response wrapper，在交给 Tomcat 之前先写过期头。
- **已有头数** = `getHeaderNames()` 里每个名字的全部值（`Set-Cookie` 有 3 条就算 3 个）。
- **`reserved-headers`（默认 5）** = Tomcat 提交时才加、事先数不到的头：Content-Type、Content-Length 或 Transfer-Encoding、Date、
  Connection、Keep-Alive。实测（`CookieBlacklistTomcatTest`）：22 个业务头 + 2 条过期头 + Tomcat 补的 Content-Length、Date = 26 行。
- 只按**整个 Cookie** 放：一个 Cookie 的所有 path × domain 要么全发、要么不发（只删了一半 path 的 Cookie 还在）。放不下的跳过，
  后面更便宜的（`__Host-` 只要 1 条）还能塞进剩余的额度。
- 额度为 0（响应自己就快满了）：这次一条都不发，打 WARN（带方法、URI、已有头数）。
- 这次没轮到的 Cookie **不会丢**：浏览器下次请求还会带上来，请求侧照样被拦（业务始终看不到），下一个请求（头少一点的）接着删。
  例：每个响应自带 21 个头、每个 Cookie 2 条 → 每次删 2 个 Cookie，6 个 Cookie 三次请求删完，每个响应都不超过 25 + 5。
- 每批的起点**轮转**：一个怎么也删不掉的 Cookie（设在没配置的 path 上）不会永远占着第一个位置、把别的挡在后面。
- 单个 Cookie 需要的条数超过"空响应的额度"时，启动打 WARN，只发前几条。

数不到的：第一个 body 字节之后业务再加的头（那时过期头已经写了）；排在本过滤器外面的过滤器在链返回之后加的头；异步请求
在链返回时就写过期头，异步部分后来加的头数不到。真遇到这些情况，把 `reserved-headers` 调大。
推迟到后面请求的 Cookie 名在 DEBUG 日志里（`deferred to a later request: [...]`）。

## 5. 响应里黑名单 Cookie 是怎么被拦住的

业务代码经 response wrapper 写出的 `Set-Cookie`——`addCookie`、`addHeader("Set-Cookie")`、`setHeader("Set-Cookie")`——在写入时
就被丢弃（不合 RFC 6265，或名字在黑名单里）。

**只管经过 wrapper 的**：排在本过滤器外面的过滤器加的、容器自己加的（Tomcat 的会话 Cookie——本来就不管），原样保留。

过期头本身的名字在黑名单里，所以它们直接写在 Tomcat 的原始 response 上（走 wrapper 会被自己丢掉）。它们在提交点才写，
业务之前的 `setHeader("Set-Cookie", ..)`（替换全部 `Set-Cookie`）、`reset()` 都碰不到它们。

## 6. 位置与顺序

- 只挂在 **`/camel/*`**（`CookieSanitizingFilterConfiguration`，不是 `@Component`——那样 Boot 会把它映射到 `/*`）。
  actuator、Swagger UI 等不经过它。
- 顺序 `HIGHEST_PRECEDENCE + 10`，在 `AuditLoggingFilter` **里面一层**：审计日志记录的是**原始**请求（含被丢的 Cookie），
  业务看到的是清洗后的。
- 被丢弃的 Cookie：黑名单原因记 DEBUG，RFC 6265 原因记 WARN；只记名字，不记值。

## 7. 已知限制

- **同一主机上别的应用的 Cookie**：浏览器的 Cookie 不按端口隔离，localhost 上 Grafana（3000）、前端（5173）等设在 `Path=/` 的
  Cookie 也会带到这里。黑名单只删名单里的，所以只要名单（尤其是 glob）不碰到它们就没事——写 `*`、`_*` 这类宽 glob 前想清楚。
- **会话 Cookie 名写死为 `JSESSIONID`**：改过 `server.servlet.session.cookie.name` 的应用，新名字不受豁免，别把它写进名单。
- **`Secure` 的 Cookie 从 http 请求删不掉**：浏览器不允许非安全来源覆盖 `Secure` Cookie。只有 HTTPS 请求能删。
- **删除是"最终会生效"**：响应没送到浏览器时指令丢失；Cookie 还在，下次请求带上来时再发。
- `getHeaderNames()` 没有改写：所有 Cookie 都被丢弃后，`Cookie` 仍出现在头名列表里，只是取值为空。
- 只处理 `/camel/*`；`/simple` 下其他路径上的 Cookie 不受影响。

## 8. 测试

| 测试 | 覆盖 |
|---|---|
| `CookieBlacklistTest` | glob：`*`、`?`、字面字符、区分 / 不区分大小写、空名单、关闭、去重；`JSESSIONID` 即使被列出 / 被 `*` 匹配也不拦；上限至少 1 |
| `CookieBlacklistFilterTest` | 请求清洗（`getCookies()` + `Cookie` 头）、过期头（多 path / domain、`__Host-` / `__Secure-`、HTTPS、关闭）、响应过滤、`setHeader` 保留过期头、`JSESSIONID`、RFC 6265 仍生效；**条数上限**：只按整个 Cookie 放、便宜的补空、单个超限截断、模拟浏览器多次请求逐批删完（7 个 Cookie、上限 4 → 4/4/4/2 条）、删不掉的 Cookie 不挡别人；**响应头个数**：自带 22 个头只放 1 个 Cookie、同名多值逐个计数、自带 25 个头一条不发（Cookie 照样拦）、在第一个 body 字节（stream / writer）、`sendError`、`flushBuffer` 时写入、头多的响应多次请求也能删完且每次不超限 |
| `CookieBlacklistTomcatTest` | **嵌入式 Tomcat + 真实 HTTP**：业务看不到黑名单 Cookie、过期头真的发出、Tomcat 新建的会话 Cookie 原样发出（`JSESSIONID` 写进名单也不过期）；业务自带 22 个头时线上总头数 ≤ 30 |
| `CookieSanitizingFilterConfigurationTest` | 默认关闭、`creed.cookie-blacklist` 绑定（含 `max-expiries-per-response` / `max-response-headers` / `reserved-headers`）、每个 Cookie 的过期头条数 |
| `CookieSanitizingFilterTest` | 原有的 RFC 6265 行为（未改） |

> 历史：2026-12-02 最初是白名单——不在名单里的全删，结果同一主机上其他应用的 Cookie 都被清掉（所以当时默认关闭）。
> 2026-12-08 改为黑名单，加了每响应条数上限；同日又改为在提交点数清已有的头再写（固定上限挡不住本身头就多的响应）。更早的版本也过滤 `JSESSIONID`，踩到 Tomcat 建会话时
> **替换**同名 `Set-Cookie`、吞掉 `JSESSIONID=; Max-Age=0` 的坑；之后 `JSESSIONID` 一概不管。

没有在 httpd 后面、也没有用真实浏览器验证过。
