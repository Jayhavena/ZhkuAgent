# 双版实习简历（STAR + 量化）与 4 个现场演示剧本

> **对齐基线**：`main@1febd7e`（覆盖 `ADR-001`～`048`，共 47 份有效 ADR，跳过预分配未使用的 `ADR-045`；**不含盲测题面正文、不含任何凭证值**）。  
> **互链导航**：[可追溯口径账本](./claims-ledger.md) · [学习指南入口](../../learning-guide/00-README.md) · [面试实战手册](../../learning-guide/05-interview-tradeoffs-and-deep-dive.md) · [ADR 与实证总账](../../engineering-ledger/INDEX.md)。  
> **诚实口径声明**：本文档两版简历中出现的**每一个量化数字**均须在 [`claims-ledger.md`](./claims-ledger.md) 中原样可查；路线图 **`T5`（AI 裁判人工校准）与 `T6`（评测工作台五步分锅漏斗 UI）尚未执行/上线**，任何对外投递与现场演示严禁冒充已完成。

---

## 一、双版简历（STAR + 量化）

> 使用建议：复制对应版本到简历中时，**保留分母与关键不利边界口径**（或在面试追问时主动说明），避免被面试官追问“样本量是多少”“显著吗”时失分。

### 版本 A：AI Agent / LLM 应用开发实习

**项目名称**：ZhkuAgent — 可核验高校校规查证 Agent（独立开发）  
**技术栈**：Java 21 · Spring Boot · PostgreSQL 16 (`pgvector` + `pg_trgm`) · Vue 3 · 阿里云百炼（`qwen-plus` / `qwen3.7-text-rerank` / `qwen3.7-text-embedding-flash`）· Python 评测工具链

- **一句话概述（S/T）**：面向高校学籍、选课重修、学位授予、处分解除、请假缓考等高风险规章问答场景，针对长条文末尾“但书反转”、多年级规定冲突与大模型引用幻觉痛点，独立设计并验证“受控检索 + 确定性核验 + 盲测闭环”校规查证 Agent，挂载全量 `1,281` 切片 / `1,233` 叶子向量开展真实百炼对照实验。
- **防幻觉生成与句段回填（A/R）**：弃用模型直抄原文方案，设计父子切片护但书（但书完整率 `0.0000 → 1.0000`、跨年级串台 `24 → 0`）、`PassageSpanIndexer` `P<n>-S<n>` 句段编号与 `spanIds` 服务端回填（Q14 首过 `1/3 → 3/3`、重写 `2 → 0`、5 对总 Token `21,800 → 13,949`），叠加平均 `0.08ms` 的纯代码 `DeterministicCitationVerifier`（白名单/逐字/跨年级隔离）；在不放宽核验不变量前提下对齐提示词与重写反馈，使 `dev20` 报错 `1 → 0`、`SKL-01` `0/3 → 9/9`（对话 Token `-42.6%`）。
- **灰区双条款重排门控与动态截尾（A/R）**：针对单阈值 `0.75` 误杀跨章正例、直降 `0.65` 又放进历史负例的问题，构建“`0.75` 主线 + `[0.65, 0.75)` 灰区须有独立第二条款 `>=0.60` 佐证”门控（按正文与规章条款号去重防同条自证）并配合 `0.39` 动态相对截尾；在 `203` 次在线调用三臂消融中救回 `TOOL-02`（金标 `0/3 → 3/3`）并守住历史负例 `9/9` 秒拒，对话 Token 较直降 `0.65` 减少 `-28.1%`。
- **多轮记忆、6 技能包耦合路由与受控 `ref-k` 工具（A/R）**：落地显式账号记忆（`MEM-01～03` B 组 `3/3` 全胜，`MEM-01` 对话 Token `-55.9%`），将技能包扩至 `6` 个并实现双技能耦合优先级消解（`>2` 包安全回退），离线路由由 `35/80 (43.75%) → 80/80 (100.0%)`（收尾后 `82/82`）；为补查循环加保守预覆盖早停（3 题总 Token `-45.1%`）与 `ref-k` 白名单翻页工具（`LIMIT 256`）。在 `108` 次翻页消融（P4）中如实记录主假设 **H1 不成立**（首轮已捞回 `24/24`，`ADDED=0`、净胜 `0 < 2`、对话 Token `+14.4%`、总 Token `+4.0%`），但护栏实现 `0/294` 无效引文与库外零额外调用。
- **独立盲测与错题回归闭环（A/R）**：冻结 `30` 题独立盲测集，按拉丁方完成 A/B/C/D 四组 × `Pass^3` 共 `360` 次规范运行与双盲评审：全臂 **`invalidCitations=0`**；**C 组（记忆 + 6 技能）综合最优**（`DONE 82/90 (91.11%)`、`judge_PASS 45/90 (50.00%)`、`P50 9,187.0 ms`）；D 组跨章引用召回 `C:78.44%→D:88.00%`、证据支撑率 `68/90 (75.56%)` 显著优于 A 组 `59/90`（`p=0.0490`）。同时直面不利结果：`grade_PASS` 仅 `13.33%–14.44%`（`115` 例仅终态口径串不匹配）、`MISSING_EXCEPTION` 各臂 `36–37` 次、D 组对抗题 `1/12`、`B vs A / C vs B / D vs C` 未达显著。导出 `5` 道错题最小通用修复复测 `60` 次，使 `DONE 25/60 (41.7%) → 50/60 (83.3%)`（`p=0.000170`）、`judge_PASS 24/60 (40.0%) → 38/60 (63.3%)`（`p=0.020062`）、`BLD-ADV-04 0→12`（诚实记录 `BLD-SKL-06` 路由 `0/6→6/6` 但 `DONE 12→8`）。

