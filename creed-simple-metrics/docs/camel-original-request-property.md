# 在每个 processor 里拿到原始 REST 请求：只读的 `originalRequest`

需求：`/camel/api/fulfillment` 的每个 processor（包括 multicast 分支和 wireTap）都要知道原始请求。本文记录
为什么 `getUnitOfWork().getOriginalInMessage()` 不行、统一的做法、`RoutePolicyFactory` 为什么能起作用、本模块两个
factory 的分工、对性能的影响，以及这个 property 能传到哪里、传不到哪里。实现见 `config/OriginalRequestRoutePolicyFactory`。
Camel 4.23.0 源码。

## 1. `getUnitOfWork().getOriginalInMessage()` 为什么不行

用一个复刻 fulfillment 结构的临时测试验证过（stream body → 模拟 json binding → multicast ×2 → wireTap）：

- **默认直接抛异常**：Camel 4 的 `allowUseOriginalMessage` 默认 `false`，`DefaultUnitOfWork.getOriginalInMessage()`
  抛 `IllegalStateException: AllowUseOriginalMessage is disabled`。当时项目里没有打开它，所以每个 processor 第一行就失败。
  （2026-11-06 起 `camel-context.xml` 设了 `allowUseOriginalMessage="true"`，按要求保留：不再抛异常，但下面的问题仍在，
  processor 仍应读 property。）
- **打开后也拿不到原始请求**：

  | 位置 | 拿到的"原始消息" |
  |---|---|
  | 第一个 processor | 原始 JSON |
  | multicast 分支、wireTap | 分叉那一刻的 body（已经是 Map） |
  | 主 exchange 上后面的 processor | 空字符串 |

  multicast 的每个分支和 wireTap 的副本都会新建自己的 UnitOfWork，它的 original 是新建时复制的 In 消息；主 exchange
  上的 original body 和当前 body 是同一个 stream cache，读过一次后再读就是空。打开开关还会让每个 exchange 都复制
  一份 In 消息，开销是全局的。

## 2. 做法：REST 入口统一存成 exchange property

`OriginalRequestRoutePolicyFactory`（`@Component`，`<camelContext>` 工厂 bean 自动发现，作用于所有 route，route 不用改）：

1. 只处理 `servlet:` 入口，每个 exchange 只存一次——嵌套的 `direct:` route 会再次触发 `onExchangeBegin`，看到
   property 已存在就跳过（和 `RestApiAuditRoutePolicyFactory` 同一套守卫）。
2. **时机在 REST binding 之前**：`RouteReifier` 先注册 route policy advice，再注册 `RestBindingAdvice`，所以此时 body
   还是原始请求，不是 `bindingMode="json"` 解析出的 Map。
3. body 是一次性的流：读成 String 后**放回 body**，binding 照样能解析；同时存进 `originalRequest`。
4. 只处理 JSON 请求（`Content-Type` 含 `json`）。multipart 上传（tutorial API-8）必须保留原来的流。

读取：

```java
import static com.creed.simple.config.OriginalRequestRoutePolicyFactory.originalRequest;
import static com.creed.simple.config.OriginalRequestRoutePolicyFactory.originalRequestInfo;

originalRequest(exchange)                          // 只要 body：没有 JSON 请求体时为 null
OriginalRequest r = originalRequestInfo(exchange); // 非 servlet: 入口时为 null
r.method(); r.uri(); r.query(); r.body();          // POST、/simple/camel/api/fulfillment、fail=catalog（没有时 null）、JSON 或 null
r.header("x-request-id");                          // 不区分大小写；没配置或请求里没有时为 null
```

### 请求行和 header（2026-12-03）

除了 body，还存了请求行（`CamelHttpMethod` / `CamelHttpUri`（无则 `CamelHttpPath`）/ `CamelHttpQuery`）和**配置里列出的**
请求 header，所以现在**每个** `servlet:` 请求都会存一份（GET、multipart 也存，只是 `body()` 为 null）。

- 列表：`creed.camel.original-request.headers`（`CREED_ORIGINAL_REQUEST_HEADERS`，逗号分隔，默认
  `Content-Type,Accept,Accept-Language,User-Agent,X-Request-Id,X-Correlation-Id,X-Channel`）。只列 processor 真要用的：每个请求都带一份。
