# Header 白名单（`/camel/*`）

> 2026-12-02 · `HeaderWhitelistFilter` + `HeaderWhitelist` · 配置 `creed.header-whitelist.*` · **默认关闭**

请求和响应各一份白名单。不在名单里的头：

| 方向 | 处理 |
|---|---|
| **请求** | 对业务代码来说**不存在**：`getHeader` → `null`，`getHeaders` / `getHeaderNames` 里没有，`getIntHeader` / `getDateHeader` → `-1`。Camel 的 servlet 绑定靠 `getHeaderNames` / `getHeaders` 把请求头复制进 exchange，所以 exchange 里也没有 |
| **响应** | 业务写出时（`setHeader`、`addHeader`、`set/addIntHeader`、`set/addDateHeader`）直接丢弃，不会到客户端 |

## 1. 开启与配置

```yaml
creed:
  header-whitelist:
    enabled: ${CREED_HEADER_WHITELIST_ENABLED:false}   # 打开：CREED_HEADER_WHITELIST_ENABLED=true
    request:            # 业务能看到的请求头（glob）
      - Accept
      - Accept-Language
      - User-Agent
      - Origin
      - traceparent     # W3C trace context
      - tracestate
      - b3              # Zipkin
      - X-B3-*
      - X-Request-Id
      - X-Correlation-Id
      - X-Channel       # 教程的 ArtisanHeaders 读它
    response:           # 能发给客户端的响应头（glob）
      - Cache-Control   # 前 6 个 = creed.camel.rest.headers.outbound-allowed
      - Content-Disposition
      - Location
      - Retry-After
      - ETag
      - Last-Modified
      - Vary
      - Content-Language
      - X-Request-Id
```

启动日志：`header whitelist on /camel/*: HeaderWhitelist[request=[...], response=[...]]`。打开了但某一侧名单为空时打 WARN——
那一侧就只剩下面"永远保留"的头。

## 2. 名字匹配

- glob：`*` 任意长度（含 0）的任意字符，`?` 恰好一个字符，其他一律按字面（`X-B3-*` 匹配 `X-B3-TraceId`，不匹配 `X-B3`）。
  和 Cookie 黑名单是同一套规则（`NamePatterns`）。
- 整个名字匹配，**永远不区分大小写**——HTTP 头名本身就不区分（RFC 9110 §5.1），所以没有开关。

## 3. 永远保留（不用写进名单，写了也一样）

| 头 | 方向 | 为什么 |
|---|---|---|
| `Content-Type`、`Content-Length`、`Transfer-Encoding`、`Content-Encoding` | 请求 + 响应 | 报文分帧：没有它们 body 读不对、写不对 |
| `Host` | 请求 | 虚拟主机、重定向、URL 构建都依赖它 |
| `Cookie` / `Set-Cookie` | 请求 / 响应 | 归 Cookie 黑名单（`creed.cookie-blacklist`，[docs/cookie-blacklist.md](cookie-blacklist.md)）管，两边规则不打架 |

## 4. 和其他几层的关系

```
请求 → AuditLoggingFilter (+0，记原始请求) → CookieSanitizingFilter (+10) → HeaderWhitelistFilter (+11) → Camel servlet
                                                                                      └─ RestHeaderFilterStrategy（Camel 层）
```

- **审计日志看到的是原始请求**：header 过滤在它里面一层。
- **Cookie 过滤先跑**，`Cookie` / `Set-Cookie` 交给它。
- **`RestHeaderFilterStrategy`**（`creed.camel.rest.headers.*`，Camel 层）**仍然生效**，两层叠加：
  - 请求：Camel 层是**黑名单**（它和 query 参数共用一个过滤器，用白名单会把路由读的 `cluster`、`resilient`、`fail` 误删）；
    这一层在 Servlet 层，只碰头、碰不到 query 参数，所以可以是白名单。
  - 响应：两层都是白名单，**能出去的 = 两份名单的交集**。打开前确认 `response` 覆盖了 `outbound-allowed`，否则 Camel 放行的头在这里会被拦掉。
- **Spring MVC 模式**（`creed.camel.enabled=false`）下没有 `RestHeaderFilterStrategy`，这一层照样生效。

## 5. 管不到的

只过滤**经过这个过滤器 wrapper 的**头：

| 来源 | 为什么管不到 |
|---|---|
| `setContentType`、`setContentLength`、`sendRedirect` 设的 `Location` | 不走 header API（Content-Type / Length 本来也永远保留） |
| 排在这个过滤器外面的过滤器加的头 | 加在原始 response 上，wrapper 没见过 |
| 容器在响应提交时加的头：`Date`、`Connection`、`Keep-Alive`…… | Tomcat 自己写，绕过所有 wrapper |

`setHeader(name, null)`（Servlet 6.1 的"删除这个头"）永远放行——删除不会泄漏任何东西。

请求侧也有一点：Tomcat 自己在过滤器之前就已经用过原始请求头（`Host` 路由、`Transfer-Encoding` 分帧、`X-Forwarded-*` 如果配了
`RemoteIpValve`），这些不受影响；这里只决定**业务代码**看到什么。

## 6. 打开之前

- 业务依赖的请求头都要在 `request` 里：内部调用约定的自定义头（如 `X-Channel`）、追踪头、`If-None-Match` / `If-Modified-Since`
  （条件请求）、`Accept-Encoding`（如果应用自己做压缩协商）……不在名单里的，业务读到的是 `null`，**不会报错**，行为悄悄变了。
- 响应同理：CORS 头（`Access-Control-*`）、限流头、业务自定义头，不写就发不出去。
- 被隐藏的请求头在 DEBUG 记一行（`hiding request headers [...]`），被丢的响应头每个 DEBUG 一行——上线前开 DEBUG 跑一遍，
  看看丢了什么。

## 7. 测试

| 测试 | 覆盖 |
|---|---|
| `HeaderWhitelistTest` | glob、不区分大小写、请求/响应名单分开、永远保留的头、关闭、`null` |
| `HeaderWhitelistFilterTest` | 请求侧五个读取方法、永远保留的头、`getContentType()` 不受影响；响应侧六个写入方法、`setContentType` / `Set-Cookie` 不受影响、`setHeader(name, null)` 放行、外层加的头不受影响；关闭时原样透传 |
| `HeaderWhitelistTomcatTest` | **嵌入式 Tomcat + 真实 HTTP**：业务只看到白名单请求头（+ `Host`）、响应里只剩白名单头 + 分帧头、`Date`（容器加的）照常 |
| `HeaderWhitelistCamelTest` | **嵌入式 Tomcat + 真实 `CamelHttpTransportServlet` + 路由**：exchange 里没有被过滤的请求头、query 参数照常到达、Camel 写回的头被过滤 |
| `HeaderWhitelistFilterConfigurationTest` | 挂在 `/camel/*`、顺序在 Cookie / 审计过滤器之内、默认关闭、配置绑定 |

没有在 httpd 后面、也没有在完整应用（全部路由）上开着跑过。
