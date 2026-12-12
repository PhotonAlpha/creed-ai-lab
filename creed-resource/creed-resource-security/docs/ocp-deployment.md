# creed-resource-security 部署到 OpenShift

清单在 `openshift-learning/manifests/resource-security/`：

| 文件 | 内容 |
|---|---|
| `Dockerfile` | `ubi9/openjdk-21-runtime` + 可执行 jar；`LOGGING_FILE_PATH=/tmp/logs`、`OTEL_SDK_DISABLED=true` |
| `base/configmap.yaml` | `resource-security-config`：`application-ocp.yml`（issuer、key 别名、token 有效期、日志级别） |
| `base/deployment.yaml` | 2 副本，profile `ocp`，挂载 ConfigMap 和两个 Secret，探针、优雅停机、非 root |
| `base/service.yaml` | `resource-security:8080` → 容器 `http`（18113） |
| `base/route.yaml` | edge TLS，`resource-security-creed-lab.apps-crc.testing` |
| `base/kustomization.yaml` | 上面四个；**两个 Secret 不在 git 里**，按 §2 用 `oc create secret` 创建 |

## 1. 配置从哪里来

profile `ocp`（jar 里的 `application-ocp.yml`）只做一件事：把三个挂载目录接到 Spring 的配置上。

| Pod 内路径 | 来源 | Spring 怎么读 | 内容 |
|---|---|---|---|
| `/etc/creed/config/` | ConfigMap `resource-security-config` | `SPRING_CONFIG_ADDITIONAL_LOCATION=optional:file:/etc/creed/config/` | `application-ocp.yml`，覆盖 jar 里的同名文件 |
| `/etc/creed/secrets/` | Secret `resource-security-passwords` | `spring.config.import: optional:configtree:/etc/creed/secrets/` | 文件名 = 属性名：`CREED_SECURITY_JWT_KEYSTORE_PASSWORD` |
| `/etc/creed/pki/` | Secret `resource-security-jwt-key` | SSL bundle `creed-security-jwt` 的 `keystore.location` | `jwt-keystore.p12`，签名 / 验签用的 RSA 私钥 |

优先级（高 → 低）：环境变量 > ConfigMap 的 `application-ocp.yml` > jar 里的 `application-ocp.yml` >
jar 里的 `application.yml`。configtree 属性的优先级和 `spring.config.import` 它的那个文件一样。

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

## 2. 创建 Secret（只做一次）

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

## 3. 构建镜像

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

## 4. 部署和验证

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

## 5. 本地已验证的内容

- `OcpProfileTest`（5 个测试）：
  - 用 manifests 里真实的 `configmap.yaml`，加上 configtree 密码文件和临时目录里的密钥启动 `ocp` profile；
  - issuer 取自 ConfigMap，签发的 token 能通过验证，`DevTokenController` 不存在；
  - 缺少密码时启动失败，报错里点名属性；
  - 密码文件末尾带换行也能用（configtree 会去掉末尾换行）；
  - Deployment 的挂载、Secret items 和 env 与 profile 一致，Route host 与 issuer 一致。
- `docker build` 后，用随机 UID `1000690000:0`、`--read-only`（只有 `/tmp` 可写）和三个只读挂载运行镜像：
  - 探针返回 200；不带 token 访问 `/actuator/metrics`、`/me` 返回 401；`/dev/token` 返回 404；
  - 用同一把密钥和同一个 ConfigMap 签发的 token，访问 `/me` 和 `/actuator/metrics` 都返回 200；
  - 日志文件写在 `/tmp/logs`。
- **没有在真实集群上 apply 过**。

## 6. 未做

- `ServiceMonitor`：Prometheus 抓取 `/actuator/prometheus` 需要 bearer token（`authorization.credentials`
  引用一个存着 token 的 Secret），而 token 会过期，需要定期刷新。
- overlays（dev / prod）、Argo CD Application：按 `openshift-learning` 第 08 章的结构再加。
- `NetworkPolicy`：只允许 router 和需要调用的服务访问。
