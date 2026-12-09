# 第 1 讲：全局地图与避坑扫盲

> **读完你能回答**：① 一个提问会经过哪 6 个角色？② 为什么配置错了系统宁可不开机？③ 哪 7 组名字最容易混？
>
> **建议时间**：30 分钟。面试追问部分可以先跳过。

---

## 0. 30 秒速览

- 系统像一个“校规查证窗口”，由 **6 个角色**接力完成一次查证。
- 开机时只要配置有一点含糊，系统**直接不启动**，而不是“先凑合跑起来”。这叫 **Fail-Closed**。
- 刚接手最容易踩的坑，是把几组长得很像的名字搞混。本讲最后会逐组拆开。

```mermaid
flowchart LR
    A["① 服务台<br/>前端页面"] --> B["② 门卫<br/>入口 + 开机自检"]
    B --> C["③ 派单前台<br/>任务账本"]
    C --> D["④ 找书员<br/>检索 + 打分"]
    D --> E["⑤ 起草员 + 审稿人<br/>AI 生成 + 程序核验"]
    C -.共用.-> F["⑥ 跑腿手册<br/>agent-runtime"]
```

---

## 1. 【大白话故事线】一条提问经过的 6 个角色

整讲都用同一个问题：

> **“我是 2023 级学生，挂科两门还能拿到学位证吗？”**

把系统想象成教务大厅的一个窗口。窗口只有一条铁规矩：

> **宁可查不到、请学生去问教务员，也绝不编一个字。**

下面按顺序认识 6 个角色。每个角色都按“它干什么 → 打个比方 → 源码在哪”来讲。

---

### 角色 ①：服务台（前端页面）

**它干什么**：显示输入框、进度、追问按钮，以及右侧的原文高亮面板。

**最特别的地方**：服务台里有一个很较真的质检员。后端递过来的结果，必须严格符合“3 号标准表格”。多一个字段、少一个字段，或者文字里夹了坏字符，质检员都直接拒收，不会显示给学生。

| 源码对照 | 作用 |
|---|---|
| [RuleCheckView.vue](../../agent/frontend/src/views/RuleCheckView.vue) | 页面本身 |
| [rule-task-workflow.js](../../agent/frontend/src/state/rule-task-workflow.js) | 提交、轮询、断网恢复 |
| [rule-agent-contract.js](../../agent/frontend/src/api/rule-agent-contract.js) | 质检员，对应 `RuleAgentContract.SCHEMA_VERSION = 3` |

---

### 角色 ②：门卫（HTTP 入口 + 开机自检）

门卫有两份工作：**白天查每个来访者**，**每天开门前先检查整栋楼**。

#### 白天：查每个请求

请求发到 `/api/zhku/controlled-preview/v2/tasks`。门卫查 4 件事：

1. 登录了吗？
2. 是学生角色吗？（`TrustedActor.Role.USER`）
3. 浏览器会话和操作者是同一个人吗？（`Owner(actorId, sessionNonce)`）
4. 请求体是合法 JSON 且不超过 64KiB 吗？

#### 开门前：开机自检（Fail-Closed）

**先说人话**：Fail-Closed 就是“拿不准就关门”。

系统启动时会检查三件事，任何一件不明确，**整个服务直接启动失败**：

| 检查项 | 要求 | 为什么 |
|---|---|---|
| 运行模式 | 必须明确写 `SIMULATED`（模拟）或 `ONLINE`（真实），不能不写 | 防止“以为在线，实际在跑模拟数据” |
| 模式互斥 | 两种模式不能同时打开；`ONLINE` 必须配好在线组件 | 防止配漏了偷偷退回模拟 |
| 数据库 | 只能连本机的专用库；禁用共享演示库端口 `54329`；密码不能写在 URL 里 | 防止误改别人的数据 |

> **比喻边界**：现实里门卫只是把人拦在门外，大楼照常营业。代码里更严格：配置一旦含糊，Spring Boot **根本起不来**，在 `BeanFactoryPostProcessor` 阶段就抛 `IllegalStateException`，一个请求都接不进来。

