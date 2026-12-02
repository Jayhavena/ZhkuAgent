# ZhkuAgent 白话架构导读与面试实战指南（`docs/learning-guide/`）

> **当前对齐基线**：`main` 分支（HEAD `d65ca06edd9f92c277c949f16f62c83e7437b770`）。  
> **安全边界说明**：本目录全部为只读学习文档，未改动任何业务代码、配置、SQL 迁移、测试、Prompt、阈值或 `STATUS.md`，也未运行全量测试、数据库或在线大模型。

---

## 一、这套学习资料怎么读？

如果你之前看《ZhkuAgent 完整模块地图与系统学习指南》觉得“名词太密、一眼望去全是工程术语”，这套 6 篇手册就是为了**把硬核源码翻译成大白话白板串讲 + 面试官连环实战**而写的。

全套资料共 6 份文件，建议按顺序从头到尾啃，不要直接扎进无关目录：

| 序号 | 文档 | 你能学到什么 | 建议投入 |
|---|---|---|---|
| **总览** | [00-README.md](./00-README.md) | 架构一图看懂、7 组易混概念极简对照、受保护红线速查、新旧版本差异 | 15 分钟 |
| **第 1 讲** | [01-global-map-and-pitfalls.md](./01-global-map-and-pitfalls.md) | 6 个核心角色怎么接力、为什么开机宁可报错不开门、7 组最容易混的概念拆解 | 45 分钟 |
| **第 2 讲** | [02-task-state-machine-and-reliability.md](./02-task-state-machine-and-reliability.md) | 从接单到交卷：短事务 A/B、租约回收、`SKIP LOCKED`、跨实例取消竞态、110s 死线与背压 | 60 分钟 |
| **第 3 讲** | [03-hybrid-retrieval-and-rerank.md](./03-hybrid-retrieval-and-rerank.md) | 父子切片护“但书”、向量+词法双路检索、HNSW 迭代扫描、RRF 与重排降级、`0.75/0.30` 与冲突门控 | 60 分钟 |
| **第 4 讲** | [04-generation-verification-and-frontend.md](./04-generation-verification-and-frontend.md) | 三态 JSON、`spanIds` 服务端回填、纯代码逐字核验、Fail-Safe、V26 账本、前端防误导与原文撤回 | 60 分钟 |
| **第 5 讲** | [05-interview-tradeoffs-and-deep-dive.md](./05-interview-tradeoffs-and-deep-dive.md) | 3 分钟（含 60 秒）口语化项目介绍稿、8 项全局架构代价总表、5 条跨模块综合连环追问剧本 | 60 分钟 |

**手机/无电脑看代码怎么用？**  
先把第 1～4 讲里的【大白话故事线】和【不这么写会出什么线上惨案】当技术故事读完，在脑子里把“一个学生提问从点击提交到显示在屏幕”的画面串起来；回到电脑旁再按每讲文末的【对应必看源码清单】，直奔指定类和关键方法核对，效率最高。

---

## 二、源码更新提示：当前 `main`（`d65ca06e`）与旧指南的 5 处差异

如果你手里还有早期基于 `feat/multi-instance-lease-and-cancel`（`7d6908e0`）写的导读笔记，注意当前 `main` 分支已经合流了 P0、P1、P2 及 RAG 句段 ID 引文回填，阅读源码时以以下 5 处最新真值为准：

