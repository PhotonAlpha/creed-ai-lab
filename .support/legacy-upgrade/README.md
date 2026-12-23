# JDK 11 + Spring Boot 2 + Camel 2 → JDK 21 + Spring Boot 4.1 + Camel 4.22 一次性升级

`upgrade.sh` + `rewrite.yml`：把一个 Maven 工程从 **JDK 11 / Spring Boot 2.x / Camel 2.x** 升到
**JDK 21 / Spring Boot 4.1.3 / Camel 4.22.3 / Jackson 3**。分三段走，每段一次 OpenRewrite、一次带测试的构建、
一个提交；哪段构建不过就停下来手改，`continue` 接着走。

和 `.support/branch-sync/`（JDK17 分支每天同步到 JDK21 分支）的区别：那是**持续**同步两个都在开发的分支；
这里是**一次性**把一个老工程升上来，升完老分支就退役。两边共用的坑（Boot 递归链改坏 `logging.file.path`、
`<camelContext>` XML 改名、Boot 4.1 搬家的类）recipe 是同一份。

## 1. 结论

- 样例工程 `fixture/`（JDK 11 + Boot 2.1.8 + Camel 2.25.4，覆盖了 Camel 2 老代码的典型写法，见 §6）**全自动跑通**：
  基线 + 三段全部构建通过、3 个测试每段都跑且全过，零手改，67 秒（2026-12-04，依赖已在本地仓库）。
- 真实工程一定会有 recipe 覆盖不到的地方（§5 清单）。脚本的设计就是为此：每段停在一个**可运行的组合**上，
  错误只来自这一段的变化；手改单独成提交，和机器改动分开审。
- Camel 2 → 3 **没有官方 recipe**（`camel-upgrade-recipes` 从 3 → 4 开始），`rewrite.yml` 里的
  `com.creed.upgrade.camel3.*` 是自己写的：类的搬家表不是凭记忆写的，是拿 Camel 2.25.4 和 3.22.4 的 jar
  做类索引比出来的（同全名在 3.22.4 消失、同简单名在 3.22.4 只有一个），再筛掉内部引擎类。

## 2. 路线：为什么是三段

| 段 | JDK | Spring Boot | Camel | Spring Cloud | 同时发生的大变化 |
|---|---|---|---|---|---|
| 0 基线 | 11 | 2.x | 2.x | — | 先确认源分支在 JDK 11 上能构建、测试能过 |
| 1 | 11 | **2.7.18** | **3.22.4** | 2021.0.9 | Camel API 大搬家；JUnit 4 → 5；仍是 javax |
| 2 | **17** | **3.5.16** | **4.18.6**（LTS） | 2025.0.3 | javax → jakarta；Security 6；Camel 3 → 4 |
| 3 | **21** | **4.1.3** | **4.22.3** | 2025.1.5 | Boot 4 模块拆分；Jackson 2 → 3 |

每一段的 Boot × Camel × JDK 都是 **Camel 自己构建和测试用的组合**（camel-parent / camel-spring-boot 的 pom：
Camel 3.22.4 = Boot 2.7.18 + JDK 11，4.18.6 = Boot 3.5.16，4.22.3 = Boot 4.1.3），所以每段编译通过就是一个
受支持的运行时，可以起服务、跑测试，再往下走。

为什么不一步到位：

- **Camel 4 必须 Boot 3+/jakarta/JDK 17，Camel 2 只能 Boot 2.x/javax。** 中间没有共存的版本；Camel 3.22 是
  唯一既支持 Boot 2.7/javax/JDK 11、又能直接接上官方 3 → 4 recipe 的落脚点。
- **把 Camel 的 API 断裂（段 1）和 jakarta 断裂（段 2）拆开**：一次全改，编译错误混在一起分不清是谁造成的。
- 段 3 单独做 Boot 4 + Jackson 3：这两个的问题大多是运行时的（静默不生效的配置、反序列化默认值），要在
  已经稳定的 Boot 3.5 上单独看。

