# camel-http：熔断（resilience4j CircuitBreaker）

> 2026-11-29。代码：`config/CircuitBreakerExecHandler.java`（exec chain 里的熔断器）、`config/CamelHttpComponents.java`
> （装配，`circuitBreakerEnabled` 按 component 开关）、`config/CamelConfig.java`（手写的组件 bean；已弃用的
> `NamedHttpComponentRegistrar` 同样处理）、`config/CircuitBreakerMetricsConfiguration.java`
> （指标）。测试：`CircuitBreakerExecHandlerTest`（真实 Camel + camel-http + 本地 HTTP 服务器）、`CircuitBreakerMetricsTest`
> （Boot 4 真实的指标自动配置）。resilience4j **2.3.0**（Spring Cloud BOM），httpclient5 **5.6.4**。
> 暂不做 bulkhead：以后只对部分 cluster 开启，放在 `resilience4j.bulkhead.instances.<name>`。

## 1. 粒度：component × 集群

一个熔断器对应一个 **camel-http component × 下游 service-id**，名字 `<component>-<service-id>`：

| 端点 | 熔断器 |
|---|---|
| `<to uri="https://catalog-resource/..."/>` | `http-catalog-resource`（默认 component 叫 `http`，`https` 是它的别名） |
| `<to uri="catalog-bulk:https://catalog-resource/..."/>` | `catalog-bulk-catalog-resource` |
| `http://127.0.0.1:18081/...`（不是 service-id、带端口） | `http-127.0.0.1:18081` |

- **按集群，不按实例**：在 RETRY 之前，请求里还是逻辑上的 service-id（route planner 建连时才挑实例）。坏实例由 LB 健康检查
  处理；熔断器回答的是"从这个池调这个集群还行不行"。
- **按 component 隔离**：bulk 池的熔断器打开，实时池（同一集群）照常 —— 与 [camel-http-per-endpoint-pools.md](camel-http-per-endpoint-pools.md)
  拆池的目的一致。

## 2. 在 exec chain 里的位置

```
logbook (first) → REDIRECT → circuitBreaker (before RETRY) → RETRY → micrometer observation → … → lbAudit (last)
```

- **RETRY 之外 = 一次操作计一次**：hc5 默认的重试策略对 503 会重试一次（间隔 1 秒）。实测 4 次 503 调用打到服务器
  8 次，熔断器记 4 次失败 —— 调用方看到的结果。放在 RETRY 之内，一次失败的操作会被记 N 次，熔断器过早打开。
- **打开时什么都不发**：`CallNotPermittedException`（RuntimeException）在发出请求之前抛出 —— 没有连接、没有 Logbook 请求行、
  没有 `http.client.request` 观测（它在 RETRY 之内）。拒绝次数只在熔断器自己的指标里（`kind="not_permitted"`）。
- camel-http 把它放进 exchange，和连接失败一样：没有 `doCatch` 的路由（`fetch-catalog` 等）回 500，审计行是
  `CAMEL-AUDIT … status=500 FAILED in 0ms error=…CallNotPermittedException: CircuitBreaker 'http-catalog-resource' is OPEN…`；
  有 `doCatch java.lang.Exception` 的（checkout、reserve）走各自的失败映射。

## 3. 什么算失败

| 结果 | 熔断器 |
|---|---|
| 异常：`IOException`（拒绝连接、reset、超时）、`HttpException`、RuntimeException | `onError` |
| 5xx 响应 | `onError(DownstreamServerErrorException(status))` —— 只是记录，不抛出，响应原样返回 |
| 4xx 响应 | `onSuccess` —— 调用方的问题 |

`record-exceptions` / `ignore-exceptions` / `record-failure-predicate` 作用在上表的异常类型上。例如只想忽略 501：
在 `record-failure-predicate` 里判断 `DownstreamServerErrorException.status()`。**设了 `record-exceptions` 时要把
`CircuitBreakerExecHandler$DownstreamServerErrorException` 列进去**，否则 5xx 不再算失败。

耗时 = 到收到响应头为止：chain 返回时 camel-http 还没读 body，`slow-call-duration-threshold` 量的是首字节时间。

## 4. 熔断器看不到的失败：整个集群没有可用实例

LB 健康检查把一个集群的实例全部剔除时，`LoadBalancerRoutePlanner.determineRoute` 抛出
`No alive instances available for service '…'`。这发生在 hc5 `InternalHttpClient.doExecute` 里、**exec chain 开始之前**，
熔断器不会被调用（实测：两个实例都没启动，25 次调用全部 500，`/actuator/circuitbreakers` 为空）。

这是有意不处理的：这种情况已经是 0ms 快速失败，效果等同于熔断打开；如果也计入熔断器，实例恢复后熔断器还会再拦
`wait-duration-in-open-state`（30s）。熔断器负责的是**实例被认为健康、业务调用却在失败**的情况。
复现熔断要让 LB 交出实例：`PUT /simple/admin/lb/health-check?enabled=false`（见 camel-http-loadbalancer.md 运行时开关）。