| 差异点 | 早期指南旧状态 | 当前 `main`（`d65ca06e`）源码真值 | 对应文件 / ADR |
|---|---|---|---|
| **1. 分支与合流进度** | 停留在 `feat/multi-instance-lease-and-cancel` | P0 + P1 + P2 + RAG 句段回填已全部合流到 `main` | `STATUS.md` |
| **2. ADR 编号延展** | 仅列到 `ADR-014`（且将多实例租约标为 `ADR-014`） | **`ADR-014` 是 110s 执行截止点与 HTTP 中断**；**`ADR-015` 才是多实例租约与取消**；**`ADR-016` 是句段稳定 ID 回填与适用性实验** | `docs/engineering-ledger/adr/ADR-014`～`016` |
| **3. 生成引用协议（重大升级）** | 让大模型在 JSON 里自己抄写 `citations[{passage_id, clause_no, quote}]` | **改用 `PassageSpanIndexer` 生成 `P<n>-S<n>` 句段标签，模型只需输出 `"spanIds": ["P1-S1"]`**，服务端精确合并相邻句段并回填原文与 UTF-16 偏移，再用 `DeterministicCitationVerifier.verifyWithSpans(...)` 全套复核 | `PassageSpanIndexer.java`、`HybridOnlineRuleAgentPipeline.java`、`DeterministicCitationVerifier.java` |
| **4. 110s 硬预算与 P1+P2 竞态** | 未展开单轮截止点与完整响应体限时 | `RuleAgentRunDeadline` 默认 110s 共享单调截止点 + `DashScopeHttpTransport` 响应体限时 + 事务 B 前清 deadline 中断位；超时与持久 `cancel_requested_at` 相撞时自动补交 `STOPPED / CANCELLED` | `RuleAgentRunDeadline.java`、`DashScopeHttpTransport.java`、`RuleAgentTaskStore.java` |
| **5. P0 受控连接池统一** | 未单列 Hikari 连接池治理 | 三大受控配置统一托管 `HikariDataSource`（PG 建连/读/取消 `1/2/1s`，主池 `8+2`，持久身份池 `2` 且包装隔离），硬拒绝非回环库与 `54329` | `RuleCheckPreviewConfiguration.java`、`ControlledPreviewConfiguration.java`、`Reviewed2025ControlledCatalogue.java` |

---

## 三、一图看懂 ZhkuAgent 全局架构

```text
[学生浏览器 Vue 3]  agent/frontend/src/views/RuleCheckView.vue
   ├─ rule-task-workflow.js（幂等键/pending/recover/epoch/原文生成代际）
   └─ rule-agent-contract.js（schemaVersion=3 精确字段数死磕校验）
          │
          │ HTTPS + Session + CSRF (/api/zhku/controlled-preview/v2/tasks)
          ▼
[铁面门卫与 HTTP 入口]  RuleAgentTaskController + RuleAgentRequestLimitFilter (64KiB)
   ├─ 启动期 Fail-Closed：RuleAgentControlledLaunchConfiguration / RuleCheckPreviewConfiguration
   └─ 读接口实时复核：GET /{taskId} 与 GET /{taskId}/originals/{token} 重查 checksum/revision/span
          │
          ▼
[异步调度与双短事务层]  RuleAgentTaskStore + BoundedVirtualTaskExecutor (8并发 + 16排队 = 24槽位)
   ├─ 前置短事务：createTask / submitClarification / recordCancelRequest (REQUIRES_NEW + 幂等表)
   ├─ 短事务 A：claimForExecution (CAS: QUEUED→RUNNING, 租约120s, version+1, 记 queueWaitMs)
   ├─ 计时死线：RuleAgentRunDeadline (110s单调时钟) + DashScopeHttpTransport
   ├─ 租约回收：RuleAgentLeaseReaper (15s巡检, 32条/批, FOR UPDATE SKIP LOCKED, 最多重试2次)
   └─ 短事务 B：completeExecution (CAS: task_id+run_id+RUNNING+version+cancel_requested_at 栅栏)
          │                                       ▲
          │ （全程严格在数据库事务之外运行！）        │ 仅状态元数据落库 PG16 (V24/V26/V27)
          ▼                                       │
[在线混合查证管线]  HybridOnlineRuleAgentPipeline
   ├─ 1. 槽位与重检：HybridSlotGapAnalyzer + 澄清恢复强制 reRetrieved=true 注入年级硬过滤
   ├─ 2. 混合召回：PgHybridRuleRetriever (V25)
   │      ├─ 向量路：DashScopeHttpEmbeddingClient (qwen3.7-text-embedding-flash, 1024维)
   │      │         → PG16 前置硬过滤 + SET LOCAL hnsw.iterative_scan=relaxed_order → Top32
   │      ├─ 词法路：AcademicLexicalTokenizer + simple tsvector + pg_trgm(0.25) → Top32
   │      └─ RRF (k=60) + 父条款折叠 (StructuredRuleChunker 450字父子切片保护“但书”)
   ├─ 3. 精排与降级：DashScopeHttpRulePassageReranker (qwen3.7-text-rerank → 5min冷却 → qwen3-rerank → RRF)
   ├─ 4. 门控与冲突：Top1 < 0.75 快拒 / 逐条 < 0.30 剔除 / 双路挂则 FAILED / 冲突 0.90·0.75·0.20 追问年级
   ├─ 5. 句段与生成：PassageSpanIndexer (P<n>-S<n>) → DashScopeHttpRuleChatClient (qwen-plus, temp=0, JSON)
   └─ 6. 核验与兜底：DeterministicCitationVerifier.verifyWithSpans (0.08ms) → 最多1次重写 → Fail-Safe(SCOPE原文)
          ▲
          │ 共享“单次 Run 生命周期与中断语义”
[轻量运行底座]  agent-runtime/ (AgentRunContext / AgentRunState / AgentRunTask)
```

