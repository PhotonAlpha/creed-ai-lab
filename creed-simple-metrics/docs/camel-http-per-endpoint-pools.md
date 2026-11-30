# camel-http：按接口隔离连接池

> 2026-11-11，2026-12-01 更新。相关代码：`config/CamelHttpComponents.java`（统一工厂）、`config/CamelConfig.java`
> （`ManualHttpComponents`：每个组件手写 bean）、`config/NamedHttpComponentRegistrar.java`（**已弃用**，可选的按配置注册，
> §10）、`lb/ManagedHttpClientPool.java`（池子）。测试：`CamelHttpComponentsTest`、`CamelConfigHttpComponentsTest`、
> `NamedHttpComponentRegistrarTest`。源码依据：camel-http **4.23.0**、httpclient5 **5.6.4**。

## 1. 问题

所有 camel-http 端点（`<to uri="https://catalog-resource/...">`）共用一个组件 `http` / `https`，也就共用一个
连接池 `camelHttpPool`。同一个集群的慢接口（批量导出、报表）和快接口（实时查询）抢同一批连接：慢接口把池占满时，
实时接口在 `connection-request-timeout` 上排队失败（[connection-pool-tuning.md](connection-pool-tuning.md) §1 的现象）。

目标：**同一个集群的不同接口可以用不同的连接池**，例如 `catalog-resource` 的 `/bulk` 和 `/items` 分开。

## 2. 前提：camel-http 的连接池挂在哪里

| 事实 | 源码位置（camel-http 4.23.0） |
|---|---|
| 组件只负责创建端点；端点在**第一次调用**时才用自己的连接池建 HttpClient | `HttpEndpoint.getHttpClient()` / `createHttpClient()` |
| 端点的连接池默认取组件的 `clientConnectionManager` | `HttpComponent.createConnectionManager()` |
| 只有**组件的那个池**才被当作共享池（`setConnectionManagerShared(true)`） | `HttpEndpoint.createHttpClient()`：`getComponent().getClientConnectionManager() == getClientConnectionManager()` |
| 端点停止时，**不是组件的池就关掉** | `HttpEndpoint.doStop()`：`!= clientConnectionManager` → `close()` |
| 组件停止时关掉组件的池 | `HttpComponent.doStop()` |
| 是否走 TLS 由 `uri.startsWith("https")` 决定 | `HttpHelper.isSecureConnection`（camel-http-base） |
| URI 剩余部分写明的协议优先 | `HttpComponent.createEndpoint()`：`remaining.startsWith("http:") \|\| remaining.startsWith("https:")` |

最后两条决定了组件命名的写法（§5）；中间两条决定了「换池」的做法有没有坑（§3）。

## 3. 三种做法对比

### 3.1 同一个 `https` 组件，按 URI 里的 service-id 选池

覆写 `HttpComponent.createEndpoint`，按 `endpoint.getHttpUri().getHost()`（即 service-id）把端点的池换掉。

- 优点：URI 一处不改；池跟着 service-id 走，组件名和主机名不可能写错；新增集群只加配置。
- 缺点：
  - 只能**按集群**隔离，同一集群的批量接口和实时接口仍然共用一个池——**不满足本需求**。
  - 换上去的池不是组件的池，§2 第 3、4 行生效：任何一个端点停止（路由移除、`toD` 端点被缓存淘汰）都会把兄弟端点
    还在用的池关掉。必须包一层 `close()` 为空的委托，并在 configurer 里 `setConnectionManagerShared(true)`。
  - 依赖 `HttpEndpoint` 关池的内部逻辑，升级 Camel 时要回归。

### 3.2 端点参数 `clientConnectionManager=#bean`

- 优点：不写代码。
- 缺点：每个 URI 都要改；§2 的关池问题同 3.1，而且没有地方加包装。

### 3.3 每个隔离单元一个组件 bean（**采用**）

