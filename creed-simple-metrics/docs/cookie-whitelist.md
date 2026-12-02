# Cookie 白名单（`/camel/*`）

> 2026-12-02 · `CookieSanitizingFilter` + `CookieWhitelist` · 配置 `creed.cookie-whitelist.*` · **默认关闭**

只放行名字在白名单里的 Cookie。不在白名单里的：

| 方向 | 处理 |
|---|---|
| **请求** | 从 `request.getCookies()` **和**原始 `Cookie` 头里都去掉——业务代码（Camel 路由、`PaymentStickyProcessor`……）看不到 |
| **浏览器** | 每个都回一条 `Set-Cookie: name=; Path=..; Max-Age=0; Expires=1970`，让浏览器把它删掉 |
| **响应** | 业务写出的 `Set-Cookie`（`addCookie`、`addHeader` / `setHeader("Set-Cookie", ..)`）丢弃 |

**`JSESSIONID` 永远不管**（`CookieWhitelist.SESSION_COOKIE`）：不管名单里有没有它，请求里不删、浏览器里不过期、响应里不拦。
会话 Cookie 由 Tomcat 创建、续期、失效，过滤器不插手——也就不用写进 `names`。

原有的 RFC 6265 校验不变、始终开启：名字或值不合法的 Cookie 照样丢弃（WARN），白名单只是在它之上多一层。

## 1. 开启与配置

```yaml
creed:
  cookie-whitelist:
    enabled: ${CREED_COOKIE_WHITELIST_ENABLED:false}   # 打开：CREED_COOKIE_WHITELIST_ENABLED=true
    names:                 # 允许的名字，glob（JSESSIONID 不用写，永远放行）
      - stickyId           # PaymentStickyProcessor：payment-resource 的粘性路由
    ignore-case: true      # 默认不区分大小写；false = 精确匹配（RFC 6265：stickyId 和 stickyid 是两个 Cookie）
    expire-in-browser: true
    expire-paths: [ / ]    # 在哪些 Path 上发过期；context path（/simple）总会自动加上
    expire-domains: []     # 另外在哪些 Domain 上发过期（例如 .example.com）；host-only 总会发
```

启动日志会打出当前生效的配置：

```
cookie sanitizing on /camel/*: RFC 6265 + CookieWhitelist[stickyId] ignore-case expire[/][]
```

`enabled: true` 但 `names` 为空时打 WARN——那意味着 `/camel/*` 上除 `JSESSIONID` 外的**所有** Cookie 都会被丢弃并在浏览器里删掉。

> **默认的 `stickyId` 不能删**：删了，payment 的粘性路由就失效（请求里看不到这个 Cookie）。

## 2. 名字匹配（glob）

| 写法 | 含义 | 例子 |
|---|---|---|
| `*` | 任意长度（含 0 个）的任意字符 | `_splunk_rum_*` 匹配 `_splunk_rum_sid`、`_splunk_rum_` |
| `?` | 恰好一个字符 | `lang?` 匹配 `lang1`，不匹配 `lang`、`lang12` |
| 其他字符 | 一律按字面 | `a.b` 只匹配 `a.b`（`.` 不是正则通配）；`x[1]`、`p+q` 同理 |
| `*` 单独一个 | 全部放行 | |

整串匹配（不是"包含"）；**默认不区分大小写**（`ignore-case: true`），`StickyId`、`STICKYID` 都算 `stickyId`。
注意 RFC 6265 和浏览器是区分大小写的——它们眼里 `stickyId` 和 `stickyid` 是两个 Cookie，默认配置会把两个都放行；
要精确匹配就设 `ignore-case: false`。`JSESSIONID` 的豁免不受这个开关影响，只认这个精确名字。

## 3. 浏览器里是怎么删掉的

过滤器**不是**在服务端把 Cookie "设成过期"——浏览器的 Cookie 只存在浏览器里。它做的是在响应里放一条删除指令：
`doFilterInternal` 一开始（业务执行之前）就用 `response.addHeader("Set-Cookie", "ab_test=; Path=/; Max-Age=0; Expires=...")`
把它挂到 Tomcat 的**原始** response 上（走 wrapper 会被白名单自己丢掉）。

```
过滤器：addHeader(Set-Cookie: ab_test=; Max-Age=0 ...)   ← 只是放进 Tomcat 的响应头缓冲
业务：  处理请求、写 body ...                           ← 头一直在缓冲里
提交：  状态行 + 全部响应头（含这几条）+ body → 浏览器
浏览器：name + path + domain 对上的那个 Cookie 被覆盖成"已过期" → 删除
```

Tomcat 在响应**提交**之前不会发出任何头，所以业务执行前加的头照样会随响应出去；放在最前面恰恰是为了保证"还没提交、一定加得上"
——放到业务之后，流式 / 大响应早已提交，就加不进去了。`Max-Age=0`（RFC 6265 §5.2.2：≤ 0 即立即过期）给现代浏览器，
`Expires=1970` 给只认 `Expires` 的老客户端。`addCookie(cookie.setMaxAge(0))` 是同样的效果，这里用 `addHeader` 是因为要绕开 wrapper、
且字符串已经拼好；用 `add` 不用 `set`，因为每个 Cookie 一行 `Set-Cookie`。

### 为什么要发好几条

浏览器只会删除 **name + path + domain 全都对上** 的那个 Cookie，而请求里的 `Cookie:` 头只有 `name=value`，看不出它当初是
用哪个 Path / Domain 设的。所以对每个要删的名字，在下面每个组合上都发一条：