| 源码对照 | 作用 |
|---|---|
| [RuleAgentTaskController.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/web/RuleAgentTaskController.java) | HTTP 入口 |
| [RuleAgentRequestLimitFilter.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/web/RuleAgentRequestLimitFilter.java) | 64KiB 限制 |
| [RuleAgentControlledLaunchConfiguration.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/web/RuleAgentControlledLaunchConfiguration.java) | 模式检查、唯一工厂检查 |
| [RuleCheckPreviewConfiguration.java](../../knowledge/src/main/java/com/zhku/knowledge/rulecheck/web/RuleCheckPreviewConfiguration.java) | 受控数据源配置 |
| `Reviewed2025ControlledCatalogue.requireIsolatedDataSource` | 数据库地址检查 |

---

### 角色 ③：派单前台（任务账本）

**问题**：查条文加上 AI 组织语言要好几秒。如果让浏览器一直等着，HTTP 连接可能超时。

**做法**：像餐厅点餐一样。

1. 请求进门，前台先在数据库账本里记一笔。
2. 立刻给浏览器一张“取餐小票”（HTTP `202 Accepted`）。
3. 真正的活交给后台慢慢做，浏览器拿着小票定时来问“好了没”。

小票里有：`taskId`（工单号）、`turnId`（第几轮对话）、`runId`（这次干活的工号）、`version`（版本）、`duplicate`（是不是重复提交）。

| 源码对照 | 作用 |
|---|---|
| [RuleAgentTaskStore.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentTaskStore.java) | 总调度 |
| [JdbcRuleAgentTaskStateRepository.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/JdbcRuleAgentTaskStateRepository.java) | 所有写库的 SQL |
| [BoundedVirtualTaskExecutor.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/BoundedVirtualTaskExecutor.java) | 后台执行器 |

第 2 讲会详细讲这一部分。

---

### 角色 ④：找书员（检索 + 打分 + 年级冲突检测）

找书员用两种方式一起找条文：

- **按意思找**：问题和条文“意思像不像”（向量检索）。
- **按字面找**：条款号、关键词对不对得上（词法检索）。

两路各找 32 条，合并后请一位“打分裁判”（重排模型）挑出最相关的 8 条。

旁边还有一位**年级裁判**：学生没说年级时，如果发现 2022 级和 2024 级的规定在打架，它会让系统先问学生是哪一级。

| 源码对照 | 作用 |
|---|---|
| [PgHybridRuleRetriever.java](../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/PgHybridRuleRetriever.java) | 两路检索 |
| [DashScopeHttpRulePassageReranker.java](../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/DashScopeHttpRulePassageReranker.java) | 打分裁判 |
| [RuleVersionConflictDetector.java](../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/RuleVersionConflictDetector.java) | 年级裁判 |

第 3 讲会详细讲。

---

### 角色 ⑤：起草员 + 审稿人（AI 生成 + 程序核验）

**起草员是 AI**（`qwen-plus`）。但它不能自由发挥：

1. 程序先把每条校规切成带编号的句子，例如 `P1-S1`、`P1-S2`。
2. AI 只能输出 JSON，引用原文时**只填编号**，不自己抄原文。

**审稿人是普通 Java 代码**，不是另一个 AI。它检查：

- 编号是不是真实存在？
- 有没有把 2022 级的规定用在 2023 级学生身上？
- 结论里写的“第 24 条”，引用的原文里真的有吗？

检查不过，给 AI 一次重写机会；还不过，就不给结论，只把原文摆给学生看（Fail-Safe）。

| 源码对照 | 作用 |
|---|---|
| [HybridOnlineRuleAgentPipeline.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java) | 整条流水线 |
| [PassageSpanIndexer.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/PassageSpanIndexer.java) | 给句子编号 |
| [DashScopeHttpRuleChatClient.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DashScopeHttpRuleChatClient.java) | 调用 AI |
| [DeterministicCitationVerifier.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java) | 程序审稿 |

