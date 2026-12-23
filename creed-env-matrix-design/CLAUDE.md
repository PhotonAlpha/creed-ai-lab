# CLAUDE.md — Env Matrix Viewer 项目构建需求大纲

本文件是项目的**构建需求大纲（requirements outline）**，供 Claude Code 在本仓库工作时参考。
当前仓库尚未落地源码，以下内容描述「要构建什么」与「如何构建」。

## 1. 项目目标

构建一个 **环境主机/端口映射矩阵查看器（Env Matrix Viewer）**：

- 以 Ant Design Pro 为模版 构建前端项目
- 以矩阵形式展示各环境的 `host` `ip` `port` ，便于排查冲突与核对配置。
- 如果存在http https 两种配置，能有个filter 能过滤掉不需要的信息
- creed-resource 下创建一个新的resource，提供一个API，使 UI/UX 能查询同数据，测试通过之后对接后端API。
- 支持对数据的增删改查（CRUD），数据库信息为 jdbc:postgresql://127.0.0.1:5432/env_matrix  username: artifactory password: artifactory_pw 。
- 提供健康检查功能，健康检查可以先后端mock 状态

## 2. 数据模型

数据单元为 **endpoint**，由以下维度唯一标识：

| 维度               | 取值示例                                                                                        |
|------------------|---------------------------------------------------------------------------------------------|
| App system       | `CCS` / `MS` / `AliYunTeir` / `TencentTeir`                                                 |
| Tier             | `SIT` / `UAT` / `NFT` / `PROD`                                                              |
| Env instance     | `UAT1`..`UAT5`、`SIT1`..`SIT5` 等（当前种子数据：`SIT1`-`SIT2`、`UAT1`-`UAT3`、`NFT1`、`PROD1`）        |
| Country          | `CN` / `SG` / `MY` / `HK` / `GD` / `ID`                                                     |
| Service          | `MS1`..`MS6` / `CCS1`..`CCS6` / `AliYunTeir1`..`AliYunTeir4` / `TencentTeir1`..`TencentTeir3` |
| Instance         | `Green` / `Green2` / `Green3` …（Active-Standby）                                             |
| Scheme           | `http` / `https` —— **属于身份的一部分**：同一服务同时暴露 http 与 https 是两条记录，不是重复         |
| Host / ip / Port | 实际的 `host` `ip` `port` 映射                                                                   |

> 维度取值以纯文本存储、不使用枚举；`GET /api/env-matrix/dimensions` 从实际数据推导过滤选项，
> 因此新增取值只需插入数据，无需改代码（但仍需按第 7 节约定同步本表）。

**拓扑关系**由三张表承载：`env_release`（一个被命名的 release）、`env_release_node`（**参与者**，
即一个环境切面 `(应用系统, 国家/地区, 环境实例)`，外加画在哪里的 `layer` / `sort_order`）、
`env_release_link`（两个参与者之间的连接，带 `direction`）。

`layer` 可空：`null` 表示「按连接关系推导」，不能用 `0` 表达（`0` 是第 0 列）；`sort_order` 非空，
默认 0。两者由拓扑图的「层级与顺序」对话框写入，随 `PUT /releases/{id}/topology` 一起保存。

节点是切面而不是应用系统，因为同一个应用系统可以在一条链里出现两次：
`SG CCS SIT3 → Global-CCS SIT2 → CN CCS SIT5`。release 负责说明哪些切面属于一起 —— 这也让
envInstance / country / service / instance 保持互不关联，只作为数据存在。

`country = '*'` 表示不区分国家。与 endpoint 之间**没有外键** —— 参与者可以指向尚未录入任何
endpoint 的切面，这个缺口正是本工具要暴露的。

- **冲突（conflict）**：在应当唯一的范围内，两个 endpoint 解析到相同 `host:port` 或 `ip:port`。
  「应当唯一的范围」由 `env-matrix.conflict.scope` 显式配置：`TIER_ENV`（默认，单个环境实例内唯一）/
  `TIER`（整个层级内唯一）/ `GLOBAL`（全局唯一）。默认不把「同一地址在两个不同环境中复用」判为冲突。


## 3. 技术栈

- 前端：React + TypeScript + Vite + Ant Design Pro。
- 后端：[creed-resource](../creed-resource)下创建新的resource
- 联调：Vite 把 `/api` 代理到 `VITE_API_TARGET`（`.env` 里是 `https://localhost:18095`）；
  连 mock 或 `dev` profile 需要 `VITE_API_TARGET=http://localhost:3001`。
  `/api/env-matrix/splunk` 单独代理到 `VITE_SPLUNK_TARGET`（`.env`：BFF `http://localhost:3002`）。
- Veracode 分析：`/api/veracode` 单独代理到 `VITE_VERACODE_TARGET`（`.env`：`http://localhost:18097`，
  `creed-resource-veracode`，明文 HTTP，Jira 在后端进程内 mock，自带示例 Veracode XML）。
- 迁移同步风险：`/api/migration-risk` 单独代理到 `VITE_MIGRATION_RISK_TARGET`（`.env`：`http://localhost:18098`，
  `creed-resource-migration-risk`，明文 HTTP，后端自带示例仓库）。
- CCRG 比较工具：`/api/ccrg` 单独代理到 `VITE_CCRG_TARGET`（`.env`：`http://localhost:8600`，
  `creed-resource/ccrg-tool-starter`，明文 HTTP），代理去掉 `/ccrg` 前缀。
  前缀可由 `VITE_CCRG_API_BASE` 修改（默认 `/api/ccrg`），`src/api/ccrg.ts` 与 `vite.config.ts` 的代理都读取它。
- Splunk 会话代理：Node BFF（`server/bff.js`），审计默认存内存，开关 `SPLUNK_AUDIT_STORE=pg` / `mysql` 时写入 PostgreSQL / MySQL。

