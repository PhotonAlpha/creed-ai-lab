# creed-resource-security 部署到 OpenShift

清单在 `openshift-learning/manifests/resource-security/`：

| 文件 | 内容 |
|---|---|
| `Dockerfile` | `ubi9/openjdk-21-runtime` + 可执行 jar；`LOGGING_FILE_PATH=/tmp/logs`、`OTEL_SDK_DISABLED=true` |
| `base/application-ocp.yml` | ConfigMap `resource-security-config` 的内容（`configMapGenerator` 生成，名字带内容哈希）：issuer、key 别名、token 有效期、日志级别 |
| `base/deployment.yaml` | 2 副本，profile `ocp`，挂载 ConfigMap 和两个 Secret，探针、优雅停机、非 root |
| `base/service.yaml` | `resource-security:8080` → 容器 `http`（18113） |
| `base/route.yaml` | edge TLS，`resource-security-creed-lab.apps-crc.testing` |
| `base/kustomization.yaml` | 上面这些；**两个 Secret 不在 git 里**，按 §3 用 `oc create secret` 创建 |
| `overlays/{sit,uat,prod}/` | 每个环境一份：namespace `creed-lab-<env>`，**整份替换** `application-ocp.yml`，Route host、副本数、镜像 tag；prod 另有 resources、反亲和、PDB。做法和原因：`openshift-learning/08-cd-gitops.md` 进阶练习 1 |

## 1. 配置从哪里来

profile `ocp`（jar 里的 `application-ocp.yml`）只做一件事：把三个挂载目录接到 Spring 的配置上。

| Pod 内路径 | 来源 | Spring 怎么读 | 内容 |
|---|---|---|---|
| `/etc/creed/config/` | ConfigMap `resource-security-config` | `SPRING_CONFIG_ADDITIONAL_LOCATION=optional:file:/etc/creed/config/` | `application-ocp.yml`，覆盖 jar 里的同名文件 |
| `/etc/creed/secrets/` | Secret `resource-security-passwords` | `spring.config.import: optional:configtree:/etc/creed/secrets/` | 文件名 = 属性名：`CREED_SECURITY_JWT_KEYSTORE_PASSWORD` |
| `/etc/creed/pki/` | Secret `resource-security-jwt-key` | SSL bundle `creed-security-jwt` 的 `keystore.location` | `jwt-keystore.p12`，签名 / 验签用的 RSA 私钥 |

优先级（高 → 低）：环境变量 > ConfigMap 的 `application-ocp.yml` > configtree（Secret）> jar 里的 `application-ocp.yml` >
jar 里的 `application.yml`。被 import 的 configtree 排在 import 它的那个文件（jar 的 `application-ocp.yml`）上面。
完整的加载过程和实测顺序见 §2。

几条规则：
- **挂目录，不用 `subPath`**：`subPath` 挂载的文件永远不会随 ConfigMap 更新。
- **配置只在启动时读一次**：改 ConfigMap 或 Secret 后要 `oc rollout restart deploy/resource-security`。
- **Secret 只是 base64，不是加密**：能 `oc get secret -o yaml` 的人就能看到密码，用 RBAC 控制谁能读。
- **密码不进环境变量**：用 configtree 文件，`/actuator/env` 和 `oc describe pod` 里都不会出现。
- **`ocp` 没有密码默认值**：jar 的 `application.yml` 里那个 `changeit` 不能签真实 token。
  - Deployment 显式列出了 Secret 的 key（`items`）。Secret 里缺这个 key 时，Pod 在挂载阶段就停住，事件里会写
    `couldn't find key`。
  - 如果仍然带着错误的密码启动，`JwtConfiguration` 的报错会指向这个属性和两个 Secret。不加这层处理时，Spring 会把
    无法解析的 `${…}` 原样当作密码，报错只有一句 "keystore password was incorrect"。
- **issuer 必填**：`creed.jwt.issuer` 在 `ocp` 下没有默认值，由 ConfigMap 给出，必须等于 Route 的
  `https://<host>/api/security`。`OcpProfileTest` 会检查这两处是否一致。
- **`dev-token` 永远不要在集群上打开**：它允许任何人签发任意 scope 的 token。Deployment 只设置 `ocp`，测试也检查了这一点。

## 2. 启动时配置是怎么进入应用的（原理）

一句话：ConfigMap 里的 `application-ocp.yml` 和 Secret（configtree）都在 **`SpringApplication.run()` 的
`prepareEnvironment` 阶段**读进 `Environment`，这时还没有 `ApplicationContext`，也没有任何 bean；之后容器 `refresh()`
创建 bean 时，`@ConfigurationProperties` 再从已经准备好的 `Environment` 里取值。签名密钥 `jwt-keystore.p12` 是例外，
它不是配置，要等到创建 SSL bundle 的 bean 时才按路径打开。

