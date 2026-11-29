# creed-tracker

用户旅程追踪（user journey）的自动配置库。用户在"起点路径"发起请求时，服务端下发一个 `sid` cookie（SameSite=Lax）。之后同一用户的每个请求都带着这个 cookie，于是这些请求的 inbound request/response 在 Logbook 日志里都打上同一个 `sid=`。在 Splunk 里按 `sid` 搜索、按时间排序，就能还原一个用户的完整操作链。

sid **只标记请求和响应**（用户旅程）。请求触发的业务处理，包括它发出的 outbound 调用（RestClient / RestTemplate / Apache HttpClient），不带 sid，用 traceId 关联。

目前由 `creed-resource-veracode` 使用。

## 解决的问题

| 问题 | 做法 |
|---|---|
| 无法把一个用户的多次请求串起来 | 在起点路径下发 `sid` cookie，并把它放进 MDC，之后每行日志都带 `sid=` |
| Logbook 同时打印入站请求和 RestTemplate 调用，看不出来源 | `TrackingSink`：每个方向一个独立 logger，并在行首加上 `direction=inbound\|outbound peer=…` |
| 响应头超过 8KB，Tomcat 直接返回 500，应用里看不到原因 | 过滤器在 chain 结束后估算响应头大小，超限时打 WARN，内容包括 sid、URL 和最大的 5 个头 |

## 接入

```xml
<dependency>
    <groupId>com.creed</groupId>
    <artifactId>creed-tracker</artifactId>
</dependency>
```

版本由根 `pom.xml` 的 dependencyManagement 统一管理。这个 jar 只要在 classpath 上，并且应用是 servlet 应用，就会自动生效，不需要写任何代码。Logbook 是 optional 依赖：应用自己引入了才会启用 `TrackingSink`。

最小配置（以 veracode 为例）：

```yaml
logbook:
  filter:
    enabled: true            # 记录入站请求（Logbook 默认就是 true；这里写出来，方便用环境变量关掉）
  format:
    style: splunk            # 一个请求/响应一行 key=value，Splunk 能自动抽取字段
  obfuscate:
    headers: [Authorization, Cookie, Set-Cookie, X-Jira-Token]   # 用户令牌必须脱敏

creed:
  tracker:
    start-paths: /api/veracode/jira/connection

logging:
  level:
    creed.tracker.http: INFO   # 设为 OFF 可关闭；也可以按 .inbound / .outbound 分别控制
```

## 配置项 `creed.tracker.*`

| 属性 | 默认值 | 说明 |
|---|---|---|
| `enabled` | `true` | 总开关 |
| `start-paths` | 空 | Ant 风格路径，**不含** servlet context-path。命中的请求会开始一段新旅程，即生成一个新的 sid |
| `cookie.name` | `sid` | |
| `rum-cookie` | `_splunk_rum_sid` | Splunk RUM 浏览器 SDK 的会话 cookie。开始新旅程时 sid 取它的会话 ID，取不到则仍用随机 UUID（见下文「sid 取自 Splunk RUM」）。留空 = 不读 |
| `cookie.same-site` | `Lax` | 同站请求和顶层导航会带上，跨站的子请求不会带 |
| `cookie.path` | `/` | |
| `cookie.http-only` | `true` | 页面 JS 读不到这个 cookie，所以 sid 另外通过响应头告诉页面 |
| `cookie.secure` | 未设置 | 未设置时跟随请求：HTTPS 请求才加 `Secure` |
| `cookie.max-age` | 未设置 | 未设置时是会话 cookie，浏览器关闭后失效 |
| `response-header` | `X-Session-Id` | 每个带 sid 的响应都会回写这个头，前端和排障时可用。留空则不写 |
| `response-header-warn-size` | 未设置 | 响应头超过这个大小时打 WARN。未设置时取 `server.tomcat.max-http-response-header-size`（默认 8KB） |
| `logbook.enabled` | `true` | 是否用 `TrackingSink` 替换 Logbook 默认的 Sink |
| `logbook.header-stats.enabled` | `true` | inbound 行是否打印 `headerBytes=… headerCount=… cookies=…`（插件 `HeaderStatsFields`，见下文） |

