# 环境映射矩阵（Env Matrix Viewer）

[English](./README.md)

环境 **主机 / IP / 端口** 映射矩阵 —— 用于查看和编辑 `CCS` / `MS` / `AliYunTeir` / `TencentTeir`
在 `SIT` / `UAT` / `NFT` / `PROD` 各环境下的端点配置。

这个工具的核心目的是**排查冲突**：一眼看出哪些本应互不相同的端点，实际解析到了同一个地址。

| | |
|---|---|
| 前端 | React 19 + TypeScript + Vite 8 + Ant Design 5 / Ant Design Pro 组件 |
| 后端 | [`creed-resource-env-matrix`](../creed-resource/creed-resource-env-matrix)（Spring Boot 4.1、PostgreSQL） |
| Mock 后端 | `server/index.js` —— 契约完全一致，无需数据库 |
| BFF | `server/bff.js` —— 托管 `dist/`，**负责 Splunk 会话代理**（`server/splunk/`），其余 `/api` 反向代理到后端 |

---

## 1. 快速开始

### 方式 A —— Mock 后端（无需数据库、无需 JDK）

```bash
npm install
npm run mock       # 终端 1 —— Mock API 运行在 :3001（含 Splunk 会话代理，始终为 mock）
npm run dev:mock   # 终端 2 —— UI 运行在 :5173，两个代理目标都指向 :3001
```

（直接 `npm run dev` 连不到 mock —— 见下面的《`npm run dev` 实际连的是哪个后端》。）

### 方式 B —— 真实后端（PostgreSQL）

```bash
# 1. 首次需要创建数据库
docker exec creed-artifactory-db createdb -U artifactory env_matrix

# 2. 在 :3001 启动后端（明文 HTTP；首次启动 Flyway 会自动建表并写入种子数据）
cd .. && mvn -pl creed-resource/creed-resource-env-matrix spring-boot:run \
  -Dspring-boot.run.profiles=dev -Dspring-boot.run.workingDirectory="$PWD"

# 3. 在 :3002 启动 BFF —— Splunk 页面调用它（审计默认存内存；SPLUNK_AUDIT_STORE=pg 或 mysql 时写入数据库）
npm run bff

# 4. 启动 UI，并把代理指向 :3001
VITE_API_TARGET=http://localhost:3001 npm run dev
```

浏览器打开 <http://localhost:5173/>。

### 方式 C —— 部署形态：BFF

```bash
npm run build
cp .env.server.example .env.server.local   # 填入密钥；已被 git 忽略
npm run bff                                # :3002 —— dist/ + Splunk 会话代理 + /api 反向代理
```

<http://localhost:3002/> 一个进程搞定：`/api/env-matrix/splunk/*` 由 BFF 自己处理，其余 `/api/*`
反向代理到 `ENV_MATRIX_API_TARGET`（默认 `https://localhost:18095`，除非设置
`ENV_MATRIX_API_INSECURE=false`，否则不校验证书），其他路径返回 `dist/`，前端路由回落到
`index.html`。审计默认存在内存中；`SPLUNK_AUDIT_STORE=pg` 或 `mysql` 时写入数据库，连不上数据库则拒绝启动。

**完整的 编译 → 打包 → 运行 指南（systemd、Docker、反向代理、检查清单、故障排查）：[DEPLOY.zh-CN.md](./DEPLOY.zh-CN.md)。**

### `npm run dev` 实际连的是哪个后端

**仓库里提交的 `.env` 指向的是 HTTPS 配置，不是 mock：**

```
VITE_API_TARGET=https://localhost:18095
VITE_SPLUNK_TARGET=http://localhost:3002
```

因此直接 `npm run dev` 会把 `/api` 代理到 **:18095** 上的 `creed-resource-env-matrix`
（`primary` / `secondary` / `cloud`；`vite.config.ts` 里的 `secure: false` 才让 Creed-CA 自签证书
可用）。上面 A、B 两种方式都监听 **:3001**，需要把目标改回去：

```bash
VITE_API_TARGET=http://localhost:3001 npm run dev
```

排查「改了没生效」之前值得先确认这一点：只要 HTTPS 后端在跑，无论有没有启动 `npm run mock`，界面都
会正常显示数据 —— 于是一个没重启的旧后端，看起来和前端坏掉一模一样。shell 里导出的
`VITE_API_TARGET` 优先于 `.env`，两者都由 `vite.config.ts` 中的 `loadEnv` 读取。

`/api/env-matrix/splunk` 单独代理到 `VITE_SPLUNK_TARGET`：Java 服务已不再提供这些接口，由 BFF
（`npm run bff`，:3002）或 mock（:3001）应答 —— `npm run dev:mock` 会把两个目标都指向 mock。

### 脚本

| 脚本 | 作用 |
|---|---|
| `npm run dev` | Vite 开发服务器（`:5173`），将 `/api` 代理到 `VITE_API_TARGET`（`.env`：`https://localhost:18095`） |
| `npm run dev:mock` | 等同 `npm run dev`，但 `VITE_API_TARGET` 与 `VITE_SPLUNK_TARGET` 都指向 mock（`:3001`） |
| `npm run mock` | Node Mock API（`:3001`，可用 `PORT=…` 修改） |
| `npm run bff` | BFF（`:3002`，可用 `BFF_PORT` 修改）；会加载 `.env.server.local`，全部变量见 `.env.server.example` |
| `npm run package:bff` | 把 `dist/` 和 BFF 复制到 `release/env-matrix-bff/`，只安装 `pg` —— 见 [DEPLOY.zh-CN.md](./DEPLOY.zh-CN.md) |
| `npm run test:server` | 用 `node --test` 跑 Splunk 会话代理的测试（`server/**/*.test.js`） |
| `npm run test:json-schema` | 用 `node --test` 跑 JSON Schema 工具的测试（`src/common/jsonSchema`、`src/pages/JsonSchema`） |
| `npm run test:dep-diff` | 用 `node --test` 跑依赖对比的测试（`src/pages/DependencyDiff`） |
| `npm run build` | 类型检查并产出 `dist/` |
| `npm run typecheck` | 仅做类型检查 |

---

## 2. 数据模型

一个**端点（endpoint）**由七个维度唯一标识，并映射到一组 `host` / `ip` / `port`。

| 维度 | 取值示例 |
|---|---|
| 应用系统 App system | `CCS`、`MS`、`AliYunTeir`、`TencentTeir` |
| 环境层级 Tier | `SIT`、`UAT`、`NFT`、`PROD` |
| 环境实例 Env instance | `SIT1`–`SIT2`、`UAT1`–`UAT3`、`NFT1`、`PROD1` |
| 国家/地区 Country | `CN`、`SG`、`MY`、`HK`、`GD`、`ID` |
| 服务 Service | `MS1`–`MS6`、`CCS1`–`CCS6`、`AliYunTeir1`–`AliYunTeir4`、`TencentTeir1`–`TencentTeir3` |
| 实例 Instance | `Green`、`Green2`（主备 Active-Standby） |
| 协议 Scheme | `http`、`https` |

`scheme` 是**身份的一部分**：同一个服务同时暴露 http 和 https 端点是合理的，这属于两条记录，而不是重复。

维度取值以纯文本存储，不使用枚举。`GET /api/env-matrix/dimensions` 会根据实际存在的数据推导出 UI 的
过滤选项，因此新增一条带有新国家或 `UAT6` 的记录后，下拉框会自动扩展，无需改代码。

---

## 3. 冲突

冲突指的是：在本应唯一的范围内，两个端点解析到了同一个地址。系统会独立检查两个键：

- **`host:port`** —— 最直观的冲突，两个逻辑端点指向同一个监听器；
- **`ip:port`** —— 被 DNS 掩盖的冲突，两个主机名解析到同一个地址。

### 唯一性范围

「本应唯一的范围」是显式且可配置的 —— `env-matrix.conflict.scope`：

| 范围 | 含义 |
|---|---|
| `TIER_ENV`（默认） | 在单个 `tier/envInstance` 内唯一，例如 `UAT/UAT1` |
| `TIER` | 在整个环境层级内唯一，即 `UAT1`…`UAT5` 之间不得重叠 |
| `GLOBAL` | 在整个环境体系内全局唯一 |

默认配置**刻意不会**把「同一地址在两个不同环境中复用」判为冲突 —— 环境相互隔离本来就是这个目的。
但仅 `scheme` 不同的端点**会**冲突：一个端口不可能同时提供 http 和 https 服务。

冲突检测基于**过滤后**的数据集运行，因此高亮结果始终能由当前屏幕上的行来解释。把过滤条件收窄到冲突
的一侧，该冲突就会消失。

种子数据中包含四处**刻意植入**的冲突（见 `note` 列），以保证全新数据库下冲突面板不为空。

---

## 4. 健康检查

健康状态默认由**后端模拟**（`env-matrix.health.mode=mock`）：结果是 `host:port` 与一个可轮换种子的
纯函数，不产生任何网络流量。矩阵描述的环境通常是本进程无法访问的，真实探测只会返回一整片 `DOWN`，
没有任何信息量。

模拟状态在多次调用之间**保持稳定**是刻意设计的 —— 如果每次渲染都重新随机，矩阵就会不停闪烁。点击
**重新检查**会轮换种子，从而以确定性的方式改变结果。

设置 `env-matrix.health.mode=real` 可改为对 `ip:port` 做 TCP 连接探测。它只能证明端口有监听，并不能
说明端口背后的服务是否健康。UI 始终显示当前模式，避免把模拟出来的绿色对勾误当作真实可达性报告。

Mock 服务器移植了 Java 的 `String.hashCode` 实现，因此在相同种子下，同一个 `host:port` 在两套后端中
返回**完全相同**的状态。

---

## 5. 页面

### 矩阵视图（`/`）

`service` 为行、`country` 为列。每个单元格汇总该交叉点上的所有端点 —— 通常是主备实例乘以在用的协议
—— 并显示协议、端口、实例和健康状态圆点。