```
kubelet 挂载卷、设置 env ──► JVM 启动 ──► prepareEnvironment ──────────────────────────► refresh() ─────────────► Started
                                         │ ① 基础属性源（命令行、系统属性、环境变量）      │ ⑥ 绑定 @ConfigurationProperties
                                         │ ② ConfigData：找位置 → 读 application.yml       │ ⑦ SslBundles 打开 .p12
                                         │ ③ 定 profile                                    │ ⑧ JwtConfiguration 取私钥
                                         │ ④ 读 application-<profile>.yml（jar + ConfigMap）│
                                         │ ⑤ 处理 spring.config.import → configtree        │
```

### 2.1 JVM 启动之前：Pod 把材料备好

kubelet 在启动容器**之前**完成两件事，所以 JVM 一启动，这些都已经存在：

| 准备的东西 | 来源（`deployment.yaml`） |
|---|---|
| `/etc/creed/config/application-ocp.yml` | ConfigMap `resource-security-config-<hash>`，挂成目录 |
| `/etc/creed/secrets/CREED_SECURITY_JWT_KEYSTORE_PASSWORD` | Secret `resource-security-passwords`，`items` 显式列出这个 key |
| `/etc/creed/pki/jwt-keystore.p12` | Secret `resource-security-jwt-key` |
| `SPRING_PROFILES_ACTIVE=ocp`、`SPRING_CONFIG_ADDITIONAL_LOCATION=optional:file:/etc/creed/config/` | `env` |

Secret 缺了 `items` 里列出的 key 时，Pod 在这一步就停住（事件 `couldn't find key`），JVM 根本不会启动。

### 2.2 ① 基础属性源

`prepareEnvironment` 先创建 `StandardServletEnvironment`，放入 `commandLineArgs`、`systemProperties`、`systemEnvironment`、
`random`。此时上面两个环境变量只是 `systemEnvironment` 里的两个普通值，还没有被解释成"profile"或"配置位置"。

### 2.3 ②–⑤ `ConfigDataEnvironmentPostProcessor`

`SpringApplication` 发布 `ApplicationEnvironmentPreparedEvent`，`EnvironmentPostProcessorApplicationListener` 依次调用各个
`EnvironmentPostProcessor`，其中 `ConfigDataEnvironmentPostProcessor` 负责所有配置文件，分几轮处理：

1. **② 确定去哪里找**。默认位置 `optional:classpath:/`、`optional:classpath:/config/`、`optional:file:./`、
   `optional:file:./config/`，再加上 `spring.config.additional-location`。`SPRING_CONFIG_ADDITIONAL_LOCATION` 按宽松绑定
   （relaxed binding）映射成这个属性，于是多了 `optional:file:/etc/creed/config/`。
   - `additional-location` 是**追加**；`spring.config.location` 是**替换**默认位置，jar 里的 `application.yml` 就不读了。
   - `optional:` 让本地运行（没有 `/etc/creed/config/`）时不报错。
   - 这个属性要在读任何配置文件**之前**确定，所以只能来自环境变量、命令行或 default property，写在 `application.yml` 里没有用。
2. **第一轮：不带 profile**。在每个位置找 `application.yml`（和 `.properties`）。只有 jar 里有，读到
   `spring.profiles.include: actuator, actuator-security`。
3. **③ 确定 profile**。`spring.profiles.active`（来自 `SPRING_PROFILES_ACTIVE=ocp`）加上 include 的几个，结果是
   `actuator, actuator-security, ocp`。
   > **include 里不能放 `dev-token`**：include 的 profile 在**每个环境**都会激活，`SPRING_PROFILES_ACTIVE` 管不住它。
   > 放进去后，集群上的 `POST /dev/token` 也会开放，任何人都能签发任意 scope 的 token。`OcpProfileTest` 会检查这一点。
4. **④ 第二轮：带 profile**。在每个位置找 `application-<profile>.yml`：
   - `classpath:application-actuator-security.yml`（creed-common-metrics 的 `application-actuator.yml` 如果有，也在这一轮）；
   - `classpath:application-ocp.yml`：jar 里的那份，所有环境都一样（挂载路径、优雅停机、探针）；
   - `file:/etc/creed/config/application-ocp.yml`：ConfigMap 里的那份，各环境不同（issuer、TTL、日志、key 别名）。
5. **⑤ 处理 import**。jar 里的 `application-ocp.yml` 写了
   `spring.config.import: "optional:configtree:${CREED_CONFIG_SECRETS_DIR:/etc/creed/secrets/}"`：
   - `ConfigTreeConfigDataLocationResolver` / `ConfigTreeConfigDataLoader` 把这个目录变成一个属性源
     `Config tree '/etc/creed/secrets'`；
   - 规则是**文件名就是属性名，文件内容就是值**，末尾的换行会被去掉（`oc create secret --from-file` 一个用 `echo`
     写出来的文件也能用）；
   - import 里的 `${CREED_CONFIG_SECRETS_DIR:…}` 在这一步就解析了，所以测试可以用命令行把目录指到临时目录；
   - `optional:`：目录不存在不报错。缺密码时由后面的占位符报错，错误信息会写出属性名。