每个隔离单元（如 `catalog-bulk`）注册一个独立的 `HttpComponent` bean，自带连接池；路由用
`catalog-bulk:https://catalog-resource/api/catalog/bulk` 选择它。

- 优点：
  - **按接口**隔离：组件选择写在每个 `<to>` 上，同一集群的不同接口可以各用各的池。
  - 完全按 Camel 的设计使用：池挂在组件上，端点自动视为共享，端点停止不会关池，只有组件停止才关
    （默认组件也是这样）。不需要子类改池、不需要包装类。
  - 路由里一眼看出走哪个池。
- 缺点（及处理）：

| 缺点 | 处理 |
|---|---|
| 组件名写成 `catalog-bulk://...` 会因 `startsWith("https")` 失败而**悄悄走明文 HTTP** | 具名组件拒绝不带协议的 URI，启动 / 首次解析时直接报错（§5） |
| 组件级配置（route planner、Logbook、observation、lbAudit、超时）每个组件都要一份，容易漏 | 统一由 `CamelHttpComponents` 工厂生成，默认组件也用它 |
| 每加一个隔离单元要写 bean | 在 `CamelConfig.ManualHttpComponents` 手写（池 + 组件 + RestTemplate 三个 bean）；配置了却没写 bean 的名字启动时 WARN。也可以打开已弃用的 `NamedHttpComponentRegistrar` 自动注册（§10） |
| 组件名和 service-id 可能对不上（`catalog-bulk:https://order-resource/...`） | 不拦：组件代表「一类调用」而不是集群，允许多个集群共用一个批量池；靠代码评审 |
| 用了新组件的 URI 要改 | 只改需要隔离的那几个接口，其余仍是 `https://...` |

### 3.4 小结

| | 3.1 按 service-id 选池 | 3.2 端点参数 | 3.3 多个组件 bean |
|---|---|---|---|
| 隔离粒度 | 集群 | 接口 | 接口 |
| 改 URI | 不改 | 每个都改 | 只改要隔离的 |
| 端点停止关池的坑 | 有，需包装 | 有，无处包装 | 无 |
| 依赖 Camel 内部行为 | 是 | 是 | 否（只用公开扩展点） |
| 组件名 / 主机名写错 | 不可能 | 可能 | 可能 |
| TLS 判断的坑 | 无 | 无 | 有，已加校验 |
| 新增 | 只加配置 | 改 URI | 只加配置 + 改要隔离的 URI |

只需要按集群隔离时 3.1 更省事；本需求是按接口隔离，所以选 3.3。两者也可以组合（默认按集群，少数接口再用具名组件），
目前没有这个需要，没有实现 3.1。

## 4. 社区做法

- **同一组件注册多个实例、用不同名字区分**是 Camel 的常规做法：最常见的例子是两个 JMS / ActiveMQ 组件
  `activemq` 和 `activemq2` 各连一个 broker，路由用 `activemq2:queue:...` 选择；《Apache Camel Developer's
  Cookbook》也把「同一组件以不同 id 实例化多次」列为标准用法。Camel 在 registry 里按 bean 名查找组件，这也是本模块
  `@Bean(name = {"http", "https"})` 能生效的原因。
- **`<自定义名>:https://...` 这种写法 camel-http 官方文档没有写**，是 `HttpComponent.createEndpoint` 源码里的
  行为（URI 剩余部分写明的协议优先）。因此用测试锁住：`CamelHttpComponentsTest.anEndpointRidesItsComponentsPoolOverHttps`
  断言 `catalog-bulk:https://...` 解析出 `https` 的 `httpUri`；升级 Camel 时这条测试会先报。
- Spring 侧：bean 名允许 `-`（`catalog-bulk`），Camel 组件名里带 `-` 也很常见（`aws2-s3`、`spring-rabbitmq`）。
  注意 bean 名**不是** `catalog:https`——`:https://...` 是 URI 的一部分，组件（bean）名只是冒号前那段。
- camel-spring-boot 的 `camel.component.<name>.*` 配置只作用于它自动配置的组件；自己注册的具名组件不读这些键，
  配置走本模块的 `creed.camel.http-components.<name>.*`。