## 4. 目录结构（目标）

```
.
├── src/                 # React 前端
│   ├── pages/
│   │   ├── Matrix       # 矩阵视图（首页 /）
│   │   ├── Topology     # 矩阵拓扑图（/topology）
│   │   ├── Config       # CRUD 编辑页（/config）
│   │   ├── Splunk       # Splunk 会话代理（/splunk）
│   │   ├── Aes          # AES 加解密（/aes）
│   │   ├── Veracode     # Veracode 报告分析（/veracode，后端 creed-resource-veracode）
│   │   ├── MigrationRisk # 迁移同步风险（/migration-risk，后端 creed-resource-migration-risk）
│   │   ├── Ccrg         # CCRG 比较工具（/ccrg/*，迁移自 ccrg-tool-ui，后端 ccrg-tool-starter）
│   │   ├── JsonSchema   # JSON Schema 工具（/json-schema，校验在 creed-resource-env-matrix）
│   │   └── DependencyDiff # 依赖对比（/dependency-diff，纯前端，报告由 .support/legacy-upgrade/dep-report.sh 生成）
│   ├── common/
│   │   └── jsonSchema/  # JSON Schema 通用代码：版本、JSON Pointer、子 schema 遍历、版本转换（生成与校验共用）
│   └── api/             # 前端 API 封装
├── server/
│   ├── index.(js|ts)    # mock API 服务
│   ├── mock.json        # 数据源（唯一真相）
│   ├── bff.js           # 部署用 BFF：dist/ + Splunk 会话代理 + /api 反向代理（:3002）
│   └── splunk/          # Splunk 会话代理实现，mock 与 BFF 共用
├── grafana/             # Grafana 演示与说明
└── vite.config.ts       # 含 /api → :3001 代理
```

## 5. 功能需求

### 5.1 矩阵视图（`/`）
- 以 **service × country** 聚合展示单元格；支持按 App system / Tier / Env instance 过滤。
- 高亮存在冲突的单元格。

### 5.2 矩阵拓扑图（`/topology`）
- 把当前过滤切面画成图：一个 endpoint 一个节点，按**参与者**分组（G6 combo）。
- **必须选定一个 release**（不是 Tier）。参与者与连接存在数据库中，在「配置编辑 → Release 拓扑」页
  维护，由 `/api/env-matrix/releases*` 提供增删改查。`env_endpoint` 只记录地址，没有任何一列表达
  调用关系，因此这层关系必须单独声明。
- 依赖箭头画在参与者分组之间，不画在 endpoint 之间。没有匹配 endpoint 的参与者画成虚线占位节点；
  不属于任何参与者的 endpoint 以横幅计数提示。
- 按国家/地区、环境实例收窄只过滤框内的 endpoint，**绝不过滤连接关系**。
- 列的顺序（层级）由连接关系推导：按存储的 `source -> target` 方向做最长路径分层。
- 其余连线全部由现有数据推导：同 `host`（同机）、同 `ip` 不同 `host`（DNS 别名）、以及
  `/conflicts` 返回的地址冲突。
- **topology 与 endpoint 的推导关系是单向的**：参与者按 `(应用系统, 国家/地区, 环境实例)` 认领
  endpoint（`country='*'` 匹配所有，具体切面优先于通配切面，第一个匹配者胜出）；endpoint 不会反过来
  产生参与者或连接。完整说明见 `README.md` / `README.zh-CN.md` 的「topology 与 endpoint 之间的
  推导关系」一节 —— 改动这层关系时必须同步该节。
- 参与者分组再按 **应用系统** 聚类成外层分组框（G6 嵌套 combo）；分层视图里外框按
  *(应用系统, 层级)* 划分，因为同一应用系统可以出现在多个层级上。
- 分层方向可切换 `→ ← ↓ ↑`；「层级与顺序」可把参与者钉到指定层级或调整顺序，写入
  `env_release_node.layer` / `.sort_order`（暂存后一次保存，走 `PUT /releases/{id}/topology`）。
  只有布局/方向/分组这类**不改变图的含义**的偏好留在 `localStorage`。
- 配置编辑页的参与者表单不编辑这两个字段，但保存时必须原样带上 —— 该保存对整个 release 具有权威性。
- 图库为 `@antv/g6` 5.x；两种布局的坐标均由 `buildGraph.ts` 自行计算，不使用 G6 内置布局。
- 「整页显示」按钮：图和详情面板以 fixed 图层铺满窗口，并对 `<html>` 请求全屏（不能对图自身元素全屏 —— antd 的弹层挂在 `body` 上，会看不见）；Esc 退出。

### 5.3 配置编辑页（`/config`）
- 表格化展示全部 endpoint，支持增、删、改。
- 「保存到文件」按钮：校验后通过 写回 数据库。

### 5.4 Splunk 会话（`/splunk`）
- **由 Node BFF（`server/bff.js`，实现在 `server/splunk/`）提供，已从 `creed-resource-env-matrix` 剥离。**
- 凭据存储：环境变量，或 `NAME_FILE` 指向的文件（`ENV_MATRIX_TOTP_SECRET` / `SPLUNK_PASSWORD` /
  `SPLUNK_DB_PASSWORD`）；`npm run bff` 会加载 `.env.server.local`，变量清单见 `.env.server.example`。
- 身份验证：标准 TOTP（RFC 6238，30 秒一个窗口，允许 ±1 个窗口误差），密钥为 `ENV_MATRIX_TOTP_SECRET`。
- 页面轮流显示当前 OTP（`ENV_MATRIX_TOTP_EXPOSE_CODE`，按需求默认开启），用户手动输入后发起请求。
- Splunk 调用使用 `node:https`；**默认返回 mock 值**，`SPLUNK_ENABLED=true` 后才真正调用获取 cookie。
  **按需求默认跳过 Splunk 证书校验**（`SPLUNK_TLS_INSECURE=true`，证书链与主机名都不校验）。