所有找到的文件都变成 `OriginTrackedMapPropertySource`，插到 `systemEnvironment` 之后、`defaultProperties` 之前。

### 2.4 实测的属性源顺序

用 `OcpProfileTest` 同样的目录结构启动 `ocp`，打印 `environment.getPropertySources()`（越靠上优先级越高，取第一个找到的值）：

```
commandLineArgs
systemProperties
systemEnvironment                                                 ← 环境变量
random
Config resource 'file [/etc/creed/config/application-ocp.yml]'    ← ConfigMap
Config tree '/etc/creed/secrets'                                  ← Secret（configtree）
Config resource 'class path resource [application-ocp.yml]'       ← jar 的 ocp
Config resource 'class path resource [application-actuator-security.yml]'
Config resource 'class path resource [application.yml]'           ← jar 的基础配置
```

由此可以总结出三条规律：

- `additional-location` 下的文件优先于 classpath 下的文件，所以 **ConfigMap 能覆盖 jar 里同名 profile 文件**中的值；
- 带 profile 的文件优先于不带 profile 的文件；
- **被 import 的属性源排在 import 它的那个文件上面**：configtree 排在 jar 的 `application-ocp.yml` 上面，但仍在 ConfigMap 文件下面。

### 2.5 占位符什么时候解析

jar 的 `application-ocp.yml` 里，密码写的是：

```yaml
password: "${CREED_SECURITY_JWT_KEYSTORE_PASSWORD}"     # 没有默认值
```

`${…}` **在读取属性值的时候**才解析：在整个 `Environment` 里按上面的顺序查找 `CREED_SECURITY_JWT_KEYSTORE_PASSWORD`，
结果在 configtree 属性源里找到。实测：

```
CREED_SECURITY_JWT_KEYSTORE_PASSWORD                        = test-only   ← Config tree
spring.ssl.bundle.jks.creed-security-jwt.keystore.password  = test-only   ← 经占位符得到
creed.jwt.issuer = https://resource-security-creed-lab.apps-crc.testing/api/security   ← ConfigMap
```

- 同名的环境变量会排在 configtree 前面先被找到。所以**不要**再设这个环境变量：密码会出现在 `oc describe pod` 和 `/proc/1/environ` 里。
- Secret 没挂上时，`Binder` 会把解析不了的 `${CREED_SECURITY_JWT_KEYSTORE_PASSWORD}` **原样当作密码**，不会立刻报错。
  直到打开 keystore 时才失败，所以 `JwtConfiguration` 在异常里写明了属性名和两个 Secret 的名字。

### 2.6 ⑥–⑧ `refresh()`：值进入 bean

- `JwtProperties`（`@ConfigurationProperties("creed.jwt")`）绑定 issuer、leeway、各类型的 TTL / refresh-window。
  ConfigMap 里没写的 key（例如 `audience`）取 jar 里的值，这是属性源逐个 key 叠加的结果；
- `SslAutoConfiguration` 根据 `spring.ssl.bundle.jks.creed-security-jwt` 创建 `SslBundles`，**这时才打开**
  `file:/etc/creed/pki/jwt-keystore.p12`。它只是一个按路径读取的文件，不是属性源。Boot 的 `SslMeterBinder` 和 actuator
  的 `SslInfo` 也会在启动时打开所有声明的 bundle，所以文件缺失会导致启动失败（CLAUDE.md §5）；
- `JwtConfiguration#jwkSource` 用 `key.alias` 和 `key.password` 从 bundle 里取出 RSA 私钥，交给签发方和验证方。

### 2.7 由此得出的规则

| 现象 | 原因 |
|---|---|
| 改了 ConfigMap 或 Secret，运行中的应用不变 | 属性源只在 `prepareEnvironment` 时建立一次，bean 在 `refresh()` 时绑定一次。kubelet 会更新挂载的文件，但没人再去读。必须重启：overlay 用 `configMapGenerator` 的哈希名触发滚动，Secret 则要 `oc rollout restart` |
| 环境变量能覆盖一切 | `systemEnvironment` 排在所有配置文件前面 |
| overlay 的 `application-ocp.yml` 漏写一个 key，值变成 jar 的默认值而不是 base 的值 | overlay 是**整个文件替换**；属性源只有"ConfigMap 文件"和"jar 文件"两层，base 那份根本不在 Pod 里 |
| 在 `application.yml` 里写 `spring.config.additional-location` 不生效 | 这时已经在读配置文件了，位置早就确定了 |
| 想查某个值实际来自哪里 | `/actuator/env/<property>`（需要 `SCOPE_actuator`）会显示 `propertySource`，就是上面列表里的名字 |