## 工作原理

```
请求 ──► ServerHttpObservationFilter (HIGHEST+1, traceId)
     ──► TrackerFilter (HIGHEST+3)
           · 命中 start-paths → 新 sid：有效的 Splunk RUM 会话 ID，否则新 UUID
             → Set-Cookie: sid=…; SameSite=Lax; HttpOnly
             并打 INFO "sid=… journey started at POST /… (previous sid=…, from=rum|random)"
           · 否则读取请求里的 sid cookie（必须匹配 [A-Za-z0-9_-]{8,64}，不匹配就忽略，防止日志注入）
           · 写 X-Session-Id 头，sid 放进 MDC
     ──► … Logbook 过滤器 (LOWEST) → 控制器（入站请求/响应行带 sid）
           → RestClient 调用 Jira（出站行不带 sid，用 traceId 关联）
     ◄── finally：估算响应头大小，超限打 WARN；恢复之前的 MDC
```

- **sid 取自 Splunk RUM**（2026-11-29 起）：页面接入了 Splunk RUM（`@splunk/otel-web`）时，开始旅程的请求会带上 SDK 写的 cookie `_splunk_rum_sid`（JS 写入，非 HttpOnly，`path=/`，同源请求都会带）。它的值是 `encodeURIComponent(JSON.stringify({expiresAt, id, startTime, …}))`，`id` 是 32 位十六进制的会话 ID。tracker 用这个 `id` 作为新的 sid，这样日志里的 `sid=` 就是 Splunk RUM 的会话 ID（span 上的 `splunk.rumSessionId`），一个值能同时查到用户在浏览器里的会话和服务端的请求。
  - 以下情况都退回随机 UUID：没有这个 cookie、URL 解码或格式不对、`id` 不满足 sid 的格式（它也是客户端发来的文本）、已过期（`expiresAt` < 现在；SDK 会在下一次活动时换新会话）。
  - 只在**开始旅程**时读 RUM cookie。之后的请求照旧读 `sid` cookie，所以旅程中途 RUM 会话轮换（空闲 15 分钟、或达到最长时长）时，旅程不变，直到下一次命中 start-paths。
  - 前提是 SDK 用默认的 `persistence: 'cookie'`；改成 `'localStorage'` 时服务端看不到。
  - 日志末尾的 `from=rum|random` 说明 sid 的来源。
- **异步分派**：过滤器在 ASYNC 分派上同样运行，所以 SSE 等异步完成的响应日志也带 sid。异步分派不会开始新旅程。
- **只在请求线程上**：sid 只放在处理请求的那个线程的 MDC 里，不跨线程传递（2026-11-22 起，去掉了原来的 `SidThreadLocalAccessor`）。业务代码切到虚拟线程或线程池后没有 sid 是预期行为，这部分日志按 traceId 查。
- **替换 Sink**：`TrackerAutoConfiguration` 声明在 `LogbookAutoConfiguration` 之前加载，它注册的 `TrackingSink` 会先于 Logbook 的 `@ConditionalOnMissingBean(Sink)` 生效，Logbook 自带的 `DefaultSink` 因此不再创建。应用自己定义了 `Sink` bean 时，以应用的为准。

## 日志格式

两个 logger，都是 INFO 级别：

- `creed.tracker.http.inbound`：本服务收到的请求和返回的响应（Logbook 的 `Origin.REMOTE`），还有旅程开始和响应头超限的那两行。
- `creed.tracker.http.outbound`：本服务对外发出的调用。

splunk 风格下，每行前面会加上：

```
sid=2f1c…e9 direction=inbound peer=10.0.0.5 headerBytes=1834 headerCount=9 cookies=3 origin=remote type=request method=GET uri=… 
direction=outbound peer=jira.example.com origin=local type=request method=POST uri=…/search/jql …
direction=outbound peer=jira.example.com origin=remote type=response status=200 …
sid=2f1c…e9 direction=inbound peer=10.0.0.5 headerBytes=412 headerCount=4 cookies=1 origin=local type=response status=200 …
```

- **只有 inbound 行带 `sid=`**。outbound 行是应用自己的处理，可能发生在别的线程上，不带 sid；要看某个请求触发了哪些外部调用，用该请求的 traceId 查。

