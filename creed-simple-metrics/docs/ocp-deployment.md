# creed-simple-metrics 部署到 OpenShift（方案 a：Kubernetes 服务发现）

> 2026-12-12。本地已验证：单元测试，以及用 `ocp` profile 在本机启动 jar（第 7 节）。
> **还没有在真实集群上 apply 过**（CRC 未启动），第 5 节的命令按 OCP 4.22 / CRC 2.64 的行为编写。

## 0. 改了什么

| 位置 | 内容 |
|---|---|
| `src/main/resources/application-ocp.yml` | OpenShift 上所有环境共用的配置（第 2.4 节） |
| `src/main/resources/logback-spring.xml` | `<springProfile name="ocp">`：只输出到控制台，不声明任何文件 appender |
| `pom.xml` | `spring-cloud-starter-kubernetes-client`（5.0.3，由 Spring Cloud 2025.1.3 BOM 管理） |
| `lb/OcpServiceNameTlsConfiguration` + `lb/ServiceNameHostnameVerifier` | `ocp` profile 的出站 TLS：连接 pod IP，按它所属 Service 的名字校验证书（第 4 节） |
| `lb/StickyMetadataServiceInstanceListSupplier` | sticky 的 key 可配置（`creed.lb.sticky.metadata-key`），并会查 pod 的 label / annotation（第 3.4 节） |
| `openshift-learning/manifests/simple-metrics/` | `Dockerfile`、`base/`（kustomize）、`downstream-contract.yaml` |
| 测试 | `OcpProfileConfigurationTest`（读取 manifests 里的 ConfigMap，校验最终生效的配置）、`ServiceNameHostnameVerifierTest`，以及 sticky 相关的两个新用例 |

本地运行的行为不变：`application.yml` 一行没动，`ocp` 以外的 profile 照旧写日志文件，照旧使用静态注册表。

## 1. 部署后的样子

```
浏览器 / 调用方
   │ https://simple-metrics-creed-lab.apps-crc.testing/simple/...
   ▼
Route (passthrough, HAProxy 不解 TLS)
   ▼
Service simple-metrics :8096 ──► Pod simple-metrics ×2 ── :8096 HTTPS 业务 (creed-partner-server 证书)
                                     │                 └─ :8097 HTTP actuator（探针 / Prometheus，不走 Route）
                                     │
                                     │ ① 服务发现：Kubernetes API（informer 缓存）
                                     │    Service catalog-resource ─► EndpointSlices ─► 就绪 Pod 的 IP:port
                                     │ ② LB 选中一个 Pod（健康检查 → 缓存 → payment 的 sticky 过滤，链路不变）
                                     │ ③ 直接连 Pod IP；TLS 按 catalog-resource.creed-lab.svc 校验证书
                                     ▼
                     Pod catalog-resource-xxx (10.128.2.17:8443) …
```

## 2. 配置从哪里来：ConfigMap / Secret 的原理

### 2.1 ConfigMap 和 Secret 是什么

- **它们是 API 对象**，和 Deployment 一样存放在 etcd 里，按 namespace 隔离，单个对象最大 1 MiB。
- **ConfigMap 的 `data`** 是字符串键值对。键可以是文件名，值可以是一整份 yml 文件。
- **Secret 的 `data`** 是 base64 编码的。**base64 只是编码，不是加密**：
  - 有权限 `get secret` 的人都能看到明文；
  - etcd 里存的是否加密，取决于集群有没有开 encryption at rest；
  - 真正的保护手段是 RBAC：Secret 的读权限要比 ConfigMap 收得更紧。
- **两者都只是数据。** Kubernetes 不知道应用会怎么用它们，也不会通知应用内容变了。

### 2.2 kubelet 怎么把它们放进容器

应用（Spring Boot）**不会去访问 Kubernetes API**。Pod 调度到节点之后，由该节点的 kubelet 把内容交给容器，有两种方式：