## 3. 创建 Secret（只做一次）

签名密钥最好单独生成一把，不要复用本地 PKI 的 `creed-gateway-partner`：

```bash
oc project creed-lab
PW=$(openssl rand -base64 24)
keytool -genkeypair -alias creed-security-jwt -keyalg RSA -keysize 2048 -validity 825 \
  -dname "CN=creed-security-jwt" -storetype PKCS12 \
  -keystore tmp/jwt-keystore.p12 -storepass "$PW" -keypass "$PW"

oc create secret generic resource-security-jwt-key --from-file=jwt-keystore.p12=tmp/jwt-keystore.p12
oc create secret generic resource-security-passwords --from-literal=CREED_SECURITY_JWT_KEYSTORE_PASSWORD="$PW"
rm tmp/jwt-keystore.p12
```

别名如果不是 `creed-security-jwt`，要同时改 ConfigMap 里的 `spring.ssl.bundle.jks.creed-security-jwt.key.alias`。

其他服务要验证这里签发的 token（或者反过来，由别的服务签发、这里验证），双方必须用同一把密钥、同一个 issuer 和 audience。

## 4. 构建镜像

```bash
# 仓库根目录；repackage 已绑定，package 直接产出可执行 jar
mvn -q -pl creed-resource/creed-resource-security -am -DskipTests package

mkdir -p tmp/ocp-build
cp creed-resource/creed-resource-security/target/creed-resource-security-1.0.0-SNAPSHOT.jar tmp/ocp-build/app.jar
cp openshift-learning/manifests/resource-security/Dockerfile tmp/ocp-build/

# 方式 A：集群内 binary build，镜像进内部 registry（deployment.yaml 用的就是这个地址）
oc new-build --name resource-security --strategy docker --binary   # 只需一次
oc start-build resource-security --from-dir tmp/ocp-build --follow

# 方式 B：本地 docker build 后推到内部 registry
#   docker build -t default-route-openshift-image-registry.apps-crc.testing/creed-lab/resource-security:latest tmp/ocp-build
#   docker push  ...（先 docker login -u $(oc whoami) -p $(oc whoami -t) <registry>）
```

## 5. 部署和验证

```bash
oc apply -k openshift-learning/manifests/resource-security/base
oc rollout status deploy/resource-security

H=https://resource-security-creed-lab.apps-crc.testing/api/security
curl -sk $H/actuator/health                 # 200 {"status":"UP"}，不带 token 看不到 components
curl -sk -o /dev/null -w '%{http_code}\n' $H/actuator/metrics   # 401
curl -sk -o /dev/null -w '%{http_code}\n' $H/me                 # 401
oc logs deploy/resource-security | grep -E 'profiles are active|Started'
```

有效的 token 必须由持有同一把密钥的一方签发。集群上没有 `/dev/token`。

## 6. 练习：ServiceMonitor 抓取 `/actuator/prometheus`（token 会过期）

**目标**：OpenShift 的用户工作负载 Prometheus 定时抓取每个 Pod 的 `/api/security/actuator/prometheus`。难点在于这个端点要求
`SCOPE_actuator` 的 Bearer token，而 token 默认 5 分钟就过期。

**前提**：已开启用户工作负载监控（`openshift-learning` 第 10 章步骤 1，`enableUserWorkload: true`），当前用户有
`monitoring-edit` 角色；已按 §3–§5 部署。下面以 `creed-lab` 为例，overlay 环境把 `-n` 换成 `creed-lab-<env>`。

### 6.1 先弄清三件事

1. **为什么要 token**：`SecurityConfiguration` 的 actuator 链只放开了 `health`（和它的探针组），其余端点（包括 `prometheus`）都要求
   `SCOPE_actuator`。Prometheus 不带 token 抓取会得到 401，target 显示 `DOWN`，`lastError` 为 `server returned HTTP status 401`。
2. **token 怎么交给 Prometheus**：ServiceMonitor 的 `endpoints[].authorization` 引用**同一个 namespace** 里的 Secret。
   Prometheus Operator 读取这个 Secret，把 token 写进生成的 Prometheus 配置。Secret 改变后，Operator 会重新生成配置并让
   Prometheus 重新加载，通常在几十秒之内。
3. **token 为什么会失效，怎么续期**：`ttl` 为 5m，`leeway` 为 60s，过了 `exp + 60s` 就会被拒绝。这个服务**只验证不登录**，
   没有 refresh_token 端点，但有**滑动续期**：带着一个快过期的 token（`exp - refresh-window ≤ now ≤ exp + leeway`，默认是
   exp 前后各 60 秒）调用任意受保护的接口，响应头 `X-Refreshed-Access-Token` 里会带回一个新 token（`JwtRefresher`）。
   所以续期的做法是：**定时拿旧 token 调一次接口，把响应头里的新 token 写回 Secret**。