- 从 exchange 上读，也就是 servlet filter（`creed.header-whitelist`）和 `RestHeaderFilterStrategy`（`inbound-denied`）之后：
  被它们拦掉的（`Authorization` 等）这里拿不到，列了也没用。
- 多值 header（camel-http 存成 List）拼成一个值，`", "` 分隔；`headers()` 是只读 Map，key 不区分大小写。
- 请求行也要在入口取：`fetch-*` route 会 `removeHeaders pattern="CamelHttp*"`。
- 对外类型是 `sealed interface OriginalRequest`，唯一实现是私有 record，所以仍然只有工厂类能创建。

### 为什么不直接存 Camel `Message`

问过（2026-12-03），按 Camel 4.23.0 源码否掉了：

1. **可变**：`setBody` / `setHeader` / `removeHeaders` 都在，只读保证没了；`safeCopy()` 返回同一个对象，`parallelProcessing`
   分支会并发写同一个 headers map（`CaseInsensitiveMap` 非线程安全）。改成每个分支 `copy()` 一次，开销就从"入口一次"变成"每个分支一次"。
2. **带着 Servlet 对象**：入口的 In 是 `HttpMessage`，它的 `copy()` → `newInstance()` = `new HttpMessage(request, response, …)`，
   副本仍持有 `HttpServletRequest` / `Response`。wireTap 在 `notify-poolB` 上可能晚于响应完成才跑，那时 Tomcat 已回收 request。
3. **`getExchange()` 指向父 exchange**（`copyFromWithNewBody` 带过去的），任何分支都能跨线程改它。

调用方真需要一个 `Message` 时，在用的地方从 `OriginalRequest` 临时 `new DefaultMessage(camelContext)` 装一个，用完即弃，别存回 exchange。

### 只读（2026-11-08）

原始请求不再存成普通 exchange property，而是 **safe-copy property**（`ExchangeExtension.setSafeCopyProperty`）：

- **route 代码改不到它**：safe-copy property 在 exchange 里单独一个 map，`setProperty` / `removeProperty` /
  `removeProperties("*")`（XML DSL 的 `<removeProperties pattern="*"/>`）都不碰这个 map；值是只有工厂类能创建的
  不可变 record，key 是私有的。要改它只能显式调用内部 API `getExchangeExtension()`，不会是误操作。
- **副本照样带着**：`AbstractExchange` 的拷贝构造会复制 safe-copy property，所以 multicast 分支、wireTap 副本
  （`Exchange.copy()` / `createCorrelatedCopy`）都能读到。
- 普通 property 做不到只读：properties 就是一个普通 Map，而 `DefaultExchange` 是 `final`，没有可拦截的写入点。
- 代价：Simple 的 `${exchangeProperty.originalRequest}` 读不到它，XML 里要用就调 `originalRequest(exchange)`（如 `${bean:...}`）。
- 测试：`OriginalRequestRoutePolicyFactoryTest`（8 个：`setProperty` / `removeProperties("*")` 之后、`parallelProcessing`
  multicast 两个分支各自尝试删除 / 覆盖之后、wireTap 副本里，读到的都是原始请求；只存一次；只处理 servlet，body 只存 JSON；
  请求行 + 只存配置的 header、大小写、多值；之后改 header / 删 `Camel*` 不影响，`headers()` 改不了）。

## 3. `RoutePolicyFactory` 为什么能起作用

一条链，从 Spring bean 到每次请求的回调：

1. **发现**：classic `<camelContext>` 的工厂 bean `AbstractCamelContextFactoryBean`（camel-core-xml）在初始化时
   `getRegistry().findByTypeWithName(RoutePolicyFactory.class)`，把 Spring 容器里每个 `RoutePolicyFactory` 加进
   `CamelContext.addRoutePolicyFactory(...)`。所以只要是 `@Component` 就生效，不用在 XML 里引用。启动日志可以确认：

   ```
   Using custom RoutePolicyFactory with id: originalRequestRoutePolicyFactory and implementation: ...
   Using custom RoutePolicyFactory with id: restApiAuditRoutePolicyFactory and implementation: ...
   ```

