# creed-author-server 的三条 SecurityFilterChain

源码：`src/main/java/com/creed/auth/config/AuthorizationServerConfiguration.java`。
版本：Spring Security 7.1.1（授权服务器已并入 `spring-security-config`）。

## 0. 匹配规则

`FilterChainProxy` 按 `@Order` 从小到大逐条检查 `securityMatcher`，**请求只进入第一条命中的链**，后面的链不再参与。
所以 `@Order` 决定一个 URL 归哪套安全规则：

| Order | Bean | securityMatcher | 认证方式 | 面向 |
|---|---|---|---|---|
| 1 | `authorizationServerSecurityFilterChain` | 授权服务器端点（`getEndpointsMatcher()`） | 按端点区分：客户端认证 / 用户会话 / Bearer token / 公开 | OAuth2 客户端、资源服务器 |
| 2 | `apiChain` | `/actuator`、`/actuator/**`、`/api/load/**` | HTTP Basic；actuator 全部放行 | curl、压测工具、Prometheus |
| 3 | `defaultSecurityFilterChain` | 无（匹配其余所有请求） | 表单登录 | 浏览器 |

下文路径都省略了 context-path `/auth-server`。

```
请求 ──► FilterChainProxy
          ├─ 命中 OAuth2/OIDC 端点？ ──► 链 1（协议端点）
          ├─ 命中 /actuator、/api/load？ ──► 链 2（Basic，关 CSRF）
          └─ 其余（含 /login） ──────────► 链 3（formLogin）
```

## 1. 链 1：OAuth2 / OIDC 协议端点（@Order(1)）

`http.securityMatcher(authorizationServerConfigurer.getEndpointsMatcher())`，只匹配授权服务器自己的端点：

| 端点 | 作用 | 访问方式 |
|---|---|---|
| `/oauth2/authorize` | 授权码流程入口 | 需要已登录的用户（会话） |
| `/oauth2/token` | 签发 token | 客户端认证（本项目注册的是 `client_secret_basic`） |
| `/oauth2/jwks` | 公钥集合，资源服务器拿它验签 | 公开 |
| `/oauth2/introspect`、`/oauth2/revoke` | token 自省 / 撤销 | 客户端认证 |
| `/.well-known/openid-configuration`、`/.well-known/oauth-authorization-server` | 元数据（discovery） | 公开 |
| `/userinfo` | OIDC 用户信息 | Bearer access token |
| `/connect/logout` | OIDC 登出（RP-initiated logout） | 携带 `id_token_hint` |

`/userinfo` 和 `/connect/logout` 只有开启 `.oidc(...)` 才会注册。

配置项说明：

- **`.with(authorizationServerConfigurer, ...)`**：把协议过滤器装进这条链。公开端点（jwks、discovery）的过滤器直接写响应，不经过后面的授权检查；`/oauth2/token` 由客户端认证过滤器处理，不需要用户登录。
- **`.oidc(oidc -> oidc.userInfoEndpoint(userInfo -> userInfo.userInfoMapper(oidcUserInfoMapper())))`**：开启 OIDC。`/userinfo` 返回的字段由 `oidcUserInfoMapper()` 生成（sub、preferred_username、name、email、email_verified）。
- **configurer 自己补的配置**（7.1.1 `OAuth2AuthorizationServerConfigurer.init` 的字节码里确认过）：
  - `oauth2ResourceServer(jwt)`：`/userinfo` 的 Bearer token 用本类的 `jwtDecoder` bean 验签。旧版本需要手写这一行。
  - `csrf.ignoringRequestMatchers(端点)`：POST `/oauth2/token` 等端点不需要 CSRF token。
- **`.authorizeHttpRequests(anyRequest().authenticated())`**：没被协议过滤器提前处理的请求（主要是 `/oauth2/authorize`）必须已认证。
- **`.exceptionHandling(defaultAuthenticationEntryPointFor(new LoginUrlAuthenticationEntryPoint("/login"), new MediaTypeRequestMatcher(MediaType.TEXT_HTML)))`**：
  - 浏览器（`Accept: text/html`）未登录时重定向到 `/login`。
  - 其他请求保留默认行为（401），API 调用方不会收到一个 HTML 登录页。
  - `/login` 不在本链的 matcher 里，**登录页由链 3 提供**。

## 2. 链 2：actuator 和压测 API（@Order(2)）