### 6.2 方案对比（本练习做 A）

| | 做法 | 优点 | 缺点 |
|---|---|---|---|
| **A. token + 续期 CronJob** | 本节步骤 | 不改代码，用的就是这个服务自己的滑动续期 | 续期链条一断（CronJob 停了、CRC 关机超过 6 分钟），token 就彻底失效，只能重新签发一个；多了 SA / Role / CronJob 三样东西 |
| B. 独立管理端口，不要 token | `management.server.port: 18114`，actuator 链在这个端口上对 `prometheus` 放行；Service 加一个 `metrics` 端口，Route 不暴露它；`NetworkPolicy` 只允许 `openshift-user-workload-monitoring` 访问 | 没有 token 生命周期问题，生产环境更常见 | 要改代码和测试；安全性靠网络隔离，而不是身份 |
| C. 长效的服务 token | 新增一个 token 类型（例如 creed-simple-metrics 的 SERVICE 类型），TTL 设为天级，只授予 `actuator` | 续期频率低 | 泄露后在很长时间内都有效，需要 jti 黑名单或轮换密钥才能作废 |

### 6.3 步骤 1：签发第一个 token（只做一次）

集群上没有 `/dev/token`，第一个 token 要在**本地**签发：用**同一把密钥、同一个 issuer**，在本地以 `dev-token` profile 启动一次。

```bash
# 仓库根目录
NS=creed-lab
ISSUER=https://resource-security-creed-lab.apps-crc.testing/api/security   # = 该环境 ConfigMap 里的 issuer
mkdir -p tmp/rs-key
oc extract secret/resource-security-jwt-key -n $NS --to=tmp/rs-key --confirm
PW=$(oc get secret resource-security-passwords -n $NS \
       -o jsonpath='{.data.CREED_SECURITY_JWT_KEYSTORE_PASSWORD}' | base64 -d)

CREED_SECURITY_JWT_KEYSTORE="file:$PWD/tmp/rs-key/jwt-keystore.p12" \
CREED_SECURITY_JWT_KEYSTORE_PASSWORD="$PW" \
CREED_SECURITY_JWT_KEY_ALIAS=creed-security-jwt \
CREED_SECURITY_JWT_ISSUER="$ISSUER" \
CREED_SECURITY_PORT=18123 \
mvn -q -pl creed-resource/creed-resource-security spring-boot:run \
  -Dspring-boot.run.workingDirectory="$PWD" -Dspring-boot.run.profiles=dev-token
```

另开一个终端：

```bash
TOKEN=$(curl -s -X POST localhost:18123/api/security/dev/token -H 'Content-Type: application/json' \
          -d '{"subject":"prometheus","scope":"actuator"}' | python3 -c 'import sys,json;print(json.load(sys.stdin)["access_token"])')
# 先在集群上试一下：200 并且返回指标文本，说明密钥、issuer、scope 都对
curl -sk -H "Authorization: Bearer $TOKEN" https://resource-security-creed-lab.apps-crc.testing/api/security/actuator/prometheus | head -3
```

完成后停掉本地进程，执行 `rm -rf tmp/rs-key`。**私钥不要留在磁盘上。**

> 检查点：如果返回 401 并且 `error_description` 提到 `iss`，说明 issuer 不一致；提到 `signature`，说明密钥或别名不对；
> 返回 403 `insufficient_scope`，说明 scope 里没有 `actuator`。

### 6.4 步骤 2：存放 token 的 Secret

```bash
oc create secret generic resource-security-scrape-token -n $NS --from-literal=token="$TOKEN"
```

和另外两个 Secret 一样，这个 Secret **不进 Git**。不要用 `--from-file` 一个带换行的文件，Prometheus 会把换行原样带进请求头。

### 6.5 步骤 3：ServiceMonitor

保存为 `openshift-learning/manifests/resource-security/base/servicemonitor.yaml`，并加到 `base/kustomization.yaml` 的 `resources` 里：

```yaml
apiVersion: monitoring.coreos.com/v1
kind: ServiceMonitor
metadata:
  name: resource-security
  labels: { app: resource-security }
spec:
  selector:
    matchLabels: { app: resource-security }     # service.yaml 已经带了这个 label
  endpoints:
    - port: http                                # Service 端口的名字，不要写数字
      path: /api/security/actuator/prometheus   # context path 不能漏
      interval: 30s
      authorization:
        type: Bearer
        credentials:                            # 同一 namespace 的 Secret
          name: resource-security-scrape-token
          key: token
```

```bash
oc apply -k openshift-learning/manifests/resource-security/base
```

ServiceMonitor 放在 base 里，所以每个 overlay 环境都会有一个。每个环境都要用**自己的**密钥和 issuer 做一遍步骤 1、2：
SIT 签发的 token 在 PROD 上会被拒绝。

验证：Console → Observe → Targets，搜索 `resource-security`，每个 Pod 一行，状态都是 `Up`。在 Observe → Metrics 里查询：