- 登录目标为下拉框：`SPLUNK_TARGETS=SIT,UAT` 配置多个 Splunk 实例，每个目标有自己的
  `SPLUNK_TARGET_<ID>_LOGIN_URL` / `_USERNAME` / `_PASSWORD`（不回退到全局变量）；切换目标时页面显示的
  登录地址、用户名随之改变，BFF 也用该目标的账号登录，密码从不发给浏览器。未设置 `SPLUNK_TARGETS` 时只有一个
  `default` 目标（`SPLUNK_LOGIN_URL` / `SPLUNK_USERNAME` / `SPLUNK_PASSWORD`）。
- OTP 通过后由 BFF 表单登录 Splunk，从响应 cookie 取 `splunkd_8000`，返回
  `document.cookie = "splunkd_8089=…; path=/; Secure; SameSite=Lax";` 供复制。
- 审计：每次 OTP 校验与 Splunk 调用都记一行（不保存 cookie 值，只保存指纹）；写不进审计则请求失败。
  **默认存内存**（最新 500 条，重启即丢失）；`SPLUNK_AUDIT_STORE=pg` 时写入 Postgres
  `splunk_broker.splunk_audit`，`mysql` 时写入 `SPLUNK_DB_URL` 所指 MySQL 数据库的 `splunk_audit`。mock 始终存内存。

### 5.5 AES 加解密（`/aes`）
- 设计图：`creed-resource/creed-resource-env-matrix/docs/design.png`。
- 算法（与真实配置文件一致）：`Secret Key = randomkey + host + ip`（直接拼接），
  `key = PBKDF2WithHmacSHA256(Secret Key, UTF-8(salt), 65536, 256)`，AES-256/CBC/PKCS5Padding，
  IV 为 UTF-8 正好 16 字节，salt 必填，密文 Base64。**页面不输入 Secret Key**，每台服务器各不相同。
  Java（`AesCryptoService`）与 mock（`server/aes.js`）必须保持一致 —— 两边测试锁定同一个向量。
- 「密钥与取值」是一个数组：每行分两排 —— 第一排 IV / salt，第二排 randomkey / Secret Key（预览，只读）/ 属性键 / 明文 / 预览密文；
  可增删行，也可「以 JSON 编辑」导入导出（未知字段拒绝）。表单的全部加密 / 全部解密针对「预览服务器」（勾选的服务器之一）。
- 服务器列表从配置（`env_endpoint`）读取不重复的 host / ip，按 App system 和 envInstance（多选）过滤，每台带 envInstance 标签。
  结果列表有同样的两个过滤（相互独立；记录的 envInstance 取自其服务器）。
- 保存：发送明文，后端按每台勾选服务器各自的 Secret Key 加密，所有行 × 所有服务器一个事务；属性键重复则拒绝。
  后端 CRUD 在 `creed-resource-env-matrix`（`env_aes_record`，Flyway V7/V8/V9）：保存密文、randomkey、**IV 和 salt**
  （V9，按需求）—— 结果列表无需输入即可解密，但数据库副本也因此可以直接解密全部值。
- 结果列表显示每条记录的 Secret Key（及 randomkey），用于核对真实配置文件；可勾选后批量解密
  （记录自身的 Secret Key + 表单中属性键相同那一行的 IV 和 salt）或删除。

### 5.6 Veracode 分析（`/veracode`）
- 后端：`creed-resource/creed-resource-veracode`；调用 Jira 使用 Spring `@HttpExchange`，本地先 mock。Jira 客户端**不校验证书和主机名**（按需求）。
- 报告来源两种（页面上两个标签页）：**上传 Veracode 详细报告**（XML，或打包了 .xml / .xsd 的 ZIP：读取其中所有 .xml，含子目录，其他文件忽略）；
  **Confluence 附件**：输入页面 ID（或粘贴页面链接）列出该页面全部附件，勾选 .xml / .zip（其他类型不可选），由后端下载并分析。
  Confluence 用用户自己的令牌（「Confluence 令牌」对话框，Cloud = 邮箱 + API 令牌，Data Center = 个人访问令牌，可「测试连接」，
  存储方式同 Jira 令牌，请求头 `X-Confluence-Token` / `X-Confluence-User`）；后端未配置 `veracode.confluence.base-url` 时只显示上传。
  两种来源都读取 SCA 部分（对接 Jira）和 SAST 静态分析漏洞（按 CWE + 类别对接 Jira，见下）；报告的影响版本（根节点 `version`，上传前可手工改）**只在表格中展示**，不参与 Jira 查询和创建。
- **Jira 版本**是可搜索的多选下拉（版本多时不撑大页面，列表来自测试连接 / 分析结果）：查找时按所选版本过滤（`affectedVersion in`，不选 = 全部版本），非必填；切换版本会自动重新分析。
  **新建时的版本**是「Jira 字段」栏第一个字段「Jira 版本」（必填，按 Jira 的 `versions` 字段随 `fields` 发送），查询条件正好选一个版本时自动带入。
  查询条件（Jira 版本 / Country）改动时只查一次：下拉框打开期间的点选只改状态，关闭下拉框才提交（关闭状态下删标签或清空则立即提交），
  集合没变不发请求；请求带 `skipSast`，只重查 SCA，页面保留原来的 SAST 结果；后端在 `meta-cache-ttl`（60s）内复用创建界面信息 —— 一次改动 = 1 次 Jira 搜索。
  默认值在后端配置 `veracode.jira.defaults`：`affects-versions`（测试连接后，若页面还没选 Jira 版本且该 Jira 有这些版本则选中，没有则页面不变）、
  `fields`（Component/s 等创建字段，按字段 id 或名称；Jira 没有的取值忽略）。