第 4 讲会详细讲。

---

### 角色 ⑥：跑腿手册（`agent-runtime`）

仓库里不止一个模块要“派人干活”。所以把“一次干活从开始、被叫停到结束怎么记录”抽成一本很薄的通用手册，不依赖 Spring。

| 源码对照 | 作用 |
|---|---|
| [AgentRunContext.java](../../agent-runtime/src/main/java/com/zhku/agent/agent/runtime/AgentRunContext.java) | 一次运行的上下文、停止信号 |
| [AgentRunState.java](../../agent-runtime/src/main/java/com/zhku/agent/agent/runtime/AgentRunState.java) | 一次运行的 7 种状态 |

---

### 先别进的 4 扇门

下面这些**不是**学生查证的主线。知道它们存在就行，初学别钻进去：

| 目录 / 类 | 是什么 |
|---|---|
| `agent/` | 通用工具 Agent 实验室，有终端、文件等高风险工具。和 `knowledge/` **没有编译依赖**，只是都用了 `agent-runtime/` |
| `knowledge/.../rag/`、`rulecheck/` | 早期普通问答和第一代 `/rule-check` 接口 |
| `governance/`、`publication/`、`ingestion/` | 校规“印刷厂”：把 PDF 清洗、审核、打标签后入库，不直接接学生请求 |
| `RuleAgentRunner`、`RuleAgentOnlineFactory` | 备用老产线（`pipeline-mode=legacy`），默认不走 |

---

## 2. 7 组最容易搞混的概念

每组都按“一句话 → 举例 → 源码”来讲。

### 混淆 1：`RuleAgentRunner` 不是当前主线

- **一句话**：它是备用老厨房，现在正常营业走新厨房。
- **细节**：配置项 `zhku.rule-agent.online.pipeline-mode` 不写时默认是 `hybrid`（`matchIfMissing = true`），装配的是 `HybridOnlineRuleAgentFactory → HybridOnlineRuleAgentPipeline`。写成 `legacy` 才走老产线。
- **源码**：[RuleAgentOnlineHttpConfiguration.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/web/RuleAgentOnlineHttpConfiguration.java)

### 混淆 2：`rag` 不是 `ruleagent`

- **一句话**：`rag` 是普通客服，搜到几段就交给模型；`ruleagent` 是专门的查证窗口，有工单、断电恢复、严格合同和逐字核验。
- **学习建议**：主线看 `ruleagent/` 和 `retrieval/structured/`，不要从 `rag/` 入门。

### 混淆 3：`TaskStatus`（5 态）不是 `AgentRunState`（7 态）

**一句话**：一个是“整张就诊单”，一个是“这一次化验单”。

| | `TaskStatus`（整张工单） | `AgentRunState`（这一次干活） |
|---|---|---|
| 给谁看 | 学生和业务层 | 后台运行记录 |
| 有哪些 | `ACTIVE`、`WAITING_USER`、`RESOLVED`、`STOPPED`、`FAILED` | `CREATED`、`RUNNING`、`STOP_REQUESTED`、`SUCCEEDED`、`INCOMPLETE`、`FAILED`、`CANCELLED` |

> 注意：数据库表里会把 `ACTIVE` 细分成 `QUEUED`（排队）和 `RUNNING`（在办），对外合同里合并成一个 `ACTIVE`。

**最反直觉的例子**：

学生问“学校报销校外租房吗？”。手册里没写，系统礼貌回答“没查到相关规定”。这时：

- `TaskStatus = RESOLVED`：系统给了学生一个负责任的交代，工单结案。
- `AgentRunState = INCOMPLETE`：这一次没有产出完整答案，如实记录。

> **比喻边界**：医院里“结案”通常表示化验做完了。代码里不一样：只要系统给了确定的交代（包括拒答 `ABSTAIN`、只答了一部分 `PARTIAL`），工单就算 `RESOLVED`。合同代码明确允许 `RESOLVED` 搭配 `SUCCEEDED` 或 `INCOMPLETE`（见 [RuleAgentContract.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentContract.java) 中 `TaskSnapshot` 的构造器检查）。