| 方式 | 写法 | 容器里看到什么 | ConfigMap 改了之后 |
|---|---|---|---|
| 环境变量 | `env.valueFrom` / `envFrom` | 进程启动时的环境变量 | **永远不变**，只有重建 Pod 才会更新 |
| 卷 | `volumes[].configMap` / `.secret` + `volumeMounts` | 一个目录，每个 key 是一个文件，文件内容就是值；Secret 已经被解码成明文 | 文件会被**原子替换**，有延迟（见下文） |

卷的实现细节（排查时用得上）：

```
/etc/creed/config/
├── ..2026_12_12_10_00_00.123456789/      真正的数据目录（带时间戳）
│   └── application-ocp.yml
├── ..data -> ..2026_12_12_10_00_00.123456789
└── application-ocp.yml -> ..data/application-ocp.yml
```

- **更新是原子的。** kubelet 先写好一个新的时间戳目录，再把 `..data` 这个软链接一次性切换过去，所以读文件的进程不会读到写了一半的内容。
- **更新有延迟。** kubelet 定期同步，还有本地缓存，一般要几十秒到一两分钟，变更才会出现在 Pod 里。
- **`subPath` 挂载永远不会更新。** 它直接绑定当时的那个文件，不经过 `..data` 软链接。所以 `deployment.yaml` 里一律按目录挂载。
- **`optional: true`** 表示对象不存在时 Pod 照样启动。本模块的 ConfigMap 里放着 `creed.jwt.issuer`，缺了它应用就没法正常工作，所以这里**没有**设 optional。
- **随机 UID 的影响。** OpenShift 用随机 UID 运行容器，挂载的文件对 GID 0 可读，`readOnly: true` 不影响读。

### 2.3 Spring Boot 怎么读

全部发生在 `SpringApplication.run()` → `prepareEnvironment()` 这一步，早于任何 bean 的创建：

1. **环境变量**由 `SystemEnvironmentPropertySource` 读取。读取时支持宽松绑定：查 `creed.rootPath` 时会尝试 `CREED_ROOTPATH`，所以 `SPRING_PROFILES_ACTIVE` 这类变量可以直接起作用。
2. **配置文件**由 `ConfigDataEnvironmentPostProcessor` 读取，读取范围包括：
   - jar 里的 `application.yml`；
   - 激活的 profile 对应的 `application-<profile>.yml`；
   - `spring.config.additional-location` 指定的目录。本模块通过环境变量 `SPRING_CONFIG_ADDITIONAL_LOCATION=optional:file:/etc/creed/config/` 指定。
   - `spring.config.import` 引入的内容。本模块引入的是 `optional:configtree:/etc/creed/secrets/`，读取方式是**文件名就是属性名，文件内容就是值**。
3. **之后**，`@Value` 和 `@ConfigurationProperties` 在 `refresh()` 阶段从这个 `Environment` 里取值。
4. **只读一次。** ConfigMap 改了以后，挂载的文件会更新，但应用不会重新读取。要生效必须执行 `oc rollout restart deploy/simple-metrics`。如果需要热更新，得引入 spring-cloud-kubernetes 的 config / reload 功能，本模块没有引入。

**优先级（高的覆盖低的），以本模块为例：**

```
命令行参数
  > 环境变量            SPRING_PROFILES_ACTIVE、SPRING_CLOUD_CONFIG_ENABLED、CREED_*（deployment.yaml）
  > jar 外的 profile 文件  /etc/creed/config/application-ocp.yml   ← ConfigMap
  > configtree 引入      /etc/creed/secrets/*                    ← Secret（被引入的文档 > 引入它的文档）
  > jar 内 application-ocp.yml
  > jar 内 application.yml
```

**容易踩的四个坑**（`OcpProfileConfigurationTest` 已经把它们固定下来）：