2. **每条 route 装一次**：`RouteReifier` 创建每条 route 时，对每个 factory 调 `createRoutePolicy(context, routeId, definition)`，
   返回的 policy 放进这条 route 的 policy 列表，再 `internal.addRoutePolicyAdvice(...)` 装到 route 的
   `CamelInternalProcessor` 上。作用于**所有** route（REST route、`direct:` route、tutorial route……），这是在 route
   **创建时**做的，不是每次请求做。本模块两个 factory 都返回同一个 policy 实例，不按 route 区分。
3. **每次进入 route 回调**：`CamelInternalProcessor.RoutePolicyAdvice` 在 exchange 进入这条 route 时（`before()`）依次调
   每个 policy 的 `onExchangeBegin(route, exchange)`，离开时（`after()`）调 `onExchangeDone`。
4. **顺序**：同一个 `RouteReifier` 里，policy advice 先于 `RestBindingAdvice` 注册，advice 的 `before()` 按注册顺序执行——
   所以 `onExchangeBegin` 看到的是 binding 之前的原始 body。

由此来的三个特性：

- **一个 exchange 会触发多次。** fulfillment 一次请求会进入 7 条 route（REST route → `fulfillment` → 两个 fetch → 两个
  enrich → notification），每次进入都回调一次，multicast 分支和 wireTap 副本进入 `direct:` route 也一样。所以两个 policy
  都要守卫：`getFromEndpoint()` 以 `servlet:` 开头（副本也继承了这个 from endpoint），再用一个 exchange property 判断
  "已经做过"（副本也复制了这个 property，于是跳过）。
- **`onExchangeBegin` 里的异常会被吞掉**：`RoutePolicyAdvice` 捕获后只打一条 WARN（"This exception will be ignored"），
  请求照常继续。policy 不能用来拦截请求；如果读 body 失败，后面的 binding 可能拿到一个已经被读过的流。
- **回调在调用方线程上同步执行**：REST route 的回调在 Tomcat 的请求线程上，分支的在 `agg-poolA` 上——policy 里的代码直接
  算进请求耗时，所以必须便宜。

## 4. 本模块的两个 `RoutePolicyFactory`

两者机制和守卫相同（只处理 `servlet:` 入口、每个 exchange 只做一次），做的事不同：

| | `RestApiAuditRoutePolicyFactory` | `OriginalRequestRoutePolicyFactory` |
|---|---|---|
| 目的 | 每个 REST 请求结束时打一行审计日志 | 让每个 processor 都能拿到原始请求体 |
| `onExchangeBegin` 做什么 | 记下 `CamelHttpMethod` / `CamelHttpUri` / `CamelHttpQuery`，挂一个 `RestApiAuditSynchronization`（`addOnCompletion`） | 记下请求行 + 配置的 header，JSON 时读 body 成 String、放回 body，一起存成只读的 safe-copy property |
| "已做过"的标记 | property `CreedRestApiAuditAttached` | `originalRequestInfo(exchange) != null` |
| 为什么必须在入口做 | 后面的 `fetch-*` route 会 `removeHeaders pattern="CamelHttp*"`，到结束时请求行已经没了 | binding 之后 body 变成 Map，原始流也已读完 |
| 输出 | 请求结束（UnitOfWork 完成）时：`CAMEL-AUDIT POST /camel/api/fulfillment status=200 in 27ms exchangeId=... route=...`，失败是 WARN | 不输出，只留下 property 给后面的 processor 用 |
| 适用请求 | 所有 REST 请求 | 所有 REST 请求；body 只存 `Content-Type` 含 `json` 的 |

二者互不依赖，顺序无关。

## 5. 对性能的影响

按代码路径分析，未做基准测试：

- **装配**：每条 route 创建时调一次 `createRoutePolicy`，启动期开销，可以忽略。
- **每次进入 route，每个 policy**：一次 `onExchangeBegin` + 一次 `onExchangeDone`（`RoutePolicySupport` 默认空实现）。
  守卫不通过时只是一次字符串 `startsWith` 加一次 property 查找就返回。fulfillment 一次请求进入 7 条 route、两个 policy，
  共约 14 次这样的调用，和一次下游 HTTP 调用（毫秒级）比可以忽略。