## 3. 怎么用

```bash
# 0. 准备：JDK 11 / 17 / 21（默认路径在脚本里，或设 JDK11_HOME / JDK17_HOME / JDK21_HOME），Maven 3.9，能访问 Maven Central
.support/legacy-upgrade/upgrade.sh --repo /Users/ethan/Desktop/workspace/sourcecode/github_space/my-spring-boot-camel plan      # 看版本、JDK、recipe，不改任何东西

# 1. 开始：从源分支建 upgrade/jdk21-boot4 + worktree（默认 <repo>-upgrade），基线构建，然后依次跑三段
.support/legacy-upgrade/upgrade.sh --repo /Users/ethan/Desktop/workspace/sourcecode/github_space/my-spring-boot-camel --source master start
#    想逐段审：--to 1 只跑到段 1，看完再 continue（也可以 --to 2）

# 2. 某段构建失败（退出码 4）：去 worktree 里改，改完
.support/legacy-upgrade/upgrade.sh --repo /Users/ethan/Desktop/workspace/sourcecode/github_space/my-spring-boot-camel continue
#    重新构建当前段；通过后把未提交的改动提交成 "Upgrade-Step: fix"，接着跑下一段。自己提交过的保持原样。

# 3. 随时看进度
.support/legacy-upgrade/upgrade.sh --repo /Users/ethan/Desktop/workspace/sourcecode/github_space/my-spring-boot-camel status
```

做完后目标分支的提交长这样，**每段的机器改动和手改分开**，可以逐个审：

```
upgrade: stage 3 fixes   - ...            Upgrade-Stage: 3  Upgrade-Step: fix      （只在需要手改时才有）
upgrade: stage 3 rewrite - JDK 21, ...    Upgrade-Stage: 3  Upgrade-Step: rewrite  （纯 recipe 输出）
upgrade: stage 2 rewrite - JDK 17, ...
upgrade: stage 1 rewrite - JDK 11, ...
upgrade: baseline - develop builds on JDK 11
```

选项：`--target`（默认 `upgrade/jdk21-boot4`）、`--worktree`、`--to N`、`--skip-tests`（不建议：测试不过的段
不算完成）、`--skip-baseline`。构建命令默认 `mvn -B verify`，`UPGRADE_BUILD_CMD` 可改（比如多模块需要
`mvn -B install`、要排除某个测试）。日志在 `<worktree>-logs/`（`rewrite-stageN.log` / `build-stageN.log`）。

退出码：0 完成；3 rewrite 失败（worktree 已回滚到上一个提交）；4 构建失败（改完 `continue`）；
5 源分支在 JDK 11 上就构建不过（先在源分支修，或 `--skip-baseline`）；1 其他。

### 3.1 每段在哪个 JDK 上跑

| 段 | rewrite 用的 JDK | 构建用的 JDK | 为什么 |
|---|---|---|---|
| 1 | 11 | 11 | rewrite 前要 `test-compile` 当前的树（§7.1），树还是 JDK 11 的；rewrite-spring / -migrate-java 是 Java 8 字节码 |
| 2 | 17 | 17 | `camel-upgrade-recipes` 是 **Java 17 字节码**，JDK 11 加载报 `UnsupportedClassVersionError`；段 1 产出的 Boot 2.7 树在 17 上能编译 |
| 3 | 17 | 21 | 同上 |

> javac 21 在 `for (x : y instanceof T t ? t : …)` 这种写法上会崩溃（本仓库根 pom 因此用 JDK 25 构建）。被升级的工程
> 如果碰到同样的 javac 崩溃，段 3 设 `JDK21_HOME=<jdk-25>` 即可（目标字节码仍是 `java.version` 21）。

### 3a. 升级前后的依赖对比：`dep-report.sh`