- 「Jira 设置」卡片顶部是带底色和边框的「查询条件」面板，Jira 版本、Country 两个下拉框带可见标签（问号图标显示说明）；其余选项和按钮在面板下方。
  「Jira 令牌」按钮（带状态标签）在该卡片标题「Jira 设置」紧右侧（mock 标签在标题栏最右）；未配置令牌、令牌被拒或项目 / 问题类型有问题时，
  卡片顶部显示警告 / 错误提示，带「配置令牌」/「查看检查结果」按钮。
  mock 模式的「示例报告」按钮在「报告来源」卡片标题栏右侧（它也是一种报告来源）。
  「Confluence 令牌」按钮在「报告来源」标题紧右侧（只在 Confluence 标签页显示，令牌状态由 `useConfluenceToken` 在页面层持有）；
  未配置或被拒时 Confluence 标签页顶部显示提示，带「配置令牌」/「查看检查结果」按钮。
- **Country** 多选下拉（「查询条件」面板中，Jira 版本右侧）：选项取自问题类型创建界面上的 Country 字段（`veracode.jira.country-field`，
  默认 `Country`，按 id 或名称；没有该字段时下拉框置灰并提示原因，测试连接前提示先测试）；查找时加 `cf[<id>] in (...)`，不选 = 不限；切换后自动重新分析；SAST 也按它过滤（用 SAST 问题类型自己的 Country 字段，SAST 那边没有该字段或没有所选值时只在 SAST 标签页报错）。只改 Jira 版本时才带 `skipSast`。
  只用于查找：新建 Jira 的 Country 取自 Jira 字段栏（`defaults.fields`），不取这里的值。
- 勾选「自动创建缺失的 Jira」时先弹框（危险按钮）提醒会一次性批量创建、需慎重，确认后才勾上，并显示橙色提示标签；分析前仍会再确认一次。
- 按 CVE（无 CVE 时按公告编号）+ Component(s) + 所选 Jira 版本在 Jira 中查找是否存在：
  存在则列出 Jira 编号、状态、优先级、经办人；不存在则可按需创建（单行 / 所选 / 全部缺失，或分析时自动创建）。
- 一行 = 一个 Veracode application + 一个 `cve_id` + 一个组件 `file_name`（同一 CVE 在两个 jar 中是两行、两个 Jira）。
  表格列：状态 / 标题（`cve_id|cwe_id`，缺失为 Unknown）/ 组件文件 / 严重级别 / CVSS / 影响版本 / 描述（完整 `cve_summary`，超过 4 行折叠，可逐行展开 / 收起）/ Jira。
- 按 Jira 标题匹配：CVE 出现在标题任意位置即可（忽略大小写和 `-` `_` 空格，但不会匹配更长的编号）；无 `cve_id` 时按 `Unknown` + `cwe_id`；
  且组件 `file_name` 要作为完整的词出现在标题中（`log4j-api-2.14.1.jar` 或 `log4j-core-2.14.10.jar` 不算），标题模板含 `{file}` 时生效。
- 新建 Jira 标题 `{project} - {cve_id}|{cwe_id} - {file_name}`，`{project}` 为 `veracode.jira.project-name`（不是 Veracode application）；
  label：`veracode`、`{project}`、application label（不含 `cve_id`）（应用别名，如 `GBT-T1-Creed-CCS` → `Creed-CCS`；没有映射时为 `app_name`）；
  描述表格按页面列顺序，含完整 `cve_summary`。
- 可一次上传多个 XML：不同 application 时表格可按 application 过滤、分组（可折叠）；相同 CVE + 相同 jar 的 Jira 已存在时不再重复创建，
  而是给它加上该 application 的 label，并重写描述（不是追加）：每个 application 一张 SCA finding 表格，本次分析中的用新数据，不在本次分析中的保留原表格（行上显示「缺少 label」，按钮为「添加 label 与描述」）。
  SAST 同理，按钮为「同步 label 与描述」：加 label 并按现在覆盖的 application 重写描述，与 SCA 规则一致：不在本次分析中的 application 保留原有的三行、漏洞行和来源（来源行带 application：`Source (名称): …`）。
  按钮按颜色区分：创建 = 蓝色（primary）+ ➕ 图标，添加 label = 橙色 + 标签图标（与「缺少 label」标签、统计卡片同色）；
  工具栏「创建全部缺失」只建缺失的，「全部添加 label 与描述」（SAST：「全部同步 label 与描述」）一键给所有缺少 label 的 Jira 加上，避免遗漏。
- 重新创建：一个漏洞（SCA 或 SAST）已有 Jira、且该行没有创建 / 添加 label 按钮时，**不论 Jira 状态**都显示红色「重新创建」（2026-11-22 起，原来只在全部 Closed / Done 时显示），
  点击后弹框列出已有的 Jira（含状态）并提醒慎重，确认后只为这一行新建（`recreateClosed`，后端只接受单个 id）；批量创建仍视为已存在。
  application 显示在分组（折叠面板）标题上，单个报告时显示在上方的报告表中；只有关闭分组、多个 application 混在一个表里时才显示 application 列。
  查找用批量 JQL 搜索：每 50 条漏洞一次（Data Center `/rest/api/2/search`，Cloud `/rest/api/3/search/jql`）。