- 支持按任意维度过滤；`scheme` 是「全部 / http / https」三态控件。
- 冲突单元格会高亮并带角标，冲突端口以红色显示。
- **冲突单元格**开关可隐藏所有无冲突的行。
- 冲突面板列出每个冲突地址，以及占用该地址的端点明细。

首次加载时默认选中第一个环境实例。若不过滤，每个单元格都会堆叠所有环境的端点，表格将无法阅读。该默
认值是一个可见、可清除的过滤条件，而不是隐藏的查询参数。

### 拓扑图（`/topology`）

把当前过滤出的切面画成图。每个 endpoint 一张卡片——服务名、`ip:port`、实例、协议,左侧色条表示健康
状态——先按参与者装进虚线分组框,这些分组框再按应用系统装进外层分组框。

四种连线,工具栏可逐个开关:

| 连线 | 含义 | 来源 |
|---|---|---|
| 实线箭头 | 声明的依赖,参与者 → 参与者 | 一行 `env_release_link` |
| 灰虚线 | 两个 endpoint 落在同一个 `host` 上 | 由 `/endpoints` 推导 |
| 蓝点线 | 两个主机名解析到同一个 `ip` | 由 `/endpoints` 推导 |
| 红虚线 | 同一个 `host:port` 或 `ip:port` 被占用两次 | `/conflicts` |

**整页显示**（工具栏「适应画布」右侧）把图和右侧详情铺满整个窗口，并请求浏览器全屏；按 Esc 或再点一次按钮退出（有对话框打开时第一次 Esc 先关对话框）。

**箭头是声明出来的数据,不是观测到的。** `env_endpoint` 记录的是地址,没有任何一列表达「A 调用 B」。
连接关系有自己的表,在 **配置编辑 → Release 拓扑** 页维护。

一个 **release** 是一组被命名的环境切面加上它们之间的连接:

| 表 | 内容 |
|---|---|
| `env_release` | 名称、环境层级(仅作标签)、状态(`DRAFT`/`ACTIVE`/`ARCHIVED`) |
| `env_release_node` | 一个 **参与者** —— `(应用系统, 国家/地区, 环境实例)`,以及画在哪里(`layer`、`sort_order`) |
| `env_release_link` | 两个参与者之间的连接,以及 `direction` |

**本页必须选定一个 release。** 连接之所以不能只写两个应用系统,是因为同一个应用系统可以在一条链里
出现两次:

```
SG CCS SIT3  →  Global-CCS SIT2  →  CN CCS SIT5
```

所以拓扑图的节点是一个 *切面*,而 release 负责说明哪些切面属于一起。这也正是让其他维度保持正交的
方式 —— 国家/地区、环境实例、服务、实例都只是纯数据,仅由 release 串联起来。

每个参与者会收拢匹配其切面的 endpoint;`country = '*'` 表示「不区分国家」,匹配所有区域。没有任何
匹配 endpoint 的参与者画成**虚线占位节点** —— 「已接入拓扑」与「已录入矩阵」之间的这个缺口,正是这
个工具要暴露的东西。当前视图中不属于任何参与者的 endpoint 会以横幅计数提示,而不会画出来。

按国家/地区或环境实例收窄只过滤*框内的 endpoint*,绝不过滤连接关系 —— 否则一条连接会因为无关的过滤
条件而消失。

列的顺序由连接本身推导:`rankParticipants` 按存储的 `source -> target` 方向做最长路径分层,所以
流向轴本身就是层级关系。`direction` 不参与分层 —— 把双向连接当成两条边会让每一对都成为环。两种布局:
**分层** 与 **按系统聚类**,坐标都由 `pages/Topology/buildGraph.ts` 计算,不走 G6 布局。

#### topology 与 endpoint 之间的推导关系

本模块的两半记录的是两类不同的事实,而图是二者的连接(join)。`env_endpoint` 说明的是**某个东西在
哪里应答**;它里面没有任何一列、也没有任何可以从 host / port 算出来的东西,能说明「A 调用 B」。
`env_release_node` / `env_release_link` 说明的是**谁与谁通信**,而它们完全不知道地址。两张表之间
**故意不设外键**。

图上的每一样东西,要么直接来自其中一张表,要么来自作用在其上的一条规则:

| 图上元素 | 来源 | 规则 |
|---|---|---|
| Endpoint 卡片 | 过滤结果中的一行 `env_endpoint` | 只有被某个参与者认领时才画出来 |
| 虚线占位节点 | 一行 `env_release_node` | 该参与者没有匹配到任何 endpoint |
| 参与者分组框 | 一行 `env_release_node` | 无论有没有 endpoint 都会画 |
| 分组框画在哪 | `env_release_node.layer` / `.sort_order` | 覆盖该参与者由连接推导出的层级 |
| 应用系统分组框 | 参与者分组框 | 按 `appSystem` 聚类 —— 仅是展示层 |
| 实线箭头 | 一行 `env_release_link` | 画在分组框之间,绝不画在卡片之间 |
| 灰虚线 | endpoint | 同 `host`,按端口串成链 |
| 蓝点线 | endpoint | 同 `ip` 不同 `host`,每个主机名取一张代表卡片 |
| 红虚线 | `GET /conflicts` | 冲突由后端判定,图只负责画 |
| 层级(列 / 行) | 连接关系 | 按 `source -> target` 做最长路径,见下 |
| Endpoint 计数、「未认领」横幅 | endpoint | 没有被任何参与者认领 |

**认领规则**就是这个 join 的全部,而且只有一个方向 —— 由参与者去认领 endpoint:

```
参与者(应用系统, 国家/地区, 环境实例)  ⟕  endpoint(应用系统, 国家/地区, 环境实例)

参与者的 country = '*' 匹配所有国家/地区
第一个匹配上的参与者胜出;排序时具体切面排在通配切面之前
```

读图之前值得先知道由此带来的三个后果:

- **没有被任何参与者认领的 endpoint 不会出现在画布上**,而是记入横幅计数 —— 这说明的是 release
  没有覆盖到它,而不是这个 endpoint 有问题。
- **没有匹配到 endpoint 的参与者仍然会出现在画布上**,画成虚线占位节点。「已接入拓扑」与「已录入
  矩阵」之间的这个缺口,正是这个工具要暴露的东西。
- **endpoint 过滤条件永远不影响连线。** 它改变的是分组框里有哪些卡片;分组框、箭头和分层只按
  release id 拉取。

**分层**只由连接关系推导,不看别的:

```
layer(p) = 0                          若没有任何声明的连接指向 p
         = max(layer(source)) + 1     对每条 source -> p 的连接取最大值
         (回到当前路径上的边会被跳过,因此用户声明出来的环不会让遍历挂死)
```

`direction` 不参与:它只决定箭头样式,而把 `BIDIRECTIONAL` 当成两条边会让每一对都变成二元环,分层
也就无从谈起。

在此基础上,参与者可以被**钉住**:`env_release_node.layer` 替换该参与者的层号,其下游仍留在连接关系
给出的位置上。`null`(每个参与者的初始状态)表示「按连接推导」,而且不能用 `0` 表达 —— `0` 是「第 0
列」。`sort_order` 对另一条轴做同样的事,应用系统整体移动(一个聚类取其成员中最小的 sort_order)。
两者都在图上的 **层级与顺序** 对话框里编辑。

反方向的推导一概不存在:新增 endpoint 不会产生参与者或箭头,新增连接也不会产生 endpoint。图上关于
「谁调用谁」的一切,都是有人在 **配置编辑 → Release 拓扑** 页里录进去的。

#### 读图控件

| 控件 | 作用 | 保存在 |
|---|---|---|
| **分层 / 按系统聚类** | 沿一个轴展开层级,或每个应用系统一块 | 当前浏览器 |
| **→ ← ↓ ↑** | 分层视图的流向;第 0 层位于箭头的尾端 | 当前浏览器 |
| **按应用系统分组** | 为同一应用系统的参与者画一个外框,并把它们排在一起 | 当前浏览器 |
| **层级与顺序** | 把参与者钉到指定层级,或调整应用系统在垂直轴上的先后顺序 | release |

这里的分界是「读图的人怎么看」与「这张图说了什么」。方向与应用系统外框属于阅读习惯,保存在
`localStorage`,换 release 也保留;而钉住的层级是对这套环境的一个判断 ——「不管连接怎么画,这个切面
就是独立的一步」—— 所以它属于 release 本身,存在 `env_release_node.layer` / `.sort_order`,下一个
打开这个 release 的人看到的是同一张图。

**层级与顺序**对话框把改动暂存,由一次 **保存** 一起写入;在保存落地之前,后面的图不会动。写入走的是
配置编辑页同一个具有权威性的 `PUT /releases/{id}/topology`,因此它会把该 release 的整份拓扑原样重发,
只替换这两个字段。清空单元格(`自动`)即把该参与者交还给推导出的分层,**全部重置**则交还整个
release —— 两者都仍需保存。

由于同一个应用系统完全可能出现在多个层级上,分层视图里的应用系统分组框是按 *(应用系统, 层级)* 来
分的:第 0 列的 `SG CCS SIT3` 和第 2 列的 `CN CCS SIT5` 是两个框,而不是一个横跨中间所有内容的
大框。

### 配置编辑（`/config`）

分为两个标签页。

**Endpoint** —— 完整的端点表格，支持新增 / 修改 / 复制 / 删除，然后点击**保存到数据库**。
行内的**复制**会打开以该行取值预填的新增对话框，确认后才会添加。只要副本的 **主机名 + IP** 与表格中已有的
某一行相同，就无法确认 —— 需修改其中之一。这项检查只属于复制对话框：保存仍按七个维度校验身份，新增和修改
不受影响，因为同一服务的 http 与 https 监听本来就共用同一个 主机名 + IP。

保存会写入**整张表**：在界面上移除的行会从数据库中删除。因此该页面始终加载完整、未经服务端过滤的数据，
并在客户端做筛选 —— 提交一个被过滤过的子集会导致过滤掉的数据被删除。实际未发生变化的行既不会计数也
不会写库，所以只改一个字段时提示的是「更新 1 条」而不是「更新 1235 条」。