### 混淆 4：`version` 不是 `snapshot_version`

**一句话**：一个是柜台内部的叫号，一个是发给储户的存折页码。

| | `version`（内部暗号） | `snapshot_version`（对外版本） |
|---|---|---|
| 什么时候 +1 | 这一行**任何**状态变化：抢单、回收、交卷、澄清后重新排队 | 只有**对外发布新结果**时：出答案、发起追问、进入下一轮、超时或取消 |
| 谁用 | 数据库 CAS（对暗号） | 前端提交追问、取消时传的 `expectedVersion` |
| 学生能看到吗 | 看不到 | 看得到 |

**为什么要分开**：后台出故障自动重试一次（`RUNNING → QUEUED → RUNNING`），`version` 会连跳两次。但学生没看到任何新结果，所以 `snapshot_version` 必须不变。否则学生明明看的是最新页面，一点提交就报 `409` 冲突。

> **比喻边界**：很多普通 CRUD 系统一个 `@Version` 字段既做乐观锁又给前端用。这里必须拆开，因为后台存在用户看不见的重试。

### 混淆 5：`0.75 / 0.30` 不是 `0.90 / 0.75 / 0.20`

**一句话**：一个是“进门分数线”，一个是“判断打架的尺子”。

| | `0.75 / 0.30` | `0.90 / 0.75 / 0.20` |
|---|---|---|
| 用来干什么 | 决定条文能不能交给 AI | 判断不同年级的规定是否在打架 |
| 怎么用 | 第 1 名 `< 0.75` → 整轮拒答，不调 AI；其余每条 `< 0.30` → 剔除 | 主导条文 ≥ 最高分的 90%；对手 ≥ 主导条文的 75%；两者都 ≥ 0.20 |
| 什么时候生效 | 重排成功时 | 学生没说年级时 |
| 源码 | [HybridOnlinePipelineConfig.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlinePipelineConfig.java) | [RuleVersionConflictDetector.java](../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/RuleVersionConflictDetector.java) |

### 混淆 6：`0.18` 和 `0.45` 都不是当前值

- `0.18`：最早期的实验对照值。
- `0.45`：上一轮试过的单条淘汰线。
- **当前默认**：`DEFAULT_ABSTAIN_RERANK_THRESHOLD = 0.75`，`DEFAULT_MIN_PASSAGE_RERANK_SCORE = 0.30`。
- **为什么从 0.45 改回 0.30**：测试题 Q24 里有一条有用的重修流程条款只得了 `0.3234` 分，`0.45` 会把它误删（第 3 讲细讲）。

### 混淆 7：`/v2/tasks` 不是 `/rule-check`

- `/api/zhku/controlled-preview/v2/tasks`：当前主接口，异步 + 轮询 + 3 号合同。
- `/rule-check`：在 `rulecheck/web/` 下，第一代同步接口和回放入口。

---

## 3. 【不这么写会出什么线上惨案】

### 惨案 1：配置缺了就“自动退回模拟模式”

| | |
|---|---|
| **偷懒写法** | 发现在线配置漏了，打一行 `WARN` 日志，自动改用模拟模式继续启动 |
| **会发生什么** | 服务绿灯启动，学生照样能提问，几百毫秒就拿到排版漂亮、带条款号的答案。但这些答案来自测试桩，是假的。学生按假规定选课、退课，直到毕业审核才发现 |
| **另一个坑** | 如果不检查数据库地址，开发机可能误连到 `54329` 共享演示库，把全组数据改坏 |
| **现在怎么挡** | 开机自检：模式必须写明、互斥、只连本机专用库 |

> 一句话：**在合规系统里，“正常启动但给假答案”比“直接起不来”可怕得多。**

### 惨案 2：只用一个 `version`，不拆 `snapshot_version`