> **旁路与隔离模块（初学先别进错门）**：
> - `agent/`：通用 ReAct/Tool Agent 演示（带终端、文件工具），与 `knowledge` **无编译依赖**，仅共用 `agent-runtime`。
> - `knowledge/.../rag/` 与 `/rule-check`：通用问答与旧版 v1 回放，不在 v3 主链路。
> - `RuleAgentRunner` / `RuleAgentOnlineFactory`：旧版 `pipeline-mode=legacy` 回退分支，默认主链路走 `HybridOnlineRuleAgentFactory`。

---

## 四、7 组最容易搞混概念的极简人话对照表

| 序号 | 极易混淆的两方 | 一句话人话区分 | 真实源码坐标 |
|---|---|---|---|
| 1 | **`RuleAgentRunner`** vs **`HybridOnlineRuleAgentPipeline`** | 前者是老厂房旧流水线（`pipeline-mode=legacy`），后者才是现在默认上线跑的主产线。 | `RuleAgentOnlineHttpConfiguration.java` |
| 2 | **`knowledge/rag`** vs **`knowledge/ruleagent`** | `rag` 是普通聊天问答角；`ruleagent` 才是带工单状态机、逐字核验、硬合同的学生查证核心区。 | `knowledge/.../rag/` vs `knowledge/.../ruleagent/` |
| 3 | **`TaskStatus`（5 态）** vs **`AgentRunState`（7 态）** | `TaskStatus` 是“总工单进度”；`AgentRunState` 是“这一次派工的动作”。工单可以 `RESOLVED`（已礼貌答复“没查到”），这次跑腿却标 `INCOMPLETE`。 | `RuleAgentContract.java`、`AgentRunState.java` |
| 4 | **`version`** vs **`snapshot_version`** | `version` 是数据库防两个线程撞改的“内部小票号”；`snapshot_version` 是给前端看的“对外公示版本号”（`expectedVersion` 对的是它）。 | `V24` SQL、`JdbcRuleAgentTaskStateRepository.java` |
| 5 | **`0.75 / 0.30`** vs **`0.90 / 0.75 / 0.20`** | `0.75 / 0.30` 是生成前的“进门安检线”（Top1 拒答 / 逐条淘汰）；`0.90 / 0.75 / 0.20` 是判断不同年级校规有没有“打架”的“裁判尺”。 | `HybridOnlinePipelineConfig.java` vs `RuleVersionConflictDetector.java` |
| 6 | **`0.18 / 0.45`** vs **`0.75 / 0.30`** | `0.18`（早期对照）和 `0.45`（上轮淘汰阈值）都是历史旧数字，当前源码默认就是 **`0.75 / 0.30`**。 | `HybridOnlinePipelineConfig.java`、`ADR-013` |
| 7 | **`/v2/tasks`** vs **`/rule-check`** | `/api/zhku/controlled-preview/v2/tasks` 是当前学生查证主接口；`/rule-check` 是 v1 老接口和回放入口。 | `RuleAgentTaskController.java` |