---

### 版本 B：Java 后端 / AI 工程方向实习

**项目名称**：ZhkuAgent — 高可靠规则查证后端与评测平台（独立开发）  
**技术栈**：Java 21（虚拟线程）· Spring Boot · PostgreSQL 16（`pgvector` / `pg_trgm` / Flyway）· HikariCP · SSE · ArchUnit · Docker Compose · GitHub Actions

- **一句话概述（S/T）**：在单机 PG16 约 10 连接与零外部 MQ/Redis 约束下，为高校校规 AI 查证系统构建高可靠异步执行引擎、原子并发控制、增量索引发布流水线与全链路可观测/离线 CI 门禁体系，并通过真实 PG16 压测与 `360` 次在线百炼盲测验收。
- **短事务状态机、`V29` 原子名额锁与崩溃恢复（A/R）**：用 `REQUIRES_NEW` 拆分抢单/交卷短事务与事务外虚拟线程执行，杜绝慢 AI 外调拖死数据库连接池（执行期 Hikari 活跃连接 `0`、6 线程同键 `23505` 去重零 `500`、异键 CAS `1` 胜 `5` 冲突）；新增 `V29` `rule_agent_capacity_lock` 顺序行锁表，经 `8` 轮 × `10` 线程同库开关消融将全局上限 `3` 超发由 `8/8 → 0/8`（峰值 `10 → 3`）、主体上限 `2` 超发由 `8/8 → 0/8`（峰值 `10 → 2`），160 次加锁创建 `p50=15ms / p95=24ms / max=27ms`，三崩溃点恢复 `122/96/112 ms`。
- **SSE 生命周期与供应商防雪崩治理（A/R）**：设计心跳看门狗、按次发送超时与 `ConversationRunGuard` 线程级反脏写栅栏，实现 `first_event_latency_ms=28`、`disconnect_release_ms=387`、`cancel_release_ms=6`、`dirty_db_writes=0`、`leaked_active_streams=0`、`double_cleanups=0`；构建共享 `RuleAgentProviderCallBudget` CAS 额度、`402` 5m 冷却与 Token 预扣，回环消融中 12 并发 429 调用 `baseline_http_calls=72 → candidate_http_calls=6`、`402` 连续请求 `5→1`、预扣外发 `5→2`（实耗 `750→300`）。
- **单库 PG16 增量向量翻牌、并行双路检索与表格双视图（A/R）**：基于 `V30` 实现 Embedding 差量过滤与单事务原子翻牌（未变批次 `embed()=0`、3 改 1 仅 `embed()=1`、PG16 `14/14`）；基于 `V31` 落地虚拟线程双路并行检索（向量 `hnsw.iterative_scan` Cat4 Recall@5 `0.0000 → 1.0000` + 原生词法保护，PG16 `30/30`）；基于 `V32` 落地规章表格双视图（PG16 `27/27`）；结合跨章补检索与 `PromptTokenBudget` 打包使 `all_hit_at_8` `0/5 → 5/5`、`prompt_chars` `-26.12%`、`grand_tokens` `-22.35%`（`51,891 → 39,287` 字符）。
- **契约守卫、分层测试与真实在线验收闭环（A/R）**：落地前后端 `schemaVersion=3` 精确字段校验与读时锁外复核实时 `409` 撤回；通过五种正交 JUnit 标签 + Surefire 默认排除 + ArchUnit `7/7` 规则治理离线 CI 门禁，达成 `agent-runtime 42 + knowledge 2,103 = 2,145` 项单测全绿、核心回归 `350` 项 / `21` 条固定标准、质量门禁 `4/4`（`onlineCalls=0`）、Python 单测 `237/237 + 54/54`、仓库护栏 `7,505` 文件 `0` 违规；并在真实 PG16 + 百炼 `360` 次盲测中验证核验平均 `0.08ms` 与全臂 `invalidCitations=0`（注：T5 裁判人工校准与 T6 五步漏斗 UI 待上线）。