| | |
|---|---|
| **偷懒写法** | 一个版本号既给数据库对暗号，也给前端用 |
| **场景** | 学生拿到 `version = 1`。后台抢单后机器重启，120 秒后另一台机器回收并重跑。版本号悄悄变成了 4 |
| **会发生什么** | 学生页面上显示的还是“第 1 版”，他点“取消”或回复追问时带着 `expectedVersion = 1`，后端一对比是 4，返回 `409 冲突`。学生刷新后再点，后台可能又重试了一次，继续冲突 |
| **现在怎么挡** | 后台内部怎么重试，`snapshot_version` 都不变，直到真的发布了新结果 |

### 惨案 3：前端“宽容解析”，或把 `INCOMPLETE` 当错误

| | |
|---|---|
| **偷懒写法 A** | 前端只取自己需要的几个字段，其余忽略 |
| **会发生什么** | 后端某次重构漏传了 `evidenceRelations`（结论和原文的绑定关系），前端照样显示结论。学生以为每句话都有原文支撑，其实没有 |
| **偷懒写法 B** | 把 `INCOMPLETE` 当成失败，弹红色错误框 |
| **会发生什么** | 学生问校外租房，系统正确地回答“校规没覆盖”（`RESOLVED + INCOMPLETE`），界面却弹“系统异常请重试”。学生反复点重试，白白浪费资源 |
| **现在怎么挡** | 前端逐字段校验；明确区分工单状态和运行状态 |

---

## 4. 【架构选型对比与代价权衡】

| 议题 | 本系统怎么做 | 常见替代做法 | 为什么选当前做法 | 代价 / 以后怎么演进 |
|---|---|---|---|---|
| **启动策略** | 严格 Fail-Closed：模式必须写明、互斥、只能有一个工厂、只连专用库 | 缺配置就用 Mock 或内存库，打个 `WARN` 继续启动 | 这是防幻觉的校规系统，多人和 AI 都会改配置。项目曾经踩过“看起来接上了，实际在跑模拟”的坑（T05） | **代价**：本地启动门槛高，少配一个开关就起不来。**演进**：提供标准化的 Compose / Helm 配置模板，而不是放松代码检查 |
| **模块隔离** | `knowledge` 和通用 `agent` 没有编译依赖，只共用薄薄的 `agent-runtime` | 把通用工具 Agent 和校规查证放在一个 Spring 包里 | `agent` 有终端和文件操作权限，混在一起会扩大安全风险，也会拖慢校规回归测试 | **代价**：改 `agent-runtime` 要同时照顾两个下游。**演进**：流量大时 `knowledge` 单独部署，`agent-runtime` 发成独立 Maven 包 |
| **合同约束** | Java `record` 构造时检查规则 + 前端逐字段校验，两边镜像同一份合同 | 普通 POJO + Bean Validation；前端忽略未知字段 | 合同里有跨字段规则，例如“每个结论至少绑 1 条原文”“冲突至少 2 条原文”“偏移长度必须等于引文长度”，必须在对象创建时就保证 | **代价**：前后端强耦合，后端加一个可空字段前端不发版就整包拒收。所以 `V26` 把监控字段放进审计表，不碰对外合同。**演进**：大改时升到 `schemaVersion = 4` 并灰度，或用 OpenAPI / JSON Schema 生成两端代码 |

---

## 5. 【面试官三层连环追问】

> 每层先给“考点”和“答题骨架”，完整口语示范默认折叠。**建议先自己按骨架说一遍，再展开对照。**

### 追问组 A：状态建模与合同分层

#### L1 原理：为什么有两套状态？`RESOLVED` 为什么能配 `INCOMPLETE`？

**考点**：能否分清“整张工单”和“单次运行”。

**答题骨架**：
1. 一张工单可能跨多轮追问、多次重试，所以需要两层状态。
2. `TaskStatus` 5 态给学生看；`AgentRunState` 7 态记录单次运行。
3. 拒答或只答一部分：对学生是“有交代了”→ `RESOLVED`；对这次运行是“没产出完整答案”→ `INCOMPLETE`。