- **list 会被整体替换，map 会被合并。** 所以 `application-ocp.yml` 里用 `catalog-resource: []` 就能清空 `application.yml` 中的 localhost 列表。但要注意：`Environment.getProperty("...catalog-resource[0].uri")` 仍然能查到底层那份旧值，只有通过 Binder 绑定时才会看到替换后的结果。
- **map 的 key 里有 `/`、`:` 这类字符时，必须用方括号括起来**，否则这些字符会被**静默删掉**。例如 `"[creed.io/discovery]": "true"`，不加括号的话 key 会变成 `creed.iodiscovery`，而且不会报任何错。
- **占位符不写默认值，就是一种"必填"检查。** `application-ocp.yml` 里写的是 `issuer: ${CREED_JWT_ISSUER}`：ConfigMap 和环境变量都没给值时，第一次读取就会报 `Could not resolve placeholder 'CREED_JWT_ISSUER'`，不会悄悄退回到 localhost。
- **用 `SPRING_PROFILES_ACTIVE` 指定 profile，会替换掉 `application.yml` 里的 `spring.profiles.active: local`。** 而 prometheus 是通过 `local` 这个 group 带进来的，所以要写成 `ocp,prometheus`。

### 2.4 本模块的四个来源

| 来源 | 挂载位置或注入方式 | 内容 |
|---|---|---|
| jar 内 `application-ocp.yml` | 打进镜像 | 所有环境共用：清空静态注册表、Kubernetes 发现参数、`creed.rootPath=/etc/creed/pki`、关闭 mod_cluster、TLS 校验名模板、sticky key、actuator 单独使用 8097 端口且只暴露 health/info/prometheus/metrics、优雅停机 |
| ConfigMap `simple-metrics-config` | `/etc/creed/config/application-ocp.yml` | 各环境不同的值：JWT issuer（等于 Route 地址）、采样率……**只写需要覆盖的 key** |
| Secret `simple-metrics-passwords` | `/etc/creed/secrets/`（configtree） | `CREED_ORDER_KEYSTORE_PASSWORD`、`CREED_ORDER_TRUSTSTORE_PASSWORD`。文件名必须和 `SslBundleConfiguration` 里 `@Value` 读取的名字完全一致 |
| Secret `simple-metrics-pki` | `/etc/creed/pki/` | 4 个 `.p12` 文件。文件名由 `SslBundleConfiguration` 在代码里写死。**server keystore 同时也是 JWT 的签名密钥** |

注意：`SslBundleConfiguration` 读取密码时带有默认值 `changeit`。如果 Secret 没挂上，它会**静默**使用 `changeit`。这是现有代码的行为，见第 8 节待办。

## 3. Kubernetes 服务发现（方案 a）

### 3.1 为什么要用它
两条下游调用链路（camel-http 的 `LoadBalancerRoutePlanner`，和 `@LoadBalanced RestClient`）、健康检查、sticky 过滤，全都基于 Spring Cloud 的 `DiscoveryClient` 接口。在 OCP 上，Pod 的 IP 随时会变，静态列表写不出来。spring-cloud-kubernetes 提供了一个 `DiscoveryClient` 的实现，返回的是"Service 后面当前已就绪的 Pod 的 IP 和端口"。上面那些链路一行代码都不用改。

### 3.2 它是怎么工作的
- **只在集群里生效。** 自动配置带有 `@ConditionalOnCloudPlatform(KUBERNETES)` 条件：只有存在 `KUBERNETES_SERVICE_HOST` 这个环境变量（也就是在集群里）时才会启用，本地运行时不会生效。
- **数据来自 informer。** 它 list + watch 本 namespace 的 Services 和 EndpointSlices（配置了 `use-endpoint-slices: true`），缓存在内存里。所以 `getServices()` 和 `getInstances()` 都是查内存，`LoadBalancerRoutePlanner` 每个请求调用一次 `getServices()` 也没有性能问题。
- **只发现打了标签的 Service。** 配置了 `service-labels: {"[creed.io/discovery]": "true"}`，只有带这个 label 的 Service 才算 service-id，namespace 里的其他 Service 不会出现在 `getServices()` 里。
- **端口和协议。** 实例的端口取 Service 上名为 `https` 的端口（`primary-port-name`）。端口名叫 `https`，或者端口号是 443/8443，实例就会被标记为 `secure`。也就是说，"TLS 跟随实例"这条规则依然成立。
- **只返回就绪的 Pod。** EndpointSlices 里只包含 Ready 的 Pod，readiness 不通过的 Pod 不会出现在列表里。我们自己的健康检查（`update-results-list: false` 那一套）仍然保留，作为第二道防线。