- Path：`expire-paths` 里的每一个 + 请求的 context path（`/simple`）；
- Domain：host-only（不带 Domain）+ `expire-domains` 里的每一个。

例如 `expire-paths: [/]`、没有 `expire-domains`，请求带了 `ab_test=B`：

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
`expire-paths` / `expire-domains`。`Expires` 里的 `1 Jan`（一位数的日）是 Spring `ResponseCookie` 的写法，合法——RFC 6265
的日期解析接受 1~2 位。

## 4. 响应里非白名单 Cookie 是怎么被拦住的

业务代码经 response wrapper 写出的 `Set-Cookie`——`addCookie`、`addHeader("Set-Cookie")`、`setHeader("Set-Cookie")`——在写入时
就被丢弃（不合 RFC 6265，或名字不在白名单里）。

**只管经过 wrapper 的**：排在本过滤器外面的过滤器加的、容器自己加的（Tomcat 的会话 Cookie——本来就不管），原样保留。

过期头本身的名字不在白名单里，所以它们直接写在 Tomcat 的原始 response 上（走 wrapper 会被自己丢掉）；业务用
`setHeader("Set-Cookie", ..)` 替换全部 `Set-Cookie` 时，wrapper 会把它们补回来。

## 5. 位置与顺序

- 只挂在 **`/camel/*`**（`CookieSanitizingFilterConfiguration`，不是 `@Component`——那样 Boot 会把它映射到 `/*`）。
  actuator、Swagger UI 等不经过它。
- 顺序 `HIGHEST_PRECEDENCE + 10`，在 `AuditLoggingFilter` **里面一层**：审计日志记录的是**原始**请求（含被丢的 Cookie），
  业务看到的是清洗后的。
- 被丢弃的 Cookie：白名单原因记 DEBUG（浏览器带的 Cookie 很多，WARN 会刷屏），RFC 6265 原因记 WARN；只记名字，不记值。

## 6. ⚠️ 打开之前必须想清楚：它会删掉别的应用的 Cookie

**浏览器的 Cookie 不按端口隔离。** 本地访问 `https://localhost:8096/simple/camel/...` 时，`localhost` 上所有应用设在 `Path=/`
的 Cookie 都会被带过来——Grafana（3000）、前端（5173）、其他服务……它们都不在白名单里，**都会被这里在浏览器中删掉**
（例如 Grafana 直接掉登录）。这就是默认关闭的原因。

生产上同理：同一个域名后面（httpd 反向代理）有兄弟应用时，打开前要么把它们的 Cookie 名都写进白名单（glob 很方便），
要么设 `expire-in-browser: false`（只在请求/响应里过滤，不删浏览器里的）。

## 7. 其他已知限制

- **会话 Cookie 名写死为 `JSESSIONID`**：改过 `server.servlet.session.cookie.name` 的应用，要把新名字写进 `names`，否则它会被当成普通
  Cookie 过滤掉。
- **`response.reset()` 会把删除指令一起清掉**：它清空全部响应头。业务（或错误处理）调了 `reset()`，这次就删不掉，
  下次请求再发。
- **`Secure` 的 Cookie 从 http 请求删不掉**：浏览器不允许非安全来源覆盖 `Secure` Cookie（删除也是覆盖）。只有 HTTPS 请求能删。
- **删除是"最终会生效"**：响应没送到浏览器（连接断开）时指令丢失；Cookie 还在，下次请求带上来时过滤器会再发一次。
- `getHeaderNames()` 没有改写：所有 Cookie 都被丢弃后，`Cookie` 仍出现在头名列表里，只是取值为空。
- 只处理 `/camel/*`；`/simple` 下其他路径上的 Cookie 不受影响。

## 8. 测试

| 测试 | 覆盖 |
|---|---|
| `CookieWhitelistTest` | glob：`*`、`?`、字面字符、区分 / 不区分大小写、空名单、去重；`JSESSIONID` 永远放行（只认这个精确名字） |
| `CookieWhitelistFilterTest` | 请求清洗（`getCookies()` + `Cookie` 头）、过期头（多 path / domain、`__Host-` / `__Secure-`、HTTPS、关闭）、响应过滤、`setHeader` 保留过期头、`JSESSIONID` 三条路径都不动、RFC 6265 仍生效 |
| `CookieWhitelistTomcatTest` | **嵌入式 Tomcat + 真实 HTTP**：业务只看到白名单 Cookie（加 `JSESSIONID`）、浏览器过期头真的发出、Tomcat 新建的会话 Cookie 原样发出、`JSESSIONID` 从不被过期 |
| `CookieSanitizingFilterConfigurationTest` | 默认关闭、`creed.cookie-whitelist` 绑定、`ignore-case` 默认 `true` |
| `CookieSanitizingFilterTest` | 原有的 RFC 6265 行为（未改） |

> 历史：最初版本也过滤 `JSESSIONID`，为此要在 `getSession()` / `changeSessionId()` 之后和链前后清理容器的 response，还踩到 Tomcat
> 建会话时（`addSessionCookieInternal`）会**替换**同名 `Set-Cookie`、把发给浏览器的 `JSESSIONID=; Max-Age=0` 吞掉的坑（只有嵌入式
> Tomcat 测试能发现）。2026-12-02 改为 `JSESSIONID` 一概不管，这整套机制随之删除。

没有在 httpd 后面、也没有用真实浏览器验证过。