<details>
<summary>展开：口语示范</summary>

“因为一个查证任务可能跨好几轮追问，也可能失败重试好几次。`TaskStatus` 是给学生和业务看的，只有 5 个：`ACTIVE`、`WAITING_USER`、`RESOLVED`、`STOPPED`、`FAILED`，其中 `ACTIVE` 在数据库里又细分成 `QUEUED` 和 `RUNNING`。`AgentRunState` 是 `agent-runtime` 定义的单次运行状态，从 `CREATED`、`RUNNING`、`STOP_REQUESTED` 到四个终态。

`RESOLVED + INCOMPLETE` 最典型的就是拒答。比如学生问校外租房补贴，系统查完说‘校规没覆盖’。对学生来说，事情已经有了明确交代，所以工单是 `RESOLVED`；但这一次运行没有产出完整答案，所以如实记 `INCOMPLETE`。只答了部分子问题（`Coverage.PARTIAL`）也是一样的道理。”

</details>

**扣分雷区**：
- 把 `INCOMPLETE` 说成“报错了”或“还没算完”。
- 把数据库里的 6 种状态（含 `QUEUED/RUNNING`）和对外合同的 5 种状态混为一谈。

#### L2 施压：学生回复追问后进入第二轮，旧结果还在吗？前端怎么知道它是旧的？

**考点**：`ACTIVE` 状态下 `previousResult` 和 `publishedVersion < version` 的约束。

**答题骨架**：
1. 旧结果保留，避免页面突然变白。
2. 合同强制：旧结果的 `publishedVersion` **必须小于**当前快照 `version`。
3. 学生回复追问时 `snapshot_version` 已经 +1，所以前端一比较就知道“这是参考，不是新答案”。
4. 新一轮成功写回时，才把 `previous_result_json` 清空。

<details>
<summary>展开：口语示范</summary>

“看 `RuleAgentContract.TaskSnapshot` 的构造器就很清楚。任务在 `ACTIVE` 时，合同允许保留上一轮已经核验过的 `previousResult`，这样界面不会白屏。但它强制要求 `result.publishedVersion() < snapshot.version()`。因为学生提交追问回复时，`snapshot_version` 已经加 1 了，而旧结果里的 `publishedVersion` 还是上一轮的数字。前端看到 `publishedVersion` 比当前版本小、并且还没终止，就知道这只是上次的参考，新结果还没出来。数据库里旧结果存在 `previous_result_json`，等新一轮 `completeExecution` 成功写回才置空。”

</details>

**扣分雷区**：说“进入下一轮就把旧结果删了”。

#### L3 拷打：前端连字段数都要精确匹配，耦合太重了吧？以后 5 个前端怎么办？

**考点**：承认代价，说明这是刻意取舍，并给出演进方案。

**答题骨架**：
1. 承认：牺牲了后端单独发版的灵活性。
2. 换来的是：合同不会悄悄漂移，不会把缺少原文绑定的结论显示给学生。
3. 现阶段的缓解：监控统计类字段放进 `V26` 审计表的 `detail_json`，不碰对外合同。
4. 多端以后：升 `schemaVersion = 4` 做多版本路由，或用一份 Schema 生成两端代码；核心核验字段保持严格，展示类扩展字段可以放宽。

<details>
<summary>展开：口语示范</summary>

“确实，这样写牺牲了后端单独改字段的灵活性，换来的是零静默漂移。校规场景最怕后端重构少吐了一个字段，前端宽容地吞掉，结果把没有原文支撑的句子展示给学生。现在是单团队维护，我们用测试同时盯住 Java 的 `RuleAgentContract` 和 JS 的 `validateRuleAgentSnapshot`，易变的监控字段都放到 `V26` 的 `task_audit_events.detail_json`，不碰 v3 合同。以后如果接小程序、App 这种独立迭代的端，就升级到 `schemaVersion = 4`，服务端做多版本适配，或者用 OpenAPI / JSON Schema 生成 Java 和 TypeScript 代码。灰度期可以把规则改成‘核心核验字段严格，扩展展示字段可控降级’。”