校验失败会返回 `422` 并携带逐行错误，且**不写入任何数据** —— 整次保存是一个事务。

**Release 拓扑** —— 左侧 release 列表，右侧选中 release 的参与者与连接，一个保存按钮。保存只对该
release 具有权威性：在此删除的行会从数据库中删除，其他 release 完全不受影响。

参与者用自由输入编辑（尚无 endpoint 的切面是合法的，会显示为占位节点）；连接的两端从本 release 的
参与者中选取，所以必须先有参与者才能连线。`layer` 与 `sort_order` 在这里不可编辑 —— 层级只有放在周围
的分组框旁边才有意义，所以它在图上设置 —— 但这一页保存时会原样带上它们：保存对整个 release 具有权威性，
漏掉这两个字段就等于清掉别人排好的层级。刚添加、尚未保存的参与者同样可选 —— 编辑器会把它作为
`ref` 提交，由保存时解析成新行的 id。同时声明 `A → B` 和 `B → A` 会被拒绝，双向连接请用
`BIDIRECTIONAL`。

### Splunk 会话（`/splunk`）

一个凭据代理：共享的 Splunk 账号保存在 **Node BFF**（`server/bff.js`，代码在 `server/splunk/`），
用户拿到可用的 Splunk Web 会话，却始终看不到密码。它原先位于 `creed-resource-env-matrix`，
Java 服务现已不再提供这些接口。

1. **一次性验证码。** 标准 TOTP（RFC 6238，HMAC-SHA1，6 位，30 秒一个窗口，前后各允许 1 个窗口的
   误差）。左侧卡片按**服务端**时钟倒计时；由于开启了 `ENV_MATRIX_TOTP_EXPOSE_CODE`，页面会轮流
   显示当前验证码 —— 因此任何能打开本页的人都能通过校验。关闭它，验证码就必须来自用
   `ENV_MATRIX_TOTP_SECRET` 绑定的身份验证器 App。一个验证码**只能使用一次**；同一地址一分钟内输错
   5 次，之后一分钟内返回 `429`。
2. **登录 Splunk。** **登录目标**下拉框列出 BFF 配置的各个 Splunk 实例（`SPLUNK_TARGETS=SIT,UAT`，
   每个目标配置 `SPLUNK_TARGET_<ID>_LOGIN_URL` / `_USERNAME` / `_PASSWORD`；未设置时只有一个 `default`
   目标，取自 `SPLUNK_LOGIN_URL` / `SPLUNK_USERNAME` / `SPLUNK_PASSWORD`）。选择后页面显示该目标的登录地址和
   **前 3 个字符打码**的用户名（`admin` → `***in`），BFF 登录时也随之换成该目标的账号。密码不会离开服务端；
   页面既不显示密码，也不显示 session / script cookie 名称（请求仍会带上该目标的 cookie 名称；审计详情中的
   用户名同样打码，cookie 名称不显示）。所选目标按浏览器
   记住。缺少地址、用户名或密码的目标会被标出，且无法提交。这些都在校验验证码**之前**检查：未知目标返回
   `400`，未配置齐全返回 `503`，两种情况验证码都不会被消耗。验证码通过后，BFF 先 `GET` 登录页拿到 `cval`
   cookie，再把 `username=…&password=…&cval=…` 以表单 `POST` 到该目标的登录地址，**不跟随重定向**
   （cookie 在 303 响应上），从 `Set-Cookie` 中读取 `splunkd_8000`。**默认不校验 Splunk 的 TLS
   证书**（`SPLUNK_TLS_INSECURE=true`：既不校验证书链，也不校验主机名）；设为 `false`（私有 CA 再配
   `SPLUNK_CA_FILE`）即开启校验。
3. **脚本。** 该值以脚本形式返回，粘贴到 Splunk 页面的开发者工具控制台执行：
   `document.cookie = "splunkd_8089=<值>; path=/; Secure; SameSite=Lax";` 读取的 cookie 名与写入的
   cookie 名是两个独立配置（`SPLUNK_SESSION_COOKIE` / `SPLUNK_SCRIPT_COOKIE_NAME`），均可按目标覆盖
   （`SPLUNK_TARGET_<ID>_…`），并可在页面上为单次登录修改。
   **Tunnel：** 配置了 `SPLUNK_TARGET_<ID>_TUNNEL=<server-host>:3000` 的目标会显示「通过 tunnel」开关 ——
   开启后 BFF 的连接打到 tunnel，而请求仍指向登录地址的主机（`Host` 头与 TLS SNI），等同 curl `--connect-to`。
4. **审计。** 每一次验证码校验、每一次 Splunk 调用都记一行审计 ——
   结果、原因、客户端地址、`X-Forwarded-For`、User-Agent、时间窗口、Splunk 状态码、耗时。同一次请求的
   两行共享一个关联 ID。cookie 本身**从不**保存 —— 只保存其 SHA-256 的前 16 个十六进制字符，足以与
   Splunk 自身日志中的会话对应。审计是强制的：写不进审计行时请求直接失败，绝不签发未记录的会话。
   **存到哪里由 `SPLUNK_AUDIT_STORE` 决定：** `memory`（默认 —— 保留最新 500 条，重启即丢失）、
   `pg`（PostgreSQL 的 `splunk_broker.splunk_audit`）或 `mysql`（`SPLUNK_DB_URL` 所指数据库中的
   `splunk_audit`，MySQL 8 / MariaDB 10.5+）；后两者的连接参数都是 `SPLUNK_DB_*`。

**密钥**来自环境变量；`ENV_MATRIX_TOTP_SECRET`、`SPLUNK_PASSWORD`、`SPLUNK_DB_PASSWORD` 也可以用
`NAME_FILE`（存放该值的文件 —— Docker / Kubernetes secret、Vault agent 输出文件）。`npm run bff`
还会加载 `.env.server.local`；全部变量见 `.env.server.example`。

**真实调用由开关控制。** `SPLUNK_ENABLED` 默认 `false`：客户端直接返回伪造的 `mock-…` 值，不发出
任何请求。Node mock 始终伪造，且审计只保存在内存中。页面会把 mock 值明确标注出来。

**为什么用独立 schema**（仅 pg）。 审计表是 `splunk_broker.splunk_audit`，而不是 `public.splunk_audit`：
后者是 Java 模块的 Flyway V6，无法从该模块删除；如果 Node 先建出同名表，全新数据库上 V6 就会失败。
BFF 首次启动时会把 `public.splunk_audit` 中已有的记录复制一次过来，原表保持不动 —— 确认无用后可手动删除。

验证码一经校验即被消耗，因此遇到「已使用」或 Splunk 调用失败时，页面会清空输入框并提示等待下一个验证码。

**由 `creed-gateway-proxy` 提供时**（API 见 `creed-gateway-proxy/docs/splunk-api.md`），页面还会：
- 按所选登录目标显示它自己的禁止时段（`targets[].block`，支持每日时段与 `2026-11-16 20:00:00 - 2026-11-20 00:00:00`
  这样的日期区间）；下拉框中当前不可用的目标带红色标签；恢复时间不在今天时带上日期；
- 目标不在允许时段内时（`reason = not_available`），提示「当前不开放」和恢复时间，**不显示允许时段本身**。
  允许时段只能通过带 token 的管理 API 修改，页面上没有入口；
- 在登录目标下方显示「当前客户端」：服务器看到的 IP 及其反向 DNS 主机名；审计表的「客户端」列同样显示主机名。

Node BFF 和 mock 不返回这些字段，页面在那种情况下的表现和以前一样。

### AES 加解密（`/aes`）

对配置值加密或解密，并**按服务器**保存密文，用来核对真实配置文件中应有的内容。布局遵循
`creed-resource-env-matrix/docs/design.png`：上方是密钥与取值，左下是服务器列表，右下是已保存的结果。

**算法** —— 与真实配置文件使用的规则一致；Java 服务（`AesCryptoService`）与 node mock（`server/aes.js`）
完全相同，由同一个测试向量锁定，`openssl kdf PBKDF2` + `openssl enc` 可复现：

```
Secret Key = randomkey + host + ip                          直接拼接，无分隔符
key        = PBKDF2WithHmacSHA256( UTF-8(Secret Key),
                                   UTF-8(salt), 65536, 256 ) 32 字节 -> AES-256
iv         = UTF-8(Initialization Vector)                   正好 16 字节
ciphertext = Base64( AES/CBC/PKCS5Padding(key, iv, UTF-8(明文)) )
```

- **Secret Key 不是输入项**，而是按服务器推导出来的，所以**同一个值在每台服务器上的密文都不同**。
  由于是直接拼接，(randomkey, host) 为 `("ab", "c…")` 与 `("a", "bc…")` 时得到同一个密钥。
- **IV 按 UTF-8 字节计数**，不是按字符：输入框显示 `n / 16`，一个汉字算 3 个字节。
- **salt 必填**（任意非空文本，按 UTF-8 字节使用）；缺失时返回 400 并指明 `salt`，与 IV 错误一样。
- **保存的内容：** 每条记录的密文、randomkey、**IV 和 salt**（V9，按需求保存），因此结果列表无需任何输入即可解密。
  IV 和 salt 不写日志、不放进 URL。需要注意：Secret Key 由已保存或公开的数据（randomkey、host、ip）构成，IV 和
  salt 也已保存，所以**拿到 `env_aes_record` 的副本（或任何备份）就能解密其中全部的值**，应当把这张表视同明文。
  V9 之前保存的记录没有 IV / salt，解密时使用表单中的值。
- CBC 没有完整性校验：密钥错误几乎总会被识别（填充错误或结果不是 UTF-8），但极少数情况下会解出一小段乱码。