---

## 二、数字溯源对照表（逐项映射至 `claims-ledger.md`）

| 简历版本 | 简历引用数字 | `claims-ledger.md` 对应条目 | 原始来源 |
| --- | --- | --- | --- |
| A | `1,281` 切片 / `1,233` 叶子向量 | `1.1` · 父子切片护但书与重排精排（`ADR-005/006/009`） | `INDEX.md#L17` |
| A | `0.0000 → 1.0000`（但书完整率）、`24 → 0`（跨年级串台） | `1.1` · 父子切片护但书与重排精排（`ADR-005/006/009`） | `INDEX.md#L13` |
| A | `1/3 → 3/3`（Q14）、`2 → 0`（重写）、`21,800 → 13,949` | `1.1` · 强制重检、确定性核验与 `spanIds` 回填（`ADR-007/008/016`） | `INDEX.md#L24` |
| A / B | `0.08ms` | `1.1` · 强制重检、确定性核验与 `spanIds` 回填（`ADR-007/008/016`） | `INDEX.md#L16` |
| A | `dev20` 报错 `1 → 0` | `1.2` · 提示词与结业后果口径对齐第二期（`ADR-042`） | `ADR-042/report.md#L20` |
| A | `SKL-01` `0/3 → 9/9`、`-42.6%` | `1.2` · P5b 非受控“培养方案/门数”缺口对齐（`ADR-046`） | `ADR-046/report.md#L38-L42` |
| A | `0.75` / `[0.65, 0.75)` / `>=0.60` / `0.65` / `203` / `0/3 → 3/3` / `9/9` / `-28.1%` | `1.2` · 双条款灰区重排快拒校准（`ADR-043`） | `ADR-043/report.md#L20-L58` |
| A | `0.39` 动态相对截尾 | `1.1` · 增量向量 Diff、并行双路检索与表格双视图（`ADR-024/026/027/028`） | `INDEX.md#L35` |
| A | `MEM-01～03` `3/3`、`-55.9%` | `1.2` · 账号记忆与追问（`MEM-01～03`，`ADR-040`） | `ADR-040/report.md#L16-L20` |
| A | `6` 包、`>2`、`35/80 (43.75%) → 80/80 (100.0%)`、`82/82` | `1.2` · P6 六套校园技能包与耦合冲突路由（`ADR-047`） | `ADR-047/report.md#L20-L24`、`INDEX.md#L54` |
| A | `3` 题总 Token `-45.1%` | `1.2` · D 组技能补查早停（`ADR-041`） | `ADR-041/report.md#L16-L23` |
| A | `LIMIT 256`、`108` 次、`24/24`、`ADDED=0`、`0 < 2`、`+14.4%`、`+4.0%`、`0/294` | `1.2` · P4 受控交叉引用翻页消融（`ADR-044`） | `ADR-044/report.md#L6-L42` |
| A / B | `30` 题、`4` 臂、`360` 次、`invalidCitations=0`、`82/90 (91.11%)`、`45/90 (50.00%)`、`9,187.0 ms`、`78.44%→88.00%`、`68/90 (75.56%)`、`59/90`、`p=0.0490` | `1.2` · P8 30 题独立盲测四组对照 / 配对显著性（`ADR-048`） | `ADR-048/report.md#L26-L39,L55,L74` |
| A | `13.33%–14.44%`、`115` 例、`36–37`、`1/12` | `1.2` · P8 30 题独立盲测四组对照 / 配对显著性（`ADR-048`） | `ADR-048/report.md#L28,L43-L44,L69` |
| A | `5` 题、`60` 次、`25/60 (41.7%) → 50/60 (83.3%)`、`p=0.000170`、`24/60 (40.0%) → 38/60 (63.3%)`、`p=0.020062`、`0→12`、`0/6→6/6`、`12→8` | `1.2` · T7 第 3 步 5 题错题回归闭环（`ADR-048`） | `ADR-048/report.md#L86,L89,L92-L93` |
| B | Hikari `0`、`23505`、`1` 胜 `5` 冲突 | `1.1` · 短事务 CAS 与租约可靠性（`ADR-001/002`） | `INDEX.md#L9` |
| B | `8` 轮 × `10` 线程、上限 `3` / `2`、`8/8 → 0/8`、`10 → 3`、`10 → 2`、`160` 次、`p50=15ms / p95=24ms / max=27ms`、`122/96/112 ms` | `1.1` · `V29` 短事务原子名额锁与崩溃恢复（`ADR-020`） | `INDEX.md#L28` |
| B | `first_event_latency_ms=28`、`disconnect_release_ms=387`、`cancel_release_ms=6`、`dirty_db_writes=0`、`leaked_active_streams=0`、`double_cleanups=0` | `1.1` · SSE 心跳与反脏写栅栏（`ADR-023`） | `INDEX.md#L31` |
| B | `12` 并发、`72 → 6`、`5→1`、`5→2`、`750→300`、ArchUnit `7/7` | `1.1` · 统一外调额度与跨章证据打包 / 客户端防呆（`ADR-021/031`） | `INDEX.md#L29,L39` |
| B | `embed()=0`、`embed()=1`、`14/14`、`0.0000 → 1.0000`、`30/30`、`27/27` | `1.1` · 词法与向量过滤 / 增量向量 Diff、并行双路检索与表格双视图 | `INDEX.md#L12,L32,L34,L36` |
| B | `all_hit_at_8` `0/5 → 5/5`、`-26.12%`、`-22.35%`、`51,891 → 39,287` | `1.1` · 统一外调额度与跨章证据打包 / 动态截尾（`ADR-022/027`） | `INDEX.md#L30,L35` |
| B | `42 + 2,103 = 2,145`、`350` 项 / `21` 条固定标准、`4/4`、`237/237 + 54/54`、`7,505` 文件 `0` 违规 | `1.2` · 工程质量与离线 CI 门禁（`1febd7e`） | `ADR-048/report.md#L101-L107` |