## 5. 命名规则与 TLS 校验

- 组件名 = URI scheme：小写字母开头，只含小写字母、数字、`+ - .`；不能是 `http` / `https`（那是默认组件），不能和已有
  bean 重名。违反时启动失败，消息指出是哪个配置键。
- 端点必须写协议：`catalog-bulk:https://catalog-resource/...`（或 `catalog-bulk:http://...`）。
  写成 `catalog-bulk://catalog-resource/...` 时，`PooledHttpComponent` 在创建端点时抛
  `IllegalArgumentException`（Camel 包成 `ResolveEndpointFailedException`），而不是让它以明文 HTTP 发给 mTLS 下游。

## 6. 配置与用法

```yaml
creed:
  camel:
    http:                       # 默认组件 http / https 的池，也是具名组件的兜底
      max-total: 50
      max-per-route: 20
      response-timeout: 10s
    http-components:
      catalog-bulk:             # 组件名；只写和默认池不同的键
        max-total: 10
        max-per-route: 5
        response-timeout: 60s
```

```xml
<!-- 批量：独立的小池 + 长超时 -->
<to uri="catalog-bulk:https://catalog-resource/api/catalog/bulk?skipRequestHeaders=true&amp;skipResponseHeaders=true"/>
<!-- 实时：仍走默认池 -->
<to uri="https://catalog-resource/api/catalog/items?skipRequestHeaders=true&amp;skipResponseHeaders=true"/>
```

- 键与 `HttpPoolProperties` 相同（池大小、四个超时、TTL、validate、max-idle、eviction-interval）。
  **未写的键继承 `creed.camel.http.*`**，再没有才用 record 默认值（`CamelHttpComponents.named`）。
- route planner（Spring Cloud LoadBalancer）、粘性路由、Logbook、`http.client.request` 观测、lbAudit 与默认组件完全相同。
- `ProducerTemplate` 同样适用：`producerTemplate.send("catalog-bulk:https://catalog-resource/...", ...)`。

## 7. 每个组件的 bean

2026-11-30 起每个组件都在 `CamelConfig.ManualHttpComponents` 里**手写**，三个 bean：

| Bean | 默认组件 | `catalog-bulk` | 作用 |
|---|---|---|---|
| 连接池 `ManagedHttpClientPool` | `camelHttpClientPool` | `catalogBulkClientPool` | mTLS 池（`creed.partner.client-bundle`）+ `IdleConnectionEvictor` + 指标（是 `MeterBinder`）+ 给 RestTemplate 的 request factory；`destroyMethod = "close"` |
| camel-http 组件 `PooledHttpComponent` | `http`（别名 `https`） | `catalog-bulk` | 用上面那个池；具名组件拒绝不写协议的 URI |
| `RestTemplate` | `camelHttpRestTemplate` | `catalogBulkRestTemplate` | 同一个池；`LoadBalancerInterceptor` + 审计拦截器 + observation |

- **池子归 Spring 管**：清理线程、指标、关闭都在 `ManagedHttpClientPool`，组件本身不再有 evictor，也不绑定指标。
  指标标签不变：`camelHttpPool`、`camelHttpPool-<name>`（`PoolMetricNames`）。
- **RestTemplate 共用池子是过渡方案**，最终都走 camel-http。两类客户端只有 keep-alive 不同：组件用 HttpClient 默认策略，
  RestTemplate 用池子的 `keep-alive` 上限；mTLS、超时相同。
- **Camel 停止时也会关这个池子（已接受）**：`HttpComponent.doStop()` 会关闭它手上的池子。这里组件只在停机时被停止
  （没有 `camel-management`，也没有代码调用 `removeComponent`；停/删/暂停路由、停 endpoint 都不会停组件），之后 Spring 的
  `close()` 再关一次，什么也不做（hc5 `closed.compareAndSet`）。代价是停机那一刻正在跑的 RestTemplate 调用可能报
  "Connection pool shut down"。如果 RestTemplate 以后要长期保留，需要把 `PooledHttpComponent.doStop()` 的保护加回来：
  调用 `super.doStop()` 期间把池子置空，**调用完再放回去**（晚于组件停止的 `HttpEndpoint` 发现池子不是组件那个引用，就会关掉它）。