- **不要用 Logbook 的 `origin=` 判断方向**：Logbook 在响应行上会把 origin 翻转（入站响应写 `local`，出站响应写 `remote`）。判断方向一律看 `direction=`。
- `peer`：入站时是客户端地址，出站时是被调用的主机。
- 还没有 sid 的请求（旅程开始前）记为 `sid=-`。
- `headerBytes` / `headerCount` / `cookies`（仅 inbound，**插件，可关可删**）：请求行上是请求头的总字节数（含请求行，每个头按 `Name: value\r\n` 计）、头的行数（同名头发两次算两行）和请求带的 cookie 个数；响应行上是响应头的总字节数、行数（不含 Tomcat 提交时自己加的头）和 `Set-Cookie` 头的个数。响应的字节数含状态行和 Tomcat 提交时自己加的头（Date、Content-Type…），这部分按 128 字节估算，所以是近似值。两边 Tomcat 默认都是 8KB 上限（`server.tomcat.max-http-request-header-size` / `max-http-response-header-size`），超了请求会被直接 400（这种请求到不了过滤器，日志里没有它；看请求行的数字离 8KB 多近）、响应会被换成 500。
  - 量的是 **原始的** `HttpServletRequest` / `HttpServletResponse`，不是 Logbook 交给 Sink 的头：那些已经按 `logbook.obfuscate.headers` 脱敏过，一个 4KB 的 `Cookie` 只剩 `XXX`，多个 `Set-Cookie` 也只剩一个值。
  - 由最外层的 `HeaderStatsFilter`（`HIGHEST_PRECEDENCE + 1`，在 blacklist `+2`、`TrackerFilter` `+3`、Logbook `LOWEST_PRECEDENCE` 之前）测：请求头在进入时就量好，响应头在写响应行时量；两者放在 request attribute `RawExchange` 里。`TrackingSink` 沿 Logbook 请求的 `ForwardingHttpRequest.delegate()` 拆到 servlet 的 `RemoteRequest`（一个 `HttpServletRequestWrapper`）取这个 attribute——**不用 ThreadLocal**（2026-11-29 起），异步请求的响应行在别的线程写也拿得到，线程池线程上也不会残留。
  - outbound 行没有这两个字段：没有对应的 servlet 请求，而脱敏后的头算出来的数是错的。
  - 关闭：`creed.tracker.logbook.header-stats.enabled: false`，日志行恢复成原来的样子。
  - 删除：删掉 `logbook/HeaderStatsFields.java` 和 `TrackerAutoConfiguration` 里的 `headerStatsFields` bean（以及上面那行属性）即可，`TrackingSink` 不用改。`HeaderStats` 留着，响应头超限的 WARN 也用它。
  - 扩展：`TrackingSink` 会收集所有 `InboundFields` bean（按 `@Order`），把它们给出的字段加在 `peer=` 后面。要再加别的字段，写一个 `InboundFields` 的 bean 就行。插件抛异常只会丢掉它自己的字段，不会丢日志行。没有任何插件时，日志行和加这个功能之前完全一样。
- json 风格下，`sid`（仅 inbound）/ `direction` / `peer` / `headerBytes` / `cookies` 会作为字段插进 JSON 对象，而不是加在行首。
- 响应可能在另一个线程上写出（异步完成的情况），所以 sid 和原始的请求/响应按 Logbook 的 correlation id 暂存，等配对的响应写出后再取用。暂存最多 4096 条，客户端断开导致永远等不到的响应不会造成泄漏。

### Splunk 查询示例

```
index=… sid=2f1c…e9 | sort _time                         # 一个用户的完整旅程
index=… "<某个请求的 traceId>" direction=outbound        # 这个请求触发的外部调用（traceId 由日志 pattern 打成 [traceId-spanId]，或响应头 X-Trace-Id）
index=… "journey started"                                 # 所有旅程的起点
index=… "exceed" "max-http-response-header-size"          # 响应头超限
```

## 响应头超过 8KB 时