### 3.3 静态列表怎么关掉
Spring Cloud 用 `CompositeDiscoveryClient` 把所有 `DiscoveryClient` 组合起来，**依次询问，返回第一个非空的结果**。`application-ocp.yml` 把 `SimpleDiscoveryClient` 里的三个列表都设成了 `[]`，所以对每个 service-id，它都返回空，请求就落到 Kubernetes 那一个上。

### 3.4 payment 的 sticky 路由
- **sticky 值必须在 Pod 自己身上。** 原来的 stickyId 是写在静态列表每个实例的 `metadata.stickyId` 里的，每个实例一个值。在 OCP 上，这个值只能来自 Pod 本身。
- **库源码里发现的问题。** spring-cloud-kubernetes 5.0.3 会把 Pod 的 labels 和 annotations 放进 `KubernetesServiceInstance.podMetadata()`，但**只把 `zone` 这一个 label 复制进 `getMetadata()`**。所以原来的 sticky 过滤器只看 `getMetadata()` 是找不到这个值的。现在改成依次查找：`getMetadata()` → Pod labels → Pod annotations。
- **为什么必须用 StatefulSet。** Deployment 创建的 Pod 共用同一份模板，没法给每个 Pod 不同的 label。StatefulSet 的 Pod 会自动带上 `statefulset.kubernetes.io/pod-name=payment-resource-N` 这个 label。`application-ocp.yml` 把 sticky key 配成了这个 label：调用方带上 `Cookie: stickyId=payment-resource-1`，请求就会被固定到这个 Pod。
- **语义变化。** stickyId 从原来那串不透明的 64 位十六进制值，变成了 **Pod 名**。调用方需要知道这一点。
- **为什么不用 annotation。** Pod 的 label 值最长 63 个字符，原来的 stickyId 是 64 个字符，放不进 label。用 annotation 又没办法给每个 Pod 单独设置。
- 下游需要满足的条件写在 `openshift-learning/manifests/simple-metrics/downstream-contract.yaml`。

### 3.5 RBAC
`base/rbac.yaml` 授予 ServiceAccount `simple-metrics` 在**本 namespace** 内读取 `services`、`endpoints`、`endpointslices`、`pods` 的权限（get / list / watch）。读 pods 是因为 sticky 要用到 Pod 的 label。不需要 ClusterRole。

## 4. TLS：连接的是 Pod IP，校验的是 Service 名

- **问题。** 下游实例的 host 现在是 Pod IP。hc5 校验证书时用的名字，默认就是连接时的 host（`HttpRoute.getTargetName()` 为空时退回到 target host，见 `DefaultHttpClientConnectionOperator`）。没有哪张证书会带 Pod IP 的 SAN。有三条链路受影响：
  - camel-http 的 route planner；
  - `@LoadBalanced RestClient`：它在 hc5 拿到请求之前就已经把 URI 改成了 Pod IP；
  - **LB 健康检查**：它请求的是 `<实例 URI>/actuator/health`。只要这里失败，所有实例都会被判定为不健康，结果是每个请求都报 `NoAvailableInstanceException`。
- **处理方式。** `ocp` profile 下注册一个 `ClientTlsPolicy` bean：`OcpServiceNameTlsConfiguration`。所有出站连接池都通过 `ClientTlsPolicy.resolve` 获取 TLS 配置，所以这三条链路都会用上它。它的做法是：
  - **信任库不变**：和 STRICT 一样，只信任客户端 bundle 里的 Creed CA。
  - **主机名校验**由 `ServiceNameHostnameVerifier` 完成。如果 host 是一个 IP，就在 `DiscoveryClient` 里查这个 IP 属于哪个 Service，然后按 `creed.lb.tls-server-name`（默认 `{serviceId}.{namespace}.svc`）生成的名字去校验证书。
  - **身份仍然绑定到具体服务**：catalog 的证书冒充不了 payment 的 Pod。
  - 如果 host 是域名，或者是一个不属于任何 Service 的 IP，就照原来的方式校验。