**「密钥与取值」是一个数组**，每行分两排：第一排是 **IV 和 salt**；第二排是 randomkey、只读的
**Secret Key（预览）**、属性键、明文和**预览**密文。每个字段都带有自己的标签；IV 和 salt 以明文显示（不打码），便于与要核对的
配置比对。可以添加、复制、删除行，也可以「以 JSON 编辑」：

```json
[
  { "iv": "0123456789abcdef", "salt": "s4lt", "randomKey": "r4nd0m",
    "propertyKey": "db.password", "plainValue": "db-p@ss", "encryptedValue": "" }
]
```

对话框可以替换或追加行；未知字段名会被拒绝而不是静默忽略，旧的 `secretKey` 字段会被拒绝并提示它现在由
系统推导。最多 200 行。

**操作流程。**
1. 在**服务器列表**中勾选服务器 —— 列出配置中所有不重复的 `host:ip`，每台带环境实例标签（列表跨多个应用系统时
   还带应用系统标签），可按**应用系统**和**环境实例**（可多选）过滤。被过滤隐藏的服务器会自动取消勾选，
   不会被误保存。
2. **预览服务器**（卡片右上角；默认是第一台勾选的服务器，也可以另选）是表单预览所用的服务器：Secret Key
   列显示它的 `randomkey + host + ip`，「全部加密」/「全部解密」也用它。IV 不可用或缺少 salt 的行会被标红并跳过，
   其他行照常处理。
3. 「保存到所选服务器」发送的是**明文**；后端用每台勾选服务器各自的 Secret Key 把每一行加密一次，在一个
   事务中保存。对同一台服务器再次保存同一个属性键会替换原值；两行属性键相同会被拒绝。已保存了表单中任一
   属性键的服务器会标记「已保存」。

**结果列表**有自己的应用系统和环境实例过滤（与服务器列表的过滤互相独立；记录的环境实例取自配置中该服务器的值；
被过滤隐藏的已选记录会自动取消选择），并在解密结果旁显示每条记录的 **Secret Key**（下方是它的 randomkey）—— 核对真实配置文件时
比对的正是这两项；其下方还列出 IV 和 salt。「解密所选」无需任何输入：每条记录用它自己的 Secret Key、IV 和
salt 解密。只有 V9 之前保存的记录（没有 IV / salt）才使用表单中**属性键相同**那一行的值（表单只有一行时用这一行）。
逐行返回结果。「载入」把一条记录（含 randomkey、IV 和 salt）放进属性键相同的那一行（否则放进一个尚未填写取值的行，
再否则新增一行），并把该记录的服务器设为预览服务器；「删除」删除记录。

按旧规则（`SHA-256(Secret Key + randomkey)`、Secret Key 由用户输入，以及不带 salt 的
`SHA-256(randomkey + host + ip)`）保存的记录，在新规则下无法解密。

---

### Veracode 分析（`/veracode`）

由**另一个服务** `creed-resource/creed-resource-veracode` 提供（明文 HTTP :18097，无数据库），经 Vite 的
`/api/veracode` 代理（`VITE_VERACODE_TARGET`）访问。它没有 node mock：Jira 由该 Java 模块在进程内 mock，
并自带一份示例 Veracode XML，使用本页需要先启动它。

- **上传报告**：拖入 Veracode 平台下载的 **Detailed Report（XML）**，只读取其中的 SCA（软件成分分析）部分：
  每个漏洞组件的每个漏洞一条记录；组件显示为「库名 版本」，标题取漏洞摘要的第一句，没有 CVE 的公告（`SRCCLR-SID-…`）以公告编号为标题。
  已缓解（mitigation）的漏洞跳过并给出提示。大小上限 50 MB。mock 模式下可点「示例报告」。
- **影响版本**：Jira 的 Affects Version 默认取报告根节点的 `version`（扫描/构建名）；扫描名不是版本号时，在上传前填写「影响版本」覆盖。
- **分析**：按 **CVE（没有 CVE 时用公告编号）+ 影响版本** 在 Jira 中按标题模糊匹配。每行显示「已有 Jira」及其编号、状态、
  优先级、经办人，或「缺失」。Jira 项目中不存在的版本标记为「Jira 无此版本」：不对其做查询，在版本创建之前也无法建单。
- **Jira 令牌**：创建 Jira 使用你自己的访问令牌（「Jira 令牌」中配置并「测试连接」）。
- **创建**：单行创建、「创建所选」或「创建全部缺失」；标题为 `<Veracode 应用> <组件> <CVE>`。后端会先重新读取上传的报告并重新检查 Jira，
  因此重复点击会返回「Jira 中已存在」而不会重复建单。勾选「自动创建缺失的 Jira」则在分析时一并创建（需确认）。
- 后端在内存中保留解析结果 2 小时，建单、导出、「重新检查 Jira」都基于该上传；服务重启后需要重新上传。
- **过滤**：按 Jira 状态 / 优先级 / 经办人 / 影响版本过滤；搜索框模糊匹配 CVE、标题、组件、Jira 号与 Jira 标题。
- **SCA 统计**：位于报告表下方，每个报告一行（多个报告时有「合计」行）：第三方组件、有漏洞的组件、是否违反策略（及违规组件数）、
  黑名单组件、漏洞数、各严重级别的数量（Very High … Informational）、最高 CVSS、已缓解（跳过）。按报告原样计数 —— 同一 jar 中重复列出的
  同一 CVE 在这里算两次，在漏洞表格中合并为一行。报告没有给出的数显示「—」，而不是 0。
- **SAST**（静态分析漏洞）—— 与 SCA 同一页面的「SAST 代码漏洞」标签页（`?tab=sast`），共用上传和令牌：
  - **Jira**：未关闭的漏洞（未修复、未缓解）按 **CWE + 类别**（flaw 的 `categoryname`）合并，跨文件、行号和 application，每组一个 Jira，
    标题 `{project} - CWE-89 - {category}`，**按这个标题查找和创建**（查找不带版本）。项目、问题类型、label 单独配置：
    `application.yml` 的 `veracode.jira.sast`（`IDB VERACODE STSA`）；标签页有自己的影响版本（问题类型要求时必选）和 Jira 字段。
    label 与 SCA 一致：新建的 Jira 带上其中每个有未关闭漏洞的 application 的 label；已存在但缺少某个 application label 的 Jira
    显示「缺少 label」，用橙色的「同步 label 与描述」/「全部同步」补上，而不是再建一个：加上 label，并按它现在覆盖的 application
    重写描述（「Jira 标题」各 application 的三行、漏洞、来源）；不在本次分析中的 application 保留原有的三行、漏洞行和来源。
    SCA 标签页的同类按钮为「添加 label 与描述」：加上 label，并重写描述：每个 application 一张 *Veracode SCA finding* 表格，本次分析中的 application 用新表格，不在本次分析中的（以前分析时建的）保留原表格，其他文字去掉。
  - **重新创建**（SCA 与 SAST 相同）：一个漏洞已有 Jira、且该行没有创建 / 添加 label 按钮时，不论 Jira 状态，
    该行都显示红色「重新创建」。点击后弹框列出已有的 Jira（含状态），提醒确认确实需要重新跟踪而不是重复报告，选「仍然创建」才新建。
    只能逐行进行，「创建全部缺失」不会这样做。
    每行可展开查看具体代码位置。SAST 项目配置错误时只在该标签页报错，SCA 不受影响。
- **Country**（「Jira 设置」里的多选下拉）：只查找 Country 为所选值之一的 Jira（SCA 和 SAST 都过滤，JQL `cf[<id>] in (...)`），不选 = 不限。
  选项来自创建界面上的 Country 字段（后端 `veracode.jira.country-field`），没有该字段时下拉框置灰并提示原因。新建 Jira 的 Country 取自 Jira 字段栏，不取这里的值。
- **自动创建**：勾选时先弹框提醒「下一次分析会一次性为所有缺失的漏洞创建 Jira」，确认后才开启，开启期间旁边显示橙色提示。
- **报告模版**（菜单「报告模版」，`/veracode-templates`）：上传公司的 Excel 模版（`.xlsx` 或带宏的 `.xlsm`，导出保留宏和扩展名），
  点击单元格绑定 SCA / SAST 字段、SCA / SAST 统计（每个报告一行，与页面的统计表一致）或汇总字段（某一行设为数据行后，导出时该行按数据条数向下重复），
  保存后在 Veracode 页面用「按模版导出」生成报告（主要导出：大号渐变按钮与右侧箭头按钮左右拼在一起，两者共用一条连续的渐变（样式同 antd 的 Gradient Button 示例），在「漏洞」卡片内容区第一行最左，导出 Excel / 导出到 Confluence 跟在后面，同一行右侧是创建按钮，第二行是过滤条件；渐变按钮直接用上次用过的模版（按钮上显示模版名），右侧箭头选择其他模版）（后端写入 JXLS 占位符并填充，未绑定的 sheet 原样保留）。
  某个漏洞（或 SAST 问题）匹配到多个 Jira 时，导出前先弹框「每行选择一个 Jira」：匹配到相同 Jira 的行共用一个选择，默认选中本次上传上次的选择，没有则为最早的未关闭 Jira —— 不会把所有 Jira 都写进同一行。Jira 单元格写 Jira 编号（ID），不写链接。
  竖排表格（一格一个值，左边是跨行合并的标签，如 A2:A5 的「数量」旁边 Very High / High / Medium / Low）不能设为数据行（页面在这类行上禁用并说明原因）：把单元格绑定为汇总字段「SCA 统计（全部报告）：…」/「SAST 统计（全部报告）：…」—— 各报告统计值相加（最高 CVSS 取最大）。「SCA Very High」等汇总字段统计的则是本次分析的漏洞条数。