- 创建 Jira 使用**用户自己的访问令牌**：页面「Jira 令牌」中配置并「测试连接」（显示令牌对应的用户、是否能访问项目），
  默认存 sessionStorage，勾选「记住」存 localStorage；随请求以 `X-Jira-Token` 发给后端，后端不保存。未配置时创建按钮不可用。
  对话框先选 **Jira Cloud**（邮箱 + API 令牌，另带 `X-Jira-User`，后端以 Basic 认证）或 **Jira Data Center**（个人访问令牌，后端以 Bearer），两者都调用 REST API v2；`base-url` 为 `*.atlassian.net` 时默认选中 Cloud。
  「测试连接」逐项显示检查结果（令牌 → 能否创建该问题类型 → 是否有影响版本字段 → 项目是否有版本），失败项给出在 Jira 中的修复方法；
  问题类型可在对话框中选择（标出哪些类型有影响版本字段），随令牌保存，以 `X-Jira-Issue-Type` 发给后端，默认取 `veracode.jira.issue-type`。
  Jira / Confluence 两个令牌对话框布局相同（`tokenHelp.tsx`）：部署方式 → 「还没有令牌？」说明 + 新标签页打开令牌页面的链接
  （Cloud：id.atlassian.com 的 API 令牌页；Data Center：实例上的个人访问令牌页）→ 邮箱 / 令牌（下方是隐私说明）→ 记住；
  「测试连接」在底部按钮栏，与取消 / 保存并列，「清除令牌」在左侧。
- 页面布局默认与 Ant Design Pro 一致：ProLayout `layout="mix"`，顶部标题栏 + 左侧可折叠菜单（ProLayout 只给第一级菜单画图标，子菜单图标由 `App.tsx` 的 `withMenuIcon` 补上）；可在「整体风格设置」抽屉中修改（见 README 第 8a 节）。
- 表格可按关联 Jira 的属性过滤（状态 / 优先级 / 经办人 / 影响版本，多选），搜索框对 CVE、标题、组件、Jira 号与 Jira 标题做模糊匹配。
- SCA 统计：报告表下方按报告列出 `<software_composition_analysis>` 的统计（第三方组件 / 违反策略及违规组件数 / 黑名单组件）与计数
  （有漏洞的组件 / 漏洞数 / 各严重级别 / 最高 CVSS / 已缓解），多个报告时带合计行。
- SAST（静态分析漏洞，`severity/category/cwe/staticflaws/flaw`）与 SCA **在同一页面**，用标签页「SCA 组件漏洞 / SAST 代码漏洞」区分（`?tab=sast`）：
  - Jira：**未关闭**的漏洞（已缓解、已修复的不建单）按 **CWE + 类别（flaw 的 `categoryname`）** 合并为一个 Jira，跨文件、行号和 application；
    标题 `{project} - CWE-89 - {categoryname}`，**按这个标题查找和创建**（查找不带版本条件）。
  - 项目、问题类型、label 与 SCA 分开，在 `application.yml` 的 `veracode.jira.sast` 配置（`{project}` / label 为 `IDB VERACODE STSA`，
    label 中的空格变为 `_`；另加各 application 的 label，缺少时「添加 label」，与 SCA 一致）；SAST 标签页有自己的影响版本选择（该问题类型要求时必选）和 Jira 字段。SAST 读取 Jira 失败只在 SAST 标签页报错，不影响 SCA。
  - 「SAST 统计」在报告表下方；SAST 标签页里是 Jira 表格（可展开看每处代码）和全部漏洞列表（含已缓解、已修复）。
- 导出到 Confluence：输入父页面 ID（或链接），用用户自己的 Confluence 令牌在其下新建子页面；后端用 Thymeleaf 模板
  （`templates/veracode/confluence-report.html`）生成 `sample/confluence-template.png` 的格式（汇总 / SCA Issues / SAST Issues），
  标题 `{project} - {version} - Reports (SAST,SCA) - {yyyy-MM-dd HH-mm-ss}`（`veracode.confluence.export-title`；project / version 默认取报告的，可在对话框修改）。
  页面底部「Veracode report(s):」附上分析的报告文件（上传的或从 Confluence 取的原文件，作为新页面的附件并链接）。
  SCA / SAST 两个表格按 repository 排序；SAST 的 Details 与页面的「Jira 标题」列相同（按 application 三行）。
- 应用别名（`app_name` → 别名 + 仓库地址；2026-11-13 起在 `/veracode-templates` 的「应用别名」标签页编辑，存数据库，
  `ApplicationAliasesPanel.tsx` + `applicationAliasApi`，整表保存；每行可复制（插在下方，重复的 app_name 标红）；
  导出 JSON = 已保存的内容（与 `GET`/`PUT` 同格式），导入 JSON 按 app_name 合并进编辑中的表格，点保存才写库；原后端配置 `veracode.applications` 已废弃）：页面表格、Jira 描述、
  Confluence 的 Repository 显示别名并可点击跳转，别名也是 Jira label；没有别名时用 `app_name`。
  模版页两个标签页都保持挂载（`hidden`），切换不丢未保存的修改——antd `Row` 自带 `display:flex` 会盖掉 `hidden`，所以外面包一层 `div`。
- Confluence 报告页面：配置 `veracode.confluence.parent-page-id` 时先列出该父页面的子页面（一次调用，最近修改在前），下拉框输入标题在前端过滤，选中后填入页面 ID，再「列出附件」；列出子页面 / 附件时全屏 loading。
- Confluence 附件列表：按上传时间倒序，默认最多 50 个，默认只列文件名含 `dd_MMM_yyyy` 日期且为 `.zip` 的附件（可取消）；
  「报告日期」下拉框按文件名中的日期再筛选（最新在前），列出后默认选最新日期，可选「所有日期」；
  关键字输入框在前端过滤已列出的结果（不调用后端，文件名 / 类型 / 上传者包含全部关键字）。