每边跑一次，得到一份 JSON（`mvn dependency:list` 解析结果，不是 pom 声明），再在 env-matrix 前端的
「依赖对比」页（`/dependency-diff`）左右对比、把疑似改名的一对逐个标记为已确认：

```bash
.support/legacy-upgrade/dep-report.sh --repo <repo> --java-home /Users/ethan/Desktop/workspace/tools/jdk/jdk-11 \
    --label "JDK 11" -o tmp/dep-old.json                  # 源分支，用它自己的 JDK
.support/legacy-upgrade/dep-report.sh --repo <repo>-upgrade --label "JDK 21" -o tmp/dep-new.json
```

- 默认 `--scope runtime`（compile + runtime，即随应用发布的）；`test` = 所有 scope。
- `maven-dependency-plugin` 固定用 3.8.1（老工程的 pluginManagement 可能钉着 2.x，输出格式不同）。
- 兄弟模块没 install 时 Maven 在 reactor 里解析不到它们：加 `--phase compile`。
- Maven 日志在 `<output>.log`；同一个 jar 在两个模块解析成两个版本时是两条记录，页面显示为「变化」。
- 2026-12-24 用 `fixture/`（JDK 11，57 个依赖）对 `creed-simple-metrics`（236 个）验证：javax → jakarta、Camel group 搬家、
  `camel-http4` → `camel-http`、HttpClient 4 → 5 都被配成疑似改名，无误配。

## 4. 每段做了什么（`rewrite.yml`）

### 段 1 `com.creed.upgrade.Stage1`（顺序有讲究）

| 顺序 | recipe | 做什么 |
|---|---|---|
| 1 | `camel3.TestsToJUnit5` | `@RunWith(CamelSpringBootRunner)` → `@CamelSpringBootTest`，`test.spring` / `test.junit4` 包 → `.junit5`，依赖 `camel-test-spring(-junit5)`、`camel-test(-junit5)`。**必须在 Boot 链之前**：Boot 2.4 那步的 JUnit 4 → 5 只认 Spring 自己的 runner |
| 2 | `camel3.Dependencies` | BOM `org.apache.camel:camel-spring-boot-dependencies` → `org.apache.camel.springboot`（**groupId 和版本一步改**，§7.2）；所有 `*-starter` 换 groupId；`camel-http4(-starter)` → `camel-http(-starter)` |
| 3 | `camel3.XmlRoutesLoader` | 加 `camel-xml-jaxb-dsl-starter`：Camel 3 起 XML 路由要单独的 loader，否则启动报 `Cannot find RoutesBuilderLoader … xml` |
| 4 | `camel3.Types` | 整包：`component.http4` → `component.http`、`util.jsse/component/jndi` → `support.*`、`management.event` → `impl.event`、`processor.exceptionpolicy` → `processor.errorhandler`；逐个类：`impl.*` / `util.*` → `support.*`（63 个）、`ServiceSupport` / `ServiceHelper` → `support.service`、`AggregationStrategy` → `org.apache.camel`、`XPathBuilder`、`HttpOperationFailedException` → `http.base` |
| 5 | `UpgradeSpringBoot_2_7` | 官方：Boot 2.x → 2.7（含 JUnit 4 → 5、属性改名） |
| 6 | `PinsStage1` | 钉死版本（§7.3），测试库版本交回 Boot BOM |
| 7 | `camel3.Uris`、`camel3.TestAssertions` | **文本替换，放最后**（§7.4）：`http4://` → `http://`，`camel.component.http4.` → `camel.component.http.`；`assertMockEndpointsSatisfied()` → `MockEndpoint.assertIsSatisfied(context)` |

### 段 2 `com.creed.upgrade.Stage2`