- **真正有成本的只有 `OriginalRequestRoutePolicyFactory` 的那一次**：
  - 把请求体整个读成一个 String（一次拷贝，内存 ≈ body 大小），并一直留到 exchange 结束；
  - 之后 binding 解析的是这个 String 而不是流——解析工作量相同，只是不再走 stream cache。

  对 JSON 接口没问题；大请求体（几 MB 以上）会占同等内存，这类接口应排除在外（现在已经排除了非 JSON 请求）。
  - 请求行 + header（2026-12-03 起，每个 REST 请求）：配置里每个名字一次 header 查找，加一个小的 `TreeMap`——几个字符串，可以忽略。
- **对比 `allowUseOriginalMessage="true"`**（现在 `camel-context.xml` 里是打开的，这部分开销当前确实存在）：那个开关会给**每个** exchange——包括每个 multicast 分支和 wireTap 副本——新建
  UnitOfWork 时都复制一份 In 消息（必要时还要缓存流），而且拿到的内容还不对（见第 1 节）。property 方案只在入口复制一次，
  副本之间共享同一个 String 引用。
- **`RestApiAuditRoutePolicyFactory`**：每个请求读 3 个 header、挂一个回调，结束时打一行日志，开销同样可以忽略。

## 6. property 能传到哪里

property 挂在 exchange 上：后面处理的还是这个 exchange、或者是 Camel 从它复制出来的 exchange，就能拿到；Camel
新建 exchange、或者出了 JVM，就拿不到。**和同步还是异步无关。**

能拿到：

| 场景 | 原因 | 依据 |
|---|---|---|
| 同一 route 里依次执行的 processor、bean | 一直是同一个 exchange 对象 | 实测 |
| 进入另一条 route（`direct:`） | 还是同一个 exchange | 实测 |
| `multicast`（包括 `parallelProcessing` 在别的线程池） | 每个分支是副本，复制时带上 property | 实测（`agg-poolA`） |
| `wireTap`（默认 `copy="true"`） | `configureCopyExchange` → `createCorrelatedCopy`，property 一起复制 | 实测（`notify-poolB`） |
| `split`、`recipientList`、`enrich` | 和 multicast 一样复制 exchange | 按源码机制，未实测 |
| `onCompletion`、`onException`、`doTry`/`doCatch` | 同一个 exchange | 按机制 |

拿不到：

| 场景 | 原因 |
|---|---|
| `wireTap copy="false"` | `configureNewExchange` 新建一个空 exchange，不带任何 property |
| processor 里用 `ProducerTemplate` 发起调用 | 新建 exchange（如 `tutorial/service/RemoteCallService`），被调用的 route 里没有 |
| 自定义 `AggregationStrategy` 自己 new exchange 当结果 | 汇总结果里没有；现有 strategy 返回已有的 exchange，所以还在 |
| 发到外部系统（http / jms / kafka …），或从别的 consumer 进来 | property 只在本进程内存里，不上线路 |
| 非 REST 入口（timer 等） | 根本没存（请求体不是 JSON 时请求行和 header 有，`body()` 为 null） |

`ProducerTemplate` 那一侧需要的话，发送前手动带过去：

```java
producerTemplate.send(uri, e -> {
    OriginalRequestRoutePolicyFactory.carryOver(exchange, e);   // 目标已有时不覆盖
    // ...
});
```

另外几点：

- **复制是浅拷贝**，副本和原 exchange 共享同一个不可变 record（`safeCopy()` 返回自身），并行分支之间互不影响。
- 分支里的 `setProperty("originalRequest", …)` 只是新建一个同名的普通 property，`originalRequest(exchange)` 不读它。
- 每个请求的 body 在内存里留到 exchange 结束——JSON 接口没问题，不适合很大的请求体。

## 7. 验证

2026-11-06，`:8096`，连运行中的 catalog（18081）/ order（18091）：

- 成功路径：请求处理、两个下游调用分支、filter、shipping、risk、wireTap（`PlainProcessor`）7 个步骤，跑在 servlet
  线程、`agg-poolA`、`notify-poolB` 上，打印的都是各自请求的完整原始 JSON。
- 失败路径（`failCatalog=true`）：`failureResponseProcessor` 也拿到了；`failCatalog` 被正确读到，说明 binding 不受影响。
- `GET /api/hello`、API-8 multipart 上传：200，不受影响。