```java
http.securityMatcher("/actuator", "/actuator/**", "/api/load/**")
    .authorizeHttpRequests(auth -> auth
        .requestMatchers("/actuator", "/actuator/**").permitAll()
        .anyRequest().authenticated())
    .httpBasic(Customizer.withDefaults())
    .csrf(AbstractHttpConfigurer::disable);
```

- **`/actuator/**` 全部放行**：供 Prometheus 抓取、健康检查使用。
- **`/api/load/**`**（`controller/MockRestController`：`GET /gateway`、`POST /heavy`、`POST /light`、`GET /logging`）：
  - 需要认证，方式是 **HTTP Basic**，用户来自 `userDetailsService()`（`demo` / `demo`）。
  - 未认证时返回 `401` + `WWW-Authenticate: Basic`，不会 302 到登录页。这正是把它单独做成一条链的原因。
- **CSRF 关闭**：调用方是 curl 或压测脚本，没有页面，也拿不到 CSRF token。不关的话 `POST /api/load/heavy` 会返回 403。

调用示例：

```bash
curl -u demo:demo -X POST http://127.0.0.1:9000/auth-server/api/load/light
curl http://127.0.0.1:9000/auth-server/actuator/health
```

## 3. 链 3：兜底表单登录（@Order(3)）

```java
http.authorizeHttpRequests(authorize -> authorize.anyRequest().authenticated())
    .formLogin(Customizer.withDefaults());
```

- 没有 `securityMatcher`，匹配前两条链没认领的所有请求。
- `formLogin` 自动生成 `GET /login`（登录页）和 `POST /login`（提交）。登录成功后用户身份保存在 HTTP session 里，链 1 的 `/oauth2/authorize` 靠这个 session 识别用户。

## 4. 授权码流程中三条链怎么配合

以 `creed-oidc-client` 为例：

```
浏览器 GET /oauth2/authorize?client_id=creed-oidc-client&response_type=code&scope=openid profile ...
  └─ 链 1：未登录 + Accept text/html ──► 302 /login
浏览器 GET /login, POST /login (demo/demo)
  └─ 链 3：表单登录成功，session 记录用户，跳回原 /oauth2/authorize 请求
浏览器 GET /oauth2/authorize ...
  └─ 链 1：已登录，requireAuthorizationConsent=false 不弹同意页
         ──► 302 http://127.0.0.1:9090/login/oauth2/code/creed-oidc?code=...
客户端 POST /oauth2/token (Basic creed-oidc-client:oidc-secret, grant_type=authorization_code)
  └─ 链 1：客户端认证 ──► access_token + refresh_token + id_token
客户端 GET /userinfo (Authorization: Bearer <access_token>)
  └─ 链 1：resource server 验签 ──► oidcUserInfoMapper() 的结果
```

`creed-client` 走 client_credentials，只用到链 1 的 `/oauth2/token`：

```bash
curl -u creed-client:creed-secret \
  -d grant_type=client_credentials -d scope=api.read \
  http://127.0.0.1:9000/auth-server/oauth2/token
```

## 5. 注意事项

- **顺序不能调换**：链 3 能匹配所有请求。如果它的 order 小于前两条，就会吞掉所有请求：`/oauth2/token` 会被要求表单登录（302），`/api/load/**` 失去 Basic 认证，CSRF 也恢复生效。
- **actuator 没有任何保护**：`/actuator/**` 整组 `permitAll`，实际能访问哪些端点取决于 `management.endpoints.web.exposure`。暴露 `env`、`heapdump` 这类端点时等于公开。更稳的写法是代码里注释掉的那段：
  - 用 `EndpointRequest.toAnyEndpoint()` 作为 matcher；
  - 只放行 `health`、`info`、`prometheus`、`metrics`；
  - 其余一律 `denyAll`。
- **两条链共用用户和 session**：
  - 链 2 的 Basic 和链 3 的表单登录查的都是 `userDetailsService()`。
  - 链 2 没有配置 `sessionManagement`，默认仍会从 HTTP session 读取 `SecurityContext`。所以浏览器经链 3 登录后，同一浏览器不带 Basic 头也能访问 `/api/load/**`。
  - 链 2 又关了 CSRF，这在原理上是一个 CSRF 入口。演示环境无所谓；生产环境的 API 链应加上 `sessionManagement(s -> s.sessionCreationPolicy(STATELESS))`，只认请求自带的凭证。
- **密钥和客户端都在内存里**：
  - `jwkSource()` 每次启动生成新的 RSA 密钥对，重启后已签发的 token 全部无法验签，资源服务器需要重新拉取 `/oauth2/jwks`；
  - `InMemoryRegisteredClientRepository` 同理，重启后状态丢失。