- **加一个具名组件**：yml 里加 `creed.camel.http-components.<name>` 块，再在 `ManualHttpComponents` 里照着
  `catalog-bulk` 写三个 bean，并把名字加进 `WIRED`。只写了配置、没写 bean 的名字，启动时 WARN。
- **开关**：`creed.camel.http-components-registrar.enabled=true` 时手写的 bean 全部关闭，改由已弃用的 registrar 按配置
  注册（§10）。两条路径会注册同名 bean，不能同时打开。

演变：2026-11-27 之前默认组件是 `CamelConfig` 里的四个 `@Bean`（池 / evictor / 指标 / 组件），具名组件由 registrar 注册，
两份 wiring 读配置的方式开始不一致，于是统一由 registrar 注册、组件自己持有池栈；2026-11-30 改回手写 `@Bean`，并为了
RestTemplate 共用把池子交给 Spring；2026-12-01 registrar 也改用 `ManagedHttpClientPool`，"组件持有池子"的模式删除。

## 8. 验证

- `CamelHttpComponentsTest`（真实 `DefaultCamelContext`）：
  - `catalog-bulk:https://...` 用 `catalog-bulk` 的池且是 https，`https://...` 用默认池；
  - `catalog-bulk://...` 被拒绝，`catalog-bulk:http://...` 可用；
  - 两个端点共用 `catalog-bulk` 的池，停掉一个后池仍可租借；Camel 停止后池关闭（`HttpComponent.doStop()`，已接受，见 §7）；
  - 配置继承：具名块 > `creed.camel.http` > record 默认值；
  - 非法名字（大写、下划线、数字开头、`http`、`https`）被拒绝。
- `CamelConfigHttpComponentsTest`（手写的 bean）：`http` / `catalog-bulk` 各有自己的 `ManagedHttpClientPool`；指标只由池子
  bean 绑定一次；Camel 按 scheme 解析到对应组件；每个 RestTemplate 用对应组件的池；Spring 关闭 context 时关池；Camel 停止也会
  关池（固定这个已接受的行为）；打开 registrar 开关后手写的 bean 不再注册。
- `NamedHttpComponentRegistrarTest`（已弃用的 registrar）：不配置时只有默认组件 `http`（`https` 是别名）；默认池绑定
  `creed.camel.http.*`，未写的键用 record 默认值（50 / 20）；每个具名组件有自己的池子 bean（`<name>ClientPool`），配置叠在
  默认块上；指标标签各自独立；Camel 按 bean 名解析到组件，组件用的就是池子 bean 的那个池；context 关闭时 Spring 关池；
  与已有 bean 重名时启动失败。
- 合并默认组件之后再次实际运行（2026-11-27，当时组件自己持有池子；2026-11-30 之后的结构**没有**实际运行验证过）：启动日志里两行 `Registering camel-http component`（`http`、
  `catalog-bulk`）；Prometheus 中 `camelHttpPool` 为 50、`camelHttpPool-catalog-bulk` 为 10；`catalog-bulk` 没有路由使用，
  所以没有它的 evictor 线程；SIGTERM 时两行 `Shutting down ClientConnectionManager`。