```promql
up{namespace="creed-lab", service="resource-security"}
http_server_requests_seconds_count{namespace="creed-lab", uri="/actuator/prometheus"}
```

> 机制：Prometheus 通过 Service → EndpointSlice 找到**每个 Pod**，分别抓取，并不经过 Service 的负载均衡。
> 两个副本用的是同一把密钥，所以同一个 token 在每个 Pod 上都能通过验证。

### 6.6 步骤 4：续期 CronJob

接下来的问题是：5 分钟后 target 会变成 `DOWN`（401，`Jwt expired at …`）。用一个每分钟运行一次的 CronJob 来续期。
保存为 `base/scrape-token-refresher.yaml` 并加到 `resources` 里：

```yaml
# 只能读、改这一个 Secret
apiVersion: v1
kind: ServiceAccount
metadata: { name: scrape-token-refresher }
---
apiVersion: rbac.authorization.k8s.io/v1
kind: Role
metadata: { name: scrape-token-refresher }
rules:
  - apiGroups: [""]
    resources: [secrets]
    resourceNames: [resource-security-scrape-token]
    verbs: [get, patch]
---
apiVersion: rbac.authorization.k8s.io/v1
kind: RoleBinding
metadata: { name: scrape-token-refresher }
roleRef: { apiGroup: rbac.authorization.k8s.io, kind: Role, name: scrape-token-refresher }
subjects:
  - { kind: ServiceAccount, name: scrape-token-refresher }
---
apiVersion: batch/v1
kind: CronJob
metadata:
  name: scrape-token-refresher
  labels: { app: scrape-token-refresher }
spec:
  schedule: "* * * * *"              # 每分钟：刷新窗口是 exp±60s，共 120 秒，每分钟一次至少能赶上一次
  concurrencyPolicy: Forbid
  startingDeadlineSeconds: 30
  successfulJobsHistoryLimit: 1
  failedJobsHistoryLimit: 3
  jobTemplate:
    spec:
      backoffLimit: 0
      ttlSecondsAfterFinished: 300
      template:
        spec:
          serviceAccountName: scrape-token-refresher
          restartPolicy: Never
          containers:
            - name: refresh
              # OpenShift 自带的 oc 镜像（openshift 命名空间的 ImageStream cli）。先按下面的检查点确认它里面有 curl
              image: image-registry.openshift-image-registry.svc:5000/openshift/cli:latest
              command: ["/bin/bash", "-c"]
              args:
                - |
                  set -euo pipefail
                  S=resource-security-scrape-token
                  OLD=$(oc get secret $S -o jsonpath='{.data.token}' | base64 -d)
                  # 走集群内的 Service，不走 Route；/me 接受任何有效 token，不要求 scope
                  CODE=$(curl -s -o /dev/null -D /tmp/h -w '%{http_code}' \
                           -H "Authorization: Bearer $OLD" http://resource-security:8080/api/security/me)
                  if [ "$CODE" != 200 ]; then echo "token refused: HTTP $CODE - re-issue it (step 1)"; exit 1; fi
                  NEW=$(awk -F': ' 'tolower($1)=="x-refreshed-access-token"{print $2}' /tmp/h | tr -d '\r')
                  if [ -z "$NEW" ]; then echo "not due yet"; exit 0; fi
                  oc patch secret $S --type merge -p "{\"stringData\":{\"token\":\"$NEW\"}}"
                  echo "refreshed"
```

```bash
# 检查点：镜像里有 oc 和 curl
oc run cli-check -n $NS --rm -it --restart=Never \
  --image=image-registry.openshift-image-registry.svc:5000/openshift/cli:latest -- bash -c 'oc version --client; curl --version | head -1'

oc apply -k openshift-learning/manifests/resource-security/base
oc get jobs -n $NS -w                                    # 每分钟一个 Job
oc logs -n $NS job/<最近的一个>                          # 大多数是 "not due yet"，大约每 4 分钟一次 "refreshed"
```

**时间线**（ttl 5m，refresh-window 60s，leeway 60s）：

```
t=0      签发            ─ exp = 5:00
t=4:00   进入刷新窗口    ─ 下一次 CronJob 拿到新 token，patch Secret
t≈4:00+  Operator 重新生成配置，Prometheus reload，开始用新 token
t=6:00   旧 token 彻底失效（exp + leeway）── 在这之前 Prometheus 必须已经换上新 token
```

余量大约 1–2 分钟。如果 Operator 和 reload 比较慢，可以在该环境的 `application-ocp.yml` 里把 `refresh-window` 调大
（例如 `2m`）。注意这对所有 token 都生效：客户端会更早拿到新 token，影响不大。SIT 的 overlay（15m / 5m）余量本来就很充足。

### 6.7 检查点

