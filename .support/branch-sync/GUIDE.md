# 分支同步操作手册：JDK17 分支 → JDK21 分支（以 ruoyi-vue-pro 为例）

> 原理、组件和 PoC 记录见同目录的 [`README.md`](README.md)；这份是**照着做的步骤**：第一次接入一个项目要做什么、
> 每天同步怎么跑、冲突时怎么解、`git rerere` 在每一步里做了什么。
>
> 所有步骤都在 2026-12-09 用 [ruoyi-vue-pro](https://github.com/YunaiV/ruoyi-vue-pro) 的 `master-jdk17`（`c17d588c8d`，
> Spring Boot 3.5.16 / Jackson 2，22 个 reactor 模块）实际跑过，输出是真实的。演练在一个**本地克隆**里做，
> 没碰原仓库、没推送任何东西（见 §8）。

## 0. 结果一览

| 项 | 结果 |
|---|---|
| recipe 输出 | 167 个文件、+903 / −894 行，JDK 21 + Boot 4.1.1 + Jackson 3 |
| 人工修复 | **8 个文件**（+49 / −83），recipe 做不到的部分（§2.4） |
| 测试 | 迁移后 JDK 21：**1453 个，0 失败，20 跳过**；源分支 JDK 17 基线：完全相同 |
| 一次 rewrite（22 模块） | 约 3.5–4 分钟 |
| 一次 `daily`（rewrite + `mvn verify` 含全部测试） | 约 6.5 分钟 |
| Day 1：普通业务提交 | 自动合并 ✅，进来的已是 Jackson 3 / Boot 4 写法 |
| Day 2：业务改了人工修复那一行 | 冲突（exit 2）→ 人解一次，rerere 记录 ✅ |
| Day 3：无关提交，同一冲突再现 | **rerere 自动解** → 构建通过 → 应用 ✅ |
| `sync.sh check` | `deterministic` ✅ |
| CI 场景：全新克隆 `rr-cache` 为空 | `rerere-train.sh` 从历史学回来，冲突 ID 与原仓库一致 ✅ |
| CI 场景：`--remote origin`（bare 仓库当远端） | 全新 clone 取 target / shadow → 构建 → 推 shadow + sync 分支 ✅；冲突时推 shadow、开发者机器 `resume` → 解 → `finish` 推 sync 分支 ✅；PR 合并后快进 → `already synced` ✅（§3.7） |

演练也暴露了 recipe 集合本身的 10 个缺口（§6.1），都已修进 `rewrite.yml` / `recipes/`。

---

## 1. 三个分支，一句话

```
source (jdk17)  ──●──────●──────●──      业务每天提交；脚本只读
                   │rewrite │rewrite │rewrite
shadow          ──S0─────S1─────S2──     机器分支：shadow = rewrite(source HEAD)
                    ╲       ╲      ╲  merge（合并基 = 前一天的 S）
target (jdk21)  ──●──●───────●──────●──  人工修复只在这里
```

每天合进 target 的是 `rewrite(今天) − rewrite(昨天)`，即"已经升级好的业务增量"。target 上的人工修复不在 shadow
里，业务没改到同一行就原样保留；改到了就冲突——`git rerere` 记住这次解法，PR 合并前它每天都会重新出现，之后自动解。
为什么非要一个 shadow 分支，见 §1.1。

| 分支 | 演练里叫 | 生产上通常是 |
|---|---|---|
| source | `sync-demo/jdk17` | `origin/master-jdk17`（只读，`git fetch` 后用） |
| target | `sync-demo/jdk21` | 本地分支 `master-jdk21` |
| shadow | `sync-demo/jdk21-shadow`（默认 `<target>-shadow`） | `master-jdk21-shadow`，只允许 CI bot push |

target 和 shadow 必须是**本地分支**（脚本要移动 target、往 shadow 上加提交）。`--shadow origin/x` 这种写法脚本会拒绝
（否则会建出一个名叫 `origin/x` 的本地分支）。要放在远端共享（CI）用 `--remote origin`：跑之前从远端取、跑完推回去（§3.7）。

### 1.1 shadow 分支的作用

**一句话：把"机器的输出"和"人的修复"分开放，让每天合进 target 的只有"业务增量，且已经是新写法"，人工修复不被冲掉。**

#### 它是什么

shadow 上每个提交 = 把 source 当天 HEAD 的**整棵树**跑一遍 recipe 的结果，提交本身不含任何人写的东西。trailer
记着它从哪来、用什么生成（演练里的真实例子）：

```
shadow: rewrite of sync-demo/jdk17@d9dbee2337

Source-Commit: d9dbee2337...      ← 对应的 source 提交
Recipe: com.creed.sync.Jdk17ToJdk21
Optional-Recipes: none
Recipe-Config: <rewrite.yml + project-rewrite.yml + recipes/ + sync.sh 的内容哈希>
```

#### 为什么需要它：三方合并的"基"

git 合并只看三样东西：合并基（base）、我方（ours）、对方（theirs）；改动 = 相对 base 的差。每天 `merge S(n)` 时
base 是 **`S(n-1)`，昨天的 shadow**（`init` 用 `-s ours` 把 S0 记成"已合并"，第一天就有了 base）：

| | 内容 | 相对 base 的改动 |
|---|---|---|
| base = S(n-1) | rewrite(昨天的 source) | — |
| theirs = S(n) | rewrite(今天的 source) | **今天的业务改动，已经是新写法** |
| ours = target | S(n-1) + 人工修复 + 以前的合并 | **人工修复** |

recipe 造成的大量改写（包名、API、pom）在 base 和 theirs 里**都有**，git 视为"没改"，不进合并；进来的只有业务今天新写的。
人工修复只在 ours 一侧，业务没碰同一处就原样保留。

演练 Day 1：source 新增 `TenantTagParser`，shadow 只变了 `2 files changed, 54 insertions(+)`——合进 target 的就是这两个
文件，已经是 `tools.jackson` / `asString()` / `DataRedisProperties` 写法，8 个人工修复一个没动。

#### 不用 shadow 会怎样

| 替代做法 | 问题 |
|---|---|
| 直接把 source 合进 target | 合并基是旧的 source 提交，进来的是 Jackson 2 / Boot 3 写法；recipe 改过的每一行两边都不同，处处冲突 |
| 只对当天的 diff / patch 跑 recipe | recipe 需要整棵源码的类型信息（`RedisProperties` 是哪个类），对 patch 跑不了 |
| 每天 rewrite 整个 source 直接覆盖 target | 人工修复全部被冲掉，每天重做 |
| 每天 rewrite，再和 target 做 diff | rewrite 结果里没有人工修复，diff 会把它们当成"要撤销的改动" |

#### 冲突从哪来

只有业务改到**人工修复的同一处**才冲突。Day 2：base（S1，recipe 原样输出）里是
`.addSerializer(Long.TYPE, NumberSerializer.INSTANCE));`——

- target（人工修复）把它改成 `...)).build();`
- shadow（业务加了一行）把它改成 `...)` + `.addSerializer(BigInteger...));`

两边都改了 base 的同一行，git 不知道取哪边 → 冲突，`git rerere` 在这里起作用（§3.3、§5）。如果把那处人工修复写成 recipe，
它就进了 base 和 shadow，这里**永远不会冲突**——这是"能写成 recipe 的绝不手改"的原因。

#### 顺带的用途

- **同步到哪了**：`daily` 从 shadow 最新提交的 `Source-Commit` 读出上次同步的 source 提交，算出新提交数
  （`d9dbee2337 -> 75b1929443 (1 new commits)`），冲突 / 失败按这些提交的作者指派。
- **确定性检查**：`sync.sh check` 用当前 recipe 重新 rewrite 那个 `Source-Commit`，与 shadow 的树比较，`deterministic` 或 `DRIFT`（§4）。
- **recipe 变更可追溯**：`Recipe-Config` 哈希变了，`daily` 即使没有新业务提交也会重新 rewrite；新的 shadow 提交的 diff
  正好就是"新 recipe 对已同步代码改了什么"，单独 review。

#### 规则

- **只由机器写**：不手改，**不要把 target 合回 shadow**（合并基就错了）。生产上分支保护，只允许 CI bot push。
- **一对 source / target 一个 shadow**，不能共用；脚本会检查 shadow 是从哪个 source 生成的（`made from`）。
- **不需要人 review shadow 本身**，review 的是每天 sync 分支开的 PR。

---

## 2. 第一次接入一个项目（一次性）

### 2.1 环境

```bash
export JAVA_HOME=/Users/ethan/Desktop/workspace/tools/jdk/jdk-21.0.11+10/Contents/Home   # rewrite + jdk21 构建
JDK17=/Users/ethan/Desktop/workspace/tools/jdk/jdk-17/Contents/Home                     # 只用来验证 source
SYNC_HOME=/Users/ethan/Desktop/workspace/sourcecode/github_space/creed-ai-lab/.support/branch-sync
```

Maven 3.9.16，能访问 Maven Central（插件和 recipe jar 按坐标拉取，**不改项目 pom**）。

> ⚠️ **构建闸门不要用 `install`**。source 和 target 的模块版本号一样（ruoyi 都是 `2026.11-SNAPSHOT`），
> `install` 会把 Boot 4 版本的 jar 装进共享的本地 Maven 仓库，覆盖 JDK17 那边的同名 SNAPSHOT——之后谁用
> `mvn -pl 某模块`（不带 `-am`）就拿到错的那份。演练第一轮就踩了，事后删掉了那 13 个目录。
> 用 `SYNC_BUILD_CMD="mvn -B -q verify"`（reactor 内解析，不安装）。上游 ruoyi 自己的 `master-jdk25` 把
> `revision` 改成了 `2026.11-jdk25-SNAPSHOT`，是另一种解法。

### 2.2 准备 source 的测试基线

先确认 source 在 JDK 17 上是绿的，记下测试数——迁移后要对得上：

```bash
git worktree add --detach ../base master-jdk17 && cd ../base
JAVA_HOME=$JDK17 mvn -B -fae verify > base.log
grep -E '^\[(INFO|WARNING|ERROR)\] Tests run: [0-9]+, Failures: [0-9]+, Errors: [0-9]+, Skipped: [0-9]+$' base.log \
  | awk -F'[ ,]+' '{t+=$4; f+=$6; e+=$8; s+=$10} END {print t, f, e, s}'      # ruoyi：1453 0 0 20
```

### 2.3 dry-run：迭代 recipe 直到能编译、测试通过

在 source 的**临时 detached worktree** 上反复跑。每轮之前先 `git reset --hard && git clean -fdx`。

```bash
git worktree add --detach ../dry master-jdk17 && cd ../dry
(cd "$SYNC_HOME/recipes" && mvn -B -q install)                  # 自写 Java recipe，测试不过就别往下
# 有项目 recipe 时：sync.sh 会把它拼在 rewrite.yml 后面，dry-run 手工拼一下。
# 路径必须是绝对路径：dry worktree 是 source 分支，里面没有 project-rewrite.yml（相对路径时 cat 只在 stderr 报一行，
# 拼出来的文件里没有 com.creed.sync.Project，插件报 "Recipe(s) not found: com.creed.sync.Project"）
PROJECT_YML=$SYNC_HOME/examples/ruoyi-vue-pro/project-rewrite.yml      # 你的项目的那份
EFFECTIVE=$SYNC_HOME/../../tmp/rewrite-effective.yml                     # 仓库的 tmp/，git-ignored
test -f "$PROJECT_YML" && grep -q '^name: com.creed.sync.Project$' "$PROJECT_YML" || echo "!! no project recipe"
{ cat "$SYNC_HOME/rewrite.yml"; echo; cat "$PROJECT_YML"; } > "$EFFECTIVE"
mvn -B -DskipTests test-compile org.openrewrite.maven:rewrite-maven-plugin:6.46.1:runNoFork \
  -Drewrite.configLocation="$EFFECTIVE" \
  -Drewrite.activeRecipes=com.creed.sync.Jdk17ToJdk21,com.creed.sync.Project \
  -Drewrite.recipeArtifactCoordinates=org.openrewrite.recipe:rewrite-spring:6.37.1,org.openrewrite.recipe:rewrite-jackson:1.29.0,org.openrewrite.recipe:rewrite-migrate-java:3.42.1,org.apache.camel.upgrade:camel-upgrade-recipes:4.23.0,org.openrewrite.recipe:rewrite-apache:2.30.0,com.creed.sync:creed-sync-recipes:1.0.0 \
  -Drewrite.exportDatatables=false > rewrite.log
# 没有项目 recipe：configLocation 用 "$SYNC_HOME/rewrite.yml"，activeRecipes 里去掉 ,com.creed.sync.Project
grep 'Recipe validation error' rewrite.log        # 必须为空：插件遇到它只打 ERROR、跳过该步、退出码仍是 0
git add -A && git commit -qm "dry: rewrite output rN"            # 每轮提交，方便和下一轮比
mvn -B -fae -DskipTests verify                     # 先编译（含测试代码），-fae 一次看全
mvn -B -fae verify                                 # 再跑测试，和 §2.2 的基线比
```

每轮看三样东西：

1. **编译错误** → 按 §2.4 分类处理。javac 在一个模块里遇到"符号找不到"会停在那一步：
   一个真正的错误后面可能跟着一页 Lombok `cannot find symbol: variable log`（注解处理没跑完），**只看第一个**。
2. **pom / 配置 diff**：`git diff master-jdk17 -- '*pom.xml' '*.yml' '*.yaml' '*.properties'`，逐行看。
   编译过 ≠ 对（ruoyi 的 fastjson 就是例子，§2.4）。
3. **"newest on the day" 的版本**：`rewrite.log` 里搜 `newVersion=.*x`。凡是上游 recipe 按"当天最新"写进去的版本，
   都要在 `PinVersions` 或项目 recipe 里钉死，否则下一个版本发布后同一个提交会 rewrite 出不同的 pom（§6.1 第 6 条）。

ruoyi 走了 5 轮（第 2 轮因为性能问题中途停掉，§6.1 第 1 条）。第 5 轮的输出和"第 4 轮 + 手工模拟的修复"**逐字节相同**——
这也顺带证明了 rewrite 的确定性。

### 2.4 每个问题放哪儿：通用 recipe / 项目 recipe / 人工修复

**原则：能写成 recipe 的绝不手改。** recipe 里的改动永远不会冲突；target 上的手改，业务一碰同一行就冲突。

| 放在 | 什么样的问题 | ruoyi 里的例子 |
|---|---|---|
| `rewrite.yml` / `recipes/`（所有项目共用） | Boot 4 / Jackson 3 本身的类搬家、方法改名、上游 recipe 的 bug | `RedisProperties`→`DataRedisProperties`、`ser.std.NumberSerializer`→`ser.jdk`、`getCurrentName()`→`currentName()`、JavaTimeModule 链被删 |
| `project-rewrite.yml`（只这个项目） | 第三方库的 Boot 4 版本、项目自己的属性名和版本 | `druid-spring-boot-3-starter`→`-4-starter`、Redisson `V2`→`V4`、`JacksonTypeHandler`→`Jackson3TypeHandler`、`springdoc.version` |
| target 上人工修复 | 语义迁移（API 形状变了）、行为变化、上游 recipe 改坏又没法精确撤销的 | `Jackson2ObjectMapperBuilderCustomizer`→`JsonMapperBuilderCustomizer`、Jackson 3 下 JSON 字段顺序、fastjson 1.x 兼容包 |

**项目 recipe 怎么接**：在 target 分支放 `.support/branch-sync/project-rewrite.yml`，定义 `com.creed.sync.Project`
（以 `---` 开头）。`sync.sh` 会把它拼在 `rewrite.yml` 后面、在基础 recipe **之后**运行，它的内容也计入 recipe 哈希。
ruoyi 的完整例子：[`examples/ruoyi-vue-pro/project-rewrite.yml`](examples/ruoyi-vue-pro/project-rewrite.yml)。

**ruoyi 的 8 个人工修复**（`init` 打印的就是这张清单）：

| 文件 | 为什么 recipe 做不到 |
|---|---|
| `YudaoJacksonAutoConfiguration`、`YudaoXssAutoConfiguration` | Jackson 2 的 `Jackson2ObjectMapperBuilderCustomizer`（`serializerByType(..)`）→ Jackson 3 的 `JsonMapperBuilderCustomizer`（`addModule(..)`）：API 形状不同。用了上游 `master-jdk25` 的写法 |
| `TimestampLocalDateTimeDeserializerTest` | rewrite-jackson 把 `static { MAPPER.registerModule(module); }` 挪成了字段初始化里的 `.addModule(module)`——引用了作用域外的变量 |
| `CodegenEngineCollectionTest` | ① `copy().registerModule(m)` 被改成 `rebuild().build().registerModule(m)`（Jackson 3 没这个方法），应为 `rebuild().addModule(m).build()`；② 断言里的字符串 `"JacksonTypeHandler"`（`ChangeType` 不改字符串） |
| `LocalWebSocketMessageSenderTest` | 行为变化：Jackson 3 下序列化字段顺序不同，断言改成按 Map 比 |
| `RedisWebSocketMessageSenderTest` | 行为变化：Boot 4 的 `DataRedisAutoConfiguration` 也按名字注册 `redisMessageListenerContainer`，导入顺序要调 |
| `yudao-dependencies/pom.xml`、`yudao-common/pom.xml` | `UpgradeSpringBoot_4_0` 会从 Boot 3.0 一路往上跑，其中 `JakartaEE10 → MigrateFastjsonForJakarta10` 把 `com.alibaba:fastjson`（项目特意用的 fastjson2 **1.x API 兼容包**，JustAuth 要用）换成了 `fastjson2`，还给 8 个依赖加了 exclusion。组合 recipe 里单独关不掉这一步，只能手改回去 |

已知没修的：`application.yaml` 里 Boot 的属性改名（`server.servlet.encoding.*`→`spring.servlet.encoding.*`、
`spring.jackson.serialization.write-dates-as-timestamps`→`datatype.datetime.*`）键是对的，但 rewrite 把注释挂错了行
（`# 设置过期时间为 1 小时` 出现在 3 处）。纯外观，想改就作为第 9 个人工修复。

### 2.5 建 target 分支，放上人工修复和工具

target **已经存在**（有人手工迁移过）时跳过本节，直接 §2.6：`init` 打印的差异就是现有人工修复的清单，逐条看能不能写成 recipe。

```bash
# dry worktree 停在：source HEAD → "rewrite output" 提交 → 若干 HAND 提交
git branch master-jdk21 HEAD
# 工具：从 creed-ai-lab 复制（README 和 examples 不需要），项目 recipe 放到固定名字
rsync -a --exclude target --exclude README.md --exclude GUIDE.md --exclude examples "$SYNC_HOME/" .support/branch-sync/
cp "$SYNC_HOME/examples/ruoyi-vue-pro/project-rewrite.yml" .support/branch-sync/project-rewrite.yml
git add .support && git commit -m "chore: branch-sync tooling"
git branch -f master-jdk21 HEAD
```

演练里 target 的历史就是这样：

```
32b74f57e6 chore: branch-sync tooling
cc4bc7e864 HAND: TimestampLocalDateTimeDeserializerTest - ...
e9984a160e HAND: codegen test asserts the Jackson3TypeHandler ...
88ecfbb7c4 HAND: websocket tests - Jackson 3 field order, Boot 4 DataRedisAutoConfiguration bean order
b433aa7932 HAND: keep com.alibaba:fastjson (fastjson2's 1.x API) - ...
0a340e0feb HAND: copy().registerModule(m) -> rebuild().addModule(m).build() ...
5f3f2dc355 HAND: Jackson2ObjectMapperBuilderCustomizer -> JsonMapperBuilderCustomizer ...
c5c963e46d dry: rewrite output r5
c17d588c8d (source HEAD)
```

一个 HAND 一个提交、说清为什么：以后冲突时，`git log -L` 一查就知道这行为什么和 recipe 输出不同。

### 2.6 `init`

`sync.sh` 跑在 target 的**一个 detached worktree** 里（脚本不移动被某个 worktree 检出的分支）：

```bash
git worktree add --detach ../tools master-jdk21 && cd ../tools
export SYNC_BUILD_CMD="mvn -B -q verify"
.support/branch-sync/sync.sh --source master-jdk17 --target master-jdk21 init
```

演练输出（5 分 12 秒）：

```
[sync] sync-demo/jdk21-shadow = 52554bb9a1 (root)
[sync] sync-demo/jdk21 now records S0 as merged. Where the target differs from the recipe output (the hand fixes):
 yudao-dependencies/pom.xml                         | 37 +++-------------------
 yudao-framework/yudao-common/pom.xml               |  4 +--
 .../TimestampLocalDateTimeDeserializerTest.java    |  5 ++-
 .../config/YudaoJacksonAutoConfiguration.java      | 29 ++++++-----------
 .../xss/config/YudaoXssAutoConfiguration.java      | 14 ++++----
 .../sender/LocalWebSocketMessageSenderTest.java    |  8 +++--
 .../sender/RedisWebSocketMessageSenderTest.java    |  9 +++---
 .../codegen/inner/CodegenEngineCollectionTest.java | 26 +++++++--------
 8 files changed, 49 insertions(+), 83 deletions(-)
```

**判断标准：这里列出的必须正好是你的人工修复。** 多出别的文件 = `init` 这次 rewrite 和 dry-run 不一致（recipe 变了、
没 install 最新的 `recipes/`……），先查清楚再往下。

### 2.7 打开 rerere（每个跑同步的仓库一次）

```bash
git config rerere.enabled true
git config rerere.autoUpdate true      # 套用后自动 git add
```

`sync.sh daily` 自己会带 `-c rerere.enabled=true -c rerere.autoUpdate=true`，但**人解冲突后的那次 `git commit`**
不经过脚本——没开的话 postimage 不会记下来，第二天同一个冲突还得再解。仓库级打开最省事（所有 worktree 生效）。

---

## 3. 每天的同步

### 3.1 流程

```
fetch ─▶ sync.sh daily ─┬─ exit 0 ── 无新提交：结束
                        │           有新提交：push sync 分支，开 / 更新 PR ─▶ review ─▶ 合并
                        ├─ exit 2 ── 冲突 ─▶ 人解（§3.3）─▶ commit（rerere 记录）─▶ sync.sh finish ─▶ PR
                        │           CI 上冲突（--remote）：在自己机器上 sync.sh resume 复现 ─▶ 同上（§3.7）
                        ├─ exit 3 ── rewrite 失败 ─▶ 看 rewrite.log：recipe 参数 / jar / 解析失败
                        └─ exit 4 ── 构建或测试失败 ─▶ 指派给这批 jdk17 提交的作者（§3.5）
```

脚本每天做的事（`cmd_daily`）：

1. source 没变、recipe 哈希没变 → `already synced`，exit 0。
2. 在 `$WORK/source`（detached worktree）里 `test-compile` + `runNoFork` rewrite source HEAD → 整棵树 = 新的 shadow 提交
   （trailer `Source-Commit` / `Recipe-Config` / `Optional-Recipes`）。
3. 从 target 建 `sync/<target>-<sha10>`（worktree `$WORK/target`），`git -c rerere.enabled=true -c rerere.autoUpdate=true merge shadow`。
4. 冲突：全部被 rerere 解掉 → 自动 commit，继续；还有没解的 → 写 `pending.json`，exit 2。
5. `$SYNC_BUILD_CMD`；`--apply` 时 compare-and-swap 快进 target。
6. 每次都写 `$WORK/runs/<日期>/*.json` + `latest.json`（设了 `SYNC_PSQL` 再写数据库）。

`$WORK` 默认是 `<主仓库>/tmp/branch-sync-work/<target 名，/ 换成 _>/`。

### 3.2 每天的命令

```bash
cd ../tools                                  # target 的 detached worktree，工具在这里
git fetch origin
S=".support/branch-sync/sync.sh --source origin/master-jdk17 --target master-jdk21"
export SYNC_BUILD_CMD="mvn -B -q verify"
$S daily                                     # 生产：之后 push sync 分支、开 PR
# $S daily --apply                           # 演练 / 无 PR 流程：直接快进 target
echo $?
jq '{result, conflicts, rerereResolved, day}' "$(git rev-parse --path-format=absolute --git-common-dir)/../tmp/branch-sync-work/master-jdk21/runs/latest.json"
```

**Day 1（2026-12-10）—— exit 0，自动合并**。Dev Zhang 在 jdk17 上新增 `TenantTagParser`（Jackson 2 `ObjectMapper` /
`JsonProcessingException` / `asText()`，Boot 3 的 `RedisProperties`）+ 单测：

```
[sync] sync-demo/jdk17: c17d588c8d -> d9dbee2337 (1 new commits)
[sync] sync-demo/jdk21-shadow -> 28dfbc5877:  2 files changed, 54 insertions(+)
Merge made by the 'ort' strategy.
[sync] building sync/jdk21-d9dbee2337: mvn -B -q verify
[sync] sync-demo/jdk21 -> 9bb45e0c1e
```

进到 jdk21 的是 `tools.jackson.*`、`new JsonMapper()`、`asString()`、`JacksonException`、`DataRedisProperties`，
JDK 21 上全部测试（含新单测）通过。

### 3.3 冲突了（exit 2）：一步一步

**Day 2（2026-12-11）**：Dev Li 在 jdk17 的 `CodegenEngineCollectionTest` 里给 `copy().registerModule(..)` 多加了一行
`.addSerializer(BigInteger.class, ..)`——正好是 jdk21 人工修复过的那条语句。

```
CONFLICT (content): Merge conflict in yudao-module-infra/.../CodegenEngineCollectionTest.java
Recorded preimage for 'yudao-module-infra/.../CodegenEngineCollectionTest.java'      ← rerere 记下了冲突
[sync] conflicts in .../tmp/branch-sync-work/sync-demo_jdk21/target (assigned to: Dev Li <dev.li@example.com>):
[sync] resolve, git add, git commit (rerere records the resolution), then: sync.sh finish
```

`assigned to` = 改了冲突文件的 jdk17 提交作者（`SYNC_ASSIGNEE` 可覆盖）。

**① 进 worktree，看冲突**

```bash
cd <主仓库>/tmp/branch-sync-work/master-jdk21/target      # 脚本留下的 worktree，已在 sync/... 分支上
git status --short          # UU = 未解决
git rerere status           # rerere 正在跟踪哪些文件（= 已记 preimage）
git rerere remaining        # 还没解决、rerere 也没套上的
```

```
<<<<<<< HEAD                                                          ← jdk21：人工修复
                    .addSerializer(Long.TYPE, NumberSerializer.INSTANCE)).build();
=======
                    .addSerializer(Long.TYPE, NumberSerializer.INSTANCE)          ← shadow：业务新增 + recipe 输出
                    .addSerializer(java.math.BigInteger.class, NumberSerializer.INSTANCE));
>>>>>>> refs/heads/sync-demo/jdk21-shadow
```

**② 解：两边的意图都要**——业务的新行 + 人工修复的 `).build()`。不要无脑取一边：取 HEAD 丢业务改动，取 shadow 丢人工修复（编译不过）。

```java
                    .addSerializer(Long.TYPE, NumberSerializer.INSTANCE)
                    .addSerializer(java.math.BigInteger.class, NumberSerializer.INSTANCE)).build();
```

**③ commit 之前看一眼 rerere 要记什么**

```bash
git rerere diff
```

```diff
-<<<<<<<
                     .addSerializer(Long.TYPE, NumberSerializer.INSTANCE)
-                    .addSerializer(java.math.BigInteger.class, NumberSerializer.INSTANCE));
-=======
-                    .addSerializer(Long.TYPE, NumberSerializer.INSTANCE)).build();
->>>>>>>
+                    .addSerializer(java.math.BigInteger.class, NumberSerializer.INSTANCE)).build();
```

注意 preimage 里的冲突标记**没有分支名**，两侧也**重新排了序**（shadow 一侧排到了前面）——rerere 按内容算冲突 ID，
不管谁是 ours / theirs、标签叫什么（README §4.5）。

**④ add + commit（这一步才写 postimage）**

```bash
git add <file>
git -c rerere.enabled=true commit --no-edit      # 仓库已开 rerere（§2.7）时不用 -c
# → Recorded resolution for '...CodegenEngineCollectionTest.java'.
ls "$(git rev-parse --git-common-dir)/rr-cache/"*/   # preimage  postimage
```

**⑤ 构建、开 PR**

```bash
cd ../tools && $S finish             # 同一对分支；构建通过 → "Push sync/... and open a PR"
# 或 $S finish --apply               # 无 PR 流程：直接快进
```

运行记录：`"result":"BUILT"`、`day.status = AWAITING_MERGE`、`assignee = Dev Li`、`resolvedBy = Ops Wang`
（提交解决结果的人）。这一天记在**发现冲突的那天**，不是解决那天。

**解错了怎么办**（rerere 会把错的解法一直套下去，必须删）：

```bash
git checkout -m <file>       # 回到带冲突标记的状态
git rerere forget <file>     # 删掉这条记录
# 重新解 → git add → git -c rerere.enabled=true commit
```

已经 commit 了才发现：在 `$WORK/target` 里 `git reset --hard HEAD~1`、重新 `merge`，再按上面做；或者直接删
`rr-cache/<ID>/`（ID 用 `git rerere status` 时的文件对应关系找，或者按 preimage 内容 grep）。

### 3.4 第二天：同一个冲突由 rerere 自动解

**Day 3（2026-12-12）**：Dev Chen 只改了 `TenantTagParser`，和冲突无关。Day 2 的 PR 还没合，所以今天的 sync 分支
又从 target 起步、merge 的 shadow 里同时带着 Day 2 和 Day 3 的改动——同一个冲突**原样再现**：

```
CONFLICT (content): Merge conflict in yudao-module-infra/.../CodegenEngineCollectionTest.java
Staged 'yudao-module-infra/.../CodegenEngineCollectionTest.java' using previous resolution.   ← rerere 套用 + autoUpdate 暂存
[sync] every conflict was resolved from a recorded resolution (rerere) - review them in the PR
[sync] building sync/jdk21-4a5ec3576f: mvn -B -q verify
[sync] sync-demo/jdk21 -> 98e802be25
```

```json
{"result":"APPLIED","rerereResolved":["yudao-module-infra/.../CodegenEngineCollectionTest.java"],"day":"COMPLETED","how":"AUTO"}
```

`rr-cache/<ID>/` 里多了 `thisimage`（今天套用出的结果）。

**PR review 必看 `rerereResolved`**：rerere 是纯文本套用，不懂语义。同样的冲突块、不同的上下文，套出来可能编译不过
或意思不对——每日构建 + 测试是兜底，但 PR 里要专门看这些文件。

Day 3 合并后，Day 2 的 sync 分支就多余了（它的 shadow 提交已经随 Day 3 进了 target）；有数据库时 `reconcile`
会把 Day 2 标成 `COMPLETED / MERGED`。关掉 Day 2 的 PR。

最终历史：

```
*   98e802be25 sync: sync-demo/jdk17@4a5ec3576f into sync-demo/jdk21      ← Day 3（含 Day 2）
|\
| * 0be5450913 shadow: rewrite of sync-demo/jdk17@4a5ec3576f
| * b7eb1a6515 shadow: rewrite of sync-demo/jdk17@75b1929443
* | 9bb45e0c1e sync: sync-demo/jdk17@d9dbee2337 into sync-demo/jdk21      ← Day 1
|\|
| * 28dfbc5877 shadow: rewrite of sync-demo/jdk17@d9dbee2337
* | 8aa9f28856 sync: baseline sync-demo/jdk21-shadow (...), marked as merged  ← init
|\|
| * 52554bb9a1 shadow: rewrite of sync-demo/jdk17@c17d588c8d             ← S0
* 32b74f57e6 chore: branch-sync tooling
```

### 3.5 exit 3 / exit 4

| 退出码 | 看哪儿 | 常见原因 | 谁处理 |
|---|---|---|---|
| 3 | `$WORK/runs/<日>/<id>-rewrite.log`、`recipes.log` | `Recipe validation error`（参数名写错、Java recipe 的构造器参数名丢了，§6.1 第 10 条）、自写 recipe 的测试不过、source 本身编译不过 | recipe 维护者；source 编译不过 → jdk17 提交作者 |
| 4 | `<id>-build.log` | 业务用了 Boot 4 / Jackson 3 删掉且没有等价物的 API；行为变化让测试变红 | `assignee` = 这批 jdk17 提交的作者。**最好在 jdk17 上改**；改不了就在 sync 分支上修、提交、`finish` |

sync 分支在失败时保留，可以直接在 `$WORK/target` 里修。

### 3.6 每天的检查清单

- [ ] `echo $?` / `latest.json` 的 `result`
- [ ] 有 `rerereResolved` → PR 里逐个看
- [ ] 有 `NOTE: the recipes changed` / `optional recipes change` → 今天的合并还带着新 recipe 对**已同步代码**的改动，单独 review（§4）
- [ ] 冲突解完用 `git -c rerere.enabled=true commit`（或仓库已开 rerere）
- [ ] 前一天没合的 PR：被今天的同步覆盖了就关掉


### 3.7 在 CI 上跑：`--remote`

CI 每次是全新 clone：本地既没有 target 也没有 shadow，跑完机器就没了。`--remote <名字>`（或 `SYNC_REMOTE`）把
target / shadow 放在远端共享：

**跑之前**：`git fetch <remote>`，把 `<remote>/<target>`、`<remote>/<shadow>` 取进本地分支：

| 本地 vs 远端 | 做法 |
|---|---|
| 本地没有 | 从远端建（CI 的常态） |
| 一样 | 不动 |
| 本地落后（PR 在远端合了） | 快进。若这个分支被某个 worktree 检出 → 报错，先 `git switch --detach` |
| 本地领先（有没推的提交） | 保留本地，打 WARN |
| 分叉 | **报错退出（exit 1）**，人先理清 |
| 远端没有（`init` 之前的 shadow） | 不动 |

**跑完后**（`init` / `daily` / `resume` / `finish`），一次 `git push --atomic` 推这次动过的：

| 推什么 | 什么时候 |
|---|---|
| shadow | **只要这次加了 shadow 提交**——冲突（exit 2）、构建失败（exit 4）也推 |
| target | `init`、`--apply` 之后 |
| sync 分支（`+` 强推，机器分支，同一天重跑会重建） | 构建通过（BUILT，开 PR 用）或失败（BUILD_FAILED，在上面修） |

推送失败 → 打 ERROR，本来成功的运行变成 exit 1。**shadow 一定要推上去**：shadow 提交带着生成时的时间，丢了就再也
做不出同一个 id；第二天的新 shadow 会接在前一天之前，而 target 一旦合了那个 PR，下一次合并的基就退回去了，
那天的改动（包括手解过的冲突）会再来一遍。

source 不动，**按远程跟踪分支传**：`--source origin/master-jdk17`（fetch 已经更新了它）。

#### CI 脚本

```bash
git clone <repo> work && cd work                       # 或复用缓存的 clone
git fetch origin
git worktree add --detach ../tools origin/master-jdk21 # 每次用 target 最新的工具（.support/branch-sync）
git config rerere.enabled true
bash /usr/share/doc/git/contrib/rerere-train.sh origin/master-jdk21 ^origin/master-jdk21~50   # §5.1
cd ../tools
export SYNC_BUILD_CMD="mvn -B -q verify" SYNC_ACTOR="ci-bot <ci-bot@example.com>"
.support/branch-sync/sync.sh --remote origin --source origin/master-jdk17 --target master-jdk21 daily
case $? in
  0) ;;                     # 无事可做，或 sync 分支已推上去：用 runs/latest.json 的 syncBranch.name 开 / 更新 PR
  2) ;;                     # 冲突：shadow 已推；通知 latest.json 的 day.assignee 用 resume 解（下面）
  *) exit 1 ;;              # 3 / 4 / 1：告警
esac
```

演练（`tmp/ruoyi-remote.git` 当远端，全新 clone，2026-12-13）：

```
[sync] fetching origin
[sync] sync-demo/jdk21: created from origin/sync-demo/jdk21 (0c647f87b6)
[sync] sync-demo/jdk21-shadow: created from origin/sync-demo/jdk21-shadow (0be5450913)
[sync] origin/sync-demo/jdk17: 4a5ec3576f -> f9f23fca88 (1 new commits)
[sync] sync-demo/jdk21-shadow -> 8f2efb4bea:  1 file changed, 4 insertions(+)
[sync] building sync/jdk21-f9f23fca88: mvn -B -q verify
[sync] built. sync/jdk21-f9f23fca88 goes to origin at the end of this run: open a PR into sync-demo/jdk21
[sync] pushing to origin: refs/heads/sync-demo/jdk21-shadow:refs/heads/sync-demo/jdk21-shadow +refs/heads/sync/jdk21-f9f23fca88:refs/heads/sync/jdk21-f9f23fca88
```

PR 在远端合并后的下一次：`sync-demo/jdk21: fast-forwarded to origin/sync-demo/jdk21` → `already synced`，什么也不推。

#### CI 上冲突了：`resume`

冲突的 worktree 留在 CI 机器上，人碰不到；在自己机器上跑 `daily` 只会说 `already synced`（shadow 已经是最新的）。
`resume` 不 rewrite，直接把 target 还没包含的 shadow 合进一个新的 sync 分支，冲突照常停下：

```bash
git fetch origin && git worktree add --detach ../tools origin/master-jdk21 && cd ../tools
S=".support/branch-sync/sync.sh --remote origin --source origin/master-jdk17 --target master-jdk21"
$S resume                     # exit 2，冲突在 <主仓库>/tmp/branch-sync-work/master-jdk21/target
# 解冲突（§3.3 ①–④）→ git add → git -c rerere.enabled=true commit --no-edit
$S finish                     # 构建；通过后 sync 分支推到 origin → 开 PR
```

演练（Day 5，2026-12-14：Dev Li 又改了同一条语句，加 BigDecimal）——CI：

```
CONFLICT (content): Merge conflict in yudao-module-infra/.../CodegenEngineCollectionTest.java
[sync] conflicts in .../ruoyi-ci2/tmp/branch-sync-work/sync-demo_jdk21/target (assigned to: Dev Li <dev.li@example.com>):
[sync] the shadow is pushed to origin: on another machine, sync.sh --remote origin --source origin/sync-demo/jdk17 --target sync-demo/jdk21 resume
[sync] pushing to origin: refs/heads/sync-demo/jdk21-shadow:refs/heads/sync-demo/jdk21-shadow
```

Dev Li 的机器（另一个全新 clone）：

```
[sync] resuming sync-demo/jdk21-shadow@9ca29848dd (rewrite of origin/sync-demo/jdk17@d2b99d6499) into sync-demo/jdk21 - no rewrite
CONFLICT (content): Merge conflict in yudao-module-infra/.../CodegenEngineCollectionTest.java
...（解决、commit：Recorded resolution）
$ sync.sh ... finish
[sync] built. sync/jdk21-d2b99d6499 goes to origin at the end of this run: open a PR into sync-demo/jdk21
[sync] pushing to origin: ... +refs/heads/sync/jdk21-d2b99d6499:refs/heads/sync/jdk21-d2b99d6499
```

PR 合并后 CI 下一次：快进 → `already synced`。这次的解法记在 Dev Li 本地的 rr-cache 里；CI 靠每次跑前的
`rerere-train.sh` 从那个合并提交学回来（§5.1），同一个冲突再出现时自动解。

#### 注意

- **换写法要放行一次**：shadow 记着生成它时 source 的写法（`shadow: rewrite of sync-demo/jdk17@…`）。从本地跑改成 CI 的
  `--source origin/sync-demo/jdk17` 后，第一次会报 `shadow ... was made from 'sync-demo/jdk17', not 'origin/sync-demo/jdk17'`，
  确认无误后 `SYNC_SHADOW_FORCE=1` 跑一次；之后所有机器都用同一种写法（同一个 remote 名）。
- **工具更新也会触发重新 rewrite**：`sync.sh` 计入 recipe 哈希，target 上的 `.support/branch-sync/` 一更新，下一次 `daily`
  会打 `NOTE: the recipes changed` 并重新 rewrite（没有新业务提交也会）。演练里加 `--remote` 后就是这样，新 shadow 只多了当天业务那 1 个文件。
- `--remote` 会往远端推 target（`init` / `--apply`）：生产上 target 有分支保护、走 PR，CI 里**不要** `--apply`。

---

## 4. 维护：recipe 变了之后

```bash
(cd .support/branch-sync/recipes && mvn -B test)       # 自写 recipe 先过测试
$S check                                               # 用当前 recipe 重新 rewrite shadow 记录的那个 jdk17 提交
```

- `deterministic: rewrite of <sha> is still <tree>` → 已同步的代码不受影响。
- `DRIFT` + diff stat → 新 recipe 会改动已同步代码。看清楚、单独 review；下一次 `daily` 会因为 `Recipe-Config` 哈希变了
  **即使 jdk17 没提交也重新 rewrite**，把这批改动带进合并。

演练里的真实例子：本次修复 recipe 后对 creed-ai-lab 自己的 PoC 跑 `check`：

```
[sync] DRIFT: rewrite of 9f6982dcbc now gives faea167e31, the shadow holds b8de486964
 creed-author-server/pom.xml | 1 -
 creed-none-author/pom.xml   | 1 -
```

两处都是 `<version>4.0.10</version>` 被去掉——PoC 当时也被写进了"当天最新的 4.0.x"，而它的 BOM 是 Boot 4.1.1（§6.1 第 6 条）。
这正是要的改动。

**Boot / Jackson 版本升级时**：改 `recipes/gen-relocations.sh` 顶部的版本（或环境变量 `OLD_BOOT` / `BOOT` / `JACKSON2` / `JACKSON3`），
重新生成搬家表，`mvn test`，再 `check`。

---

## 5. git rerere 在这套流程里

| 时刻 | rerere 做了什么 | 存在哪儿 |
|---|---|---|
| `daily` merge 出冲突 | 取冲突块，去掉标记上的标签、两侧排序后算 SHA-1 = 冲突 ID；存 `preimage` | `$(git rev-parse --git-common-dir)/rr-cache/<ID>/` |
| 人 `git commit` 解决结果（rerere 开着） | 存 `postimage` | 同上 |
| 之后的 `daily` 遇到同一 ID | 把 preimage→postimage 的改动三方合并到当前文件（`thisimage`），`autoUpdate` 时 `git add` | 同上 |
| `sync.sh` 发现没剩冲突 | 自动 `commit`，文件写进 `rerereResolved`，继续构建 | 运行记录 |

要点：

- **一个文件的所有冲突块算一个 ID**。文件里有两处冲突、其中一处变了 → 整个文件都要人解。
- **只对一模一样的冲突生效**。业务第二次改同一段、写法不同 → 新 ID、再解一次。根治办法是把那处人工修复写成 recipe。
- **rr-cache 在本地仓库里，所有 worktree 共用**（所以 `$WORK/target` 里记的，下次换了新 worktree 也能用），**不随 push / clone 走**。
- **过期**：已解决的默认 60 天（`gc.rerereResolved`）、未解决的 15 天（`gc.rerereUnresolved`），`git gc` 时清理。
  冲突周期更长就调大，或依赖下面的 `rerere-train.sh`。
- **只管合并冲突**：exit 3 / 4 与它无关。

### 5.1 CI 上 rr-cache 是空的

CI 每次全新 clone，rerere 等于没开。两种办法：

1. **缓存目录**：`.git/rr-cache` 进 CI cache，key 固定（如 `rerere-master-jdk21`），跑完存回去。
2. **从历史重学（推荐）**：每次 `daily` 前先跑 git 自带的 `contrib/rerere-train.sh`。它把指定范围内的每个合并提交在本地重放：
   重新产生冲突（记 preimage），再用合并提交里的结果当 postimage。sync 的合并提交都在 target 的历史里，人解过的冲突都能学回来。

```bash
git config rerere.enabled true
# macOS Homebrew：/opt/homebrew/opt/git/share/git-core/contrib/rerere-train.sh
# 多数 Linux：/usr/share/doc/git/contrib/rerere-train.sh
bash <path>/rerere-train.sh origin/master-jdk21 ^origin/master-jdk21~50   # 限定范围，别每次重放全部历史
```

演练实测（全新克隆，`rr-cache` 为空）：

```
Recorded preimage for 'yudao-module-infra/.../CodegenEngineCollectionTest.java'
Recorded resolution for 'yudao-module-infra/.../CodegenEngineCollectionTest.java'.
$ ls .git/rr-cache/                 → 7ad5a9c849a109bb4a6c6b1a88321ab31162be02
$ ls <原仓库>/.git/rr-cache/        → 7ad5a9c849a109bb4a6c6b1a88321ab31162be02
```

注意：Day 2 的解决结果从没单独合进 target，是 Day 3 的合并提交（rerere 自动解的那次）里带着它——rerere-train 照样学得到。
它会在**当前工作区**逐个 checkout 合并提交，跑之前工作区必须干净；全新 clone 里跑最合适。

---

## 6. ruoyi 演练发现的问题（都已处理）

### 6.1 通用 recipe 的缺口（改在 `rewrite.yml` / `recipes/`，所有项目受益）

| # | 现象 | 原因 | 处理 |
|---|---|---|---|
| 1 | `RedisProperties`、`SqlInitializationProperties`、`MeterRegistryCustomizer`、`RedisAutoConfiguration` … 编译不过 | rewrite-spring 6.37.1 的 `MigrateAutoconfigurePackages` 只覆盖一部分 Boot 4 搬家 | `recipes/gen-relocations.sh` **从 jar 算**：Boot 3.5.16 有、4.1.1 同名没有的类 → 4.1.1 里唯一同名（或 `Data` + 名字）的类；1134 个类，压成 214 个 `ChangePackage` + 395 个 `ChangeType`，存成 TSV。**不能写成 600 条声明式步骤**：每条扫一遍全部源文件，ruoyi 的 rewrite 从 4 分钟变成 20 分钟以上还没跑完。改成自写的 `RelocateTypes`：每个文件看一次用到的类型，只对命中的跑 `ChangeType` / `ChangePackage` |
| 2 | `ser.std.NumberSerializer`、`deser.std.StringDeserializer` 不存在 | Jackson 3 把这些挪到了 `ser.jdk` / `deser.jdk` / `ser.bean`…，rewrite-jackson 1.29.0 只改了包前缀 | 同一个生成器，jackson-databind 2.21.8 vs 3.1.9：80 个类，`Jackson3Relocations` |
| 3 | `getCurrentName()` / `getCurrentValue()` 不存在 | Jackson 2 的弃用方法在 3 里删了 | `Jackson3Fixes`：`ChangeMethodName` → `currentName()` / `currentValue()` / `assignCurrentValue()` |
| 4 | `SimpleModule m = addDeserializer(..)`（接收者和 `addSerializer` 都没了） | rewrite-jackson 删 `new JavaTimeModule()` 时把它后面的调用链一起删了 | 自写 `JavaTimeModuleChainToSimpleModule`：作为接收者的 `new JavaTimeModule()` 先换成 `new SimpleModule()`。**必须排在 `UpgradeSpringBoot_4_0` 之前**——它内部经 `UpgradeSpringFramework_7_0` 已经跑了 `UpgradeJackson_2_3`（第一次放在 Jackson recipe 前面，没生效） |
| 5 | `class NumberSerializer extends NumberSerializer` | `ChangeType`（rewrite-java 8.90.2）在文件里已有同名类时仍然加 import | `RelocateTypes` 检测到同名就去掉那行 import、引用写全限定名（有测试） |
| 6 | 模块 pom 里出现 `<version>4.0.10</version>`、`<version>3.1.9</version>` | `UpgradeSpringBoot_4_0` 用 `newVersion=4.0.x`、Jackson 用 `3.1.x`：**当天最新**，既不是 4.1.1，也不确定。`RemoveRedundantDependencyVersions` 在同一次 run 里删不掉（模块还按 Boot 3.5 的 BOM 解析，Boot 4 才有的 starter 不算"受管"） | `PinVersions`：`RemoveXmlTag` 按 XPath 删 `/project/dependencies/dependency[groupId='org.springframework.boot' / 'tools.jackson.core']/version`。creed PoC 也中了（§4） |
| 7 | ruoyi 的 Boot 版本还是 4.0.10 | 属性叫 `spring.boot.version`，`PinVersions` 只认 `spring-boot.version` | 两种写法都钉 |
| 8 | `application.yaml` 没加 `use-jackson2-defaults` | `MergeYaml` 的 `filePattern` 只写了 `application.yml` | `application.{yml,yaml}` |
| 9 | Maven 警告 `jackson-databind` 重复声明 | rewrite-jackson 把 `jackson-datatype-jsr310` 改成了第二个 `jackson-databind` | `RemoveDuplicateDependencies` |
| 10 | 修了 1 之后 `table: is required`，搬家全没做，插件**退出码 0** | OpenRewrite 按**构造器参数名**绑定 YAML 里的 option，`recipes/` 编译没带 `-parameters` | `maven.compiler.parameters=true`；加了"从 YAML 加载、校验全部 option"的测试（去掉 `-parameters` 时它会失败）。`sync.sh` 本来就把 `Recipe validation error` 当 exit 3 |

### 6.2 项目 recipe（`examples/ruoyi-vue-pro/project-rewrite.yml`）

| 子 recipe | 内容 |
|---|---|
| `Boot4Starters` | druid / mybatis-plus / dynamic-datasource / jimureport / jimubi 的 `*-boot3-starter` → `*-boot4-starter`（管理和使用处一起改）；`com.alibaba.druid.spring.boot3` → `boot4` 包 |
| `Redisson` | 去掉 `redisson-spring-data-41` 的 exclusion 和 `redisson-spring-data-35`（Boot 4 就是 Spring Data Redis 4）；`RedissonAutoConfigurationV2` → `V4` |
| `MybatisPlusJackson3` | `JacksonTypeHandler` → `Jackson3TypeHandler`；codegen 模板 `*.vm` 里的同名文本 |
| `PinVersions` | 有 Boot 4 版本的库：`springdoc 3.2.0`、`easy-trans 4.0.2`、`spring-boot-admin 4.1.5`（与上游 `master-jdk25` 一致）；上游 recipe 按"当天最新"写的：`kotlin 2.2.21`、surefire `3.6.1`、compiler `3.16.0` |

参照物：ruoyi 自己维护的 `origin/master-jdk25`（Boot 4.1.2，人工迁移、定期 merge `master-jdk17`）。拿不准一个错误怎么修时，
`git diff master-jdk17 origin/master-jdk25 -- <file>` 看上游怎么改的，再决定写 recipe 还是手改。

### 6.3 适用范围的限制

- **只 rewrite reactor 里的模块**。ruoyi 根 pom 注释掉了 bpm / report / mall / iot / ai … 等 17 个模块，它们原样进 shadow
  （仍是 Jackson 2 / Boot 3 写法），也不参加 jdk21 构建。要同步它们，先在 source 和 target 都启用这些模块，再从 §2.3 重来。
- 组合 recipe 会**重跑旧版本的迁移步骤**（`UpgradeSpringBoot_4_0` → 3.0 的 `JakartaEE10` → fastjson）：已经在 Boot 3.5 上的
  项目也会被改，看 pom diff 才发现得了。

---

## 7. 上生产前（摘自 README §8，ruoyi 补充）

1. CI 定时（jdk17 每天收工后）：`rerere-train.sh`（§5.1）→ `sync.sh --remote origin --source origin/<jdk17> --target <jdk21> daily`（§3.7）
   → 按退出码：`0` 开/更新 PR、`2` 通知 `assignee` 在自己机器上 `resume`、`3`/`4` 告警。
2. 不要 `--apply`：`--remote` 推上去的 `sync/<target>-<sha>` 开 PR，由人合并；PR 描述贴 shadow 的 diff stat 和 `rerereResolved`。
3. shadow 分支保护：只允许 CI bot push；`SYNC_ACTOR` 和 `GIT_AUTHOR_*` / `GIT_COMMITTER_*` 设成同一个 bot。
4. `SYNC_BUILD_CMD` 用 `verify`，不用 `install`（§2.1）。
5. 有数据库就设 `SYNC_PSQL`：`days` / `reconcile` / `mark` / `assign`（README §4.4）。

---

## 8. 附：演练的完整复现命令

演练全在 `creed-ai-lab/tmp/`（git-ignored）里，用 ruoyi 的一个本地克隆，**原仓库和远端都没动**：

| 路径 | 是什么 |
|---|---|
| `tmp/ruoyi-sync` | `git clone --branch master-jdk17 <本地 ruoyi>`；另 fetch 了 `origin/master-jdk25` 作参照（`upstream/master-jdk25`） |
| `tmp/ruoyi-tools` | target 的 detached worktree，跑 `sync.sh` 的地方 |
| `tmp/ruoyi-src` | `sync-demo/jdk17` 的 worktree，模拟业务提交 |
| `tmp/ruoyi-sync/tmp/branch-sync-work/sync-demo_jdk21/` | `$WORK`：`source/`、`target/`、`runs/2026-12-09..12/` |
| `tmp/ruoyi-ci` | 全新克隆，验证 `rerere-train.sh` |
| `tmp/ruoyi-remote.git` | bare 仓库，`--remote` 演练的远端（`ruoyi-sync` 里的 remote 叫 `demo`） |
| `tmp/ruoyi-ci2`、`tmp/ruoyi-ci2-tools` | CI：全新 clone + target 的 detached worktree |
| `tmp/ruoyi-dev`、`tmp/ruoyi-dev-tools` | 开发者机器：`resume` / `finish` |

```bash
cd tmp/ruoyi-tools
export JAVA_HOME=<jdk21> SYNC_BUILD_CMD="mvn -B -q verify" SYNC_ACTOR="ci-bot <ci-bot@example.com>"
S=".support/branch-sync/sync.sh --source sync-demo/jdk17 --target sync-demo/jdk21"
SYNC_DATE=2026-12-09 $S init
# Day 1：ruoyi-src 里 Dev Zhang 提交 TenantTagParser → 
SYNC_DATE=2026-12-10 $S daily --apply                       # exit 0
# Day 2：Dev Li 改 CodegenEngineCollectionTest 的 registerModule 链 →
SYNC_DATE=2026-12-11 $S daily                               # exit 2
#   在 $WORK/target 解冲突 → git add → git -c rerere.enabled=true commit --no-edit
SYNC_DATE=2026-12-11 $S finish                              # BUILT，不 apply（模拟 PR 未合）
# Day 3：Dev Chen 改 TenantTagParser →
SYNC_DATE=2026-12-12 $S daily --apply                       # rerere 自动解，APPLIED
$S check                                                    # deterministic
```

用完清理：`git -C tmp/ruoyi-sync worktree prune` 后整个删掉 `tmp/ruoyi-*` 即可。