- 整个应用实际运行（2026-11-11）：catalog、order 用 `primary` 启动，simple-metrics 通过启动参数声明 `catalog-bulk`
  （`max-total=4`、`max-per-route=2`、`response-timeout=60s`），临时把 `fetch-catalog` 改成 `catalog-bulk:https://...`
  （验证后已改回）：
  - `GET /simple/camel/api/catalog` 三次都是 200；lbAudit 日志 `pool[route 1/2 …; total 1/4 …]`，正是 `catalog-bulk` 的上限；
  - Prometheus：`httpcomponents_httpclient_pool_total_max{httpclient="camelHttpPool-catalog-bulk"} 4`，它有 1 条连接，
    默认 `camelHttpPool` 为 0；`http_client_request_seconds_count{net_peer_name="catalog-resource"}` 照常计数；
  - `POST /fulfillment` 的批量拉取日志来自 `LoadBalancerAuditInterceptor`（RestClient），两个 camel-http 池都没有新连接；
  - SIGTERM 关闭时两个池各由自己的组件关闭（两行 `Shutting down ClientConnectionManager`），没有异常。

## 9. 未做的事

- 现有路由**一个都没改**：`camel-context.xml` 里的 camel-http 调用都是实时 / 事务调用；批量拉取
  （`fetch-catalog-bulk` / `fetch-order-bulk`）走的是 `RemoteClusterProcessor` 的 `@LoadBalanced` RestClient，
  不经过 camel-http。要隔离哪个接口，配置一个名字并把那个 `<to>` 改成 `<name>:https://...` 即可。
- 没有按 service-id 自动选池（3.1）。
- 现在还没有代码使用 `camelHttpRestTemplate` / `catalogBulkRestTemplate`，它们是给迁移期调用方准备的。

## 10. 源码说明：`NamedHttpComponentRegistrar`（已弃用，可选）

> 2026-11-30 起标记 `@Deprecated`，默认不注册。打开方式：`creed.camel.http-components-registrar.enabled=true`
> （`CamelConfig` 里的 `@ConditionalOnProperty`），此时 `ManualHttpComponents` 的手写 bean 全部关闭。它注册的结构和手写的
> 一样（池子 bean + 组件），只是**不注册 RestTemplate**。

文件：`src/main/java/com/creed/simple/config/NamedHttpComponentRegistrar.java`，由 `CamelConfig.namedHttpComponentRegistrar()`
注册。和它配套的是 `CamelHttpComponents`（名字校验、属性绑定、组件工厂）。RestClient 那一侧的同构实现是
`lb/NamedRestClientRegistrar`，见 `docs/lb-rest-client-named-pools.md`。

### 10.1 为什么是 `BeanDefinitionRegistryPostProcessor`

bean 的个数和名字取决于配置（`creed.camel.http-components` 下有几个键就注册几组），没法写成固定的 `@Bean` 方法。
`BeanDefinitionRegistryPostProcessor` 在**所有 bean 实例化之前**运行，能往 registry 里加 bean 定义。之后这些 bean
和手写的 `@Bean` 没有区别：能被注入、被 Camel 的 Spring registry 按名字查到、被 Boot 的 `MeterBinder` 收集。

两个由此带来的约束：

- **`static @Bean`**（`CamelConfig` 里）。post-processor 必须很早实例化；如果是非静态方法，Spring 得先创建
  `CamelConfig` 实例，它的 `@Value` / 注入还没就绪，启动日志会出现 "is not eligible for getting processed by all
  BeanPostProcessors"。
- **不能注入任何 bean。** 它运行时其他 bean 都还没创建，所以只实现 `EnvironmentAware`（读配置）和
  `BeanFactoryAware`（之后取 bean），协作对象一律放进 supplier，**到 bean 被实例化时才取**（10.3）。

### 10.2 `postProcessBeanDefinitionRegistry`：默认组件、具名组件

```java
register(registry, "http", false, CamelHttpComponents.defaults(environment));   // ① 默认组件
registry.registerAlias("http", "https");
for (String name : CamelHttpComponents.names(environment)) {                     // ② 具名组件
    register(registry, name, true, CamelHttpComponents.named(environment, name));
}
```

1. 默认组件和具名组件走同一个 `register`，区别只有两点：配置前缀（`creed.camel.http` 或叠加后的具名块），以及
   具名组件要求 URI 写明协议。