- [ ] 不带 token 时 target 为 `DOWN`、401；放进 Secret 后变成 `Up`
- [ ] `up{service="resource-security"}` 每个副本一条序列，值为 1
- [ ] CronJob 运行 10 分钟以上：日志里至少出现两次 `refreshed`，target 一直是 `Up`
- [ ] `oc get secret resource-security-scrape-token -o jsonpath='{.data.token}' | base64 -d | cut -d. -f2 | base64 -d 2>/dev/null`
      每次续期后 `jti`、`exp` 都变了，`sub`、`scope` 没变
- [ ] 故意 `oc patch cronjob scrape-token-refresher -p '{"spec":{"suspend":true}}'`，大约 6 分钟后 target 变成 `DOWN`，
      `lastError` 是 401。恢复 `suspend:false` 后**不会自己好**：Job 日志里是 `token refused`，因为已经过了窗口，只能回到步骤 1 重新签发
- [ ] （思考）为什么续期用 `/me` 而不是 `/actuator/prometheus`？（提示：拉一次完整的指标文本更重；而且 `/me` 不要求 scope，
      以后 token 的 scope 变了也不会影响续期）

### 6.8 常见坑

- **target 一直是 `DOWN`、404**：`path` 漏了 context path `/api/security`。
- **ServiceMonitor 创建了，但 Targets 里没有**：没开用户工作负载监控；或者 `selector` 和 Service 的 label 对不上；或者 `port` 写成了数字。
- **CRC 关机过夜后 target 变成 `DOWN`**：token 早就过了 `exp + leeway`，续期链条已经断了。这是方案 A 的固有缺点，只能回到步骤 1。
  需要长期稳定的环境用方案 B。
- **用 Argo CD 管理时**：`resource-security-scrape-token` 不在 Git 里，Argo CD 不跟踪它，CronJob 对它的 patch 不算漂移；
  ServiceMonitor 和 CronJob 在 Git 里，正常同步。

## 7. 练习：Argo CD Application（sit / uat / prod）

**目标**：三个 overlay 交给 OpenShift GitOps 管理。SIT 自动同步并自愈，UAT 和 PROD 手动 Sync（相当于人工审批门）。
镜像晋级就是一次修改 overlay 里镜像 tag 的提交。

**前提**：已安装 OpenShift GitOps（`openshift-learning` 第 08 章步骤 2）；改动已经推送到 Git（Argo CD 只读远端仓库，不读你的工作区）。

### 7.1 步骤 1：准备三个 namespace（kubeadmin）

```bash
for e in sit uat prod; do
  oc new-project creed-lab-$e
  # 允许 openshift-gitops 的 Argo CD 管理这个 namespace，否则同步时报 "namespace ... is not managed"
  oc label ns creed-lab-$e argocd.argoproj.io/managed-by=openshift-gitops
  # 允许从 creed-lab 的 ImageStream 拉取镜像
  oc policy add-role-to-group system:image-puller system:serviceaccounts:creed-lab-$e -n creed-lab
done
```

namespace 由你创建，不在 Application 里用 `CreateNamespace=true`：因为 Secret 必须在第一次同步**之前**就存在。

### 7.2 步骤 2：每个环境的 Secret（不进 Git）

按 `openshift-learning/08-cd-gitops.md` 进阶练习 1 的步骤 2，每个环境生成一把密钥，创建 `resource-security-jwt-key` 和
`resource-security-passwords`。PROD 的密钥别名是 `creed-security-jwt-prod`，和 `overlays/prod/application-ocp.yml` 一致。

> 先做这一步：如果先同步，Pod 会停在 `ContainerCreating`，事件里是 `secret "resource-security-jwt-key" not found`，
> Argo CD 显示 `Progressing`，超过 `progressDeadlineSeconds` 后变成 `Degraded`。

### 7.3 步骤 3：Application

保存为 `openshift-learning/manifests/argocd/resource-security-sit.yaml`：

```yaml
apiVersion: argoproj.io/v1alpha1
kind: Application
metadata:
  name: resource-security-sit
  namespace: openshift-gitops
spec:
  project: default
  source:
    repoURL: https://github.com/PhotonAlpha/creed-ai-lab.git
    targetRevision: master-jdk21                 # 推送了 overlays 的分支
    path: openshift-learning/manifests/resource-security/overlays/sit
  destination:
    server: https://kubernetes.default.svc
    namespace: creed-lab-sit
  syncPolicy:
    automated: { prune: true, selfHeal: true }
```

`resource-security-uat.yaml` 和 `resource-security-prod.yaml` 把 `sit` 换成对应环境，并**删掉 `syncPolicy.automated`**（只保留手动 Sync）。

```bash
oc apply -n openshift-gitops -f openshift-learning/manifests/argocd/resource-security-sit.yaml \
                             -f openshift-learning/manifests/argocd/resource-security-uat.yaml \
                             -f openshift-learning/manifests/argocd/resource-security-prod.yaml
oc get applications -n openshift-gitops          # sit: Synced/Healthy；uat、prod: OutOfSync，等你手动 Sync
```