`UpgradeToJava17` → 官方 `Camel418LTSMigrationRecipe`（3.x → 4.0 → … → 4.18.5，Java API、`<routes>` XML、pom、
`@EndpointInject(uri=)` → `value`）→ `CamelSpringXml`（`<roundRobin/>` → `<roundRobinLoadBalancer/>`、
`<inOnly uri>` → `<to pattern="InOnly">`，官方 recipe 不管 Spring `<beans>` 里的 `<camelContext>`）→ 官方
`UpgradeSpringBoot_3_5`（javax → jakarta、Security 6 …）→ `LoggingFilePathFix` → `PinsStage2`。

### 段 3 `com.creed.upgrade.Stage3`

`UpgradeToJava21` → Camel `camel419` … `camel422_2` 的逐版本 recipe（4.18 → 4.22 没有聚合 recipe）→ 官方
`UpgradeSpringBoot_4_0`（还没有 4.1 的 recipe；`spring-boot-starter-web` → `-webmvc` 等）→ 官方
`UpgradeJackson_2_3`（`com.fasterxml.jackson` → `tools.jackson`、`JsonProcessingException` → `JacksonException`）
→ `Boot41Relocations`（4.1 / Security 7 搬家的类）→ `LoggingFilePathFix` → `Boot4Config`
（`spring.jackson.use-jackson2-defaults: true`）→ `PinsStage3`。

## 5. recipe 做不到、要人看的（检查清单）

**每段都要看**：`git show <Rn> -- '*.yml' '*.properties' '*.xml'` 逐行看配置改动——编译过、测试过 ≠ 对
（§7.5 的 `logging.file.path` 就是测试全过的静默错误）。

**段 1（Camel 2 → 3）**
- 删除了、没有替代的：`JndiRegistry`、`PropertyPlaceholderDelegateRegistry`、`management.event.FailureEvent`、
  `FatJarRouter`、`@EndpointInject/@Produce/@Consume` 的 `ref` / `context` 属性。
- `EventNotifier` 的签名从 `EventObject` 变成 `CamelEvent`；`impl.Default*` 里引擎内部的类（`DefaultProducerTemplate`、
  `DefaultUnitOfWork`…）搬到了 `impl.engine`，没做映射——用到它们的代码本来就该换成公共 API。
- `camel-test-spring` 的其他 JUnit 4 runner（`CamelSpringJUnit4ClassRunner` 等）、`CamelTestSupport` 里被覆写的
  JUnit 4 专有钩子。
- 还在用 `org.apache.camel:camel-spring-boot-dependencies` 以外方式管版本的（自己的 parent、逐个写版本）：
  `PinsStage1` 只处理 `camel.version` 属性和 BOM。
- 只有 Camel 2.25（Boot 2.1）验证过；更老的 Camel 2.x 配 Boot 1.x 的，先单独跑 `UpgradeSpringBoot_2_0`。

**段 2（Boot 3 / jakarta / Camel 4）**
- `<camelContext>` 写在 Spring XML 里（`@ImportResource`）：Camel 4 + Boot 不再推荐两个 context，改成
  `camel/*.xml` 的 `<routes>`。
- `spring.factories` 里的自动配置 → `META-INF/spring/…AutoConfiguration.imports`；Hibernate 6 的查询/方言；
  Security 的 `WebSecurityConfigurerAdapter`（recipe 只改简单写法）。
- 不归 Boot 管的 javax 依赖（老的 JAXB、JAX-WS 客户端、`javax.servlet` 的第三方 filter）。

**段 3（Boot 4 / Jackson 3）**
- Boot 4 模块拆分（根 CLAUDE.md §5）：`spring-boot-starter-test` 不再带 MockMvc / TestRestTemplate
  （加 `spring-boot-starter-webmvc-test` / `spring-boot-resttestclient`），`RestTemplateBuilder` 要
  `spring-boot-starter-restclient`，`flyway-core` 单独不跑迁移（要 `spring-boot-starter-flyway`），
  actuator 不再带 tracing。症状都是"包不存在"或"bean 静默没配上"。
