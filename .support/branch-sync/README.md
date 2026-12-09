# JDK17 分支 → JDK21 分支 每日自动同步（PoC）

> 场景：JDK17 + Spring Boot 3 + Camel 3 + Jackson 2 的分支每天有业务提交；目标分支是 JDK21 + Spring Boot 4 +
> Camel 4 + Jackson 3。每天 JDK17 分支提交完成后，要把改动同步到 JDK21 分支，且自动把 Camel 3 XML、Jackson 2
> 代码升级成新写法。
>
> 本文是在 `develop/spring-boot-3-traceid-1` 上做的 PoC 的完整记录（2026-11-30 ~ 12-01），所有结论都在本地跑过。
>
> 工具在 `master-jdk21` 的 `.support/branch-sync/`：`sync.sh`、`rewrite.yml`、`schema.sql`、`recipes/`（自写 Java recipe）和本文。
>
> **照着做的操作手册（接入一个新项目、每天同步、冲突与 rerere 的每一步）见 [`GUIDE.md`](GUIDE.md)**，
> 以 ruoyi-vue-pro（22 模块、Boot 3.5.16）为例完整跑过（2026-12-09）；项目专用 recipe 的例子在 `examples/ruoyi-vue-pro/`。
> 文中的 PoC 分支（`sync-poc/jdk17`、`sync-poc/jdk21`、`sync-poc/shadow`）和样例工程 `tmp/powermock-poc` **只在本地**，没有推送；
> 例子里的命令都显式带上了这几个分支名。

## 1. 结论