UAT 和 PROD 在 Argo CD 界面里点 Sync，先看一遍 Diff 再确认。

### 7.4 步骤 4：一次配置变更和一次晋级

```bash
# 配置变更：只改 SIT 的日志级别
sed -i '' 's/com.creed.resource.security: DEBUG/com.creed.resource.security: TRACE/' \
  openshift-learning/manifests/resource-security/overlays/sit/application-ocp.yml
git commit -am "ocp(sit): resource-security TRACE" && git push
# 三分钟内（轮询间隔）：新的 resource-security-config-<新哈希>，Deployment 滚动发布；旧 ConfigMap 被 prune 删除

# 晋级：UAT 用 SIT 验证过的那个镜像 tag
cd openshift-learning/manifests/resource-security/overlays/uat
kustomize edit set image image-registry.openshift-image-registry.svc:5000/creed-lab/resource-security=image-registry.openshift-image-registry.svc:5000/creed-lab/resource-security:<sha>
git commit -am "ocp(uat): resource-security -> <sha>" && git push
# Argo CD 中 uat 变成 OutOfSync → 看 Diff（只有 image 变了）→ Sync
```

（没有安装 `kustomize` 时，直接编辑 `kustomization.yaml` 里的 `newTag`，效果一样。）

### 7.5 检查点

- [ ] 三个 Application：sit 为 Synced/Healthy；uat、prod 手动 Sync 之后也是 Synced/Healthy
- [ ] `oc scale deploy/resource-security --replicas=3 -n creed-lab-sit`，几秒后被 selfHeal 改回 1；在 uat 上做同样的操作，Argo CD 只显示 OutOfSync，不会改回去
- [ ] 改了 SIT 的 `application-ocp.yml` 并推送后：ConfigMap 换成新的哈希名，Pod 滚动，旧 ConfigMap 被 prune 删除；
      `/actuator/env/logging.level.com.creed.resource.security` 显示新的值，来源是 `file [/etc/creed/config/application-ocp.yml]`
- [ ] Argo CD 的 History and Rollback 回到上一个版本：旧哈希名的 ConfigMap 被重新创建，Pod 滚回去
- [ ] 三个 namespace 里的 Secret 在 Argo CD 资源树中**都不出现**（未被跟踪），prune 也不会删除它们
- [ ] 做完 §6 的话：ServiceMonitor 和 CronJob 出现在资源树里；CronJob 每次 patch token Secret，Application 都不会变成 OutOfSync

### 7.6 常见坑

- **`namespace creed-lab-sit is not managed`**：漏了步骤 1 的 `managed-by` 标签。
- **`ImagePullBackOff`、unauthorized**：漏了 `image-puller`。
- **旧 ConfigMap 越积越多**：Application 没开 `prune`（uat / prod 手动 Sync 时，要在 Sync 对话框里勾选 Prune）。
- **以后加 HPA**：副本数由 HPA 决定，overlay 里的 `replicas` 补丁要删掉，并且 Application 要 `ignoreDifferences` `/spec/replicas`，
  否则会和 selfHeal 来回争抢这个字段（第 08 章实验 3）。
- **Argo CD 拉不到仓库**：私有仓库要先在 Settings → Repositories 里添加凭据。

## 8. 本地已验证的内容

- `OcpProfileTest`（11 个测试）：
  - 用 manifests 里真实的 `application-ocp.yml`（base 和 sit / uat / prod 各一次），加上 configtree 密码文件和临时目录里的密钥启动 `ocp` profile；
  - issuer 取自 ConfigMap，签发的 token 能通过验证，`DevTokenController` 不存在；
  - 缺少密码时启动失败，报错里点名属性；
  - 密码文件末尾带换行也能用（configtree 会去掉末尾换行）；
  - Deployment 的挂载、Secret items 和 env 与 profile 一致，Route host 与 issuer 一致；
  - 每个 overlay 的 `application-ocp.yml` 包含 base 的全部 key，四个环境的 issuer 互不相同。
- `docker build` 后，用随机 UID `1000690000:0`、`--read-only`（只有 `/tmp` 可写）和三个只读挂载运行镜像：
  - 探针返回 200；不带 token 访问 `/actuator/metrics`、`/me` 返回 401；`/dev/token` 返回 404；
  - 用同一把密钥和同一个 ConfigMap 签发的 token，访问 `/me` 和 `/actuator/metrics` 都返回 200；
  - 日志文件写在 `/tmp/logs`。
- **没有在真实集群上 apply 过**，§6、§7 的练习也还没有在集群上跑过。

## 9. 未做

- `NetworkPolicy`：只允许 router、用户工作负载 Prometheus，以及需要调用它的服务访问（§6.2 方案 B 也需要它）。