- 页面顶部是三张独立的 antd `Card`（标题带图标，标题栏用 Card 的语义化 `styles` 填充 `colorFillAlter` 背景；antd 5 只支持对象写法）：「报告来源」（上传 / Confluence 附件标签页）、
  「Jira 设置」（Jira 版本、版本覆盖、自动创建、令牌等工具栏和 Jira 字段）、「报告概要」（有分析结果时：报告表与 SCA / SAST 统计，可点右上角收起 / 展开，状态存 sessionStorage）。
  三张卡片鼠标悬停时有阴影（`hoverable`，光标保持默认，因为卡片本身不可点击）。
  这三张卡片与 SCA「漏洞」、SAST Jira 两张 ProCard 外包一层 `components/BorderBeam.tsx`（Magic UI 的 Border Beam，纯 CSS：`offset-path: rect()` + mask，颜色取主题 token，`delay` 错开；包在卡片外而不是放进卡片，因为「报告概要」收起时隐藏 body；`radius` 要与卡片一致：Card = `borderRadiusLG`（默认），ProCard = `borderRadius`；`prefers-reduced-motion` 或浏览器不支持 `offset-path: rect()` 时不显示）。
- 漫游引导（antd `Tour`，`useVeracodeTour.tsx`）：首次访问播放 `intro`（报告来源 / Jira 令牌 / 查询条件 / Jira 字段 / 引导按钮），首次出现分析结果播放 `results`（报告概要 / 按模版导出 / 创建 / 过滤 / SAST 标签）；关闭时记入 localStorage `veracode.tour`（中途刷新会重播），页头「使用引导」重播全部。步骤按 `data-tour` 属性定位，目标不在页面上的步骤跳过；分析中或有对话框打开时不自动开始。新增步骤：加 `data-tour`、`STEPS` 和 `veracode.tour.<id>.title/description` 中英文案。
- 令牌配置文件（页头「令牌配置」下拉，`tokenFile.ts` + `TokenFileModal.tsx`）：导出 Jira / Confluence 令牌为 JSON（`type: creed-veracode-tokens`，`version: 1`）；用户在导出对话框中选择加密（默认，需两次输入相同密码；WebCrypto：PBKDF2-SHA256 60 万次 → AES-256-GCM，`encrypted` 字段）或不加密（明文 `content`，显示警告）；非安全上下文（非 HTTPS / localhost）不能加密也不能解密。导入只取页面保存的字段（`clean`），按「记住」写入 localStorage / sessionStorage，并像在令牌对话框中保存一样立即测试。「请先配置 Jira 令牌」提示也提供导入按钮。文件不经过后端。
- 上传 / 从 Confluence 分析时全屏 loading（`Spin fullscreen`，上传阶段显示百分比）。
- 新建 Jira 描述的 Source：上传的文件加为 Jira 附件；从 Confluence 下载的给出附件地址和所在页面的链接（`on page [标题|页面地址]`）。
- SAST 标签页「Jira 标题」列按 application 显示三行（`<名称>: <SAST project-name> - <类别>` / `CWE 117 <名称>` / `CWE 117 (Flaw IDs: …)`），
  合并了原「未关闭漏洞」列；Jira 标题本身不变（仍按标题查找），新建的 SAST Jira 在描述开头写同样的三行（按 application）。
- **报告模版**（`/veracode-templates`，`pages/Veracode/templates/`）：上传公司 Excel 模版（.xlsx / .xlsm，导出保留宏与扩展名）→ 后端解析成 JSON → 页面按 Excel 样子渲染（列字母、行号、合并、列宽、粗体、填充色）→
  点选单元格：所在行可设为 SCA / SAST / SCA 统计 / SAST 统计数据行（导出时按条数向下重复，统计每个报告一行，下方内容下移），该行单元格绑定数据集字段；其他单元格绑定汇总字段 → 保存映射
  （后端校验，错误指出单元格）→ Veracode 页面「按模版导出」：重新分析并由后端写入 JXLS 占位符后填充。一行匹配到多个 Jira 时，导出前弹框（`TemplateIssuePickModal.tsx`）让用户为每行选一个（相同 Jira 集合的行一组，默认上次的选择 / 最早的未关闭 Jira，规则与后端 `TemplateFields.pick` 一致），随 `POST /report-templates/{id}/export` 发送；Jira 单元格只写编号，不写链接（原「Jira 链接」字段已并入「Jira 编号」）。位于跨行合并单元格内的行不能设为数据行（页面禁用并提示合并范围，后端同样拒绝）；竖排的一格一值表格绑定汇总字段里的统计合计（`scaStats*` / `sastStats*`，全部报告相加，标签由 `veracode.tpl.statsTotal` 拼出）。
  「按模版导出」是主要导出：按 antd「Gradient Button」示例：大号渐变主按钮与右侧只有箭头的按钮左右拼在一起（`Space.Compact`），两者共用一条渐变（宽度 = 整组宽度，左按钮画开头、箭头画结尾；画在 `::after` 上，因为 antd 在拼接主按钮的第二个的 `::before` 上画分隔线），悬停整组淡出（CSS module `gradientButton.module.css`，项目没有 antd-style），位于 SCA「漏洞」卡片内容区第一行最左（导出组：按模版导出 / 导出 Excel / 导出到 Confluence；同一行右侧是创建 / 加 label 按钮，第二行是状态、application、搜索过滤 —— 卡片标题栏不再放按钮）；渐变按钮直接用上次用过的模版（存 localStorage，按钮上显示模版名），右侧箭头选择模版 / 管理模版。模版和映射存在后端 H2 文件库（`postgres` profile 用 PostgreSQL）。
- 模版上传时全屏 loading 并显示进度（Server-Sent Events：`Accept: text/event-stream` 时上传接口边读边推送 `progress` 事件，
  最后 `done` 返回模版或 `error`）：先是上传字节数，再是后端读取工作簿（第几个 sheet、第几行），最后保存。
  任一 sheet 超出显示范围（100 行 × 60 列，`TEMPLATE_MAX_ROWS` 与后端 `TemplateWorkbook.MAX_ROWS` 保持一致）时，描述区域显示红色 alert 列出这些 sheet 及其实际行列数，「保存绑定」不可用（后端同样拒绝）；
  内容下方只有结果为空的公式 / 空白文本时显示黄色提示（导出时跳过它们，建议在 Excel 中删除）。