- Jackson 3：`use-jackson2-defaults: true` 是保守起点，逐个应用核对报文后再去掉；自己 new 的 `ObjectMapper`
  被改成 `JsonMapper`，原先的 `configure(...)` 链要改成 `JsonMapper.builder()`（mapper 不可变）。
- `@CamelSpringBootTest` 是以全限定名插入的（`ReplaceAnnotation` 不加 import），能编译，想好看可以在 IDE 里
  optimize imports。
- XML 路由 loader：`camel-xml-jaxb-dsl-starter` 和 Camel 2 的解析行为一致；路由确认能解析后可换成更快、更严格的
  `camel-xml-io-dsl-starter`。

## 6. 样例工程 `fixture/`：怎么验证 recipe

`fixture/` 是一个最小的老工程（不在根 reactor 里），故意包含 Camel 2 老代码会踩的写法：

| 写法 | 在哪 | 由谁处理 |
|---|---|---|
| `http4://` 端点、`component.http4.HttpOperationFailedException` | `OrderRoute` | 段 1 `Uris` / `Types` |
| `org.apache.camel.util.ExchangeHelper`、`exchange.getOut()` | `OrderEnricher` | 段 1 `Types`（`getOut()` 在 4.22 仍可用） |
| `processor.aggregate.AggregationStrategy` | `PriceAggregation` | 段 1 `Types` |
| Jackson 2 `ObjectMapper` + `catch (JsonProcessingException)` | `OrderEnricher` | 段 3 Jackson |
| `javax.annotation.PostConstruct` | `AuditService` | 段 2 jakarta |
| `<routes>` XML 里的 `<inOnly>`、`<loadBalance><roundRobin/>` | `camel/fanout.xml` | 段 2 Camel + `CamelSpringXml`；段 1 `XmlRoutesLoader` |
| `logging.path` | `application.yml` | 段 1 Boot；段 2/3 `LoggingFilePathFix` |
| JUnit 4 + `@RunWith(CamelSpringBootRunner)` + `@EndpointInject(uri=)` | `OrderRouteTest` | 段 1 `TestsToJUnit5`；段 2 Camel |
| JUnit 4 `CamelTestSupport` + `assertMockEndpointsSatisfied()` | `PriceAggregationTest` | 段 1 `TestsToJUnit5` / `TestAssertions` |
| `Message` 上的附件（`message.addAttachment`、`exchange.getIn().getAttachment`），同名的非 Camel `addAttachment` 不动 | `UploadProcessors`、`UploadRouteTest` | 段 1 `Attachments`（按类型改名成占位符 + 加 `camel-attachments`）→ `AttachmentCalls`（文本，换成 `AttachmentMessage`） |
| `DeadLetterChannelBuilder.setRedeliveryPolicy(new RedeliveryPolicy().disableRedelivery())` | `UploadRouteTest` | 段 1 `BuilderRedeliveryPolicy` → `BuilderRedeliveryPolicyCalls`（改成 `RedeliveryPolicyDefinition().maximumRedeliveries(0)`）；`Types` 搬 `processor.*` 的 5 个错误处理类到 `processor.errorhandler` |
| `routeDefinition.adviceWith(ctx, builder)`、`getInputs().get(0)`、`SimpleRegistry.put(name, bean)` | `AdviceAndRegistryTest` | 段 1 `RouteDefinitionApi` → `RouteDefinitionApiCalls`（`AdviceWith.adviceWith(route, ..)`、`getInput()`）；`SimpleRegistryBind`（`bind`，只改声明为 `SimpleRegistry` 的变量） |
| XML DSL `<setHeader headerName=>`（还有 `removeHeader` / `setProperty propertyName=` / `removeProperty`）、REST 动词 `<post uri=>` | `camel/fanout.xml`（REST 动词只在 my-spring-boot-camel 上验证过） | 段 1 `XmlDslAttributes`（→ `name=` / `path=`） |
| `camel.component.servlet.mapping.context-path`（yml 和 `@Value`），REST 绑定 JSON 时错误码 ≥ 300 的响应体已是 JSON | `GreetingRestRoute`、`application.yml`、`RestBindingTest`（真 HTTP，映射特意不用默认的 `/camel/*`） | 段 1 `SpringBootProperties`（`ChangeSpringPropertyKey` → `camel.servlet.mapping`；`AddSpringProperty` 加 `camel.rest.skip-binding-on-error-code: true`，3.x starter 把它默认成了 false，错误体会被再编码一次） |
| `ResponseEntity.getStatusCodeValue()`（Boot 3.5 只是废弃，Spring 7 删了：段 3 才编译失败） | `OrderController`、`OrderControllerTest` | 段 2 `SpringRemovedApis`（按类型改成占位名）→ `SpringRemovedApisCalls`（文本，`getStatusCode().value()`） |
| 缓存着的 `@SpringBootTest` 上下文 + 另一个起真 Web 服务器的测试（Camel 4 的 servlet 把所有在跑的上下文的 REST consumer 放在一个 JVM 级注册表里 → `Duplicate request path for servlet:/...`） | `OrderRouteTest` | 不是改名，recipe 不处理：其他 `@SpringBootTest` 类加 `@DirtiesContext(AFTER_CLASS)`（fixture 已加）。真实工程到段 2 遇到就手改 |