---

## 五、受保护红线速查卡（改代码/面试必背）

| 红线项 | 当前源码真值 | 乱动的后果 |
|---|---|---|
| **重排门控阈值** | `abstainRerankThreshold = 0.75`，`minPassageRerankScore = 0.30`（仅 `0.30` 可设为 `0` 关闭），`candidateLimit = 32`，`topK = 8`，`maxRewriteAttempts = 1` | 调高 `0.30`（如回到 `0.45`）会误杀有效弱相关证据（如 Q24 `0.3234`）；调低 `0.75` 会把库外垃圾题放进大模型 |
| **版本冲突策略** | `RuleVersionConflictDetector.DEFAULT`：窗口 `5`、领跑前 `2` 席、RRF `0.85 / 0.85`、重排 `0.90 / 0.75`、绝对下限 `0.20`、不同条款主题 Dice `>= 0.35` | 放宽会天天追问年级（Over-clarification）；收紧会漏掉跨年级冲突 |
| **v3 合同闭合** | `RuleAgentContract.SCHEMA_VERSION = 3`；前后端精确字段数校验；`Evidence` 必被 `EvidenceRelation` 使用；`CLAIM >= 1`、`CONFLICT >= 2` 证据 | 后端增删任何字段，前端 `rule-agent-contract.js` 直接整包拒收 |
| **硬预算上限** | `DEFAULT_BUDGET`：单 run 最多 `5` 次模型尝试、`6` 工具步、单次模型 `20s`、整 run `110s`；单 task 最多 `3` 次 run、`12` 次模型、`2` 轮澄清；`8` 条证据 / `32KiB` / 请求 `64KiB` / 输出 `1024` tokens / 等待 `5min` / 任务 `15min` | 前端同步硬校验 `modelAttemptCount 0..5`、`toolStepCount 0..6`，只改一边必炸 |
| **生成与引用协议** | `SYSTEM_PROMPT` 强制三态 JSON + `spanIds`；`temperature = 0.0`；最短有效句段 `MIN_QUOTE_CHARS = 8`；单引文上限 `MAX_QUOTE_CHARS = 4096`；严禁未归因条款号与跨年级串用 | 未经真在线复核不得往生产 Prompt 加实验指令（Q15/Q24 实验仍在实验桩） |
| **父子切片边界** | `StructuredRuleChunker.DEFAULT_MAX_CHILD_CHARS = 450`；整条作父块，超长才拆子块，但书/列举强粘合 | 机械定长切分在实测 `E0` 会把“但……除外”完整率打成 `0.0000` |
| **启动期 Fail-Closed** | 受控模式必须显式 `SIMULATED` 或 `ONLINE`（互斥、无默认）；只允许唯一 `Factory`；查证库仅允许专用回环库且禁 `54329`；RAG 开但无 active profile 直接拒启 | 静默回退会把本地模拟当成真实在线服务，导致严重线上欺骗性事故 |
| **事务外 I/O 纪律** | 向量计算、重排、对话 HTTP、澄清前证据 `revalidate` 严禁放在数据库事务内（`PgHybridRuleRetriever` 等会代码断言抛异常） | 8–12 连接的 Hikari 池数秒被拖死，全站接口雪崩 |
| **既有全量测试红灯** | `STATUS.md` 2026-12-01 记录 `knowledge` 全量 2,079 项含 27 失败、145 错误、14 跳过（依赖独立空库/专库或 Windows 子进程） | 禁止直接跑全量 `mvn test` 当作回归门禁，应跑指定离线定向测试集 |