- 支持导出 Excel（Severity 按等级填充背景色；*SCA summary* 工作表与页面的 SCA 统计一致；*SAST flaws* / *SAST summary* 两个工作表对应 SAST 部分）。
- 统计卡片（漏洞总数 / 已在 Jira / 缺失 / 已创建）按状态用不同背景色（主题 token）；表格分页受控，默认每页 50 条（20 / 50 / 100 / 200）。
- 刷新页面不丢数据：分析结果、所选 Jira 版本、字段取值、过滤条件、每页条数存 sessionStorage（随标签页关闭清除）；
  结果超出存储配额时只存上传 id，刷新后自动重新分析（后端上传保留 2 小时）。恢复时提示缓存时间，可重新分析或清除。
- 上传报告时显示进度：先显示上传百分比和字节数（XMLHttpRequest，fetch 没有上传进度）；上传完成后显示「正在解析并在 Jira 中查找」的进行中进度条（服务端这一步不报告进度，不显示百分比）。

### 5.7 迁移同步风险（`/migration-risk`）
- 后端：`creed-resource/creed-resource-migration-risk`；RefactoringMiner（目录比较模式）+ JGit + JDT；结果存 PostgreSQL `migration_risk`（也支持 MySQL：`mysql` profile）。
- 两种比较方式：**Git**（repo1 / repo2 / 可选 repo2B 各自选择分支）；**文件夹**（repo1 / repo2 / 可选 repo2B 普通目录，不需要 git）。两个仓库不需要共同的 git 历史。
- **没有基线**：repo1 HEAD 与 repo2（repo2A + repo2B 合并为一个代码库）直接比较。一次 RefactoringMiner 分析（repo1 → repo2）找出移动 / 重命名 / 拆分；
  Java 按类逐个成员比较（格式、Javadoc、import 不算差异），配置项全局逐个 key 比较，pom 逐个依赖比较，`.vm` 先草拟成 `.ftl` 再比较，Camel XML 路由按 route id 跨文件逐步比较，其他文件逐行比较。
  规则表见模块 `README.md` 与页面中的「风险分级规则」。详情行按 `git diff repo1 repo2` 的方向：`-` 为 repo1，`+` 为 repo2。
- repo1 独有行按 `migration-risk.api-rules` 检查需迁移的 API；同一文件中只有 API 命中、没有其他差异时视为迁移的改写，不报告。
- 填写 **release** 时结果写入数据库并归到该 release；每个文件可人工 review：「安全」/「需关注」/「已同步」（可写备注）。
  同一 release 再次分析时，内容没变的文件沿用上次的结论。留空则只分析不保存。
- 「对比视图」：后端 Thymeleaf 页面 `/api/migration-risk/view/diff`，RefactoringMiner 的左右对比（Monaco）视图，左边 repo1、右边 repo2；
  只有一个按钮「repo1 对比 repo2」。基线时代的「上游改动」视图和三方对比视图已去掉。

### 5.8 CCRG 比较工具（`/ccrg/*`）
- 旧 Vue 应用 `ccrg-tool-ui` 的全部页面迁移到此：拉取配置 / 生成报告 / 批量导出 / 跨项目比较 / 快捷跳转 / 安全管理 / 字典管理，
  另新增「生成 YAML」（`/ccrg/yaml`，`pages/Ccrg/Yaml`）：一个或多个来源（批量导出来源的结构，可一键复制；可增删、复制、前移/后移，最多 10 个；宽屏一行两个来源（xl 及以上），合并顺序为先左后右、再从上到下）→ `POST /api/prompt/generate-yaml/merge` → 按列表顺序合并（**后面的来源覆盖前面的**，与 Spring 多个 config location 的规则一致），取值不同的 key 以 `conflicts` 返回并在页面列出 → 生效配置 `.yml`，页面显示 + 下载；`ccrg.yaml` 本地存储由单个对象改为数组（旧格式仍可读取）；排除 ccrg-tool 自身 `classpath:` 的属性源；
  菜单为一个分组。页面布局参考 `ccrg-tool-ui/ui-current.png`：上方查询卡片，下方表格卡片 + 底部操作按钮。
- 后端响应为 `R<T>` 信封 `{code, data, msg}`，成功 `code = 0`；报告下载成功返回文件、失败返回 JSON（HTTP 都是 200），按 content-type 区分。
- 批量导出与跨项目比较共用 `pages/Ccrg/Comparison`（`mode`），差异见 `model.ts`。跨项目比较（2026-11-20，按需求）不在来源之间复制 / 锁定项目、发布目录、国家、应用，可自由比较 SG 与 CN；「生成 HTML 报告」走 `POST /api/prompt/generative/crossover` 发布 Confluence 页面（与生成报告同一流程），zip 下载另有按钮。生成报告（`/ccrg/report`）同样有「下载 HTML（zip）」（`POST /api/prompt/generative/download`，服务端按 instance matrix 展开组合后复用批量导出的 zip）和发布后的链接弹框。各页面保存的表单使用各自的 localStorage 键。
- 详细说明见 `README.md` / `README.zh-CN.md` 的「CCRG 比较工具」一节。

### 5.9 JSON Schema 工具（`/json-schema`）
- 开发阶段使用：`openapi.yaml` → JSON Schema → 样例 JSON；JSON → JSON Schema；校验 JSON 是否符合 schema。
- **只有校验在后端**（`POST /api/env-matrix/json-schema/validate`，`creed-resource-env-matrix`，networknt `json-schema-validator` 3.x）；
  解析 OpenAPI、转换、生成样例、推断 schema 都在浏览器中完成。前端不再装第二个校验器（Monaco 的 JSON 服务只做语法检查）。