改了 `rewrite.yml` 以后，把 fixture 整个跑一遍：

```bash
rm -rf tmp/legacy-fixture tmp/legacy-fixture-upgrade tmp/legacy-fixture-upgrade-logs
cp -R .support/legacy-upgrade/fixture tmp/legacy-fixture
(cd tmp/legacy-fixture && git init -q -b main && git add -A && git commit -qm "legacy app")
.support/legacy-upgrade/upgrade.sh --repo tmp/legacy-fixture --worktree tmp/legacy-fixture-upgrade start
grep "Tests run:.*Fail" tmp/legacy-fixture-upgrade-logs/build-stage*.log | grep -v "Tests run: 0"   # 每段 9 个
```

真实工程上发现的新写法，最好也补一个进 fixture，这样它就一直被验证。

### 6.1 迭代 recipe

某段的 rewrite 结果不对（而不是需要手改业务代码）：

```bash
git -C <worktree> reset --hard <Rn 的上一个提交>   # 扔掉第 n 段的 rewrite（status 列出了各段提交）
# 改 rewrite.yml
upgrade.sh --repo <repo> continue                   # 从第 n 段重新 rewrite
```

原则和 branch-sync 一样：**纯改名 / 搬家的修复一律写成 recipe**，只有 recipe 表达不了的才手改。

声明式 recipe 改不了调用的接收者（`m.addAttachment(..)` → `x.getIn(AttachmentMessage.class).addAttachment(..)`），纯文本替换又
分不清类型（JavaMail 的 `MimeMessageHelper.addAttachment` 同名）。办法是两步：先用按类型匹配的 `ChangeMethodName` 把**只属于
Camel 类型**的调用改成占位名（`camel3Attachment_*`、`camel3RedeliveryPolicy_set`），再在段末用 `FindAndReplace` 按占位名改文本。
段做完后代码里还剩占位名 = 文本那步没认出的写法，手改。

## 7. 踩到的坑（都已处理，2026-12-04 用 fixture 跑出来的）

### 7.1 rewrite 前必须 `test-compile`
`runNoFork` 按 `target/classes` 给测试源码定类型；没编译过，项目自己的类全是"类型缺失"，按类型匹配的
recipe 会**静默跳过**。所以每段 rewrite 都在同一个 Maven 调用里先 `test-compile`——这也决定了 rewrite 的 JDK
必须能编译上一段留下的树（§3.1）。