</details>

**扣分雷区**：一味说“精确校验永远最好”，不敢承认发版耦合的代价。

---

### 追问组 B：开机自检与环境隔离

#### L1 原理：开机自检具体有哪几道卡？在哪个阶段拦？

**考点**：`BeanFactoryPostProcessor` 前置检查、模式互斥、唯一工厂、数据源隔离。

**答题骨架**：
1. **第一道**：`RuleAgentControlledLaunchConfiguration` 在 Bean 定义阶段检查——模式必须写明；模拟和在线不能同时开；`RuleAgentTaskStore.Factory` 必须**正好 1 个**。
2. **第二道**：`RuleAgentOnlineHttpConfiguration.Hybrid`——走在线混合模式却没有数据源也没有外部检索端口，启动失败。
3. **第三道**：`requireIsolatedDataSource` 检查真实连接地址——非本机、端口 `54329`、URL 带明文密码，一律拒绝；`RagProviderConfiguration` 开了 RAG 却没有有效 profile，也拒绝启动。

<details>
<summary>展开：口语示范</summary>

“主要靠三块配置在 Spring 上下文刷新时拦住。第一块是 `RuleAgentControlledLaunchConfiguration`，它用 `BeanFactoryPostProcessor` 在 Bean 定义阶段就检查，那时还没建连接池、没读 API Key。要求 `zhku.rule-agent-launch.executor` 必须是 `SIMULATED` 或 `ONLINE`，不能缺省；模拟和 `online-enabled=true` 不能同时开；容器里的 `RuleAgentTaskStore.Factory` 必须正好一个，多了直接报错，不准用 `@Primary` 糊过去。第二块是 `RuleAgentOnlineHttpConfiguration.Hybrid`，在线混合模式下既没有 `DataSource` 也没有外部 `RuleRetrievalPort`，就启动失败。第三块是数据源和 RAG：`Reviewed2025ControlledCatalogue.requireIsolatedDataSource` 检查真实的 `HikariDataSource` 地址，非回环、`54329` 端口、URL 带密码都拒绝；`RagProviderConfiguration` 开了 RAG 但没配有效 profile 也拒绝启动。”

</details>

**扣分雷区**：把运行时异常当成开机自检；漏掉“多个工厂不能用 `@Primary` 覆盖，必须显式报错”。

#### L2 施压：源码注释说“不给在线工厂加 `autowireCandidate=false`”，为什么？`legacy` 不用了为什么不删？

**考点**：是否真读过源码注释和 `ADR-012`。

**答题骨架**：
1. `autowireCandidate=false` 也会挡住**构造器注入**，在线分支自己都拿不到工厂，装配失败。
2. 所以改为在 `BeanFactoryPostProcessor` 里用 `getBeanNamesForType` 显式检查唯一性。
3. 不删 `legacy`：它支撑既有的 T06 受控宿主和一批回归测试；保留它作为一键回退通道，风险最低（`ADR-012`）。

<details>
<summary>展开：口语示范</summary>

“`autowireCandidate=false` 不只是阻止别人顺手注入它，Spring 对构造器参数注入也认这个标记。一旦加在在线工厂上，`ONLINE` 分支连自己要用的 `Factory` 都注入不进去，装配直接失败。所以作者改成在 `BeanFactoryPostProcessor` 里调 `getBeanNamesForType` 做唯一性检查，既防了双工厂，又不破坏正常注入。不删 `legacy` 是为了保留可逆性：`ADR-012` 写明旧的 `RuleAgentOnlineFactory` 还支撑着 T06 受控宿主和一批回归测试，正式退役前只把默认值切到 `hybrid`，`legacy` 留作应急回退。”

</details>

**扣分雷区**：现编“为了动态代理”；或者说“忘了删”。

#### L3 拷打：互联网系统都讲高可用和优雅降级，你们动不动就不让启动，误改一个参数全挂怎么办？