- **新建 Jira 的版本**是「Jira 字段」栏的第一个字段（必填），与查询条件的「Jira 版本」分开 —— 查询条件可以不选或多选；查询条件正好选一个时自动带入。
- **令牌对话框**（Jira / Confluence）：「还没有令牌？」一栏说明在哪里生成，并提供在新标签页打开令牌页面的链接，生成后回到对话框粘贴即可。
- **卡片**：顶部三张卡片悬停时有阴影；「报告概要」可收起 / 展开。这三张卡片和 SCA「漏洞」、SAST Jira 两张表格卡片的边框上有一道流动的光（Border Beam，主题主色渐变到紫色，各卡片错开；系统设置「减少动态效果」时不显示）。
- **使用引导**：第一次打开 Veracode 页面时自动播放漫游引导（报告来源 → Jira 令牌 → 查询条件 → 新建 Jira 的字段）；第一次有分析结果时再播放结果区域的引导（报告概要 → 按模版导出 → 创建 / 加 label → 过滤 → SAST）。每段只播放一次（记在本浏览器的 localStorage），右上角「使用引导」按钮可随时重看。
- **令牌配置文件**：右上角「令牌配置」→「保存令牌到文件」把 Jira 和 Confluence 令牌（含部署方式、邮箱、问题类型）下载为本地 JSON 文件；导出时选择「设置密码加密（推荐，默认）」或「不加密」：加密需输入两次相同的密码，文件在浏览器内用 AES-256-GCM 加密（密钥由 PBKDF2-SHA256 从密码派生）；不加密则为明文并给出警告。浏览器数据被清理后，「从文件导入令牌」（「请先配置 Jira 令牌」提示中也有该按钮）选择文件、输入密码即可恢复并立即测试连接。文件只在浏览器中读写，不上传服务器；加密需要 HTTPS 或 localhost。
  - SCA 统计下方的「SAST 统计」：评级、分数、报告给出的漏洞总数 / 未缓解数，然后是列出的、未关闭、已缓解、已修复、
    未关闭且影响策略的数量，以及未关闭漏洞按严重级别的分布（多个报告时有「合计」行）。
  - Jira 表格下方的「SAST 漏洞」卡片列出全部漏洞：默认只显示未关闭的（未关闭 / 全部 / 已缓解 / 已修复），可按严重级别、application 过滤，
    搜索 CWE、文件、类别、问题编号；CWE 链接到 MITRE，文件显示为 `文件名:行号`，悬停可见完整路径。
    「已缓解」= 缓解已被批准，「已修复」= `remediation_status="Fixed"`。
- **导出到 Confluence**（配置了 Confluence 时显示）：在你指定的页面（ID 或链接）下、同一空间里，用你的 Confluence 令牌新建一个子页面，
  格式同 `sample/confluence-template.png`：*SCA Issues Summary*（SCA 漏洞与未关闭的 SAST 漏洞按严重级别统计）、*SCA Issues*
  （Jira、Jira 标题、严重级别、Veracode application、Jira 状态、空白的 Remarks；同一个 Jira 只占一行，共用它的多个 repository 换行列在一起）、*SAST Issues*（每个 CWE + 类别一行，含漏洞数）。
  标题 `{project} - {version} - Reports (SAST,SCA) - {yyyy-MM-dd HH-mm-ss}`：project / version 默认取报告的 application 和版本，
  可在对话框中修改。和导出 Excel 一样，Jira 状态是导出时重新读取的。
  分析的报告文件（上传的，或从 Confluence 取的）会作为附件加到新页面上，并在页面最后一行 *Veracode report(s)* 中链接。
- **导出 Excel**：下载一次新的分析结果（*Findings*、*SCA summary*（同上的统计）、*SAST flaws*（含每个漏洞对应的 Jira）、*SAST summary* 与 *Source* 五个工作表）。
- **应用别名**（2026-11-10；2026-11-13 起在「报告模版」页的「应用别名」标签页编辑，存数据库，原后端配置 `veracode.applications` 废弃；
  「导出 JSON」/「导入 JSON」在环境之间搬运，导入按 app_name 合并、点保存才写库；每行可一键复制）：把 `app_name` 映射为别名和仓库地址（`GBT-T1-Creed-CCS` → `Creed-CCS`，`https://…/browse`）。
  页面表格、Jira 描述（*Veracode application*）和导出的 Confluence 页面（*Repository*）显示该名称，点击直接跳转；它也是该 application 的 Jira label
  （取代 `application-label` 正则，label 不带链接）。没有映射时使用 `app_name` 本身。
- **Confluence 报告页面**：配置了 `veracode.confluence.parent-page-id`（`CREED_CONFLUENCE_PARENT_PAGE`）时，来源标签页列出该页面的全部子页面一次
  （最近修改在前），在下拉框中输入即可按标题过滤（只在浏览器中过滤）；选中后填入页面 ID，再点「列出附件」与原来一致。列出时全屏 loading。
- **Confluence 附件**按上传时间倒序列出，默认最多显示 50 个（50 / 100 / 200 / 全部），默认只显示文件名中带报告日期 `dd_MMM_yyyy`（`09_Nov_2026`）
  且后缀为 `.zip` 的附件 —— 页面上通常还有同一次扫描的 PDF。两个过滤条件都可以取消。
  页面保留每次扫描（`03_Nov_2026`、`09_Nov_2026` …）时，「报告日期」下拉框列出文件名中出现的日期（最新在前，带附件数），
  列出附件后默认选中最新的日期；选「所有日期」恢复为只要求带日期。
  「按关键字过滤」只在浏览器里过滤已列出的附件（不重新查询）：文件名、类型、上传者中包含所有关键字（空格分隔，不区分大小写）。
- **上传（或从 Confluence 下载）处理过程中**整个页面显示全屏 loading：先显示上传百分比，再显示「正在解析并在 Jira 中查找」。
- **新建 Jira 的来源**：上传的文件作为附件加到 Jira 上，描述中的 *Source* 注明这一点；从 Confluence 下载的报告则在 *Source* 中给出该附件的 Confluence 地址，以及附件所在的原始页面（页面标题，可点击跳转）。
- **SAST 的 Jira 标题列**按 application 显示（只影响显示 —— Jira 仍按标题查找和创建，标题见单元格提示）：
  `Creed-CCS: IDB VERACODE STSA - CRLF Injection` / `CWE 117 <CWE 名称>` / `CWE 117 (Flaw IDs: 257, 258)`；「未关闭漏洞」列合并到该列。
  导出的 Confluence 页面中 SAST 的 *Details* 相同，两个表格都按 repository 排序。新建的 SAST Jira 描述开头也按 application 写这三行
  （标题仍是一行，因为它是查找 Jira 的依据）。

### 迁移同步风险（`/migration-risk`）

由另一个**独立服务** `creed-resource/creed-resource-migration-risk`（明文 HTTP :18098；保存结果用 PostgreSQL、MySQL 或 H2）
提供，经 Vite 的 `/api/migration-risk` 代理（`VITE_MIGRATION_RISK_TARGET`）。没有 node mock：Java 模块启动时生成**示例仓库**。

适用场景：repo2 是 repo1 迁移后的版本（Boot 4 / Jackson 3 / Camel 4），另一个 team 还在往 repo1 提交。填写 repo1 和 repo2
（后端机器上 `migration-risk.allowed-roots` 之下的路径，或 `remotes.allowed-hosts` 中的 https git 地址）各自的分支；迁移把 repo1
拆成两个仓库时再填 **repo2B**。**没有基线**：repo1 HEAD 与 repo2（repo2A + repo2B 合并为一个代码库）直接比较。

一次 RefactoringMiner 分析（repo1 → repo2）找出 repo2 移动、重命名、拆分了什么；Java 按类逐个成员比较（格式、Javadoc、import
不算差异），配置项在所有 properties / yml 中逐个 key 比较，`pom.xml` 逐个依赖比较，Velocity 模板先草拟成 FreeMarker 再比较，
Camel XML 路由在所有路由文件中按 route id 逐步比较（from、to、filter 等，路由被移到别的文件也能找到），其他文件逐行比较。结果是每个不同的**文件**一行：

| 风险 | 类别 | 含义 |
|---|---|---|
| 高 | repo2 中没有 / repo2 中已拆分 | repo1 有，repo2 哪里都没有 / 只有被抽取或拆分后的版本 |
| 高 | 配置不同 / 依赖不同 | 配置项在 repo2 中取值不同或不存在；pom 不同 |
| 中 | 内容不同 | 两边都有这个方法 / 字段 / 类，内容不同 |
| 中 | 已移动 / 重命名 | repo2 中换了名字或位置，且内容不同 |
| 中 | 使用了需迁移的 API | repo1 独有的行用到 Jackson 2、`javax.*`、Boot 3 的类等（只在同一文件有其他差异时显示） |
| 中 | 模板已转换 / 其他文件不同 | `.vm` 对照 repo2 的 `.ftl`；其他文件附逐行差异 |
| 低 | 仅 repo2 有 / repo2 中相同 / 配置已同步 | 迁移自己新增的；移动后内容相同；改名后的 key 取值相同 |

没有基线时，差异本身说明不了是谁改的 —— 迁移的改写和另一个 team 的新代码都表现为「内容不同」，要靠对比视图判断。
「详情」按 `git diff repo1 repo2` 的方向：红色 `-` 是 repo1 的行，绿色 `+` 是 repo2 的行。此前保存的（有基线的）分析仍可打开，显示原来的类别。

**文件夹、release、复核、对比视图。** *文件夹* 模式填写 repo1 / repo2 / repo2B 三个目录，不需要 git（按磁盘现状读取，跳过 `target`、
`build`、`node_modules`、`.idea` 等）。填写 **release** 后结果会保存：每个文件可复核为「安全」「需关注」（可写备注）「已同步」，
可单行也可批量；同一 release 重新分析时沿用没变的结论，标记 新增 / 变化 / 不变，repo2 已一致的自动标为已同步，「已解决」页签列出消失的差异。
只有一个按钮 **repo1 对比 repo2**，打开后端的左右对比视图（RefactoringMiner 的 Monaco 视图）：左边 repo1，右边 repo2。

#### 大项目的进度显示