- **代码升级**用 [OpenRewrite](https://docs.openrewrite.org/)：官方/社区 recipe 覆盖 Java 21、Boot 4.0、Jackson 2→3、
  Camel 3→4 的大部分；官方没覆盖的（`<camelContext>` XML、Boot 4.1 / Security 7 的类搬家、配置）写成**我们自己的
  声明式 recipe**，放在同一个 `rewrite.yml` 里。
- **每天同步**没有现成框架，用 git 搭一个 **影子分支（shadow）**：`shadow = rewrite(jdk17 HEAD)`，每天把 shadow
  merge 进 jdk21。合并基是昨天的 shadow，所以进来的就是"已经升级好的业务增量"；jdk21 上的手工迁移修复不会被冲掉。
- PoC 跑通三天：自动合并 ✅、冲突人工解一次 ✅、同一冲突第二天由 `git rerere` 自动复用 ✅、每天都在 JDK21 上
  构建 + 测试 ✅、recipe 输出可复现（`sync.sh check`）✅。

## 2. 原理

```
jdk17  ──●──────●──────●──────●──        业务每天在这里提交（不动它）
          │      │      │      │
       rewrite rewrite rewrite rewrite    OpenRewrite，对【整棵】源码树跑
          ▼      ▼      ▼      ▼
shadow ──S0─────S1─────S2─────S3──       机器专用分支：shadow = rewrite(jdk17 HEAD)
           ╲      ╲      ╲      ╲  merge
jdk21  ──●──●──────●──────●──────●──     目标分支：人工迁移修复只在这里
```

- `merge S(n)` 的三方合并基是 `S(n-1)` → 合进来的是 `rewrite(今天) − rewrite(昨天)` = 业务增量的新写法。
- jdk21 上的手工修复不在 shadow 里，只要业务没改同一行就自动保留；改了同一行就冲突（场景 B），解一次后
  `git rerere` 记住，之后重复出现自动解（原理和用法见 §4.5）。
- 不要"逐个 cherry-pick 后对 patch 跑 rewrite"：recipe 需要完整源码的类型信息，必须对整棵树跑。
- recipe 必须**确定性**：所有版本钉死。升级 recipe 版本 = shadow 一次大 diff，要单独做、单独 review。

## 3. PoC 的分支

| 分支 | 内容 |
|---|---|
| `develop/spring-boot-3-traceid-1` | 起点（实际已是 Boot 4.0.6 / Java 21，没有 Camel，见 §8） |
| `sync-poc/jdk17` | 模拟的 JDK17 业务分支：Java 17、Boot 3.5.14、Camel 3.22.4、Jackson 2 + 3 个模拟业务提交 |
| `sync-poc/shadow` | 机器生成：每个提交 = rewrite 了某个 jdk17 提交，trailer `Source-Commit:` 记录来源 |
| `sync-poc/jdk21` | 目标分支：Java 21、Boot 4.1.1、Camel 4.23.0、Jackson 3；工具在 `.support/branch-sync/` |
| `sync/jdk21-<sha>` | `sync.sh daily` 每天建的同步分支（生产上就是 PR 的源分支） |

## 4. 组件

### 4.1 `.support/branch-sync/rewrite.yml`

入口 recipe `com.creed.sync.Jdk17ToJdk21`，**顺序有意义**：

| # | Recipe | 作用 | 来源 |
|---|---|---|---|
| 1 | `com.creed.sync.LocalRules` | 删掉只为旧栈存在的 workaround（Camel 3 on Boot 3 要钉的 javax JAXB）。放最前：否则 Camel recipe 会先把它"迁移"成 jakarta 依赖留下来 | 自写 |
| 2 | `com.creed.sync.jackson.JavaTimeModuleChainToSimpleModule` | 作为调用链接收者的 `new JavaTimeModule()` → `new SimpleModule()`：rewrite-jackson 删它时把 `.addSerializer(..)` 链一起删了。**必须在 4 之前**——4 内部已经跑了 `UpgradeJackson_2_3` | 自写 Java recipe（2026-12-09，ruoyi） |
| 3 | `org.openrewrite.java.migrate.UpgradeToJava21` | Java 21 | rewrite-migrate-java 3.42.1 |
| 4 | `org.apache.camel.upgrade.CamelMigrationRecipe` | Camel 3→4.23：Java API（`adapt()`→`getCamelContextExtension()`）、依赖、`<routes>` XML | camel-upgrade-recipes 4.23.0 |
| 5 | `org.openrewrite.java.spring.boot4.UpgradeSpringBoot_4_0` | Boot 3.5→4.0（含 Spring Cloud 2025.1、Security 7、模块化 starter、部分类搬家；经 Framework 7 也跑了 Jackson 2→3） | rewrite-spring 6.37.1 |
| 6 | `org.openrewrite.java.jackson.UpgradeJackson_2_3` | `com.fasterxml.jackson`→`tools.jackson`、`JsonProcessingException`→`JacksonException`、`asText`→`asString`、`elements()`→`values()`、`fields()`→`properties()`、删除等于新默认值的 feature 开关 | rewrite-jackson 1.29.0 |
| 7 | `com.creed.sync.Jackson3Fixes` | 6 留下的：Jackson 3 挪了包的 80 个类（`ser.std.NumberSerializer`→`ser.jdk`…，生成的表）、`getCurrentName/Value()`→`currentName/Value()` | 自写 + 生成（2026-12-09） |
| 8 | `com.creed.sync.CommonsLang` | commons-lang 2 → lang3；lang3 3.17（Boot 3.5）→ 3.20（Boot 4.1）的弃用替换（§4.1.1） | 自写 + rewrite-apache 2.30.0 + 自写 Java recipe |
| 9 | `com.creed.sync.CamelSpringXml` | 官方 recipe 不碰的 `<camelContext>` XML 改名 | 自写 |
| 10 | `com.creed.sync.generated.Boot4Relocations` | Boot 3.5.16→4.1.1 搬家的**全部** 1134 个类（214 个整包 + 395 个单类），从 jar 算出来（`recipes/gen-relocations.sh`），`RelocateTypes` 一遍过 | 生成（2026-12-09） |
| 11 | `com.creed.sync.Boot41Relocations` | Boot 4.1 / Security 7 搬家的类（没有 4.1 recipe；大部分已被 10 覆盖，保留无害） | 自写 |
| 12 | `com.creed.sync.Boot4Config` | 修上游 recipe 的一个 bug + Jackson 3 默认值（§7）；`application.yml` 和 `.yaml` | 自写 |
| 13 | `com.creed.sync.PinVersions` | 最后把版本钉成 jdk21 实际用的（Boot 4.1.1——`spring-boot.version` / `spring.boot.version` 两种属性名、Cloud 2025.1.3、Camel 4.23.0）；删掉上游 recipe 写进 `<dependencies>` 的 Boot / Jackson 版本字面量（"当天最新的 4.0.x / 3.1.x"，不确定）；去重复依赖 | 自写 |

项目专用的（第三方 starter 的 Boot 4 版本、项目自己的属性）不进这里：放 target 分支的 `.support/branch-sync/project-rewrite.yml`，
定义 `com.creed.sync.Project`，`sync.sh` 把它拼在本文件后面、在上表**之后**运行（`SYNC_PROJECT_CONFIG` 可改路径），内容计入 recipe 哈希。
例子：`examples/ruoyi-vue-pro/project-rewrite.yml`（GUIDE §2.4、§6.2）。

#### 4.1.1 Commons Lang（`com.creed.sync.CommonsLang`）

两个分支的 lang3 版本都由 Boot BOM 管：Boot 3.5.14 → **3.17.0**，Boot 4.1.1 → **3.20.0**。用反射把两个 jar 的公开
`@Deprecated` 成员做了 diff（2026-12-01）：

- **没有删除任何公开 API**——不迁移也能编译、能跑；
- **新增 90 个弃用**，其中有替代写法、而且业务代码最常用的是下面这些，都由这个 recipe 改写：

| 3.17 写法（3.18+ 弃用） | 3.20 写法 | 怎么改 |
|---|---|---|
| `StringUtils.equals(a, b)` / `equalsIgnoreCase` | `Strings.CS.equals(a, b)` / `Strings.CI.equals(a, b)` | 自写 Java recipe `StringUtilsToStrings` |
| `startsWith` / `endsWith` / `contains` / `indexOf` / `lastIndexOf` / `compare` / `remove*` / `replace*` / `appendIfMissing` / `prependIfMissing` 及其 `IgnoreCase`、`Any` 变体（共 40 个签名） | `Strings.CS.xxx(..)` / `Strings.CI.xxx(..)` | 同上 |
| `ObjectUtils.defaultIfNull(a, b)` | `ObjectUtils.getIfNull(a, b)` | `ChangeMethodName` |
| `NumberUtils.compare(int, int)`（long / short / byte 同） | `Integer.compare(a, b)` … | `ChangeMethodTargetToStatic` |
| `SystemUtils.LINE_SEPARATOR` / `FILE_SEPARATOR` / `*_KEY` | `System.lineSeparator()` / `File.separator` / `SystemProperties.*` | rewrite-apache `MigrateSystemUtilsDeprecations` |
| `CharEncoding.UTF_8` … | `StandardCharsets.UTF_8.name()` … | rewrite-apache `UseStandardCharsets` |

**commons-lang 2.x**（`org.apache.commons.lang`，两个 Boot 都不管它的版本）先迁到 lang3，由 `com.creed.sync.CommonsLang2To3`
完成：逐步照抄 rewrite-apache 的 `UpgradeApacheCommonsLang_2_3`——改依赖、改包名、`WordUtils` 移到 commons-text、
`ExceptionUtils.getFullStackTrace`→`getStackTrace`、`NullArgumentException`→`NullPointerException`——**只改了一处：版本钉死**。
原 recipe 要的是 `commons-lang3:3.x`、`commons-text:1.x`，也就是"跑的那天的最新版"，新版本一发布，同一个 jdk17 提交就会
rewrite 出不同的 pom，违反确定性（§2）。这里 lang3 交给 Boot BOM（`RemoveRedundantDependencyVersions`），commons-text 钉 `1.15.0`。

没覆盖的（出现时编译仍然通过，只是带弃用警告）：`RegExUtils` 的 `String` 重载（替代方法同名、只是参数改成 `CharSequence`，
调用处写法不用变）、`SystemProperties` 的若干 getter、`mutable.*`、`concurrent.TimedSemaphore` 等低频 API；静态导入
（`import static ...StringUtils.equals`）的调用会被改写，但遗留的静态 import 需要手工删。

#### 4.1.2 自写 Java recipe（`.support/branch-sync/recipes/`）

声明式 `rewrite.yml` 表达不了的改写放在这里。`StringUtils.equals(a, b)` → `Strings.CS.equals(a, b)` 就是一例：静态调用变成
"常量上的实例调用"，没有任何 `ChangeMethodName` / `ChangeMethodTargetToStatic` 组合能写出 `Strings.CS.x(..)`，rewrite-apache 2.30.0 也没有。

| 文件 | 内容 |
|---|---|
| `recipes/pom.xml` | `com.creed.sync:creed-sync-recipes:1.0.0`，独立 Maven 工程，**不在根 reactor 里**；`rewrite-java` 8.90.2 `provided`（运行时由插件提供） |
| `recipes/src/main/java/com/creed/sync/lang3/StringUtilsToStrings.java` | 40 个弃用签名 → `Strings.CS/CI`，用 `JavaTemplate` 生成新调用并补 import |
| `recipes/src/test/java/.../StringUtilsToStringsTest.java` | 5 个 `RewriteTest`：CS/CI、可变参数、不该动的重载保留 import、无事可做、lang 2 链式（见下） |
| `recipes/src/main/java/com/creed/sync/jackson/JavaTimeModuleChainToSimpleModule.java` | 见上表第 2 行；测试 2 个 |
| `recipes/src/main/java/com/creed/sync/relocate/RelocateTypes.java` | 读一张 TSV 搬家表（`type`/`package` 旧→新），每个文件只看一次它用到的类型，命中才跑 `ChangeType` / `ChangePackage`。600 条声明式步骤每条都扫全部文件：ruoyi 从 4 分钟变成 20 分钟以上。顺带修了 `ChangeType` 在文件已有同名类时仍加 import 的问题。测试 4 个，含"从 YAML 加载、option 全部绑定上" |
| `recipes/gen-relocations.sh` → `src/main/resources/META-INF/creed-sync/*.tsv` | 生成 Boot / Jackson 搬家表：旧 jar 有、新 jar 同名位置没有的类 → 新 jar 里唯一同名（Boot 另试 `Data` 前缀）的类。版本变了就重跑。包装它们的两个 recipe 在 `META-INF/rewrite/relocations.yml`（随 jar 自动加载） |

几个设计点：

- **精确匹配签名，绝不用 `(..)`**：保留的重载（`contains(CharSequence, int)`、`indexOf(CharSequence, int)`、`remove(String, char)`、
  `compare(String, String, boolean)`）没弃用，不能动。
- **lang 2 的 `String` 签名也要匹配**：lang 2 代码经 `ChangePackage` 改成 lang3 之后，方法类型里的参数仍是 lang 2 的 `(String, String)`，
  只认 `(CharSequence, CharSequence)` 会漏掉。每个签名同时匹配"`CharSequence` 全换成 `String`"的版本。
- **lang 2 的 `containsAny(String, String)` 不能改**：它的意思是"包含其中**任一字符**"，lang3 `Strings.CS.containsAny(cs, String...)` 是"包含任一**子串**"。
  精确匹配天然避开了它（`String` 版本对应的是 `(String, String[])`），链式测试专门锁住这一点。
- **`commons-lang3` 是 compile 依赖**：`JavaTemplate` 用 `JavaParser.classpath("commons-lang3")` 做类型解析，要在 recipe 的运行时 classpath 上。
- **编译必须带 `-parameters`**（`maven.compiler.parameters`）：OpenRewrite 按构造器**参数名**绑定 YAML 里的 option，
  没有它 `RelocateTypes(table)` 拿到 null——`Recipe validation error ... table: is required`，那一步被跳过，插件退出 0（2026-12-09）。
- **测试依赖对齐 JUnit**：`rewrite-test` 8.90.2 带 jupiter-api 5.14.x，engine 版本不一致时 surefire fork 直接报
  `NoClassDefFoundError: org/junit/platform/engine/OutputDirectoryCreator` → pom 里 import `junit-bom 5.14.4`。

`sync.sh` 每次 rewrite 前先 `mvn install` 这个工程（**测试不过就 exit 3**，不会带着坏 recipe 去改代码），然后在
`recipeArtifactCoordinates` 里引用它。版本号可以一直是 `1.0.0`：shadow 提交的 `Recipe-Config` 和运行记录的
`recipe.configHash` 是 **`rewrite.yml` + `sync.sh` + `recipes/pom.xml` + `recipes/src/main` 的内容哈希**，recipe 一改，哈希就变，和它引起的 diff 放在一起。
哈希和 shadow 上记录的不同时，`daily` 即使 jdk17 没有新提交也会**重新 rewrite**，并打 `NOTE`：今天的合并会带上新 recipe 对已同步代码的改动。

改了 recipe 之后：先在 `recipes/` 里 `mvn test`，再 `sync.sh check`——没有漂移说明已同步的代码不受影响；有漂移就把差异单独 review（§5 步骤 7）。

#### 4.1.3 可选：PowerMock → Mockito 5 + JUnit 5/6（`--optional powermock`）

**不在** `com.creed.sync.Jdk17ToJdk21` 里，按需打开：

```bash
.support/branch-sync/sync.sh --source <jdk17> --target <jdk21> --optional powermock daily
export SYNC_OPTIONAL=powermock      # 或环境变量（CI 里统一打开）
```

`rewrite.yml` 里的 `com.creed.sync.optional.PowerMockToMockito5`，**在基础 recipe 之前**跑（原因见下）：

| # | Recipe | 作用 |
|---|---|---|
| 1 | `com.creed.sync.powermock.WhenNewWithPrebuiltMock`（自写） | `whenNew(C.class).withXxx(..).thenReturn(预先建好的 mock)` → `try (var cConstruction = Mockito.mockConstruction(C.class, (c, context) -> stub)) { 之后的语句 }`，之后用到的 `c` → `cConstruction.constructed().get(0)`。**必须在上游之前**：上游会删掉 `C c = mock(..)` |
| 2 | `org.openrewrite.java.testing.mockito.Mockito1to5Migration` | 含 `ReplacePowerMockito`：`mockStatic(X)` → `MockedStatic<X>` 字段 + `@BeforeEach` 打开 / `@AfterEach closeOnDemand()`、`when(X.m())` → `mockedX.when(() -> X.m())`、`Whitebox` → 反射、删 `@PrepareForTest` / `@PowerMockIgnore` / runner、删 PowerMock 依赖 |
| 3 | `org.openrewrite.java.testing.junit5.JUnit4to5Migration` | JUnit 4 → 5 |
| 4 | `com.creed.sync.powermock.VerifyStaticToMockedStaticVerify`（自写） | `PowerMockito.verifyStatic(X.class[, mode]); X.m(args);` → `mockedX.verify(() -> X.m(args)[, mode]);`。**必须在上游之后**：要用它生成的 `MockedStatic<X>` |
| 5 | `com.creed.sync.powermock.RemoveStaticDoNothing`（自写） | 删 `doNothing().when(X.class, "voidMethod")`——`mockStatic` 后静态 void 方法本来就什么都不做；上游把它改成了 Mockito 里不存在的 `Mockito.doNothing().when(X.class, "m")` |
| 6 | `org.openrewrite.java.testing.junit6.JUnit5to6Migration` | Boot 4.1 管 Jupiter 6.0.3 |
| 7 | `RemoveRedundantDependencyVersions`（`org.mockito`、`org.junit*`） | 上游写进 pom 的是"当天最新"（2026-12-01：mockito-core 5.25.0、junit-jupiter 5.14.5 / 6.1.3），不确定且不是 Boot 4.1 管的版本 → 交给 BOM（Mockito 5.23.0、Jupiter 6.0.3） |

额外加载的 jar（只在打开时）：`rewrite-testing-frameworks:3.44.0`，以及 `rewrite-static-analysis:2.41.1`——前者声明的 2.41.0 里没有
它要用的 `RemoveDuplicateAnnotations`，不显式钉 2.41.1 就是一条 recipe 校验错误（`sync.sh` 会按 exit 3 处理）。

**为什么叫"可选"却又建议打开**：不打开时 PowerMock 代码**并不会原样保留**。`UpgradeSpringBoot_4_0` 会一路跑到 Boot 2.4 的
`SpringBoot2JUnit4to5Migration` → `Mockito1to4Migration` → `ReplacePowerMockito`（同一个 3.44.0），删掉 PowerMock 依赖、改出上游那三处
编译错误——每日构建 exit 4，`assignee` 指向写这个测试的人。打开后在基础 recipe 之前把 PowerMock 迁完，基础链里的 `ReplacePowerMockito`
就无事可做。

**打开 / 关闭的影响**：shadow 提交记下 `Optional-Recipes: powermock`，运行记录里是 `recipe.optional`。集合和 shadow 上的不同时，
`daily` 即使 jdk17 没有新提交也会重新 rewrite（打 `NOTE`），今天的合并会带上它对**已同步**代码的改写；`check` 永远按 shadow 上记录的集合复算。

**还得人工处理的**（都会编译失败，不会悄悄过去）：

| 写法 | 为什么 | 怎么改（在 jdk17 上改最好） |
|---|---|---|
| stub 私有方法 `doReturn(..).when(spy, "price")` | Mockito 不能 stub 私有方法；上游会加一行注释 | 方法改成包可见，或抽成协作类 |
| `doReturn(..)` / `doThrow(..).when(X.class, "m", args)` | 只有方法名字符串，没法安全写出 `mockedX.when(() -> X.m(..))` | 手工改成 `mockedX.when(() -> X.m(..)).thenReturn(..)` |
| `whenNew` 返回字段 / 参数里的 mock，或 mock 不在同一个代码块 | 自写 recipe 只认"同一块里的局部变量" | 手工改成 `mockConstruction` |
| 只有 `Whitebox` 的少见用法 | 上游加注释 `could not be automatically migrated` | 改成反射 |

**语义上要注意的**（编译能过，所以更要留意）：

1. **静态 mock 变成了全类生效**：上游把 `mockStatic(X)` 放进 `@BeforeEach`，同一个类里**原来没 mock X 的测试**现在也拿到 mock（返回 null / 0）。PoC 里的 `issuedIsPrivateState` 不碰 `OrderIds`，所以没事；碰的话会变红。
2. **Mockito 的静态 mock 只在当前线程有效**：被测代码在别的线程（线程池、Camel 的异步路由 / `wireTap` / `multicast parallelProcessing`）里调这个静态方法，拿到的是真实实现；PowerMock 改字节码，对所有线程都生效。
3. **`mockConstruction` 拦截 try 块里该类的所有构造**，`withArguments(..)` 的参数条件丢了。
4. JDK 17 上 PowerMock 需要的 `surefire argLine --add-opens …` 会留在 pom 里（无害，可以顺手删）。

### 4.2 `.support/branch-sync/sync.sh`

| 命令 | 做什么 |
|---|---|
| `sync.sh init` | 第一次：rewrite 当前 jdk17 → 无父提交的 `S0`；在 jdk21 上 `merge -s ours --allow-unrelated-histories S0`（"jdk21 已含它的迁移"）。打印 S0 与 jdk21 的差异 = 现有的人工修复清单 |
| `sync.sh daily [--apply]` | jdk17 没变 → 退出；否则 rewrite 新 HEAD → shadow 加一个提交 → 从 jdk21 建 `sync/jdk21-<sha>` → `merge shadow`（rerere 开）→ 在 JDK21 上 `mvn install`。`--apply` = 直接快进 jdk21（PoC 里代替"合并 PR"） |
| `sync.sh finish [--apply]` | 冲突手工解决并 commit 后，继续构建 / 应用 |
| `sync.sh resume [--apply]` | 不 rewrite，把 target 还没包含的 shadow 合进新的 sync 分支（冲突照常停下）：CI 上冲突了、shadow 已推到远端，在自己机器上复现那次合并，解完 `finish`（GUIDE §3.7） |
| `sync.sh check` | 漂移检查：再 rewrite 一次 shadow 上次记录的 jdk17 提交，tree 必须完全相同 |
| `sync.sh reconcile` | （DB）把 shadow 提交已进入 jdk21 的未完成日标为 `COMPLETED / MERGED`，完成人 = 把它合进来的那个提交的作者。每次 init/daily/finish 结束时自动跑 |
| `sync.sh days [N]` | （DB）最近 N 天（默认 14）：完成没有、怎么完成、谁完成、该谁处理 |
| `sync.sh mark DATE COMPLETED\|SKIPPED [NOTE]` | （DB）手工关闭某一天，完成人 = `SYNC_ACTOR` |
| `sync.sh assign DATE WHO` | （DB）指定某一天由谁处理 |

所有命令都接受分支参数 `--source` / `--target` / `--shadow`（见 §4.3），`--optional NAME[,NAME]`（可选 recipe，见 §4.1.3），
以及 `--remote NAME`（`SYNC_REMOTE`：跑之前 fetch 并把 `NAME/<target>`、`NAME/<shadow>` 取进本地分支，跑完 `--atomic` 推回 shadow /
sync 分支 / 被 `init`、`--apply` 移动的 target；CI 用，GUIDE §3.7），放在命令前后都行。

退出码：`0` 完成/无事可做，`2` 冲突，`3` rewrite 失败（含 recipe 参数校验错误），`4` 构建失败，`1` 其他错误（含分支名不对）。
其他环境变量：`SYNC_PROJECT_CONFIG`（项目 recipe 文件，默认 `<脚本目录>/project-rewrite.yml`，没有就不用）、`REWRITE_JAVA_HOME`、
`BUILD_JAVA_HOME`、`SYNC_BUILD_CMD`、`SYNC_WORK_DIR`（默认见 §4.3）、
`SYNC_ACTOR`（运行者，默认 git 身份）、`SYNC_PSQL`（见 §4.4）、`SYNC_ASSIGNEE`（冲突时覆盖自动指派）、
`SYNC_DATE`（这次运行算哪一天，默认今天；只用于补录和测试）。

### 4.3 指定 source / target 分支

三个分支：**source**（JDK17 业务分支，只读）、**target**（JDK21 分支，脚本往里合）、**shadow**（这一对专用的机器分支）。

**传法**（优先级从高到低）：

| 方式 | 写法 |
|---|---|
| 命令行参数 | `--source <分支>` `--target <分支>` `--shadow <分支>`，或 `--source=<分支>` 形式；放在命令前或后都可以 |
| 环境变量 | `SYNC_SOURCE` / `SYNC_TARGET` / `SYNC_SHADOW`（适合 CI 统一配置） |
| 默认值 | **没有**：source / target 不给就报错退出；shadow 默认 `<target>-shadow` |

```bash
S=.support/branch-sync/sync.sh

# 第一次（生产：jdk21 分支已存在）
git fetch origin
git branch release-jdk21 origin/release-jdk21            # target 必须是本地分支
$S --source origin/release-jdk17 --target release-jdk21 init

# 每天：参数放命令前或命令后都行
$S --source origin/release-jdk17 --target release-jdk21 daily
$S daily --source=origin/release-jdk17 --target=release-jdk21

# 冲突解决后、查看状态、标记——都要带上同一对分支
$S --source origin/release-jdk17 --target release-jdk21 finish
$S --source origin/release-jdk17 --target release-jdk21 days

# CI：用环境变量
export SYNC_SOURCE=origin/release-jdk17 SYNC_TARGET=release-jdk21
$S daily
```

**规则**：

| 分支 | 要求 |
|---|---|
| source | 本地分支或远程跟踪分支都可以（`origin/<名>`，先 `git fetch`）。脚本只读它 |
| target | **必须是本地分支**：`init` 和 `--apply` 会移动它。远程的先 `git branch <名> origin/<名>`。`init` / `--apply` 时它不能被任何 worktree 检出（脚本会拒绝，先 `git switch --detach`） |
| shadow | 不传时默认 `<target>-shadow`（如 `release-jdk21-shadow`）。**一对 source/target 一个 shadow**，不同的分支对不能共用 |

- **每天要用同一种写法**：`origin/release-jdk17` 和 `release-jdk17` 在运行记录和数据库里是两个不同的分支对（`pair` 字段 = `"<source> -> <target>"`）。
- **工作目录按分支对隔离**：默认 `tmp/branch-sync-work/<target 名，/ 换成 _>/`（例如 `tmp/branch-sync-work/sync-poc_jdk21/`），里面有冲突时留下的 worktree、`pending.json`、`runs/`。两对分支可以在同一台机器上各跑各的。
- 多对分支 = 每对各跑一次 `init`，之后每天各跑一次 `daily`：
  ```bash
  for pair in "origin/release-jdk17 release-jdk21" "origin/hotfix-jdk17 hotfix-jdk21"; do
      set -- $pair
      $S --source "$1" --target "$2" daily || echo "$1 -> $2 exit $?"
  done
  ```

**校验**（`init` / `daily` / `finish` / `check` 在动任何东西之前检查，失败退出码 `1`）：

| 情况 | 报错 |
|---|---|
| source 不存在（拼错、没 fetch） | `source branch 'x' not found (a remote one is origin/<name>, after git fetch)` |
| target 不是本地分支 | `target branch 'origin/x' is not a local branch: create one first (git branch x origin/x) and pass --target x` |
| 三个分支有重名 | `source, target and shadow must be three different branches` |
| shadow 是从别的 source 生成的（传错了 `--shadow`） | `shadow 'y' was made from 'a', not 'b': wrong --shadow?`。确实改了 source 的名字（比如从 `jdk17` 改成 `origin/jdk17`）时，用 `SYNC_SHADOW_FORCE=1` 跑一次放行 |
| 参数没给值 | `--source needs a branch name` |

每次运行第一行日志会打印这次实际用的三个分支：`[sync] source origin/release-jdk17 -> target release-jdk21 (shadow release-jdk21-shadow)`。

### 4.4 运行记录（JSON）与每日完成状态（PostgreSQL）

**每次** `init` / `daily` / `finish` 都写一条 JSON（`EXIT` trap，失败也写）：
`$SYNC_WORK_DIR/runs/<日期>/<时分秒>-<run id>.json`，同目录附上本次的 rewrite / merge / build 日志，另有
`runs/latest.json`。字段（`schemaVersion: 1`）：

```json
{ "runId": "...", "command": "daily", "pair": "sync-poc/jdk17 -> sync-poc/jdk21", "syncDate": "2026-12-03",
  "result": "CONFLICT", "exitCode": 2,
  "source": {"branch": "...", "sha": "...", "previousSha": "...", "newCommits": 1},
  "shadow": {"branch": "...", "sha": "..."}, "target": {"branch": "...", "sha": "..."},
  "syncBranch": {"name": "sync/jdk21-af367971e4", "head": null},
  "conflicts": ["creed-author-server/.../AuthorizationServerConfiguration.java"], "rerereResolved": [],
  "day": {"status": "CONFLICT", "completion": null, "completedBy": null,
          "assignee": "Dev Zhang <dev.zhang@example.com>", "resolvedBy": null},
  "runner": "ci-bot <ci-bot@example.com>", "host": "...",
  "recipe": {"name": "com.creed.sync.Jdk17ToJdk21", "configHash": "...", "plugin": "..."},
  "startedAt": "...Z", "finishedAt": "...Z", "durationSeconds": 16 }
```

设了 `SYNC_PSQL`（完整的 psql 命令，含连接；密码走 `PGPASSWORD` / `~/.pgpass`，不要写在命令行）时，同一条记录
再写进 PostgreSQL。表在 `migration_risk` 库的独立 schema `branch_sync`（`.support/branch-sync/schema.sql`，幂等，
每次写入前自动执行；不进 migration-risk 的 Flyway 历史），将来 UI 放在 `/migration-risk` 页面读这里：

```bash
export SYNC_PSQL="docker exec -i creed-artifactory-db psql -U artifactory -d migration_risk"   # 本地
export SYNC_PSQL="psql postgresql://branch_sync@db.internal:5432/migration_risk"               # CI，PGPASSWORD 由 secret 注入
```

| 表 | 一行 = | 用途 |
|---|---|---|
| `branch_sync.sync_run` | 一次运行 | 审计：结果、退出码、冲突文件、rerere 自动解的文件、运行者、耗时、完整 JSON（`record jsonb`） |
| `branch_sync.sync_day` | 一个分支对的一天 | **这天完成没有、由谁完成** |

`sync_day` 的状态与"谁"：

| 运行结果 | `status` | `completion` | `completed_by` | `assignee`（未完成时该谁处理） |
|---|---|---|---|---|
| jdk17 当天无新提交 | `NO_CHANGES` | `AUTO` | 运行者 | — |
| 构建通过、等 PR | `AWAITING_MERGE` | — | — | — |
| 合并冲突 | `CONFLICT` | — | — | 改了冲突文件的 jdk17 提交作者（或 `SYNC_ASSIGNEE`） |
| rewrite / 构建失败 | `FAILED` | — | — | 这批 jdk17 提交的作者 |
| `daily --apply` 成功（含 rerere 自动解） | `COMPLETED` | `AUTO` | 运行者 | 保留 |
| 冲突手工解决后 `finish --apply` | `COMPLETED` | `MANUAL` | 提交解决结果的人（`resolved_by`） | 保留 |
| PR 被合并（`reconcile` 发现） | `COMPLETED` | `MERGED` | 合并提交的作者 | 保留 |
| 后一天的同步把前一天一起带进去 | `COMPLETED` | `MERGED` | 那次合并提交的作者 | 保留 |
| `sync.sh mark` | `COMPLETED` / `SKIPPED` | `MARKED` | `SYNC_ACTOR` | 保留 |

规则：同一天多次运行，以最后一次为准；`NO_CHANGES` 永远不覆盖已有的状态；`finish` 记在**发现冲突的那一天**，不是解决那天。
数据库写失败只打 WARN、不影响同步退出码——磁盘上的 JSON 才是事实来源，可以事后补录。

`reconcile` 怎么知道"谁合并的"：沿 jdk21 的 first-parent 往回找**最早一个仍包含**该 shadow 提交的提交，取它的作者。
GitHub 网页合并时 merge commit 的 author 是点合并的人（committer 是 GitHub），所以取 author。
（`git rev-list --first-parent --ancestry-path` 在这里返回空：first-parent 遍历不会走进 merge 的第二父，判定不了祖先关系。）

### 4.5 git rerere：原理与用法

`rerere` = **re**use **re**corded **re**solution：git 记住"某个冲突是怎么解的"，下次遇到**一模一样的冲突**时自动套用。
在这套流程里它解决的是：同一处冲突（jdk17 改了 jdk21 人工修复过的那几行）在 PR 合并前每天都会重新出现——
每天的 sync 分支都是从 jdk21 重新建的，没有前一天的解决结果。

#### 原理

```
第一次冲突                                   解决并 commit                 之后再遇到同样的冲突
──────────                                   ──────────────                ────────────────────
merge 产生冲突                               git commit 时                 merge 产生冲突
  │                                            │                             │
  ├─ 取出冲突块，归一化后算 SHA-1 → 冲突 ID    ├─ 把解决后的文件              ├─ 同样算出冲突 ID
  └─ 存 rr-cache/<ID>/preimage                │   存 rr-cache/<ID>/postimage  ├─ rr-cache 里有 postimage
     （带冲突标记的文件）                     └─ （"这个冲突 → 这样解"）     ├─ 把 preimage→postimage 的改动
                                                                             │   三方合并到当前文件（thisimage）
                                                                             └─ rerere.autoUpdate=true 时直接 git add
```

- **冲突 ID 只看冲突块的内容**：冲突标记上的标签（`HEAD`、`refs/heads/sync-poc/shadow`）会被去掉，两侧文本先排序再算
  哈希——所以 ours/theirs 互换、冲突块在文件里的行号变了、文件其他地方改了，都还是同一个 ID。
- **一个文件的所有冲突块一起算一个 ID**：文件里有两处冲突、其中一处变了，就算新冲突，整个文件都不会自动解。
- **存在本地仓库里**：`$(git rev-parse --git-common-dir)/rr-cache/`。同一仓库的所有 worktree 共用（所以脚本在
  `tmp/branch-sync-work/<target 名>/target` 里记下的解决结果，下次 daily 换了新 worktree 也能用），但**不会随 push/clone 传出去**。

PoC 里真实留下的记录：

```
.git/rr-cache/
├── 252cc58d544f37ce256e52b8e61c6e55ed966c7d/   # Day 2 的冲突（configurer 变量改名）
│   ├── preimage     # 带 <<<<<<< ======= >>>>>>> 的整个文件（标记上的分支名已去掉）
│   ├── postimage    # 人工解决后的文件："新变量名 + new OAuth2AuthorizationServerConfigurer()"
│   └── thisimage    # Day 3 重新遇到时套用出的结果
└── b768ee8fc24e7ed3261ea9ad311163a9d79a143f/   # 12-03 的冲突（serverConfigurer）
    ├── preimage
    └── postimage
```

`preimage` 里的冲突块就是这样（注意标记后面没有分支名）：

```
<<<<<<<
        OAuth2AuthorizationServerConfigurer authorizationServerConfigurer =
                new OAuth2AuthorizationServerConfigurer();
        ...
=======
        OAuth2AuthorizationServerConfigurer configurer =
                OAuth2AuthorizationServerConfigurer.authorizationServer();
        ...
>>>>>>>
```

#### 在 sync.sh 里怎么用的

| 时机 | 做了什么 |
|---|---|
| `daily` 合并 shadow | `git -c rerere.enabled=true -c rerere.autoUpdate=true merge ...`：有记录的冲突自动解并暂存 |
| 冲突全被 rerere 解掉 | 日志出现 `Staged '<file>' using previous resolution`，脚本自动 `commit`，继续构建；这些文件写进运行记录的 `rerereResolved`，**PR 里要专门看** |
| 还有没解的冲突 | exit 2，留下 worktree；人解完 `git -c rerere.enabled=true commit`——**commit 这一步才会写 postimage** |

建议在仓库里直接打开，省得每条命令带 `-c`（所有 worktree 生效）：

```bash
git config rerere.enabled true
git config rerere.autoUpdate true      # 套用后自动 git add；不开的话套用了也要手动 add
```

#### 常用命令

| 命令 | 作用 |
|---|---|
| `git rerere status` | 当前冲突中，哪些文件 rerere 正在记录 preimage |
| `git rerere diff` | 当前解决结果 vs preimage 的 diff（就是将要记成 postimage 的内容） |
| `git rerere remaining` | 还没被解决（rerere 也没套上）的冲突文件 |
| `git rerere forget <path>` | **删掉这个文件当前冲突的记录**——记错了一定要用它，否则错的解法会被一直套用 |
| `git rerere clear` | 放弃本次合并里 rerere 记的状态（`git merge --abort` 会自动调用） |
| `git rerere gc` | 清理过期记录：已解决的默认留 60 天（`gc.rerereResolved`），未解决的 15 天（`gc.rerereUnresolved`）；`git gc` 会顺带执行 |

记错了的处理：

```bash
cd tmp/branch-sync-work/<target 名>/target
git checkout -m <file>          # 回到带冲突标记的状态
git rerere forget <file>        # 删掉错误的 postimage
# 重新解 → git add → git -c rerere.enabled=true commit
```

#### 记录不在 CI 机器上怎么办

rr-cache 只在本地。CI 每次全新 clone 时它是空的，rerere 等于没开。两种办法：

1. **缓存目录**：把 `.git/rr-cache` 放进 CI cache（key 固定，比如 `rerere-<target 分支>`），每次跑完再存回去。
2. **从历史重新学（推荐，不依赖缓存）**：git 自带的 `contrib/rerere-train.sh` 会把指定范围里的每个合并提交在本地重放一遍：
   重新产生冲突（记 preimage），再用合并提交里的结果当作 postimage。sync 的合并提交都在 jdk21 历史里，所以人工解过的冲突都能学回来。

   ```bash
   git config rerere.enabled true
   # macOS Homebrew：$(brew --prefix git)/share/git-core/contrib/rerere-train.sh
   # 多数 Linux 发行版：/usr/share/doc/git/contrib/rerere-train.sh
   bash <path>/rerere-train.sh origin/<jdk21>          # 也可以限定范围：origin/<jdk21> --since=90.days
   ```

   **PoC 实测**：全新 clone（`rr-cache` 为空）跑 `rerere-train.sh origin/sync-poc/jdk21` 后，重建出
   `252cc58d…` 和 `b768ee8f…` 两条，ID 与原仓库完全一致。
   注意：它会在**当前工作区**逐个 checkout 合并提交，跑之前工作区必须干净；放在 CI 的全新 clone 里跑最合适。

#### 注意事项

- **套用是纯文本的**：rerere 不知道代码语义。它套用的解法放到新上下文里可能编译不过，或者语义不对——所以 `rerereResolved` 里的文件必须在 PR 里看，每天的构建和测试也是兜底。
- **只对完全相同的冲突生效**：业务每天改同一段的不同写法（比如 Day 2 → 12-03 的两次变量改名），每次都是新冲突，要人解一次。真正的根治办法还是把人工修复写成 recipe（§5 步骤 2 的原则）。
- **过期**：默认 60 天后已解决的记录会被 `git gc` 清掉。冲突周期更长的话调大 `gc.rerereResolved`，或者依赖 `rerere-train.sh` 重学。
- **它只处理合并冲突**：rewrite 失败、构建失败（exit 3 / 4）跟 rerere 无关。

## 5. 实现步骤（照着做即可复现）

### 步骤 0：环境

```bash
export JAVA_HOME=/Users/ethan/Desktop/workspace/tools/jdk/jdk-21.0.11+10/Contents/Home   # rewrite + jdk21 构建
JDK17=/Users/ethan/Desktop/workspace/tools/jdk/jdk-17/Contents/Home                     # 只用来验证 jdk17 分支
# 在主仓库根目录执行：rewrite.yml / recipes/ 只在这里（jdk17 分支上没有），后面在 worktree 里一律用这个绝对路径
export SYNC_HOME=$PWD/.support/branch-sync
```

Maven 3.9.16，本地仓库 `/Users/ethan/Desktop/workspace/repos`，需要能访问 Maven Central（插件和 recipe 由
`rewrite-maven-plugin` 按坐标拉取，**不需要改任何 pom**）。

### 步骤 1：准备 JDK17 源分支（PoC 才需要）

`develop/spring-boot-3-traceid-1` 已经是 Boot 4.0.6，所以先造一个真正的 JDK17 基线 `sync-poc/jdk17`（提交 `df79b42`）：

1. 根 pom：`java.version 17`、`spring-boot.version 3.5.14`、`spring-cloud.version 2025.0.2`（即 `c9025a4` 时的值）。
2. `creed-none-author`：改回 Boot 3 的安全自动配置包名和 `spring-boot-starter-aop`。
3. 新模块 `creed-camel-legacy`：经典 `<camelContext>` Spring XML（含 Camel 3 独有写法 `<roundRobin/>`、
   `<inOnly>`）、`ExtendedCamelContext#adapt`、Jackson 2 `ObjectMapper` 代码、一个端到端测试 `OrderRouteTest`。
4. `JAVA_HOME=$JDK17 mvn -pl creed-camel-legacy -am test` 通过。

> **注意**：Camel 3.x 官方只支持 Boot 2.7（javax）。Boot 3 + Camel 3 要钉 `javax.xml.bind:jaxb-api 2.3.1` +
> `com.sun.xml.bind:jaxb-impl 2.3.9`（Boot 3 BOM 把 JAXB 管成 jakarta 4.x，Camel 的 Spring XML handler 报
> `NoClassDefFoundError: javax/xml/bind/JAXBException`），还要显式加 `camel-core-languages`（`simple`）。

### 步骤 2：dry-run，迭代 recipe 直到 jdk21 能编译

在 jdk17 的一个**临时 detached worktree** 上反复跑（每次先 `git reset --hard && git clean -fdx`）。
rewrite.yml 和 recipes/ **只在主仓库**里，worktree 里没有，所以路径必须用步骤 0 的 `$SYNC_HOME`，不能写
`$PWD/.support/branch-sync/...`——文件不存在时插件不报错，只会说 `Recipe(s) not found: com.creed.sync.Jdk17ToJdk21`。
`sync.sh` 用的是脚本自己的目录（`$HERE/rewrite.yml`），不受影响。

```bash
git worktree add --detach tmp/sync-poc-dry sync-poc/jdk17 && cd tmp/sync-poc-dry
(cd "$SYNC_HOME/recipes" && mvn -B -q install)   # 自写 Java recipe（§4.1.2）；sync.sh 每次自动做
# test-compile 不能省，见 §7.4（注释别写在续行的 \ 后面：\ 后面有字符就不再是续行）
mvn -B -DskipTests test-compile org.openrewrite.maven:rewrite-maven-plugin:6.46.1:runNoFork \
  -Drewrite.configLocation="$SYNC_HOME/rewrite.yml" \
  -Drewrite.activeRecipes=com.creed.sync.Jdk17ToJdk21 \
  -Drewrite.recipeArtifactCoordinates=org.openrewrite.recipe:rewrite-spring:6.37.1,org.openrewrite.recipe:rewrite-jackson:1.29.0,org.openrewrite.recipe:rewrite-migrate-java:3.42.1,org.apache.camel.upgrade:camel-upgrade-recipes:4.23.0,org.openrewrite.recipe:rewrite-apache:2.30.0,com.creed.sync:creed-sync-recipes:1.0.0 \
  -Drewrite.exportDatatables=false
mvn -B -fae install            # 用 JDK21；-fae 一次看到所有模块的错误
git diff -- '*.yml' '*.properties'   # 配置改动要逐行看：编译过 ≠ 对（§7.2）
```

每轮把能机械化的修复加进 `rewrite.yml`：

| 编译错误 / 发现 | 加到 |
|---|---|
| `MetricsEndpoint` / `ClientHttpRequestFactorySettings` / `OAuth2AuthorizationServerConfiguration(er)` 找不到 | `Boot41Relocations`（4 个 `ChangeType`，与 master-jdk21 的修法一致） |
| `logging.file.path` 被改成 `logging.file.name.path` | `Boot4Config` |
| `<roundRobin/>` / `<inOnly>` 没动 | `CamelSpringXml` |
| javax JAXB 被迁成 jakarta 依赖留下 | `LocalRules`（放第一位） |

原则：**纯改名/搬家的修复一律写成 recipe**——写在 recipe 里它就永远不会冲突；只有 recipe 表达不了的才留到步骤 3 手改。

### 步骤 3：建 jdk21 分支 + 人工修复

```bash
git worktree add -b sync-poc/jdk21 tmp/sync-poc-jdk21 sync-poc/jdk17
# 把 dry-run 的结果树搬过来
(cd tmp/sync-poc-dry && git add -A && git write-tree)          # -> <tree>
(cd tmp/sync-poc-jdk21 && git read-tree -u --reset <tree>)
```

recipe 做不到、只能手改的（PoC 里 3 处，提交 `40c605c`）：

1. `AuthorizationServerConfiguration`：Security 7 删了静态工厂 `authorizationServer()`，改 `new OAuth2AuthorizationServerConfigurer()`（工厂→构造器不是改名）。
2. `JacksonUtils`：Jackson recipe 删完配置留下的空 `static {}`。
3. `application.yml`：`logging.file.path` 纠正时丢掉的那行注释。

`JAVA_HOME=<21> mvn -B install` 通过后提交，再把 `.support/branch-sync/` 和本文档提交到 jdk21。

> 真实场景里 jdk21 分支**已经存在**（已有人手工迁移过）。步骤 3 就跳过，直接步骤 4：`init` 打印的
> "S0 与 jdk21 的差异"就是现有人工修复的完整清单——逐条看，能写成 recipe 的写进去，差异越小，日后冲突越少。

### 步骤 4：`init`

```bash
cd tmp/sync-poc-jdk21 && git switch --detach      # sync.sh 不移动被 worktree 检出的分支
.support/branch-sync/sync.sh --source sync-poc/jdk17 --target sync-poc/jdk21 --shadow sync-poc/shadow init
```

（PoC 的 shadow 叫 `sync-poc/shadow`，不是默认的 `<target>-shadow`，所以 PoC 的每条命令都要带 `--shadow sync-poc/shadow`；分支怎么传见 §4.3。）

PoC 输出：差异正好是步骤 3 的 3 个文件（也证明 recipe 输出与 dry-run 一致）。

### 步骤 5：每天 `daily`

```bash
S=".support/branch-sync/sync.sh --source sync-poc/jdk17 --target sync-poc/jdk21 --shadow sync-poc/shadow"
$S daily            # 生产：之后 push sync 分支、开 PR
$S daily --apply    # PoC：直接快进 jdk21
```

### 步骤 6：冲突时

```bash
cd tmp/branch-sync-work/<target 名>/target      # 脚本报 exit 2 时留下的 worktree（PoC：sync-poc_jdk21）
# 解冲突 → git add → git -c rerere.enabled=true commit --no-edit   （带 rerere 才会记下这次解法，见 §4.5）
$S finish [--apply]   # 与 daily 同一对分支
```

### 步骤 7：定期 / 升级 recipe 后 `check`

`sync.sh check` 失败 = 同一个 jdk17 提交今天 rewrite 出来和当时不一样（recipe/插件/JDK 变了）。这时把 shadow 的
差异单独做成一次 review，再继续每日同步。

## 6. PoC 验证结果（2026-11-30）

| 天 | jdk17 提交 | shadow | 合并 | 结果 |
|---|---|---|---|---|
| 0 | `df79b42` 基线 | `dcf11f8`（S0） | `init`：`-s ours` | jdk21 记录 S0 已合并；差异 = 3 处人工修复 |
| 1 | `cc36498` 新 VIP 路由（`<failover/>`、`<inOnly>`、`adapt()`、Jackson 2 `elements()/fields()/asText()/isTextual()/textValue()`、`JsonProcessingException`）+ 改了 author-server 另一行 | `f0fdef8` | 自动合并（含人工修复所在文件） | 进来的已是 `<failoverLoadBalancer/>`、`<to pattern="InOnly">`、`getCamelContextExtension()`、`values()/properties()/asString()/isString()/stringValue()`、`JacksonException`；人工修复保留；JDK21 构建 + 2 个 Camel 4 路由测试通过 |
| 2 | `fefc6ee` 业务改了**人工修复那一行**（变量改名） | `ab05755` | **冲突**（exit 2） | 手工合并"新变量名 + 构造器"，rerere 记录；这个 sync 分支**故意不合**（模拟 PR 还在 review） |
| 3 | `346b000` 无关改动（线程池大小） | `b4daf56` | 同一冲突再现 → **rerere 自动解** | `Staged ... using previous resolution`，构建通过，`--apply` 后 jdk21 = `238ee09` |
| — | — | — | `sync.sh check` | `deterministic: rewrite of 346b000be2 is still b4d91e8...` |

最终 jdk21 上 `com.fasterxml.jackson.databind` / `adapt(ExtendedCamelContext` 零残留。一次 rewrite（7 个模块）约 15–35 s。

### 6.1 运行记录 + DB 验证（2026-11-30，用 `SYNC_DATE` 模拟 12-01 ~ 12-07）

```
    day     |   status   |  how   |             completed_by              |             assignee              |           resolved_by
------------+------------+--------+---------------------------------------+-----------------------------------+---------------------------------
 2026-12-06 | SKIPPED    | MARKED | Release Manager <rm@example.com>      | Ops Wang <ops.wang@example.com>   |
 2026-12-05 | COMPLETED  | AUTO   | ci-bot <ci-bot@example.com>           |                                   |
 2026-12-04 | COMPLETED  | MERGED | ci-bot <ci-bot@example.com>           | Dev Chen <dev.chen@example.com>   |
 2026-12-03 | COMPLETED  | MANUAL | Ops Wang <ops.wang@example.com>       | Dev Zhang <dev.zhang@example.com> | Ops Wang <ops.wang@example.com>
 2026-12-02 | COMPLETED  | MERGED | Reviewer Li <reviewer.li@example.com> |                                   |
 2026-12-01 | NO_CHANGES | AUTO   | ci-bot <ci-bot@example.com>           |                                   |
```

| 天 | 发生了什么 |
|---|---|
| 12-01 | jdk17 无新提交 → `NO_CHANGES` |
| 12-02 | Dev Zhang 干净提交 → `BUILT`（`AWAITING_MERGE`）→ Reviewer Li 合并 PR → `reconcile` → `MERGED` by Reviewer Li |
| 12-03 | Dev Zhang 又改了人工修复那行 → `CONFLICT`，自动指派 Dev Zhang → Ops Wang 解冲突、`finish --apply` → `MANUAL` by Ops Wang |
| 12-04 | Dev Chen 用了 Camel 4 删掉的 `<route><description>` → Camel 4 XSD 校验失败，`BUILD_FAILED`（exit 4），指派 Dev Chen |
| 12-05 | Dev Chen 在 jdk17 上修掉 → ci-bot `daily --apply` → `AUTO`；`reconcile` 顺带把 12-04 标成 `MERGED`（它的 shadow 提交随 12-05 一起进了 jdk21） |
| 12-06 | Release Manager `mark ... SKIPPED "release freeze"`，`assign` 给 Ops Wang |
| 12-07 | 不设 `SYNC_PSQL`：只写 JSON；`SYNC_PSQL` 指向不存在的容器：WARN，退出码仍 0 |

### 6.2 Commons Lang 验证（2026-12-01）

jdk17 上 Dev Liu 提交 `88cdaec`：`creed-camel-legacy` 加 `commons-lang:2.6` + `commons-lang3`（Boot 管，3.17.0），新增
`LegacyText`（lang 2：`isBlank`、`equalsIgnoreCase`、字符集语义的 `containsAny(code, "xyz")`、`WordUtils`、`getFullStackTrace`）、
`OrderText`（lang3：`startsWithIgnoreCase`、`endsWith`、`equalsAnyIgnoreCase`、`removeEndIgnoreCase(replace(defaultIfNull(..)))`、
`NumberUtils.compare`、`SystemUtils.LINE_SEPARATOR`）和 `TextHelpersTest`（JDK 17 上通过）。`sync.sh daily` 后进入 jdk21 的是：

| jdk17 | jdk21（自动） |
|---|---|
| `org.apache.commons.lang.StringUtils.equalsIgnoreCase(a, b)` | `Strings.CI.equals(a, b)`（lang 2 → lang3 → Strings，一次 run 完成） |
| `StringUtils.containsAny(code, "xyz")`（lang 2，字符集） | `StringUtils.containsAny(code, "xyz")`（lang3 同语义重载，**没动**） |
| `org.apache.commons.lang.WordUtils` | `org.apache.commons.text.WordUtils` + pom 加 `commons-text:1.15.0` |
| `ExceptionUtils.getFullStackTrace(t)` | `ExceptionUtils.getStackTrace(t)` |
| `StringUtils.startsWithIgnoreCase(id, "vip-") && !StringUtils.endsWith(id, "-test")` | `Strings.CI.startsWith(id, "vip-") && !Strings.CS.endsWith(id, "-test")` |
| `StringUtils.equalsAnyIgnoreCase(tier, "gold", "silver", "bronze")` | `Strings.CI.equalsAny(tier, "gold", "silver", "bronze")` |
| `StringUtils.removeEndIgnoreCase(StringUtils.replace(ObjectUtils.defaultIfNull(id, ""), "_", "-"), ".TMP")` | `Strings.CI.removeEnd(Strings.CS.replace(ObjectUtils.getIfNull(id, ""), "_", "-"), ".TMP")` |
| `NumberUtils.compare(a, b)` | `Integer.compare(a, b)` |
| `SystemUtils.LINE_SEPARATOR` | `System.lineSeparator()` |
| pom：`commons-lang:2.6` + `commons-lang3` | 只剩一个 `commons-lang3`（无版本，Boot 管 3.20.0）+ `commons-text:1.15.0` |

JDK 21 构建通过，`TextHelpersTest` 同一套断言通过，`-Dmaven.compiler.showDeprecation=true` 编译 **0 条弃用警告**；
Reviewer Li 合并 PR → `reconcile` 把 2026-12-01 标成 `COMPLETED / MERGED`；加 recipe 前后各跑一次 `sync.sh check` 都是 `deterministic`。
唯一瑕疵：`AddDependency` 插入的 `commons-text` 缩进是 2 格、和周围的 4 格不一致（纯格式）。

### 6.3 PowerMock 验证（2026-12-01）

**独立样例** `tmp/powermock-poc`（git 历史里有三个版本）：PowerMock 2.0.9 + Mockito 3.12.4 + JUnit 4，6 种写法 7 个测试，JDK 17 全绿。

| | 只用上游 recipe | `PowerMockToMockito5`（含自写 3 个） |
|---|---|---|
| `mockStatic` / `when` / `@Before` 共享 | ✅ | ✅ |
| `verifyStatic` | ❌ 原样留着（依赖已删） | ✅ `mockedIdGen.verify(() -> ..)` |
| 静态 void `doNothing` | ❌ 不存在的 Mockito API | ✅ 删除 |
| `whenNew` + 预建 mock | ❌ mock 的声明被删 | ✅ `mockConstruction` + 初始化器 |
| `Whitebox` | ✅ 反射 | ✅ |
| 私有方法 stub | ❌（预期） | ❌（预期，改生产代码） |
| 人工改动 | 5 处 | **1 处**（`price()` 改包可见） |

改完 1 处后 7/7 在 JDK 21 + Mockito 5.25 + JUnit Jupiter 6.1.3 上通过。

**同步流水线**：jdk17 上 Dev Zhao 提交 `9f6982d`（`creed-camel-legacy`：`OrderIds` 静态、`Stamp` 被 `new`、`OrderNumbersTest` 用
`mockStatic` + `doNothing` + `whenNew` + `verifyStatic(.., times(1))` + `Whitebox`；Mockito 钉 3.12.4 + vintage engine，JDK 17 通过）：

1. 不带 `--optional`：BUILD_FAILED（exit 4），`org.powermock.* does not exist` 等——Boot 链里的 `ReplacePowerMockito` 已经删了依赖。
2. 带 `--optional powermock`：先后撞上两个问题（§7.4 后两条：`rewrite-static-analysis` 版本、测试源码丢类型），修好后
   `daily` 因为"可选集合 / recipe 哈希变了"在**没有新提交**的情况下重新 rewrite → BUILT，`OrderNumbersTest` 2/2 通过（Mockito 5.23.0 / Jupiter 6.0.3，由 Boot BOM 管）。
3. Reviewer Li 合并 → `reconcile`：2026-12-01 `COMPLETED / MERGED`；`sync.sh check`（自动按 shadow 记录的 `powermock` 复算）：`deterministic`。

## 7. 踩到的坑（都已处理）

### 7.1 官方 Camel recipe 不处理 `<camelContext>` Spring XML

`camel-upgrade-recipes` 的 `XmlDslRecipe` 只匹配 `/routes/route`（XML IO DSL），`CircuitBreakerXmlDslRecipe` 只管
`resilience4jConfiguration`。Spring `<beans><camelContext>` 里的路由**一个字都不改**。

用 `camel-spring.xsd` 3.22.4 与 4.23.0 的顶层元素 diff 找到真实差异：

- 负载均衡：`roundRobin` / `random` / `failover` / `sticky` / `topic` / `weighted` → `*LoadBalancer`
- 删除：`inOnly` / `inOut`（→ `<to pattern=...>`）、`serviceCall` 全家、`description` 元素、`xstream`、`tidyMarkup`、`csimple`、`joor`
- 已写进 `CamelSpringXml`：前两类。`serviceCall`、`description` 等没有机械等价物，出现时只能手改（构建会报）。
- 更正：`strategyRef` / `executorServiceRef` 是 **Camel 2** 写法，Camel 3.22 已是 `aggregationStrategy` / `executorService`。

### 7.2 Boot recipe 静默改坏配置

`UpgradeSpringBoot_4_0` 会沿链跑到 Boot 2.2 的属性迁移，其中 `logging.file → logging.file.name`（`except: [.+]`）
在 YAML 嵌套写法 `logging: file: path:` 上照样触发，产出 `logging.file.name.path`——**能编译、能启动，日志目录悄悄
失效**。`Boot4Config` 里用 `ChangeSpringPropertyKey` 改回（会丢掉该键上方的注释，jdk21 上手工补回）。
教训：每次 recipe 升级都要单独看 `*.yml` / `*.properties` 的 diff。

### 7.3 Jackson recipe 删配置：这次是对的，但要验证

`UpgradeJackson_2_3` 把 `FAIL_ON_EMPTY_BEANS=false`、`FAIL_ON_UNKNOWN_PROPERTIES=false`、
`WRITE_DATES_AS_TIMESTAMPS` 关闭、`registerModule(new JavaTimeModule())` 全删了，换成 `new JsonMapper()`。
用 jshell 核对 jackson-databind 3.1.8：三个特性默认值都是 `false`，java.time 内置 → 行为不变。
反方向（Jackson 3 **新打开**的默认值，如 `FAIL_ON_NULL_FOR_PRIMITIVES`）recipe 不管：`Boot4Config` 给每个
`application.yml` 合并 `spring.jackson.use-jackson2-defaults: true`。不经 Spring 的手写 `JsonMapper` 仍是 Jackson 3 默认值。

### 7.4 其他

- 没有 Boot 4.1 的 recipe（rewrite-spring 6.37.1 只有 `UpgradeSpringBoot_4_0` 和 4.1 的属性表）→ `PinVersions` + `Boot41Relocations`。
- **`runNoFork` 不编译 → 测试源码里项目自己的类全都没有类型**（2026-12-01 才发现）：它按 `target/classes` 解析测试源码，干净 worktree 里没有，
  `OrderIds`、`Stamp` 在测试里全是 "type is missing"，所有按类型匹配的 recipe 在测试代码上**静默跳过**（`FindMissingTypes` 查出来的）。
  现在 `sync.sh` 在同一次 Maven 调用里先 `test-compile`。这次修复让之前的 shadow 出现漂移（只有 `OrderNumbersTest`），由 `daily` 的"recipe 哈希变了就重跑"带进合并。
  `rewrite:run`（会 fork 到 `process-test-classes`）没有这个问题，但更慢。
- **上游 recipe jar 的传递依赖版本可能不够**：`rewrite-testing-frameworks:3.44.0` 声明 `rewrite-static-analysis:2.41.0`，其中没有它用到的
  `RemoveDuplicateAnnotations` → 显式钉 2.41.1。这类问题只会表现为一行 `Recipe validation error`，插件照样退出 0——`sync.sh` 的校验检查又一次挡住了。
- recipe 参数写错（如 `AddTagAttribute` 的 `newValue` 写成 `attributeValue`）插件只打 ERROR 日志、**跳过该步继续、退出码 0** → `sync.sh` 检查日志里的 `Recipe validation error`，按失败处理。
- 先 `git add` 后 `git checkout -- .` 恢复的是索引不是 HEAD：清 dry-run worktree 用 `git reset --hard && git clean -fdx`。
- **上游 recipe 里的 `3.x` / `1.x` 版本号 = 不确定性**：rewrite-apache 的 lang 2 → 3 要"最新 3.x"，同一输入会随时间产出不同的 pom → 照抄步骤、钉死版本（§4.1.1）。用任何第三方 recipe 前都要看它的 `newVersion` / `version` 写的是不是通配。
- **链式迁移看的是"原来的"方法类型**：`ChangePackage` 只改声明类型，参数类型还是 lang 2 的 `String`；后面的 recipe 按 lang3 签名匹配会漏 → 两种签名都匹配（§4.1.2）。
- 基线分支已有的问题：`creed-author-server` 的测试类包名是 `java.com.creed.auth`，JVM 拒绝加载（JDK17 上一样）。
  不是同步该修的，PoC 用 `SYNC_BUILD_CMD="mvn -B -q install -Dtest=!ActuatorMetricsLoggerTest -Dsurefire.failIfNoSpecifiedTests=false"` 排除它（默认构建命令是 `mvn -B -q install`）。
- **ruoyi-vue-pro 演练（2026-12-09）又找出 10 个缺口**，全部修进本目录，明细见 GUIDE §6.1。要点：rewrite-spring 的 Boot 4 类搬家
  不全（→ 生成的搬家表）；上游 recipe 按"当天最新"写版本（`4.0.x` → 4.0.10，PoC 的 shadow 里也有，`check` 现在会报这两行 DRIFT，属于修复）；
  `UpgradeSpringBoot_4_0` 会重跑 Boot 3.0 的 `JakartaEE10`，把 fastjson 1.x 兼容包换成 fastjson2（只能人工改回）。
- **构建闸门别用 `install`**：source 与 target 的模块版本号相同时（ruoyi 都是 `2026.11-SNAPSHOT`），`install` 会用 Boot 4 的 jar 覆盖
  本地仓库里 JDK17 那份。ruoyi 用 `SYNC_BUILD_CMD="mvn -B -q verify"`。
- **主仓库里 `git rev-parse --git-common-dir` 返回相对路径**（相对于 `-C` 的目录，不是当前目录），worktree 里却是绝对路径 → `sync.sh` 用 `--path-format=absolute`。只在 worktree 里测过的脚本，挪到主仓库第一次跑就报 `cd: ../../.git/..: No such file or directory`。

## 8. 上生产要补的

1. **分支名**（§4.3）：`--source origin/<jdk17> --target <jdk21>`（或 `SYNC_SOURCE` / `SYNC_TARGET`），shadow 默认 `<jdk21>-shadow`；CI 里先 `git fetch` 并把 target 建成本地分支，最后 push shadow 和 sync 分支。
2. **不要 `--apply`**：push `sync/<jdk21>-<sha>` 并开 PR，由人合并；PR 描述贴上 shadow 的 diff 统计和 rerere 自动解过的文件。
3. **CI 定时**（jdk17 每天收工后，如 GitHub Actions `schedule` / Jenkins cron）：`fetch` → `sync.sh daily` → 退出码
   `0` 开/更新 PR，`2` 开带冲突说明的 PR 或通知，`3/4` 告警。
4. **rerere 记录要能带到 CI**：`.git/rr-cache` 放 CI cache，或者每次先跑 `rerere-train.sh origin/<jdk21>` 从历史重学（§4.5），否则冲突每天都要重新解。
5. **shadow 只能由机器写**：分支保护，只允许 CI bot push；bot 身份写进 `GIT_AUTHOR_*` / `GIT_COMMITTER_*`。
6. **生产 jdk21 已存在**：只跑一次 `init`（本地、detached），之后全交给 CI。
7. **数据库账号**：给同步一个专用角色，只授 `branch_sync` schema 的权限；第一次建 schema 需要 `CREATE` 权限，也可以由 DBA 先执行一次 `schema.sql`。
   CI 里设 `SYNC_ACTOR=<bot>`，并把 `GIT_AUTHOR_*` / `GIT_COMMITTER_*` 设成同一个 bot，`--apply` 产生的合并提交才会归到它名下。
8. **评审辅助**：`creed-resource-migration-risk` 就是做"旧仓库 vs 迁移副本"同步风险的（RefactoringMiner），可以把 jdk17/jdk21 喂给它，报告附在每日 PR 上。
9. **缩短双轨期**：同步只是止血；recipe 永远追不上所有 API 删除（如 Camel `serviceCall`、Security 静态工厂），双轨越久，人工修复和冲突越多。

## 9. 已知限制

- recipe 只能机械改写：行为变化（默认值、删掉的组件/EIP）只能靠测试和构建在每日 PR 上暴露。
- 改到人工修复同一行就冲突（场景 B）；把修复做成 recipe 是唯一根治办法。
- 业务在 jdk17 上用了 Camel 4 / Boot 4 已删除且没有等价物的 API 时，每日构建会失败（exit 4）——这正是我们要的报警。
- 脚本假设 Maven 单仓（根 pom 聚合所有模块）；Node 模块不在 rewrite 范围内。