Tomcat 11 在提交响应时发现头超过 `server.tomcat.max-http-response-header-size`（默认 8KB），会抛 `HeadersTooLargeException`，然后自己返回一个**不带任何头的 500**。这时应用（包括 Logbook）记下的还是自己设置的状态码，看不到这个 500。实际能看到的日志：

1. **请求行能看到**：Logbook 的 inbound request 行在控制器执行之前就写了，带着 sid。
2. **响应行看不到**：Logbook 那一行的状态码不可信，或者干脆没有。
3. **tracker 的 WARN 能看到**：

   ```
   WARN creed.tracker.http.inbound sid=… GET /api/… response headers ~9312 bytes exceed 8192 bytes
     (server.tomcat.max-http-response-header-size): the container answers 500 instead of status 200;
     largest headers: X-Big=8800, Content-Type=30, …
   ```

估算方法：每个头按 `Name: value\r\n` 计算，再加 128 字节，近似状态行和 Tomcat 自己补的头。这是近似值，所以接近阈值时可能出现误报或漏报。如果要提前预警，可以把 `response-header-warn-size` 调到比阈值小一些。

## 响应头 / cookie 黑名单

`creed.tracker.response-blacklist.*`：名单里的响应头和 cookie 一律不会出现在响应里。两个名单都为空（默认）时，过滤器直接放行，什么都不做。

```yaml
creed:
  tracker:
    response-blacklist:
      enabled: true                    # 默认 true；false = 整个功能不注册
      headers: [X-Powered-By, Server-Timing]   # 头名，不区分大小写；写 Set-Cookie 等于删掉所有 cookie
      cookies: [JSESSIONID]            # cookie 名，区分大小写；匹配 Set-Cookie 里 = 前面的名字
```

Servlet 没有 `removeHeader`，而且过滤器的"链后"代码执行时，响应常常已经提交（body 大、流式、`flushBuffer()`），提交后什么都删不掉。所以分三层：

1. **响应包装器**：应用或后面的过滤器调用 `setHeader` / `addHeader` / `set|addIntHeader` / `set|addDateHeader` / `addCookie` 时，被拉黑的直接丢弃，根本不会写进响应。提交前后都有效。
2. **请求包装器**：Tomcat 创建会话或换 id 时，会把 `JSESSIONID` 直接加在自己的响应上，绕过所有包装器。所以在 `getSession()` / `changeSessionId()` 之后立刻清理一次。
3. **清理**：进链前清一次（排在前面的过滤器已经加上的头），出链后、还没提交时再清一次。删除用的是 `setHeader(name, null)`（Servlet 6.1），被保留的 `Set-Cookie` 会重新加回去。

过滤器排在 `HIGHEST_PRECEDENCE + 2`，在 tracker（+3，它会加 sid cookie 和 `X-Session-Id`）和其他所有过滤器之前。所以 tracker 自己加的头也能拉黑。Logbook 在最内层，它记下的响应就是最终发出去的样子。

### 各个类的分工

| 类 | 作用 |
|---|---|
| `ResponseBlacklistProperties` | 绑定 `creed.tracker.response-blacklist.*`，只是配置 |
| `ResponseBlacklist` | **名单本身和判定规则**，加上第 3 层的清理。不依赖过滤器，三层共用同一个实例 |
| `BlacklistedResponse` | 第 1 层：响应包装器，每次写头时调用 `ResponseBlacklist.blocked(...)` 判断要不要丢 |
| `SessionScrubbingRequest` | 第 2 层：请求包装器，会话 cookie 刚加上就调用 `ResponseBlacklist.scrub(...)` |
| `ResponseBlacklistFilter` | 把上面几个串起来：进链前 `scrub`，用两个包装器跑链，出链后再 `scrub` |

`ResponseBlacklist` 负责的事：

- **规范化名单**：去掉空白和空项。头名统一转成小写，所以匹配不区分大小写，和 HTTP 一致。cookie 名保持原样，所以区分大小写，和浏览器一致。`isEmpty()` 为真时过滤器直接放行。
- **判定**：
  - `headerBlocked(name)`：按头名判断。
  - `cookieBlocked(cookieName)`：按 cookie 名判断。
  - `blocked(name, value)`：两者合起来判断。头名在名单里，或者它是一个 `Set-Cookie` 且 cookie 名在名单里，就算命中。cookie 名取 `Set-Cookie` 值里第一个 `=` 前面的部分（`cookieName("a=1; Path=/")` 得到 `a`），这样 `addHeader("Set-Cookie", …)` 和 `addCookie(…)` 走的是同一条规则。