「分析」作为后端任务运行，页面通过 Server-Sent Events 跟踪：打开 → 比较文件 → 导出 → RefactoringMiner → 比较 Java → 其他文件 → 保存，
带进度条和「取消」。RefactoringMiner 在一次调用结束前不汇报进度 —— 没有基线时它要处理所有不同的 Java 文件，大项目需要几分钟。

### CCRG 比较工具（`/ccrg/*`）

旧的 Vue 应用 `ccrg-tool-ui`（Element Plus）逐页迁移到本框架。后端为 **`creed-resource/ccrg-tool-starter`**
（明文 HTTP :8600），经 Vite 的 `/api/ccrg` 代理（`VITE_CCRG_TARGET`）访问，代理会去掉 `/ccrg` —— 后端的
`/api/admin`、`/api/prompt`、`/api/system/...` 否则会被兜底的 `/api` 规则发往 env-matrix。所有响应都是
`R<T>` 信封 `{code, data, msg}`，成功为 `code = 0`。

这个前缀本身由 `.env` 的 `VITE_CCRG_API_BASE` 配置（默认 `/api/ccrg`）：`src/api/ccrg.ts` 用它发请求，开发代理
注册同一个前缀并改写为 `/api`，所以只需改 `.env`，两边一起变（改后重启 `npm run dev`，Vite 启动时读取 `.env`）。
部署时该值在 `npm run build` 时写入产物，部署环境需要把这个前缀转发到 ccrg-tool-starter。

| 页面 | 路由 | 功能 |
|---|---|---|
| 拉取配置 | `/ccrg/install` | 已安装的 release，每个项目一棵树；从 Artifactory 按 项目 → release → 构建号 安装；卸载单行、整个项目或所选 |
| 生成报告 | `/ccrg/report` | 比较同一项目 / 国家 / 应用的两个 release，以 xlsx 或 HTML 发布到 Confluence（SSE 进度；「生成 HTML 报告」完成后与跨项目比较一样弹框显示页面链接）；「下载 HTML（zip）」把同样的组合下载为 zip（`POST /api/prompt/generative/download`，不发布）；列出、打开、删除已生成页面 |
| 批量导出 | `/ccrg/batch` | 多个组合，每个组合两个来源，**同一**项目 → 下载一份 xlsx / HTML |
| 跨项目比较 | `/ccrg/crossover` | 同一表单，来源之间不再联动限制：每个来源**各自**选择项目、发布目录、国家和应用（同一 release 下 SG 对 CN 也可以），不复制、不锁定。「生成 HTML 报告」像「生成报告」一样发布 Confluence 页面（`POST /api/prompt/generative/crossover`，在 `/ccrg/report` 列出；两边国家 / 应用 / 环境不同时分别标出）；「下载 HTML（zip）」保留原来的下载 |
| 生成 YAML | `/ccrg/yaml` | 一个或多个来源（与批量导出的来源结构相同，也可从其复制）→ 各自生效的配置按从上到下的顺序合并成一个 `.yml`：多个来源设置同一个 key 时取列表中最靠下的来源的值，所有取值不同的 key 都会列出；页面显示并可下载（`POST /api/prompt/generate-yaml/merge`；单个来源：`/generate-yaml`） |
| 快捷跳转 | `/ccrg/shortcut` | 项目 → 分支 → release → Artifactory 构建；GO 复制名称并打开该构建 |
| 安全管理 | `/ccrg/secure` | 用十六进制对称密钥解密一个值 |
| 字典管理 | `/ccrg/dict` | 级联下拉所遍历的配置目录树：增删改、复制、JSON 导出 / 导入、导出 `data.sql` |

- **批量导出与跨项目比较**是同一个组件（`pages/Ccrg/Comparison`，`mode` 区分），差异写在 `model.ts`。
  同一组合内，两个来源处于同一 release 时选择的国家 / 应用会复制到另一个来源并锁定。
- **生成 YAML** 输出*生效*视图：每个键一个值（优先级最高的属性源胜出），占位符已解析，键排序。经 `classpath:` 位置加载的
  属性源被排除 —— 那是 ccrg-tool 自己的 classpath，不是被检查的应用的。仍含未解析 `${...}` 的属性列在文本上方。
  生成的 `.yml` 由 Spring 加载回来与原属性完全一致（`PropertySourcesTranslateUtilTest`）。
- 「保存配置」按页面分别存 `localStorage`（`ccrg.batch`、`ccrg.crossover`、`ccrg.prompt`、`ccrg.shortcut`、`ccrg.yaml`）。
  旧页面中批量导出和跨项目比较共用一个键，互相覆盖。
- 「从模板创建」即表单的 JSON —— 复制出来分享，粘贴进去替换。
- 与旧 UI 一致：「合并 Confluence 页面」仍不可用。改为可用：「重新加载 Release 目录」（旧版无动作）、拉取配置的搜索
  （前端过滤，旧版为占位）、Confluence「查看」链接（`VITE_CCRG_CONFLUENCE_BASE`；旧 URL 是两个主机拼在一起）。
  只有设置 `VITE_CCRG_GUIDELINE_URL` 时才显示指南横幅。移除：批量导出中无法打开的 zip 上传对话框。

### JSON Schema 工具（`/json-schema`）

开发辅助工具，分三个标签页；除最后一步外都在浏览器中完成，**合法与否只由后端判定**
（`POST /api/env-matrix/json-schema/validate`，networknt `json-schema-validator` 3.x）。

| 标签页 | 输入 → 输出 | 使用的库 |
|---|---|---|
| OpenAPI → Schema 与样例 | `openapi.yaml`（YAML 或 JSON，打开文件或粘贴）→ 选择请求体、响应（按状态码与 content type）或组件 schema → 独立的 JSON Schema + 样例 JSON | `yaml`、自写转换（`openapi.ts`）、`openapi-sampler` |
| JSON → Schema | JSON 样例 → 推断出的 2020-12 schema（可选：顶层数组 = 多份样例合并推断） | `genson-js` |
| 校验 | schema + JSON → 合法，或错误表格（JSON Pointer、关键字、说明、schema 位置）；点击一行在编辑器中选中对应位置 | 后端 |

两个生成标签页都有**目标版本**下拉框（draft-04 / 06 / 07、2019-09、2020-12；默认为生成结果的版本）。切换时按关键字转换，
而不只是改 `$schema`：`definitions` ↔ `$defs`、布尔型 ↔ 数值型 `exclusiveMinimum`、元组 `items` ↔ `prefixItems`、
`dependencies` ↔ `dependentRequired` / `dependentSchemas`、`id` ↔ `$id`、`const` ↔ `enum`，以及 `$ref` 旁边的关键字
（draft-07 及以前被忽略，2019-09 起生效）。升级不丢信息；降级时去掉旧版本无法表达的关键字（`unevaluatedProperties`、
draft-07 之前的 `if`/`then`/`else`、draft-06 之前的 `contains` / `propertyNames` 等），并在 schema 上方逐条列出及其位置。
样例始终由生成的原始 schema 产生（与版本无关）。已用后端验证：示例文档的每个请求/响应体在五个版本下，对正确样例和错误样例的判定都相同。

前两个标签页可把结果交给第三个（「用该 schema 校验样例」）。编辑器是 Monaco，打包在本地（不走 CDN），只随本页面加载；
编辑内容刷新后仍在（sessionStorage）。

**公共部分（JSON → Schema 标签页）。** 同一平台的报文共用外层结构（`serviceRequestHeader.requesterContext`、
`serviceRequestBody.profile.customerInfo`），其余部分各不相同（`serviceRequestBody.data`）。生成器可以引用这部分，而不是在每个 schema 里重复。
*公共部分*指字段全是普通值的对象（≥ 2 个字段）；打开「外层对象」后（base.json 方式总是打开），根下的直接子对象也算。来源：
- **通用 JSON** —— 粘贴外层结构，有两种用法：
  - *放进本 schema 的 `$defs`*：其中的公共部分成为生成 schema 的 `$defs` 条目。
  - *放进单独的 base.json*：生成第二份文档 `base.json`（显示在 schema 下方），schema 变为
    `{ "$schema", "$id": "https://schema.example.com/message.json", "allOf": [ { "$ref": "common/base.json#/$defs/Envelope" }, { "properties": <报文多出的部分>, "required": [...] } ] }`，
    自身不带 `$defs`。**`$id` 和路径只是示例**，请改成生产环境中文件实际所在的位置；base.json 自己的 `$id` 是该路径相对于 schema `$id` 解析的结果。
    不从后端读取，也不在后端存储。
- **识别出的候选** —— 打开「顶层数组 = 多份样例」后，在 ≥ 2 份报文中同名且字段相似（Jaccard ≥ 0.6）的对象会列出供勾选。
报文节点比公共部分多出字段时，生成 `allOf: [{$ref}, <多出的属性>]`（任意深度的多出字段都保留，数组元素里的也保留）；同名字段类型不同、或缺少公共部分要求的字段时，保留原样并给出警告（否则 `$ref` 会拒绝生成它的那份样例）。不同来源的同名公共部分使用不同的 `$defs` 名称（`CustomerInfo2`）。
只从一份样例推断的公共部分，所有字段都是 `required`，需要人工调整。

「用该 schema 校验这份 JSON」会把 base.json 一起发给后端（`POST /validate` 的 `resources: { <它的 $id>: <内容> }`），`$ref` 因而能够解析；
校验标签页列出随之发送的文档，可选择不再发送。

**字段规则（JSON → Schema 标签页）。** `required` 只检查字段是否存在，`"channelId": ""` 也能通过。「必填字符串不能为空」（默认打开）
给每个必填字符串加 `minLength: 1`；「也不能只有空格」改用 `pattern: "\\S"`（拒绝 `"  "`）。**可选字段出现时允许为空。**
字段是否必填无法从样例得知，因此「字段规则」表列出所有字段（路径、类型），带「必填 / 不能为空 / 可为 null」勾选框，初始值为推断结果；
修改按路径保存（sessionStorage），编辑样例后仍然有效。「粘贴字段清单」接受从接口规范复制的行（`路径<Tab>Y`，也可用 `,` / `;`，
`M`/`O`、`必填`/`可选`；路径写法 `a.b`、`list[].x`、`$.a.b`、`/a/b`）。规则同样作用于通用 JSON（在切出公共部分之前），
因此约束也会出现在 `$defs` / base.json 中。识别出的候选不受影响（它们由多份样例合并而来）。