- **对下游证书的要求。** 证书 SAN 里必须有 `DNS:<service>.<namespace>.svc`。现在 `CA-Generation.sh` 签出的是 `DNS:<name>,DNS:localhost`，**要补上这个名字**（第 8 节待办）。
- **sit 和 ocp 不能同时激活。** `sit` 和 `ocp` 一起激活会产生两个 `ClientTlsPolicy` bean，启动直接失败。这是 `ClientTlsPolicy` 的既定规则：系统不应该在两种信任配置之间自己挑一个。
- **入站方向。** Route 使用 `passthrough`，HAProxy 不解开 TLS，由 Pod 自己的证书（`creed-partner-server`）应答。不能用 `edge`：那样到 Pod 这一段是明文 HTTP，而 8096 只接受 HTTPS。如果用 `reencrypt`，需要把 Creed CA 配置为 `destinationCACertificate`。

## 5. 部署步骤（CRC，namespace `creed-lab`）

```bash
# 1. 构建 jar（repackage 已绑定，target/*.jar 可以直接 java -jar）
export JAVA_HOME=/Users/ethan/Desktop/workspace/tools/jdk/jdk-25.0.3+9/Contents/Home
mvn -q -pl creed-simple-metrics -am -DskipTests package

# 2. 构建镜像：构建上下文只放 jar 和 Dockerfile
CTX=tmp/sm-image && rm -rf $CTX && mkdir -p $CTX
cp creed-simple-metrics/target/creed-simple-metrics-1.0.0-SNAPSHOT.jar $CTX/app.jar
cp openshift-learning/manifests/simple-metrics/Dockerfile $CTX/
oc new-build --binary --strategy=docker --name=simple-metrics -n creed-lab   # 只需执行一次
oc start-build simple-metrics --from-dir=$CTX --follow -n creed-lab

# 3. 两个 Secret（不提交到 git）。文件名必须和 SslBundleConfiguration 里写死的一致
P=.support/scripts/pki
oc create secret generic simple-metrics-pki -n creed-lab \
  --from-file=$P/creed-gateway-partner-keystore.p12 --from-file=$P/creed-gateway-partner-truststore.p12 \
  --from-file=$P/creed-gateway-partner-CLI-keystore.p12 --from-file=$P/creed-gateway-partner-CLI-truststore.p12
oc create secret generic simple-metrics-passwords -n creed-lab \
  --from-literal=CREED_ORDER_KEYSTORE_PASSWORD='…' --from-literal=CREED_ORDER_TRUSTSTORE_PASSWORD='…'

# 4. 其余资源
oc apply -k openshift-learning/manifests/simple-metrics/base -n creed-lab

# 5. 检查
oc get route simple-metrics -n creed-lab -o jsonpath='{.spec.host}'   # 必须和 ConfigMap 里 creed.jwt.issuer 的 host 一致
oc logs deploy/simple-metrics -n creed-lab | grep -E "Profile 'ocp'|Started|Tomcat started"
curl -k https://$(oc get route simple-metrics -n creed-lab -o jsonpath='{.spec.host}')/simple/camel/api/hello
oc exec deploy/simple-metrics -- curl -s localhost:8097/actuator/health/readiness

# 修改 ConfigMap 之后
oc apply -k openshift-learning/manifests/simple-metrics/base -n creed-lab && oc rollout restart deploy/simple-metrics -n creed-lab
```

下游服务（catalog / order / payment）也必须部署在同一个 namespace，并按 `downstream-contract.yaml` 的约定配置：Service 名等于 service-id、带 `creed.io/discovery` 标签、端口名为 `https`、证书 SAN 正确、payment 使用 StatefulSet。在它们部署之前，simple-metrics 能正常启动，但下游调用会返回 `NoAvailableInstanceException`。

## 6. Deployment 里的几个设定