## 5. 配置

```yaml
creed:
  camel:
    http:
      circuit-breaker:
        enabled: true            # CREED_CAMEL_HTTP_CIRCUIT_BREAKER_ENABLED；所有 component 的默认值
    http-components:
      catalog-bulk:
        circuit-breaker:
          enabled: false         # 单个 component 关掉（不设 = 继承上面）

resilience4j:
  circuitbreaker:
    configs:
      default:                   # 每个 <component>-<service-id> 熔断器的默认配置
        sliding-window-size: 50  # CREED_CAMEL_CB_WINDOW
        minimum-number-of-calls: 20
        failure-rate-threshold: 50
        wait-duration-in-open-state: 30s
    instances:
      catalog-bulk-catalog-resource:   # 覆盖某一个；启动时就创建，第一次调用前 /actuator/circuitbreakers 就能看到
        failure-rate-threshold: 30
```

关掉的 component 不加 handler（exec chain 里没有这一环），registry 里也不会有它的熔断器。
开着熔断却没有 `CircuitBreakerRegistry` bean 时启动失败 —— 不会悄悄不熔断。

## 6. 指标与端点

Prometheus（实测，`/simple/actuator/prometheus`）：

```
resilience4j_circuitbreaker_state{name="http-catalog-resource",state="open"} 1.0
resilience4j_circuitbreaker_failure_rate{name="http-catalog-resource"} 100.0
resilience4j_circuitbreaker_calls_seconds_count{kind="failed",name="http-catalog-resource"} 20
resilience4j_circuitbreaker_not_permitted_calls_total{kind="not_permitted",name="http-catalog-resource"} 6.0
resilience4j_circuitbreaker_buffered_calls{kind="failed",name="http-catalog-resource"} 20.0
resilience4j_circuitbreaker_slow_call_rate{name="http-catalog-resource"} 0.0
```

端点：`/simple/actuator/circuitbreakers`、`/simple/actuator/circuitbreakerevents`（暴露配置已是 `*`）。

Splunk：`creed-common-metrics` 的 `ActuatorMetricsLogger` 每个周期（`creed.metrics.jvm-memory.interval-ms`，默认 10s）把所有
`resilience4j.*` 指标打到 `METRICS` logger，名字和上面一致，例如
`actuator-metrics metric=resilience4j_circuitbreaker_state application=creed-simple-metrics name=http-catalog-resource state=open value=1.0`；
状态只打当前那一个。查询：`metric=resilience4j_circuitbreaker_state value=1 | stats latest(state) by name`。

**这些指标是 `CircuitBreakerMetricsConfiguration` 绑的，不是 resilience4j 自带的。** resilience4j-spring-boot3 2.3.0 的
`CircuitBreakerMetricsAutoConfiguration` 在 Boot 4 上什么都不绑：它排在 Boot 3 的
`org.springframework.boot.actuate.autoconfigure.metrics.MetricsAutoConfiguration` 之后，这个类在 Boot 4 里搬走了，
排序被忽略，它按字母序排在前面（`io.github…` < `org.springframework…`），`@ConditionalOnBean(MeterRegistry)` 判断时还没有
registry。不报错，没有指标。`CircuitBreakerMetricsTest#resilience4jsOwnMetricsConfigurationBindsNothingOnBoot4` 固定了这个
事实 —— resilience4j 支持 Boot 4 后它会失败，届时删掉我们自己的 binder。

`TaggedCircuitBreakerMetrics` 监听 registry 的新增事件，所以第一次调用时才创建的熔断器也有指标。
只有 `name` 一个标签（池指标是 `httpclient=camelHttpPool-<name>`）：没有加 `component` / `cluster` 标签，因为
`instances.*` 里启动时创建的熔断器不带这些标签，同名指标标签集不同会被 Prometheus 注册表拒绝。

resilience4j 自带的健康检查同样针对 Boot 3，不生效；`register-health-indicator: false`。熔断打开也不应该让本节点
在 httpd / LB 里变成 DOWN。

## 7. 以后

- **503 而不是 500**：熔断打开是"暂时不可用"，可以在 `<camelContext>` 加 `onException(CallNotPermittedException)` 转成
  503 + `Retry-After`。注意它会影响 multicast 分支（`direct:fetch-*` 被聚合路由复用）的结果，要单独验证。
- **bulkhead（只对部分 cluster）**：放在同一个 handler 里，`Bulkhead(CircuitBreaker(call))`，按名字查
  `resilience4j.bulkhead.instances.<name>`，没声明的名字不加 bulkhead；`max-concurrent-calls` ≤ 池的 `max-per-route`，
  否则请求先在池里排队，bulkhead 永远满不了；许可要在响应 entity 关闭时才释放（chain 返回时 body 还没读）。
  指标同样要自己绑（`TaggedBulkheadMetrics`），理由同 §6。