**其他细节。** 样例中只有 `null` 的字段在字段表里可选择实际类型（仍可为 null）。识别出的候选从应用了字段规则的报文 schema 中切出，
`$defs` 因而保留 `minLength`；节点的约束（`minLength`、`pattern`、`enum` 等）与公共部分不同时保留原样并给出警告。
打开「顶层数组 = 多份样例」时，「校验」**逐份校验每条样例**（schema 描述的是一条报文），并以 `#1 ✓ #2 ✗ 3` 列出。
目标版本不是 2020-12 时，**base.json 一起转换**，schema 的 `$ref` 随之改变（draft-07 及以下为 `#/definitions/…`）。
`$id` / 路径有误时在输入框处提示；通用 JSON 与样例没有共同顶层字段时会说明。校验标签页的「引用的文档」面板列出随 schema 发送的文档，
可编辑（IRI 与内容）、添加、移除。该标签页的开关与选择在刷新后保留。

**通用代码**放在 `src/common/jsonSchema/`，所有生成器和校验都复用：版本列表与 `$schema` URI（也是 API 的 `defaultDialect` 类型）、
JSON Pointer 的解析与解引用、覆盖五个版本全部子 schema 位置的统一遍历器，以及版本转换。纯 TypeScript ——
`npm run test:json-schema` 用 node 直接运行它和页面的生成器测试。

**OpenAPI schema 如何变成 JSON Schema**（`src/pages/JsonSchema/openapi.ts`）：
- 请求/响应体的 schema 作为根，它引用到的每个 `components/schemas` 复制到 `$defs`（draft-04 为 `definitions`）下并改写引用。
  引用保持为引用，因此递归模型也没问题。列出请求/响应体时会跟随指向 `requestBodies` / `responses` / path item 的引用。
- **3.1** 的 schema 本身就是 JSON Schema 2020-12，原样复制；3.1 文档里仍使用 3.0 写法（布尔型 `exclusiveMinimum`、`nullable`）时给出提示。
- **3.0** 的 schema 是 draft-04 的一种方言，因此会转换并标为 **draft-04**（不标 2020-12 —— 那会改变 `exclusiveMinimum: true` 的含义）：
  `nullable` → 加上 `"null"` 类型（`enum` 中加 `null`），`example` → `examples`，去掉 `discriminator` / `xml` / `externalDocs` / `deprecated`，
  去掉 OpenAPI 专有的 format（`int32`、`byte` 等）。Swagger 2.0 会给出提示并拒绝。
- **方向**：请求中把 `readOnly` 属性从 `properties` **和** `required` 中去掉；响应中去掉 `writeOnly` 属性。这一步在前端做，而不是交给校验器：
  校验器的 readOnly 模式只检查属性是否出现，不处理 `required`，而且 draft-07 之前不存在。组件 schema 可以按请求、响应或不区分转换。
- 样例由生成的 schema 产生（优先 `example` / `default` / `enum`，其次类型默认值），跳过另一方向的属性；「样例只包含必填属性」即 `skipNonRequired`。

**校验**（后端）：版本取自 `$schema`，没有时用页面上的「无 $schema 时的版本」（默认 2020-12）。「校验 format」默认开启 —— 从 2019-09 起
`format` 默认只是注解，写错的日期也会通过。不是合法 JSON 时判为不合法，并给出行号和列号（重复的键也算）。schema 本身无法使用时 —— 不是 JSON、
有**任何一处**无法解析的 `$ref`（事先整体检查，而不只检查实例走到的分支）、未知的 `$schema` —— 返回 422，显示在编辑器上方。
指向其他文档的 `$ref` 一律不加载（既不走网络，也不读 classpath）。mock 返回 `501`：校验需要 Java 后端。

### 依赖对比（`/dependency-diff`）

把一个工程升级前后（JDK 11 分支 vs JDK 21 分支）Maven 实际解析到的依赖左右对比。全部在浏览器中完成：没有后端，文件不会上传。

1. 用 `.support/legacy-upgrade/dep-report.sh`（仓库根目录）给两边各生成一份报告 —— 把 `mvn dependency:list` 转成
   JSON（`format: creed-dep-report`，`version: 1`）。读的是 Maven **最终解析**的版本（BOM、依赖调解、排除都已生效），
   所以 BOM 升级带动的二十个传递依赖在这里能看到，在 pom diff 里看不到。老分支一般要用它自己的 JDK：
   `--java-home tools/jdk/jdk-11`。其他选项见脚本开头（`--scope`、`--pl`、兄弟模块没 install 时 `--phase compile`、`--mvn-arg`）。
2. 把两个文件分别拖到「升级前」/「升级后」卡片上（存 `localStorage`；⇄ 交换两边）。
3. 表格左边是旧坐标 + 版本，右边是新坐标 + 版本，每个 `groupId:artifactId[:classifier]` 一行：

| 状态 | 含义 |
|---|---|
| 疑似改名 | 左边删除、右边新增，而两者看起来是同一个库：javax → jakarta、group 搬家（`org.apache.camel` → `org.apache.camel.springboot`）、粘在名字上的版本号（`camel-http4` → `camel-http`、`httpclient` → `httpclient5`），或已知改名（`mysql-connector-java` → `mysql-connector-j`、Boot 4 的 `starter-web` → `starter-webmvc` 等）。分数 = artifactId（70%）与 groupId（30%）的加权词元相似度，阈值 60%；按分数从高到低配对，每边只用一次 |
| 降级 / 升级 / 变化 | 坐标相同、版本不同；「变化」= 最高版本相同但版本集合不同（两个模块解析到两个版本） |
| 删除 / 新增 | 另一边没有对应项 |
| 未变 | 版本相同 |

疑似改名的一对中，不同的部分用警告色显示。**已确认**表示这一行已审核；**不是同一个库**把疑似的一对拆开，分别算作删除和新增
（左边的库可能接着和下一个候选配对）。两种标记按报告对保存 —— 两边各自的项目名 + 标签，所以修完再跑一次脚本，标记还在。
「导出结果」下载整份对比和标记（`format: creed-dep-diff`）。逻辑在 `src/pages/DependencyDiff/diff.ts`，测试 `npm run test:dep-diff`。

## 6. API

基础路径 `/api/env-matrix`。过滤条件使用可重复的查询参数 —— `?tier=UAT&tier=SIT&scheme=https`
—— 均为可选，不同维度之间是「与」的关系。

| 方法 | 路径 | 用途 |
|---|---|---|
| `GET` | `/ping` | 存活探测 + 当前健康探测模式 |
| `GET` | `/dimensions` | 各维度的去重取值，用于过滤下拉框 |
| `GET` | `/endpoints` | 平铺列表（可过滤） |
| `GET` | `/endpoints/{id}` | 单个端点 |
| `POST` | `/endpoints` | 新增 → `201`；身份重复返回 `409` |
| `PUT` | `/endpoints/{id}` | 更新 |
| `DELETE` | `/endpoints/{id}` | 删除 → `204` |
| `PUT` | `/endpoints` | 整表批量保存 → `200`，或 `422` 并返回逐行错误 |
| `GET` | `/releases` | Release 列表；`?tier=` `?status=` 过滤 |
| `GET` | `/releases/{id}` | 单个 release |
| `POST` | `/releases` | 新增 → `201`；重名返回 `409` |
| `PUT` | `/releases/{id}` | 更新 |
| `DELETE` | `/releases/{id}` | 删除 → `204`，参与者与连接一并删除 |
| `GET` | `/releases/{id}/topology` | `{release, nodes[], links[]}` —— 图的数据源 |
| `PUT` | `/releases/{id}/topology` | 替换某个 release 的拓扑 → `200`，或 `422` 并返回逐行错误 |
| `GET` | `/matrix` | `服务 × 国家` 矩阵及冲突 |
| `GET` | `/conflicts` | 仅返回冲突分组 |
| `GET` | `/health` | 各端点状态、汇总及探测模式 |
| `POST` | `/health/recheck` | 重新执行探测（轮换模拟种子） |
| `GET` | `/splunk/totp` | TOTP 周期 / 位数 / 误差 + 服务端时间、Splunk 模式 —— **`/splunk/*` 由 BFF / mock 提供，不在 Java 服务中** |
| `GET` | `/splunk/totp/current` | 当前验证码（仅在开启 `expose-current-code` 时；否则 `404`） |
| `POST` | `/splunk/session` | `{code, target?}` → cookie 脚本（`target` 为登录目标 id，省略时用默认目标）；`400` 未知目标，`401` 验证码错误/已使用，`429` 已锁定，`502` Splunk 失败，`503` 未配置 |
| `GET` | `/splunk/audit` | 审计记录，按时间倒序（`?limit=`，默认 50） |
| `GET` | `/aes/servers` | 从 endpoint 中取不重复的 `(appSystem, host, ip)`；`?appSystem=` 过滤 |
| `POST` | `/aes/encrypt` | `{iv, randomKey, host, ip, plainValue}` → `{encryptedValue}`；Secret Key = randomKey + host + ip；IV 不是 16 字节时返回 `400` 并指出 `iv` |
| `POST` | `/aes/decrypt` | `{iv, randomKey, host, ip, encryptedValue}` → `{plainValue}`；`422 decrypt_failed` |
| `POST` | `/aes/encrypt/batch` | `{items: [{iv, randomKey, host, ip, value}]}` → 逐行返回 `{index, value \| error, field, message}` |
| `POST` | `/aes/decrypt/batch` | 同上，`value` 为密文；逐行返回，`no-store` |
| `GET` | `/aes/records` | 已保存的密文及推导出的 `secretKey`；`?appSystem=`、`?propertyKey=` |
| `POST` | `/aes/records` | `{propertyKey, plainValue, iv, randomKey?, note?, servers[]}` → 按服务器加密，存在则更新 |
| `POST` | `/aes/records/batch` | `{items: [{propertyKey, plainValue, iv, randomKey?, note?}], servers[]}` → 每项按每台服务器加密保存，一个事务；属性键重复或 IV 无效返回 `400` |
| `PUT` | `/aes/records/{id}` | 更新；与其他记录身份冲突时返回 `409 duplicate_aes_record` |
| `DELETE` | `/aes/records?ids=…` | 批量删除 → `204`；不存在的 id 忽略 |
| `POST` | `/aes/records/decrypt` | `{items: [{id, iv}]}`（Secret Key 取自记录）→ 逐行返回 `{id, plainValue \| error, message}` |
| `POST` | `/json-schema/validate` | `{schema, json, formatAssertions?, defaultDialect?}`（两者均为文本）→ `200 {valid, dialect, formatAssertions, errors[]}`；`422 invalid_schema`；`400` 过大 / 未知版本；mock：`501` |