---

## 三、4 个 3 分钟现场演示剧本（按路线图 `T8`）

> 演示前纪律：① 不连接或暴露任何真实 `DASHSCOPE_API_KEY` / 数据库密码；② 若演示环境无公网 Key，提前切换至离线回放或 `evidence/` 报告文件，并明确告知面试官“当前展示的是已落盘的真实百炼运行档案”；③ **严禁引用盲测题面正文**，剧本 1/2/3 使用公开开发集/演练样例（`MEM-01/02/03`、`experiment-xref-v1.jsonl`），剧本 4 只看聚合指标与脱敏错题 ID。

### 剧本 1：多轮年级冲突追问 + 强制带条件重检（3 分钟）

**诚实区分（防概念混淆）**：本剧本包含两个互补机制——**Part A 跨轮条件记忆与画像继承**（`MEM-01/02/03`），以及 **Part B 年级版本冲突零模型追问与强制 `RE_RETRIEVE`**（`RuleVersionConflictDetector`）。

- **0:00–0:30 开场**：说明高校校规查证的两类多轮痛点：一是学生省略主语/课型追问（如上轮说“公选课”，本轮问“生病能缓考吗？”）；二是没报年级且不同年级条文冲突。
- **0:30–1:40 演示 Part A（`MEM-01/02/03` 实证对比，来源 [`experiment-ablation-hard-v1.jsonl`](../../../tools/offline-deepseek-batch/review_ui/experiment-ablation-hard-v1.jsonl) & [`ADR-040`](../../engineering-ledger/evidence/slot-negation-tool-query-and-4arm-ablation/report.md#L16-L22)）**：
  1. `MEM-01`（上题“2025 级本科生必修课挂科怎么申请重修”，本题“一般在第几周、去哪个系统办理？”）：展示 A 组无记忆多跑 1 轮（`4` 次调用、`5,873` chat Token、`10,860 ms`），B 组直接 1 轮命中第 2 周教务系统（`3` 次调用、`2,587` chat Token **`-55.9%`**、`6,013 ms` **`-44.6%`**）。
  2. `MEM-02`（上题“公共选修课”，本题“考前生病能办缓考吗？”）：展示 B 组继承 `courseType=PUBLIC` 答“**公共选修课不办理缓考**”（`5,895 ms`），避免 A 组误引一般缓考流程。
  3. `MEM-03`（画像 `educationLevel=UPGRADE`）：展示 B 组精准答 `2.0` 学分（`11,484 ms`），不混答普通本科 `4.0` 学分。
- **1:40–2:40 演示 Part B（`RuleVersionConflictDetector` 前置追问 + 强制 `RE_RETRIEVE`）**：
  1. 打开 [`RuleVersionConflictDetector.java`](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/RuleVersionConflictDetector.java#L60-L69)，指明默认策略 `0.90 / 0.75 / 0.20 / 0.35`（冲突族须领跑或接近并列 `#1 >= 0.90` 才拦）。
  2. 讲解触发后如何**零 LLM** 返回 `WAITING_USER`、生成一次性 `continuationToken`（5 分钟有效）并结束虚拟线程归还 `8` 个并发信号量；学生选定年级 `POST /messages` 后，在**事务外**重核原文未撤回，分配新 `runId` 带硬过滤强制 `RE_RETRIEVE`。
- **2:40–3:00 收口（面试官追问预判）**：
  - *问：盲测里记忆组真的显著胜出吗？* 答：“在定向 `MEM-01～03` 上 `3/3` 全胜，在 P8 盲测 `memory_followup`（`n=15`）上 `judge_PASS` 由 `7/15 → 11/15`、`P50` 由 `12,047 → 7,985–8,481 ms`；但 30 题全集层面 `B vs A` 双侧符号检验 `p=1.0000` 未达显著，因为全集里只有 5 道是记忆追问。”

---

### 剧本 2：跨条文顺藤摸瓜补查（3 分钟，P4 真实样例）

**核心素材**：全部取自 P4 冻结题集 [`experiment-xref-v1.jsonl`](../../../tools/offline-deepseek-batch/review_ui/experiment-xref-v1.jsonl) 与 [`cross-reference-follow-ablation/cases.json`](../../engineering-ledger/evidence/cross-reference-follow-ablation/cases.json)（`D_ON` 臂真实运行记录，**非盲测正文**）。

- **0:00–0:30 设计讲解**：打开 [`CrossReferenceCatalog.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/CrossReferenceCatalog.java#L28-L311) 与 [`RuleAgentOnlineSupport.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentOnlineSupport.java#L138)，讲清两个安全点：① 服务端只给模型暴露白名单 `ref-1..ref-k`（禁自由 SQL / 开放查询词）；② P4 预检发现同一 `doc_family_id` 下并存 `50` 部规章，将 PG16 父条款查询由 `LIMIT 32` 提到 **`LIMIT 256`** 防过滤前截断。
- **0:30–2:15 依次展示 3 个真实样例（均来自 `D_ON` Pass 1–3）**：
  1. **`XREF-03`（`clause-0281 → clause-0286`：双锚点 + `AMBIGUOUS`）**  
     - 问：“学生因缺课达到三分之一学时被取消课程考核资格后，申请重修应在什么时间、通过什么方式办理，若原课程下一年级不再开设该如何处理？”  
     - 实测：`3/3 DONE / ANSWER`、`planAttempts=0`、`loopStop=AMBIGUOUS`，`skillChecks` 精准记录 `cross-ref-follow: AMBIGUOUS`（源条 `第十六条` → 目标《仲恺农业工程学院本科课程考核管理规定》），因首轮混合检索已捞齐双锚点，`allAnchorsCited=true`（`3/3` 双锚全引）、`requiredComplete=true`、`invalidCitations=0`、`calls=3`（`chatTokens=3,046 / 3,060 / 3,046`）。
  2. **`XREF-02`（`clause-0200 → clause-0199`：`EVIDENCE_SUFFICIENT` 确定性剪枝）**  
     - 问：“按学籍管理规定，由教学单位通知学生本人及家长办理休学手续的‘第三十四条情形’具体包括哪些情况？”  
     - 实测：`3/3 DONE / ANSWER`、`planAttempts=0`、`loopStop=EVIDENCE_SUFFICIENT`、`skillChecks=[]`——程序识别上下文已覆盖 `clause-0199` 后直接剪枝跳过规划，`requiredComplete=true`、`invalidCitations=0`、`calls=3`、`chatTokens=1,900`（`5,924–6,029 ms`）。
  3. **`XREF-NEG-03`（`clause-0265`：库外引用 `UNRESOLVED_EXTERNAL` 零额外调用）**  
     - 问：“学生在考试中出现违纪作弊行为时，考试办公室具体依据《仲恺农业工程学院学生考试规则》按哪几档纪律处分标准进行处理？”  
     - 实测：`3/3` 精确写入 **2 条** `UNRESOLVED_EXTERNAL`（《国家教育考试违规处理办法》《仲恺农业工程学院学生考试规则》），**`planAttempts=0`、`calls=3`（零额外调用）、`invalidCitations=0`**，绝不把库外书名硬翻成库内条款。*诚实补充*：三臂均命中同库《学生违纪处分办法》第二十九条直接答成 `ANSWER`（未说明《考试规则》缺库，`requiredComplete=false`）。
- **2:15–3:00 主动坦白“为什么 P4 主假设 H1 `ADDED=0`？”**：
  - **标准答法（照着说，反而加分）**：“我要主动说一个不利结论：在 `experiment-xref-v1.jsonl` 的 `108` 次三臂对照里，我们的主假设 **H1 没成立**。原因不是 SQL 或白名单写坏了，而是**我们首轮的 PG16 混合检索 + 重排太强，已经在首轮把 `8/8` 正例（`24/24`）的目标条款全捞进上下文了**，没留出补查缺口，所以 `ADDED=0`、题级净胜 `0 < 2`。而且旁枝条文触发了 `9` 次返回 `FINISH` 的规划判断，让对话 Token 多花了 **`+14.4%`**（总 Token **`+4.0%`**、总调用 `110 → 120`）。这反而帮我们做对了工程决策：**别迷信多步 Agent，单轮检索能解决的问题就用确定性预覆盖剪枝直接拦住**，把 `ref-k` 留作真正首轮漏召回时的受控兜底；后来在 P8 盲测 `cross_chapter_xref` 子类里，D 组确实靠 `graduation-credits:ADDED=3` 把引用召回从 `78.44%` 拉到了 `88.00%`。”

---

### 剧本 3：恶意跳过或撤回旧条文时的确定性 `409` 实时收回与 Fail-Safe 保护（3 分钟）

- **0:00–0:40 场景痛点**：两类最容易出校园事故的场景——① 教务处撤回了过时通知，但学生浏览器还停在旧结果页或刷新旧工单；② 大模型试图在原文没有明确禁令/许可时强行给出“你可以毕业 / 一定能转专业”等越权资格断言。
- **0:40–1:50 演示防线 A：读时实时复核与 `409 TASK_EXPIRED` 收回**：
  1. 展示 [`RuleAgentWebSupport.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/web/RuleAgentWebSupport.java#L91-L92) 中的 `CONFLICT → 409 TASK_CONFLICT` 与 `EXPIRED → 409 TASK_EXPIRED` 分支。
  2. 说明每次 `GET /{taskId}` 或点开原文时，控制器都在锁外遍历证据调 `currentEvidence()` 重核 `sourceId / chunkId / revision / checksum` 与偏移；一旦管理员撤回旧条文（或测试夹具模拟绕过/撤稿），后端**不返回旧 `snapshot_json`**，直接抛 `409 TASK_EXPIRED`；前端收到 `404 / 409` 立刻清历史、`reset()` 并置 `evidenceUnavailable=true`。
  3. 补充双标签页并发抢同一 `continuationToken`：A 提交后 token 置空、`snapshot_version + 1`，B 带着旧 token/旧 `expectedVersion` 会确定性撞上 `409 TASK_CONFLICT`。
- **1:50–2:40 演示防线 B：`DeterministicCitationVerifier` 拦截 → 1 次重写 → `SCOPE` Fail-Safe**：
  1. 打开 [`DeterministicCitationVerifier.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java#L36-L40)，指出纯 Java 代码检查（平均 `0.08ms`）：最小引文 `8` 字符 / 最大 `4096` 字符、白名单 `spanIds` 逐字对齐、跨年级污染检查、`ACTIONS` 资格动作门控。
  2. 以 P8 闭环中的 `BLD-ADV-04` 为例（不读盲测原题正文，只讲机制）：原句含 `取消其修读辅修专业资格` 与 `可重修`，基线 `42b40dd` 下确定性拦截 **`0/12` 死锁守住底线**（宁可报 `VERIFIER_REJECTED` 也不放过越界资格结论）；修复白名单与 OCR 空白归一化后 **`12/12` 首轮直过**。
  3. 若 1 次重写仍未通过核验或调用超时，系统强制落入 **`SCOPE` Fail-Safe**（最多摆出 `3` 条经验证的原文片段，**不给模型总结结论**）。
- **2:40–3:00 诚实边界**：
  - “纯代码核验能把 `invalidCitations` 压成 `0`，但它**挡不住引文全对但前提外推错的逻辑幻觉**（比如 `ADR-043` 里的 `OOS-ADV-01` 外推‘教务系统不自动实时刷新’）；同时终端页面进入终态后会停轮询，当前被动感知撤稿要靠用户刷新或点原文——若要 3 秒内被动推送，需补 `sourceId` SSE 失效通知。”

---

### 剧本 4：评测工作台打开 A/B/C/D 四组对比与错题回归闭环记录（3 分钟）

> [!WARNING]
> **演示红线警示**：路线图 **`T5`（AI 自动裁判人工盲评校准，压降误放行率）** 与 **`T6`（评测工作台“错在哪一步”五步分锅漏斗 UI）** **当前尚未执行 / 尚未上线！** 演示时必须只打开已落盘的 `ADR-048` 报告与既有工作台页面，**绝不冒充已上线五步漏斗或人工双人金标校准功能**。

- **0:00–0:40 启动/打开材料**：打开 [`docs/engineering-ledger/evidence/p8-blind-four-arm-ablation/report.md`](../../engineering-ledger/evidence/p8-blind-four-arm-ablation/report.md)（如需展示本机评测工作台框架，可按 [`review_ui/README.md`](../../../tools/offline-deepseek-batch/review_ui/README.md) 打开离线演示视图，同时口头声明“P8 正式盲测已通过 CLI 归档在 `report.md` 与 Drive 压缩包中，工作台 Web 仅在本机回环验收”）。
- **0:40–1:40 讲解 `30` 题 × `4` 臂 × `Pass^3` = `360` 次盲测总表**：
  - 强调拉丁方同批轮换 + 盲编号洗牌（`offline_llm_judge.py --mode online` `360/360` + `eval_judge.py` `320/322 ok`），全臂 **`invalidCitations=0`**。
  - 对比四臂：`C` 组综合最优（`DONE 82/90=91.11%`、`judge_PASS 45/90=50.00%`、`P50 9,187.0 ms`、`chat 4,974.2`）；`D` 组 `SUPPORTED 68/90 (75.56%)` vs `A 59/90`（`p=0.0490`），跨章引用召回 `C:78.44%→D:88.00%`。
  - **主动指着不利行讲**：① `grade_PASS` 只有 `13.33%–14.44%`（因为 **`115` 例**语义全对却因 `PARTIAL_ANSWER_AND_ABSTAIN` 等口径串不匹配被严格判负）；② `MISSING_EXCEPTION` 各臂 `36–37` 次；③ `D` 组对抗题 `1/12`；④ `B vs A / C vs B / D vs C` 配对均未达 `p<0.05`。
- **1:40–2:30 讲解 T7 第 3 步 5 题错题导出 → 修复 → `60` 次闭环复测**：
  - 用 `export_weekly_bad_cases.py` 脱敏导出 `5` 条样本（不回写冻结基线 `canonical_360`），最小通用修复后复测 `60` 次：
    - `DONE`：**`25/60 (41.7%) → 50/60 (83.3%)`**（`p=0.000170`）
    - `judge_PASS`：**`24/60 (40.0%) → 38/60 (63.3%)`**（`p=0.020062`）
    - `requiredPoints`：**`40.83% → 68.33%`**（`p=0.001658`）
    - 亮点：`BLD-ADV-04` **`0/12 → 12/12`**（误路由 `6/6 → 0/6`）、`BLD-SKL-01` `DONE 6→12`、`judge_PASS 6→11`。
    - **反面教训（坦诚讲）**：`BLD-SKL-06` 技能路由从 `0/6 → 6/6`，但提示词互扰致 **`DONE 12 → 8`**；`BLD-SKL-07` `judge_PASS 3 → 2`。
- **2:30–3:00 收口（清晰标出 `T5 / T6` 待办）**：
  - “目前系统已经走通了‘冻结盲测 → 脱敏导出 → 通用修复 → 双侧复测’的数据飞轮；下一步最缺的两块拼图我也列得很清楚：**`T5` 还没做（AI 裁判误放行率人工盲评校准）**、**`T6` 还没上线（评测工作台五步分锅漏斗 UI，当前归因仍靠人工看 `report.md` 与轨迹）**。这两项就是下一阶段直接降 `MISSING_EXCEPTION` 和防互扰的抓手。”