- OpenAPI 3.0 → draft-04（`nullable`、`example`、OpenAPI 专有 format 的转换），3.1 原样（= 2020-12）；Swagger 2.0 拒绝。
  组件 schema 复制到 `$defs` / `definitions` 并保留引用（递归模型可用）。请求方向去掉 `readOnly` 属性、响应方向去掉 `writeOnly` 属性
  （`properties` 与 `required` 一起），由前端完成。规则见 `README.md` / `README.zh-CN.md` 的「JSON Schema 工具」一节，改动时同步。
- 校验：版本取 `$schema`，否则用页面选择（默认 2020-12）；format 断言默认开启；JSON 语法错误（含重复键）判为不合法并给出行列；
  schema 不可用（含任何一处无法解析的本文档 `$ref`）为 422；外部 `$ref` 只能指向请求 `resources` 中随附的文档，其他一概不加载。mock 返回 501。
- **公共部分**（JSON → Schema 标签页，`pages/JsonSchema/common.ts`）：多份报文共有的外层结构（`serviceRequestHeader.requesterContext`、
  `serviceRequestBody.profile.customerInfo`）不在每个 schema 里重复。三种来源：粘贴「通用 JSON」（叶子对象 + 可选外层对象成为 `$defs` 条目）、
  顶层数组多份样例里**识别出的候选**（同名且字段相似度 ≥ 0.6、出现在 ≥ 2 份样例）。通用 JSON 有两种输出：放进本 schema 的 `$defs`，
  或**放进单独的 base.json**：结果形如 `{ $schema, $id, allOf: [{ $ref: "common/base.json#/$defs/Envelope" }, { 报文多出的属性 + required }] }`，
  base.json 作为第二份输出显示。`$id` 与路径是可编辑的示例值，**不从后端读取、后端也不存储**；校验时页面把 base.json 放进请求的
  `resources`（按其 `$id`）一起发送。改动时同步 README。
- **字段规则**（`pages/JsonSchema/fields.ts`）：必填字符串默认加 `minLength: 1`（可选「也不能只有空格」= `pattern: "\\S"`），
  **可选字段出现时允许为空**（按需求）；字段表按路径覆盖必填 / 不能为空 / 可为 null，可粘贴字段清单（`路径<Tab>Y/N`）。
  规则先作用于通用 JSON 的整体推断结果再切出公共部分，所以 base.json 里同样带约束。
- 多份样例（顶层数组）交给校验时**逐份校验**；目标版本非 2020-12 时 base.json 一起转换、`$ref` 改为 `#/definitions/…`；
  候选按应用字段规则后的 schema 切出，约束不一致的节点不替换（`common.ts` 的 `CONSTRAINTS`）。
- 两个生成标签页有「目标版本」下拉框：按关键字转换（不只改 `$schema`），降级丢失的关键字逐条列出；样例与版本无关。
- 通用部分（版本列表与 URI、JSON Pointer、子 schema 遍历、版本转换）在 `src/common/jsonSchema/`，生成与校验都从这里引用，不要在页面里再写一份。
  测试：`npm run test:json-schema`（node:test，无需额外依赖）。
- Monaco 本地打包（不走 CDN），页面懒加载；编辑内容存 sessionStorage。

### 5.10 依赖对比（`/dependency-diff`）
- 两份 `creed-dep-report` JSON（`.support/legacy-upgrade/dep-report.sh` = `mvn dependency:list` 的解析结果）左右对比：升级 / 降级 / 删除 / 新增 / 疑似改名（javax → jakarta、group 搬家、已知改名表）。
- 纯前端，文件不上传；疑似改名可人工「已确认」或「不是同一个库」（拆开），标记按报告对存 localStorage，可导出。
- 规则见 `README.md` / `README.zh-CN.md` 的「依赖对比」一节，逻辑在 `pages/DependencyDiff/diff.ts`（`npm run test:dep-diff`）。

## 6. 命令

```bash
npm install
npm run dev                                        # 启动 UI（:5173），后端取自 .env
npm run mock                                       # 无需数据库的 mock API（:3001）
npm run dev:mock                                   # 让 UI（含 Splunk）全部连 mock
VITE_API_TARGET=http://localhost:3001 npm run dev  # 让 UI 连 dev profile（Splunk 仍走 :3002 的 BFF）
npm run bff                                        # BFF（:3002）：dist/ + Splunk + /api 代理
npm run test:server                                # Splunk 会话代理的 node:test 测试
npm run test:json-schema                           # JSON Schema 工具的 node:test 测试（通用代码 + 生成器）
npm run test:dep-diff                              # 依赖对比的 node:test 测试
npm run build && npm run package:bff              # 部署包 release/env-matrix-bff/（详见 DEPLOY.zh-CN.md）
```

- 矩阵视图：`http://localhost:5173/`
- 拓扑图：`http://localhost:5173/topology`

**`npm run dev` 默认连的不是 mock。** 提交在仓库里的 `.env` 是
`VITE_API_TARGET=https://localhost:18095`，即该模块常规的 HTTPS 实例。后果是：只要那个实例在跑，
界面就有数据，一个没重启的旧后端看起来和前端坏掉完全一样 —— 排查问题前先确认代理指向。

## 7. 约定（给 Claude 的工作准则）

- 基于Ant Design Skills
- 前端文案保持中英文一致风格创建中英文的文档。
- 每次代码调整完成之后，将文案文档做出相应的更新
- 新增维度取值时，同步更新本文件第 2 节的数据模型表。
- 类型检查用 `npm run typecheck`（即 `tsc -b`）。**不要用 `tsc --noEmit`** —— 根 `tsconfig.json`
  是 solution 形式，`--noEmit` 不跟随 project references，满是错误也会返回 0。