2. `CamelHttpComponents.names` 用 `Binder` 把 `creed.camel.http-components` 绑成 `Map<String, Object>`，只取键。
   此时 `@ConfigurationProperties` 还没生效，只能直接读 `Environment`。每个名字经 `requireValidName` 校验：
   必须是合法 URI scheme（`[a-z][a-z0-9+.-]*`），不能是 `http` / `https`；不合法就启动失败，消息里带配置键。
3. 组件名和池子 bean 名撞上已有 bean 或别名（`requireFree`）直接失败，而不是悄悄覆盖。
4. `postProcessBeanFactory` 什么也不做，所有注册都在上一步完成。

camel-http-starter 不冲突：它的自动配置只注册 `ComponentCustomizer`，不会用 `@ConditionalOnMissingBean` 自己建组件 bean。

### 10.3 `register`：池子 bean + 组件 bean

```java
registry.registerBeanDefinition(poolName, ManagedHttpClientPool 定义，supplier = createPool(...), destroyMethod "close");
registry.registerBeanDefinition(name, PooledHttpComponent 定义，supplier = createComponent(..., getBean(poolName)),
                                      dependsOn(poolName));
```

- **池子 bean 名**：默认组件 `camelHttpClientPool`（和手写的一致），具名组件 `<name>ClientPool`。刻意不用 `<name>Pool`，
  那是 `NamedRestClientRegistrar` 给 `creed.partner.rest-clients.<name>` 用的名字。
- **`dependsOn(poolName)`**：supplier 里用 `getBean` 取池子，Spring 不会因此登记依赖；显式声明后，销毁时先销毁组件、再关池子。
- **属性在注册时就绑好**（`props` 是普通值），一个键写错，启动时就失败，而不是等到第一次调用。
  `named()` 调用 `HttpPoolProperties.layered(env, 具名前缀, 默认前缀)`：两组 `ConfigurationPropertySource`
  按顺序叠在一起，先找到的键生效，所以具名块只需写和默认池不同的键。
- **协作 bean 在 supplier 里取**（`SslBundles`、`ClientTlsPolicy`、`LoadBalancerRoutePlanner`、`ObservationRegistry`、
  `Logbook`、`CircuitBreakerRegistry`），因为注册时它们还不存在。
- **`Shared`**：route planner、observation、Logbook、`creed.audit.pool-stats.*`、熔断器这些是所有组件共用的设置，
  打包传给 `CamelHttpComponents.create` / `createNamed`，两者走同一个 `configure()`，所以每个组件都有完全相同的
  exec chain（Logbook → 熔断器 → observation → lbAudit）、route planner 和超时。手写的 `ManualHttpComponents` 也走这两个方法。
  pool-stats 两个值用 `Binder` 而不是 `Environment.getProperty` 读，因为 `"1s"` 要靠 Boot 的转换才能变成 `Duration`。

### 10.4 `PooledHttpComponent`

只剩一件事：`createEndpoint`（仅具名组件）要求 URI 剩余部分以 `https:` / `http:` 开头。camel-http 判断走不走 TLS，只看
`uri.startsWith("https")`（`HttpHelper.isSecureConnection`），所以 `catalog-bulk://catalog-resource/...` 会以明文发给 mTLS
下游，这里在创建端点时直接拒绝。池子的清理、指标、关闭都在 `ManagedHttpClientPool`（§7）。

### 10.5 （registrar 打开时）加一个具名组件会发生什么

1. 在 yml 里加 `creed.camel.http-components.<name>` 块，只写不同的键。
2. 启动：名字校验、属性绑定、注册池子和组件两个 bean，日志 `Registering camel-http component '<name>' on pool bean
   '<name>ClientPool' (…)`；Prometheus 出现 `httpclient="camelHttpPool-<name>"` 的序列。
3. 把要隔离的 `<to>` 改成 `<name>:https://<service-id>/...`。不改路由，新组件就不会被用到，只是多一个空池；
   池子的清理线程照样运行（它属于 Spring 的池子 bean）。