**考点**：区分“可用性”和“正确性”的权重，结合发布流程。

**答题骨架**：
1. 看业务：推荐位配置丢了可以降级显示热门；但校规答错会影响学籍、学位，错误成本远大于短暂不可用。
2. 检查都在**启动阶段**，配合滚动发布 / 蓝绿部署的 Readiness 探针，配置错的新实例过不了健康检查，不会接流量，旧实例继续服务。
3. 所以这反而是在发布门口第一时间暴露问题，更安全。

<details>
<summary>展开：口语示范</summary>

“这得看业务权重。电商首页推荐位配置丢了，降级显示默认热门完全没问题。但我们回答的是学籍、学位、补考这类问题，一旦错误回退到模拟工厂或连错库，学生会以为拿到了学校的权威答复，这种带病高可用的代价远大于短暂不可用。而且检查全在启动阶段，只要配了滚动发布或蓝绿部署的 Readiness 探针，配置错的新实例根本过不了健康检查、接不到流量，旧实例还在正常顶着。问题在发布环节就暴露了，反而更安全。”

</details>

**扣分雷区**：只说“老板要求的”，不结合发布机制解释。

---

## 6. 【3 句人话总结 + 必看源码清单】

### 3 句话

1. 表面上是“查校规的 AI”，骨子里是**把 AI 关进工单、门控、逐字核验三道笼子**的合规系统；宁可不启动、宁可拒答，也不给假答案。
2. 读源码直奔 `ruleagent/`、`retrieval/structured/` 和前端合同，先别进 `agent/` 和 `rag/`。
3. 先分清三组概念：**工单状态 vs 运行状态**、**内部暗号 `version` vs 对外版本 `snapshot_version`**、**进门分数线 `0.75/0.30` vs 打架尺子 `0.90/0.75/0.20`**。

### 必看源码（按顺序）

| 顺序 | 文件 | 先看什么 |
|---|---|---|
| 1 | [RuleAgentContract.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentContract.java) | 文件开头的常量和 `DEFAULT_BUDGET`；然后看 `ResultEnvelope`、`TaskSnapshot` 的构造器检查 |
| 2 | [rule-agent-contract.js](../../agent/frontend/src/api/rule-agent-contract.js) | `fields()` 和 `validateRuleAgentSnapshot()`，对照 Java 版看两边如何镜像 |
| 3 | [AgentRunState.java](../../agent-runtime/src/main/java/com/zhku/agent/agent/runtime/AgentRunState.java)、[AgentRunContext.java](../../agent-runtime/src/main/java/com/zhku/agent/agent/runtime/AgentRunContext.java) | 7 种状态怎么流转；`finishUnlessStopped()` |
| 4 | [RuleAgentControlledLaunchConfiguration.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/web/RuleAgentControlledLaunchConfiguration.java) | `ruleAgentLaunchModeGuard()` 和 `requireSingleFactory()` |
| 5 | [RuleAgentOnlineHttpConfiguration.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/web/RuleAgentOnlineHttpConfiguration.java) | `Hybrid` 和 `Legacy` 两个内嵌配置类的 `@ConditionalOnProperty` |

---

## 7. 闭卷自测

<details>
<summary>1. 学生问了手册里没有的问题，系统礼貌拒答。TaskStatus 和 AgentRunState 分别是什么？为什么？</summary>

`TaskStatus = RESOLVED`（给了学生负责任的交代），`AgentRunState = INCOMPLETE`（这次运行没有产出完整答案）。

</details>

<details>
<summary>2. 后台自动重试了一次，version 和 snapshot_version 各怎么变？</summary>

`version` 会增加（抢单、回收、再抢单都会 +1）；`snapshot_version` 不变，因为没有对外发布新结果。

</details>

<details>
<summary>3. 运维忘了写 zhku.rule-agent-launch.executor，系统会怎样？</summary>

启动失败。`RuleAgentControlledLaunchConfiguration` 在 Bean 定义阶段就会抛 `IllegalStateException`，不会默认退回模拟模式。

</details>