- **清理（`scrub(response)`）**：把**已经在**响应上的违规条目删掉，也就是包装器没机会拦的那些：排在前面的过滤器加的，以及 Tomcat 自己加的 `JSESSIONID`。被拉黑的头用 `setHeader(name, null)` 删除（Servlet 6.1）。`Set-Cookie` 没法单条删除，所以先整个删掉，再把保留的逐条 `addHeader` 回去，顺序不变。响应已经提交时什么都不做，因为提交后删不掉。

### 为什么是真删，而不是覆盖 `getHeaderNames` / `getHeaders`

覆盖 getter 只改变了**通过包装器读取**时看到的结果，不改变发出去的内容。Tomcat 提交响应时，直接序列化它内部 `coyote.Response` 的头，不会调用任何包装器的 getter。

- **header 照样发出去**：内层的过滤器和 Logbook 读不到被藏的头，客户端却照样收到。日志说"没有"，实际已经发了，比不做还糟。
- **对会话 cookie 无效**：`JSESSIONID` 是 Tomcat 在 `Request.doGetSession()` 里直接加在自己的 connector Response 上的，根本不经过包装器。只有在它加完之后、提交之前把它从底层响应上真正删掉才有效，这正是 `SessionScrubbingRequest` 调用 `scrub` 的时机。
- **各层看到的数字一致**：因为是真删，每一层读到的都是同一份、也就是实际发出去的头。最外层的 `HeaderStatsFilter`（`+1`）量出来的 `headerBytes` / `cookies` 才可信。如果改成藏 getter，`+2` 以内和以外会看到两套数字，真实的是外层那套。

覆盖**请求**的 `getHeaders` 是另一回事：它只能对应用隐藏客户端发来的头，和响应里会发出什么无关。

管不到的：
- 排在它前面的过滤器在出链后才加的头；
- Tomcat 提交时自己加的头（`Date`、`Content-Type`、`Content-Length`、`Transfer-Encoding`）；
- `setContentType` / `setLocale` 之类的专用方法。

被丢弃的条目会在 logger `creed.tracker.response-blacklist` 上打 DEBUG。

可插拔：关闭用 `enabled: false`。要删除，删掉 `blacklist/` 整个包和 `AutoConfiguration.imports` 里那一行即可，其余代码不依赖它。

## 测试

```bash
mvn -pl creed-framework/creed-tracker test
```

- `TrackerFilterTest`：起点路径下发 cookie，已有 cookie 保持不变，非法 cookie 被忽略，context-path 的处理，`Secure` 跟随请求。
- `it/TrackerJourneyTest`：在 RANDOM_PORT 上启动真实 Tomcat，使用 splunk 风格。验证 inbound 请求/响应行带 sid，在虚拟线程上发出的 outbound 调用行不带 sid；验证响应头超过 8KB 时返回 500，同时请求行和 WARN 都记录了下来。

## 注意

- sid 只用来关联日志，**不是**身份凭证，不能用于鉴权。
- Logbook 的入站过滤器默认开启（`logbook.filter.enabled` 不写就是 `true`），排在过滤器链最后（`LOWEST_PRECEDENCE`）。顺序、写日志的时机，以及未处理异常时没有响应行、表单 `@RequestParam` 被读空这些坑，见 [docs/logbook-servlet-filter.md](docs/logbook-servlet-filter.md)。开启后，请求头里的令牌也会被打印，所以 `logbook.obfuscate.headers` 要把所有令牌头都列进去。veracode 的配置已经包含 `Authorization`、`Cookie`、`Set-Cookie`、`X-Jira-*`、`X-Confluence-*`。`Set-Cookie` 被脱敏后，sid 的值只会出现在 "journey started" 那一行。
- 自定义 `Sink` bean 会让 `TrackingSink` 失效，日志就不再带 `sid` 和 `direction`。