### 7.2 pom 的中间状态必须能解析
OpenRewrite 每改一处 pom 就重新解析一次依赖。BOM 先改 groupId（`org.apache.camel.springboot:…:2.25.4`）或先改
版本（`org.apache.camel:…:3.22.4`）都是**不存在的坐标**，解析失败后，**这次运行里之后所有 pom recipe 静默失效**——
现象是 `camel-http4-starter` 只换了 groupId 没换 artifactId、`camel-xml-jaxb-dsl-starter` 没加上，日志里只有
`Failed to download …` 的 WARNING。解法：BOM 用一个 `ChangeDependencyGroupIdAndArtifactId` 同时改 groupId 和
`newVersion`（版本属性 `${camel.version}` 会保留）；http4 直接改到最终坐标，不分两步。

### 7.3 上游 recipe 写"当天最新版"
`JUnit4to5Migration` 在 Boot 2.7 的工程里写了 `junit-jupiter 5.14.5`（Boot 2.7 管的是 5.8.2）。不确定、也和 Boot
不一致。每段的 `Pins*` 最后跑 `LeaveTestVersionsToBoot`（`RemoveRedundantDependencyVersions` junit / mockito /
assertj），Boot、Camel、Spring Cloud 版本全部写死。

### 7.4 文本替换会把文件变成纯文本
`FindAndReplace` 改过的文件变成 PlainText，**之后的 Java recipe 再也看不到它**。所以文本类 recipe（URI、
`assertMockEndpointsSatisfied`）一律放在段的最后。

### 7.5 Boot 递归链把 `logging.file.path` 改成 `logging.file.name.path`
和 branch-sync 同一个上游 bug，但这里**在段 2 就出现了**（`UpgradeSpringBoot_3_5` 也往下递归到 2.2）。测试全过、
服务能起，日志静默写到默认位置。`LoggingFilePathFix` 在段 2 和段 3 的 Boot recipe 之后各跑一次。

### 7.6 `camel-upgrade-recipes` 是 Java 17 字节码
在 JDK 11 上加载报 `UnsupportedClassVersionError`，插件**只记 "Recipe validation error" 然后继续执行其余 recipe**，
留下半成品。脚本检查这条日志；rewrite 失败（含校验失败）时把 worktree 回滚到上一个提交，否则下次 `continue`
会把半成品当成上一段的 fix 提交。

### 7.7 Camel 3 的 XML 路由需要 loader
Camel 2 的 camel-spring-boot 自带 JAXB 解析 `camel/*.xml`；Camel 3 起没有 loader 时上下文直接起不来。这个错误
连带让同一次 surefire 里的纯 `CamelTestSupport` 测试报 `CamelContext is stopped`——单独跑是好的，别被它带偏。

### 7.8 小坑
- `strings` 默认只打印 ≥4 字符的串：查注解属性 `uri` / `ref` 要 `strings -n 3`，否则会误以为 Camel 3 删了 `uri`
  （实际 3.22 还在，只是 deprecated；段 2 的官方 Camel recipe 把它改成 `value`）。
- `git -C <repo> worktree add <相对路径>` 按 repo 解析相对路径，脚本其他地方按当前目录——脚本把 `--worktree`
  先转成绝对路径。

## 8. 已知限制

- 只支持 Maven（Gradle 工程要换 rewrite 的 Gradle 插件，recipe 本身可以复用）。
- Commons Lang 2 → 3、PowerMock → Mockito 5 不在这里：需要的话把 `.support/branch-sync/rewrite.yml` 里的
  `CommonsLang*` / `optional.PowerMockToMockito5` 拷过来，加到段 3。
- Spring Cloud 只改 BOM 版本；Netflix 组件（Hystrix、Ribbon、Zuul）从 2020.0 起就没有了，要人工换成
  Resilience4j / Spring Cloud LoadBalancer / Gateway。
- 版本全部写死在 `rewrite.yml` 的 `Pins*` 和 `upgrade.sh` 的 `stage_title` 里；升级目标版本时两处一起改，然后跑 §6。