错误统一使用同一个结构：`{error, message, fields?, time}`。

记录冲突是**被允许的** —— 发现并记录冲突正是这个工具的意义，因此冲突只会被报告，绝不会被拒绝。只有
**身份重复**才会被拒绝（`409`）。

---

## 7. 目录结构

```
.
├── src/
│   ├── api/            # 类型化客户端 + 与后端对应的 DTO
│   ├── components/     # FilterBar、健康标签/圆点
│   ├── hooks/          # useDimensions
│   ├── locales/        # en-US / zh-CN 及 Provider
│   └── pages/
│       ├── Matrix/     # 矩阵视图（/）
│       ├── Topology/   # 拓扑图（/topology）
│       │                # buildGraph.ts 为纯函数：endpoints + conflicts + links -> 节点/边
│       ├── Config/     # 增删改查编辑页（/config）
│       └── Aes/        # AES 加解密（/aes）
├── server/
│   ├── index.js        # Mock API —— 契约一致，零依赖
│   ├── aes.js          # mock 的 /aes/* 接口与加解密实现（测试向量见 aes.test.js）
│   ├── mock.json       # Mock 数据源，保存时会被回写
│   ├── bff.js          # 可部署的服务：dist/ + Splunk 会话代理 + /api 反向代理
│   └── splunk/         # Splunk 会话代理（TOTP、登录客户端、pg/内存审计），两者共用
└── vite.config.ts      # /api/env-matrix/splunk → VITE_SPLUNK_TARGET，/api → VITE_API_TARGET
```

`server/mock.json` 刻意纳入版本管理：它是 Mock API 的唯一真相来源。配置页保存时 Mock 服务器会就地重写
该文件，因此在 Mock 模式下使用界面后会看到它产生 diff。

---

## 8. 国际化

支持 English 与简体中文，通过顶部导航切换。选择会保存在 `localStorage`，初始语言跟随浏览器。antd 自带的
语言包会同步切换，因此分页、空状态等内置文案也会一起变化。

`zh-CN.ts` 的类型声明为 `Record<keyof typeof enUS, string>` —— 漏翻译会导致编译报错，而不是静默回退。
**修改界面文案时，请同时更新这两个文件。**

---

## 8a. 整体风格设置

即 Ant Design Pro 的设置抽屉，入口是每个页面右侧边缘的齿轮按钮：

- **整体风格**：亮色或暗色（暗色会切换整个应用的 antd 算法，不只是菜单）。
- **主题色**、**导航模式**（侧边 / 顶部 / 混合）、内容区域宽度、固定 Header、固定侧边菜单、
  自动分割菜单（仅混合模式）。
- **内容区域**：隐藏顶栏、页脚、菜单或菜单头。
- **色弱模式**。

默认值与 Pro 一致：混合布局、亮色、`#1677FF`。设置保存在 `localStorage`（`env-matrix.layout-settings`），
不写进 URL —— 抽屉默认会把每项设置写进查询参数，这里已关闭。抽屉文案跟随语言切换。没有「重置」按钮：
删掉这个键即恢复默认。

---

## 9. 依赖说明

- **使用 antd 5 而非 6。** `@ant-design/pro-components@2.8.10` 声明的 peer 依赖是
  `antd: ^4.24.15 || ^5.11.2`，不支持 antd 6；而兼容 antd 6 的 Pro 版本（`3.1.14-5`）目前仍是预发布版。
- **必须引入 `@ant-design/v5-patch-for-react-19`**，并在 `main.tsx` 中最先导入：antd 5 面向 React 16–18，
  缺少该补丁会打印兼容性告警，且 Modal / message 在 React 19 下行为异常。
- **`path-to-regexp` 版本覆盖。** `@ant-design/pro-layout` 将其锁定在 `8.2.0`，该版本存在两个高危 ReDoS
  公告；`overrides` 将其提升到已修复的 `8.4.2`，同时无需降级 Pro。
- **`npm run typecheck` 用的是 `tsc -b`，不是 `tsc --noEmit`。** 根 `tsconfig.json` 是 solution
  形式，`--noEmit` 不会跟随 project references —— 即使满是类型错误也会返回 0。
- **只引 `@antv/g6`，不用 `@ant-design/graphs`。** 后者为了省下一层薄封装会带进
  `styled-components@6` 和 `@antv/graphin`；本项目已经为 antd 5 打了一个 React 19 兼容补丁，不需要
  再添一个变量。G6 本身不声明任何 React peer 依赖。
- **JSON Schema 页面：`yaml`、`openapi-sampler`、`genson-js`、`jsonc-parser`、`monaco-editor` + `@monaco-editor/react`。**
  没有用 `@openapi-contrib/openapi-schema-to-json-schema`：它的运行时依赖包括 `yargs`、`@types/node` 和 `openapi-typescript`，
  而 3.0 → draft-04 的规则只有几十行（`openapi.ts`）。Monaco 从 `monaco-editor/editor/editor.api` 加上 JSON / YAML 的注册模块导入
  （不用主入口，它带上所有语言），并通过 `loader.config({ monaco })` 交给 React 封装 —— 封装默认从 CDN 加载编辑器。
  页面用 `lazy()` 懒加载，约 2.8 MB 的编辑器分包不会出现在其他页面。
- **`react-router-dom` 7.18.1** 在 `npm audit` 中仍会命中 `GHSA-qwww-vcr4-c8h2`（RSC 模式 CSRF）。本项目
  是纯 `BrowserRouter` SPA，未使用 RSC 模式和 server actions，该路径不可达，且 7.x 尚无修复版本。**请勿降级**：
  7.11.0 及更早版本存在 14 个已在 7.18.0 修复的公告。
- **`@splunk/otel-web` 3.2.0**（Splunk RUM，`src/rum.ts`）只在配置了 RUM 时通过动态 `import()` 加载，因此是单独的
  约 140 KB（gzip）分包，未配置 RUM 的构建永远不会下载它（也不会预加载）。

## 10. Splunk RUM（真实用户监控）

`src/rum.ts` 启动 Splunk RUM 浏览器 SDK（Splunk Observability Cloud）：以 OpenTelemetry span 的形式采集真实浏览器的
页面加载、路由切换、Web Vitals、每个 fetch / XHR 请求和 JS 错误。**未配置时关闭**：没有 token 和 realm（或 beacon）时什么都不加载。

这些值在**构建时**生效（Vite 会内联 `import.meta.env`）：在 `npm run dev` / `npm run build` 之前设置，写在 `.env.local`
（已被 git 忽略）或 shell 环境变量里，**不要**写进提交的 `.env`。

| 变量 | 默认值 | 含义 |
|---|---|---|
| `VITE_SPLUNK_RUM_TOKEN` | — | RUM access token。按设计只能上报、对外可见（会打进前端包）：**绝不能**填 API / org token |
| `VITE_SPLUNK_RUM_REALM` | — | Observability realm（`us0`、`eu0`、`jp0`…） |
| `VITE_SPLUNK_RUM_BEACON` | — | 显式指定上报地址，替代 realm 推导出的地址（例如 collector）；允许 `http://` |
| `VITE_SPLUNK_RUM_APP` | `creed-env-matrix-design` | Splunk 中的 `app` |
| `VITE_SPLUNK_RUM_ENV` | Vite mode | Splunk 中的 `environment` |
| `VITE_SPLUNK_RUM_DEBUG` | — | `true` = 在控制台输出 SDK 调试日志 |

`app.version` 取 `package.json` 的版本号（`__APP_VERSION__`，在 `vite.config.ts` 中定义）。

- **在首次渲染之前启动**（`main.tsx` 中 `await startRum()`），页面的第一批 API 调用也会被追踪；启动失败只打一条警告，监控不会拖垮应用。
- **上报前去掉 query string 和 fragment**（`http.url` / `http.target` / `location.href`）：URL 里的过滤值或 ID 是用户数据，不是指标。
- **前后端串联**：SDK 会给同源的 `/api` 请求加 `traceparent`，后端的 trace 接续浏览器的 trace —— 从点击到数据库是同一个 trace ID。
- **`sid` = RUM 会话**：SDK 把会话存在 cookie `_splunk_rum_sid` 中（`path=/`，JS 可读，同源请求都会带上）。开始旅程时
  （例如 Veracode 页面的 Jira 连接测试），`creed-tracker` 用该会话的 ID 作为新的 `sid`，服务端日志里的 `sid=<id>` 就能在
  Splunk RUM 中找到同一个用户的会话（`splunk.rumSessionId`）。没有这个 cookie 时退回随机 ID。请保持 SDK 默认的
  `persistence: 'cookie'` —— 改成 `'localStorage'` 时服务端看不到它。
- `creed-gateway-proxy` 目前没有设置 CSP；以后如果加上，`connect-src` 必须允许 `https://rum-ingest.<realm>.observability.splunkcloud.com`。
- 会话回放（Session Replay）是单独的包（`@splunk/otel-web-session-recorder`），**未**包含。