- **探针**：全部走 8097 管理端口（纯 HTTP，没有暴露给 Route）。`startupProbe` 最多等 3 分钟，因为要等 Camel context 启动、informer 首次同步完成（`wait-cache-ready` 默认 true，超时 60s）。
- **优雅停机**：执行顺序是：
  1. 运行 `preStop sleep 5`，在这 5 秒里 Pod 继续正常处理请求；
  2. 这段时间里 EndpointSlice 删除该 Pod 的消息传播到路由器和各个客户端；
  3. 然后进程收到 SIGTERM，Spring 开始优雅停机，最多等 20s。

  `terminationGracePeriodSeconds: 40` 必须大于这两者之和。
- **日志**：`ocp` profile 下只输出到控制台。`METRICS` 和 Logbook 审计日志仍然使用各自的 logger 名，在日志平台上按 logger 名过滤就能区分。
- **资源**：request 设为 512Mi，limit 设为 1Gi。`-XX:MaxRAMPercentage=75` 在 Dockerfile 里设置。

## 7. 已经验证过的

| 验证项 | 结果 |
|---|---|
| `ServiceNameHostnameVerifierTest`（5 个用例） | Pod IP 按 Service 名校验通过；别的服务的证书过不了；陌生 IP 和域名的校验方式不变 |
| sticky 相关用例（Pod label 匹配、annotation、metadata 优先） | 通过 |
| `OcpProfileConfigurationTest`（4 个用例；直接读取 `base/configmap.yaml`） | 静态注册表被清空；路径是绝对路径；ConfigMap 按 key 覆盖了 jar 里的值；缺 issuer 时报错；`local` profile 不受影响 |
| 本机以 `ocp,prometheus` 启动 jar（模拟 ConfigMap 目录和 configtree 目录） | 8096 HTTPS，`/simple/camel/api/hello` 返回 200；8097 HTTP，liveness / readiness / prometheus 都是 200，`env` 返回 404；8096 上没有 actuator；工作目录里没有写出日志文件；Kubernetes 发现没有激活（本机不在集群里） |
| 本机以 `local` profile 启动 | 三个日志文件照常生成 |
| `kubectl kustomize base` | 渲染出 7 个对象，没有报错 |

**没验证过的**：在真实集群上 apply；informer 的 RBAC 是否足够；Pod IP 到 Service 名的映射在真实 EndpointSlices 下的表现；HAProxy passthrough 的实际行为。

## 8. 待办和风险

1. **下游服务还没有 OCP 部署。** 包括它们的 Service、证书 SAN（`CA-Generation.sh` 要加上 `DNS:<svc>.<ns>.svc`）、payment 改成 StatefulSet、`/actuator/health` 能通过 https 端口访问。
2. **`LoadBalancerRoutePlanner` 碰到未注册的 host 会走 DNS（这是改动之前就有的问题）。** 当前代码对未注册的 host 调用 `directPlanner`，而 skill 和 `LoadBalancerRoutePlannerTest` 要求的是"拒绝"。这两个测试在 HEAD 上就是失败的。在集群里，DNS 可以解析任何 Service 名，这意味着一个写错的 service-id 会带着 mTLS 客户端证书连到别的 Service 上。**上 OCP 之前要先修好。**
3. **`changeit` 默认值。** `SslBundleConfiguration` 读密码时带有 `:changeit` 默认值，Secret 没挂上也不会报错。建议去掉默认值，并把 `CREED_ORDER_*` 这个名字（从 order 模块复制过来的）改掉。
4. **sticky 的语义变成了 Pod 名**（第 3.4 节）。调用方生成 cookie 的方式需要跟着改。
5. **cookie 黑名单的响应头预算。** "代理只允许 30 个头"这个前提原本是针对 httpd 的，现在前面的代理换成了 HAProxy，它有自己的 `tune.bufsize` / `maxrewrite`，需要重新测 `max-response-headers` 和头大小。
6. **Prometheus。** 8097 端口已经在 Service 上暴露，但还没写 `ServiceMonitor`（要求集群开启了 user workload monitoring）。
7. **JWT issuer** 必须和 Route 的 host 完全一致。如果 Route 改成自定义域名，ConfigMap 要一起改。
