# 双版实习简历（STAR + 量化）与 4 个现场演示剧本

> **对齐基线**：**`ADR-001`～`056`（共 `55` 份有效 ADR**，跳过预分配未使用的 `ADR-045`；**不含盲测题面正文、不含任何凭证值**）。  
> **互链导航**：[可追溯口径账本](./claims-ledger.md) · [学习指南入口](../../learning-guide/00-README.md) · [面试实战手册](../../learning-guide/05-interview-tradeoffs-and-deep-dive.md) · [ADR 与实证总账](../../engineering-ledger/INDEX.md) · [锁评审计记录](../../../tools/offline-deepseek-batch/review_ui/owner-review-lock-v1.json)。  
> **诚实口径声明**：本文档两版简历中出现的**每一个量化数字**均须在 [`claims-ledger.md`](./claims-ledger.md) 中原样可查；`T6` 五步漏斗（`ADR-049`）、`T5` 自动裁判先排雷工具链与三家族 `PoLL`（`ADR-050/052/053`）、`57/57` 全规章注册表（`ADR-054`）、双回流飞轮演练（`ADR-055`）与 **`cal64` 单人锁评（`ADR-056`）** 均已落地，但 **`cal64` 为 `SELF_REVIEWED_SINGLE_REVIEWER`（含 `46/64` 合成样本，非多人独立双盲）**、余 **`115/151` 扩题为 `AUTO_VERIFIED_CANDIDATE`**、**`ADR-055` 通知为 `SYNTHETIC_DEMO_NOTICE`（非真实校规）**，对外投递与演示严禁夸大为多人独立金标。

---

## 一、双版简历（STAR + 量化）

> 使用建议：复制对应版本到简历中时，**保留分母与关键不利边界口径**（或在面试追问时主动说明），避免被面试官追问“样本量是多少”“显著吗”时失分。

### 版本 A：AI Agent / LLM 应用开发实习

**项目名称**：ZhkuAgent — 可核验高校校规查证 Agent 与双回流评测飞轮（独立开发）  
**技术栈**：Java 21 · Spring Boot · PostgreSQL 16 (`pgvector` + `pg_trgm`) · Vue 3 · 阿里云百炼（`qwen-plus-2025-12-01` / `kimi-k2.5` / `deepseek-v4.1-flash-1214` / `qwen3.7-text-rerank` / `qwen3.7-text-embedding-flash`）· Python 评测工具链

- **一句话概述（S/T）**：面向高校学籍、选课重修、学位授予、处分解除等高风险规章问答场景，按“**知识底座 → 查证 Agent → 运营进化**”构建微型闭环数据飞轮，挂载全量 `1,281` 切片 / `1,233` 叶子向量开展真实百炼多臂消融与双回流闭环验证。
- **防幻觉生成与灰区双条款门控（A/R）**：设计父子切片护但书（但书完整率 `0.0000 → 1.0000`、跨年级串台 `24 → 0`）、`PassageSpanIndexer` `spanIds` 服务端回填（Q14 `1/3 → 3/3`、重写 `2 → 0`、5 对总 Token `21,800 → 13,949`）与平均 `0.08ms` 纯代码 `DeterministicCitationVerifier`；对齐提示词使 `dev20` 报错 `1 → 0`、`SKL-01` `0/3 → 9/9`（对话 Token `-42.6%`）；构建“`0.75` 主线 + `[0.65, 0.75)` 灰区须有独立第二条款 `>=0.60` 佐证”门控配 `0.39` 动态相对截尾（`203` 次在线调用救回 `TOOL-02` 金标 `0/3 → 3/3`，守住历史负例 `9/9` 秒拒，较直降 `0.65` 对话 Token `-28.1%`）。
- **记忆、6 技能包耦合路由与受控 `ref-k` 工具（A/R）**：落地显式账号记忆（`MEM-01～03` `3/3` 全胜，`MEM-01` 对话 Token `-55.9%`），将技能包扩至 `6` 个并实现双技能耦合优先级消解（`>2` 包安全回退），离线路由由 `35/80 (43.75%) → 80/80 (100.0%)`（收尾后 `82/82`）；为补查循环加保守早停（3 题总 Token `-45.1%`）与 `ref-k` 翻页工具（`LIMIT 256`）。在 `108` 次翻页消融（P4）中如实记录主假设 H1 不成立（`24/24` 首轮命中、`ADDED=0`、净胜 `0 < 2`、对话 Token `+14.4%`），并在 P8 与 `ADR-054` 再次复现 `ADDED=0`（`AMBIGUOUS=19`），护栏实现 `0/294` 无效引文与库外零额外调用。
- **独立盲测与 5 题错题回归闭环（A/R）**：冻结 `30` 题独立盲测集完成 A/B/C/D 四组 × `Pass^3` 共 `360` 次规范运行：全臂 `invalidCitations=0`，**C 组唯一 Pareto 最优**（`DONE 82/90 (91.11%)`、`judge_PASS 45/90 (50.00%)`、`pass^3=30.0%`、`P50 9,187.0` ms）；D 组跨章引用召回 `C:78.44%→D:88.00%`、`SUPPORTED 68/90 (75.56%)` 显著优于 A 组 `59/90`（`p=0.0490`）。直面不利项：`grade_PASS` 仅 `13.33%–14.44%`（`115` 例仅口径串不匹配）、`MISSING_EXCEPTION` 各臂 `36–37` 次、D 组对抗题 `1/12`、`n=30` `MDE=±28.0 pp`。导出 `5` 道错题复测 `60` 次使 `DONE 25/60 (41.7%) → 50/60 (83.3%)`（`p=0.000170`）、`judge_PASS 24/60 (40.0%) → 38/60 (63.3%)`（`p=0.020062`）、`BLD-ADV-04 0→12`（诚实记录 `BLD-SKL-06` 路由 `0/6→6/6` 但 `DONE 12→8`）。
- **评测体系闭环、三家族 `PoLL` 与双回流飞轮（A/R）**：上线五步归因漏斗 UI（P8 回放 `0` 未归因异常）；将 `PROMPT_V3` 真实校验拒收由 `22/62 (35.5%) → 1/62 (1.6%)`，组建 `qwen-plus-2025-12-01` + `kimi-k2.5` + `deepseek-v4.1-flash-1214` 三家族 `PoLL`（`cal64` 单人锁评 `64/64` 后 **`63/64 (98.4%)`、`Cohen's κ=0.964`、误杀 `0/20 (0.0%)`、误放行 `1/44 (2.3%)`**，真实管线子集 `17/18 (94.4%)`）；以 `semanticVerdict` 消除 `109/115 (94.8%)` 假阴性；跨家族扩题 `151` 道覆盖 **`57/57 (100.0%)`** 顶层规章（`287` 唯一切片、`7` 集 `0` 违规），在 `weak-buckets` `40×4`（`160` 条）中验证 `citationValidity=100.0%`、`POLARITY_INVERSION A:5 → D:0`（`n=40` `MDE≈±24.2 pp`）；落地 `ADR-055` 双回流飞轮（`KNOWLEDGE_GAP_OR_STALE` 分流 `knowledge_base` + 同桶回归联动）及临时 PG16 合成通知原子翻牌演练（`DL-GAP-2025.C` 拒答转答对、`DL-PEER-2024.C` 零跨年级泄露；注：`cal64` 为单人自审且含 `46/64` 合成样本，余 `115/151` 扩题待抽检）。

---

### 版本 B：Java 后端 / AI 工程方向实习

**项目名称**：ZhkuAgent — 高可靠规则查证后端与双回流评测平台（独立开发）  
**技术栈**：Java 21（虚拟线程）· Spring Boot · PostgreSQL 16（`pgvector` / `pg_trgm` / Flyway）· HikariCP · SSE · ArchUnit · Docker Compose · GitHub Actions

- **一句话概述（S/T）**：在单机 PG16 约 10 连接与零外部 MQ/Redis 约束下，为高校校规 AI 查证系统构建高可靠异步执行引擎、原子并发控制、增量索引发布流水线、分层 CI 门禁与双回流评测闭环，并通过真实 PG16 压测与 `360` 次 + `160` 条在线百炼实测验收。
- **短事务状态机、`V29` 原子名额锁与崩溃恢复（A/R）**：用 `REQUIRES_NEW` 拆分抢单/交卷短事务与事务外虚拟线程执行，杜绝慢 AI 外调拖死连接池（执行期 Hikari 活跃连接 `0`、6 线程同键 `23505` 去重零 `500`、异键 CAS `1` 胜 `5` 冲突）；新增 `V29` `rule_agent_capacity_lock` 顺序行锁表，经 `8` 轮 × `10` 线程同库开关消融将全局上限 `3` 超发由 `8/8 → 0/8`（峰值 `10 → 3`）、主体上限 `2` 超发由 `8/8 → 0/8`（峰值 `10 → 2`），160 次加锁创建 `p50=15ms / p95=24ms / max=27ms`，三崩溃点恢复 `122/96/112 ms`。
- **SSE 生命周期与供应商防雪崩治理（A/R）**：设计心跳看门狗、按次发送超时与 `ConversationRunGuard` 线程级反脏写栅栏，实现 `first_event_latency_ms=28`、`disconnect_release_ms=387`、`cancel_release_ms=6`、`dirty_db_writes=0`、`leaked_active_streams=0`、`double_cleanups=0`；构建共享 `RuleAgentProviderCallBudget` CAS 额度、`402` 5m 冷却与 Token 预扣，回环消融中 12 并发 429 调用 `baseline_http_calls=72 → candidate_http_calls=6`、`402` 连续请求 `5→1`、预扣外发 `5→2`（实耗 `750→300`）。
- **单库 PG16 增量向量翻牌、并行双路检索与表格双视图（A/R）**：基于 `V30` 实现 Embedding 差量过滤与单事务原子翻牌（未变批次 `embed()=0`、3 改 1 仅 `embed()=1`、PG16 `14/14`），并在 `ADR-055` 以 `COEXIST_BY_COHORT` 实测 `1,281 → 1,282` 切片 / `superseded=0` / `DL-PEER-2024.C` 零跨年级泄露；基于 `V31` 落地虚拟线程双路并行检索（向量 `hnsw.iterative_scan` Cat4 Recall@5 `0.0000 → 1.0000` + 原生词法保护，PG16 `30/30`）；基于 `V32` 落地规章表格双视图（PG16 `27/27`）；结合跨章补检索与 `PromptTokenBudget` 使 `all_hit_at_8` `0/5 → 5/5`、`prompt_chars` `-26.12%`、`grand_tokens` `-22.35%`（`51,891 → 39,287` 字符）。
- **契约守卫、分层 CI 与评测注册表/飞轮自动化（A/R）**：落地前后端 `schemaVersion=3` 精确字段校验与读时锁外复核 `409` 撤回；通过五种正交 JUnit 标签 + Surefire 默认排除 + ArchUnit `7/7` 规则治理离线 CI，达成 `agent-runtime 42 + knowledge 2,103 = 2,145` 项单测全绿、核心回归 `350` 项 / `21` 条固定标准、质量门禁 `4/4`（`onlineCalls=0`）；接入 `eval_registry.py` 强检（`7` 集 `0` 违规、`57/57 (100.0%)` 规章、`287` 唯一切片）与 `eval_flywheel.py`（6 信号三分流 + `--registry` 同桶联动，Python 单测 `237/237` + `68/68`），并在真实 PG16 + 百炼盲测中验证核验平均 `0.08ms` 与全臂 `invalidCitations=0`。

---

## 二、数字溯源对照表（逐项映射至 `claims-ledger.md`）

| 简历版本 | 简历引用数字 | `claims-ledger.md` 对应条目 | 原始来源 |
| --- | --- | --- | --- |
| A | `1,281` 切片 / `1,233` 叶子向量 | `1.1` · 父子切片护但书与重排精排（`ADR-005/006/009`） | `INDEX.md#L17` |
| A | `0.0000 → 1.0000`、`24 → 0` | `1.1` · 父子切片护但书与重排精排（`ADR-005/006/009`） | `INDEX.md#L13` |
| A | `1/3 → 3/3`、`2 → 0`、`21,800 → 13,949` | `1.1` · 强制重检、确定性核验与 `spanIds` 回填 | `INDEX.md#L24` |
| A / B | `0.08ms` | `1.1` · 强制重检、确定性核验与 `spanIds` 回填 | `INDEX.md#L16` |
| A | `dev20` 报错 `1 → 0` | `1.2` · 提示词与结业后果口径对齐第二期（`ADR-042`） | `ADR-042/report.md#L20` |
| A | `SKL-01` `0/3 → 9/9`、`-42.6%` | `1.2` · P5b 非受控缺口对齐（`ADR-046`） | `ADR-046/report.md#L38-L42` |
| A | `0.75` / `[0.65, 0.75)` / `>=0.60` / `0.65` / `203` / `0/3 → 3/3` / `9/9` / `-28.1%` / `0.39` | `1.2` · 灰区重排快拒校准（`ADR-043`） & `1.1`（`ADR-027`） | `ADR-043/report.md`、`INDEX.md#L35` |
| A | `MEM-01～03` `3/3`、`-55.9%` | `1.2` · 账号记忆与追问（`ADR-040`） | `ADR-040/report.md#L16-L20` |
| A | `6` 包、`>2`、`35/80 (43.75%) → 80/80 (100.0%)`、`82/82` | `1.2` · P6 六套技能包与耦合冲突路由（`ADR-047`） | `ADR-047/report.md#L20-L24` |
| A | `3` 题总 Token `-45.1%` | `1.2` · D 组技能补查早停（`ADR-041`） | `ADR-041/report.md#L16-L23` |
| A | `LIMIT 256`、`108` 次、`24/24`、`ADDED=0`、`0 < 2`、`+14.4%`、`0/294` | `1.2` · P4 受控交叉引用翻页消融（`ADR-044`） | `ADR-044/report.md#L6-L42` |
| A / B | `30` 题、`360` 次、`invalidCitations=0`、`82/90 (91.11%)`、`45/90 (50.00%)`、`pass^3=30.0%`、`9,187.0` ms、`78.44%→88.00%`、`68/90 (75.56%)`、`59/90`、`p=0.0490`、`13.33%–14.44%`、`115`、`36–37`、`1/12`、`MDE=±28.0 pp` | `1.2` · P8 盲测（`ADR-048`） & `1.3`（`ADR-053`） | `ADR-048/report.md`、`ADR-053/report.md#L45-L47` |
| A | `5` 题、`60` 次、`25/60 (41.7%) → 50/60 (83.3%)`、`p=0.000170`、`24/60 (40.0%) → 38/60 (63.3%)`、`p=0.020062`、`0→12`、`0/6→6/6`、`12→8` | `1.2` · T7 第 3 步 5 题错题回归闭环（`ADR-048`） | `ADR-048/report.md#L86-L93` |
| A | `0` 未归因异常 | `1.3` · T6 五步归因漏斗 UI（`ADR-049`） | `ADR-049/report.md#L27-L34` |
| A | `22/62 (35.5%) → 1/62 (1.6%)` | `1.3` · `PROMPT_V3` 备注硬约束（`ADR-052`） | `ADR-052/report.md#L15` |
| A | `64/64`、`63/64 (98.4%)`、`Cohen's κ=0.964`、`0/20 (0.0%)`、`1/44 (2.3%)`、`17/18 (94.4%)`、`109/115 (94.8%)`、`46/64`、`115/151` | `1.3` · 三家族 `PoLL` 评审团与单人锁评（`ADR-053` / `ADR-056`） | `ADR-053/report.md`、`ADR-056/report.md` |
| A / B | `151`、`57/57 (100.0%)`、`287`、`7` 集 `0` 违规、`40×4`、`160`、`citationValidity=100.0%`、`A:5 → D:0`、`AMBIGUOUS=19`、`MDE≈±24.2 pp` | `1.3` · `weak-buckets 40×4` 与注册表 CI（`ADR-054`） | `ADR-054/report.md#L17-L49` |
| B | Hikari `0`、`23505`、`1` 胜 `5` 冲突、`8` 轮 × `10` 线程、上限 `3`/`2`、`8/8 → 0/8`、`10 → 3`/`10 → 2`、`160` 次、`p50=15ms / p95=24ms / max=27ms`、`122/96/112 ms` | `1.1` · `ADR-001/002` & `ADR-020` | `INDEX.md#L9,L28` |
| B | `first_event_latency_ms=28`、`disconnect_release_ms=387`、`cancel_release_ms=6`、`dirty_db_writes=0`、`leaked_active_streams=0`、`double_cleanups=0`、`12` 并发、`72 → 6`、`5→1`、`5→2`、`750→300` | `1.1` · `ADR-021/023/031` | `INDEX.md#L29,L31,L39` |
| B | `embed()=0`、`embed()=1`、`14/14`、`1,281 → 1,282`、`superseded=0`、`0.0000 → 1.0000`、`30/30`、`27/27`、`0/5 → 5/5`、`-26.12%`、`-22.35%`、`51,891 → 39,287` | `1.1` · `ADR-004/022/024/026/027/028` & `1.3`（`ADR-055`） | `INDEX.md#L12,L30,L32,L34-L36,L62` |
| B | ArchUnit `7/7`、`42 + 2,103 = 2,145`、`350` 项 / `21` 条固定标准、`4/4`、`237/237`、`68/68` | `1.1` · `ADR-031` & `1.2` · 离线 CI 门禁 | `ADR-048/report.md#L101-L107` |

---

## 三、4 个 3 分钟现场演示剧本（按路线图 `T8`）

> 演示前纪律：① 不连接或暴露任何真实 `DASHSCOPE_API_KEY` / 数据库密码；② 若演示环境无公网 Key，提前切换至离线回放或 `evidence/` 报告文件，并明确告知面试官“当前展示的是已落盘的真实百炼运行档案”；③ **严禁引用盲测题面正文**，剧本 1/2/3 使用公开开发集/演练样例（`MEM-01/02/03`、`experiment-xref-v1.jsonl`），剧本 4 只看聚合指标、脱敏错题 ID 与明确标注的合成演练通知。

### 剧本 1：多轮年级冲突追问 + 强制带条件重检（3 分钟）

**诚实区分（防概念混淆）**：本剧本包含两个互补机制——**Part A 跨轮条件记忆与画像继承**（`MEM-01/02/03`），以及 **Part B 年级版本冲突零模型追问与强制 `RE_RETRIEVE`**（`RuleVersionConflictDetector`）。

- **0:00–0:30 开场**：说明高校校规查证的两类多轮痛点：一是学生省略主语/课型追问（如上轮说“公选课”，本轮问“生病能缓考吗？”）；二是没报年级且不同年级条文冲突。
- **0:30–1:40 演示 Part A（`MEM-01/02/03` 实证对比，来源 [`experiment-ablation-hard-v1.jsonl`](../../../tools/offline-deepseek-batch/review_ui/experiment-ablation-hard-v1.jsonl) & [`ADR-040`](../../engineering-ledger/evidence/slot-negation-tool-query-and-4arm-ablation/report.md#L16-L22)）**：
  1. `MEM-01`：展示 A 组无记忆多跑 1 轮（`4` 次调用、`5,873` chat Token、`10,860 ms`），B 组直接 1 轮命中第 2 周教务系统（`3` 次调用、`2,587` chat Token **`-55.9%`**、`6,013 ms` **`-44.6%`**）。
  2. `MEM-02`：展示 B 组继承 `courseType=PUBLIC` 答“**公共选修课不办理缓考**”（`5,895 ms`），避免 A 组误引一般缓考流程。
  3. `MEM-03`：展示 B 组继承 `educationLevel=UPGRADE` 精准答 `2.0` 学分（`11,484 ms`），不混答普通本科 `4.0` 学分。
- **1:40–2:40 演示 Part B（`RuleVersionConflictDetector` 前置追问 + 强制 `RE_RETRIEVE`）**：
  1. 打开 [`RuleVersionConflictDetector.java`](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/RuleVersionConflictDetector.java#L60-L69)，指明默认策略 `0.90 / 0.75 / 0.20 / 0.35`。
  2. 讲解触发后如何**零 LLM** 返回 `WAITING_USER`、生成一次性 `continuationToken`（5 分钟有效）并结束虚拟线程归还 `8` 个并发信号量；学生选定年级 `POST /messages` 后，在**事务外**重核原文未撤回，分配新 `runId` 带硬过滤强制 `RE_RETRIEVE`。
- **2:40–3:00 收口**：
  - *问：盲测里记忆组真的显著胜出吗？* 答：“定向 `MEM-01～03` 上 `3/3` 全胜，P8 盲测 `memory_followup`（`n=15`）上 `judge_PASS` 由 `7/15 → 11/15`、`P50` 由 `12,047 → 7,985–8,481 ms`；但 `30` 题全集层面 `B vs A` 双侧符号检验 `p=1.0000` 未达显著。”

---

### 剧本 2：跨条文顺藤摸瓜补查（3 分钟，P4 真实样例）

**核心素材**：全部取自 P4 冻结题集 [`experiment-xref-v1.jsonl`](../../../tools/offline-deepseek-batch/review_ui/experiment-xref-v1.jsonl) 与 [`cross-reference-follow-ablation/cases.json`](../../engineering-ledger/evidence/cross-reference-follow-ablation/cases.json)（`D_ON` 臂真实运行记录，**非盲测正文**）。

- **0:00–0:30 设计讲解**：打开 [`CrossReferenceCatalog.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/CrossReferenceCatalog.java#L28-L311) 与 [`RuleAgentOnlineSupport.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentOnlineSupport.java#L138)，讲清白名单 `ref-1..ref-k` 与 `LIMIT 256`（防 50 部规章截断）。
- **0:30–2:15 依次展示 3 个真实样例（均来自 `D_ON` Pass 1–3）**：
  1. **`XREF-03`（`clause-0281 → clause-0286`：双锚点 + `AMBIGUOUS`）**：`3/3 DONE / ANSWER`、`loopStop=AMBIGUOUS`、`allAnchorsCited=true`、`invalidCitations=0`、`calls=3`。
  2. **`XREF-02`（`clause-0200 → clause-0199`：`EVIDENCE_SUFFICIENT` 确定性剪枝）**：`3/3 DONE / ANSWER`、`planAttempts=0`、`loopStop=EVIDENCE_SUFFICIENT`、`invalidCitations=0`、`calls=3`、`chatTokens=1,900`。
  3. **`XREF-NEG-03`（`clause-0265`：库外引用 `UNRESOLVED_EXTERNAL` 零额外调用）**：`3/3` 精确写入 **2 条** `UNRESOLVED_EXTERNAL`，**`planAttempts=0`、`calls=3`（零额外调用）、`invalidCitations=0`**。
- **2:15–3:00 主动坦白“为什么三次实验 `ADDED=0`？”**：
  - 答：“在 P4（`108` 次）、P8 与 `weak-buckets`（`ADR-054` `AMBIGUOUS=19`）三次实验中，**首轮 PG16 混合检索 + 重排都已经把目标条文召回进上下文了**，所以 `ADDED=0`、P4 主假设 H1 不成立（`0 < 2`、`chat +14.4%`）。这帮我们确立了重要原则：**别迷信多步 Agent，单轮能解决就确定性剪枝拦住**，把 `ref-k` 留作真正漏召回时的受控兜底。”

---

### 剧本 3：恶意跳过或撤回旧条文时的确定性 `409` 实时收回与 Fail-Safe 保护（3 分钟）

- **0:00–0:40 场景痛点**：教务处撤回过时通知时旧页面未刷新；或大模型试图越权给出“你可以毕业 / 一定能转专业”结论。
- **0:40–1:50 防线 A：读时实时复核与 `409 TASK_EXPIRED` 收回**：展示 [`RuleAgentWebSupport.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/web/RuleAgentWebSupport.java#L91-L92)，说明每次 `GET /{taskId}` 都在锁外重核 `sourceId / chunkId / revision / checksum`，撤稿即抛 `409 TASK_EXPIRED` 并由前端清历史置 `evidenceUnavailable=true`；双标签页抢同一 `continuationToken` 撞上 `409 TASK_CONFLICT`。
- **1:50–2:40 防线 B：`DeterministicCitationVerifier`（`0.08ms`）→ 1 次重写 → `SCOPE` Fail-Safe**：打开 [`DeterministicCitationVerifier.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java#L36-L40)，以 `BLD-ADV-04`（不读盲测原题正文，仅讲机制）从 `0/12` 守底线到修复后 `12/12` 直过说明；不过重写落入 `SCOPE` Fail-Safe 只摆最多 `3` 条原文片段。
- **2:40–3:00 诚实边界**：纯代码核验挡不住“引文全对但前提外推错”（如 `OOS-ADV-01`）；终端进入终态停轮询后被动感知撤稿需刷新或点原文（3 秒强实时需补 `sourceId` SSE 失效通知）。

---

### 剧本 4：评测工作台（五步漏斗 / `PoLL` / Pareto）与双回流飞轮闭环演示（3 分钟）

> [!NOTE]
> **当前上线与诚实边界**：`T6` 五步归因漏斗（[`ADR-049`](../../engineering-ledger/evidence/five-step-failure-attribution-funnel/report.md)）、`T5` 先排雷与三家族 `PoLL` 工具链（[`ADR-050`](../../engineering-ledger/evidence/judge-calibration-and-hard-veto/report.md)/[`ADR-052`](../../engineering-ledger/evidence/judge-prompt-v3-and-hard-veto-tuning/report.md)/[`ADR-053`](../../engineering-ledger/evidence/eval-closed-loop-poll-judge-and-stats/report.md)）、`57/57` 注册表（[`ADR-054`](../../engineering-ledger/evidence/weak-buckets-live-eval-and-57-doc-expansion/report.md)）、双回流飞轮（[`ADR-055`](../../engineering-ledger/evidence/dual-loop-knowledge-return-and-peer-regression/report.md)）与 **`cal64` 单人锁评（[`ADR-056`](../../engineering-ledger/evidence/owner-blind-lock-and-rogan-gladen-recalc/report.md)）均已落地可展示**。演示时必须如实说明：① **`cal64` 为 `SELF_REVIEWED_SINGLE_REVIEWER`（含 `46/64` 合成样本，非多人独立金标）**；② **余 `115/151` 扩题为 `AUTO_VERIFIED_CANDIDATE`**；③ **`ADR-055` 翻牌通知为 `SYNTHETIC_DEMO_NOTICE`（非真实校规）**。

- **0:00–0:45 看板五步分锅漏斗 + Pareto 前沿（[`ADR-049`](../../engineering-ledger/evidence/five-step-failure-attribution-funnel/report.md) / [`ADR-053`](../../engineering-ledger/evidence/eval-closed-loop-poll-judge-and-stats/report.md)）**：
  - 打开评测工作台 / `ADR-049` & `ADR-053` 报告，展示 P8 `canonical_360` 脱敏回放（`A:52 / B:51 / C:45 / D:48` 已归因、**`0` 未归因异常**）以及 **Pareto 前沿图**（**`Arm C` 唯一 Pareto 最优**：`45/90=50.0% [39.9%, 60.1%]`、`pass^3=30.0%`、`chat=4,974.2`）。
  - 主动指出 `grade_PASS 13.33%–14.44%`、`semanticVerdict` 消掉 `109/115 (94.8%)` 假阴性，以及 `n=30` 下 `MDE=±28.0 pp`。
- **0:45–1:40 三家族 `PoLL` 评审团与 `57/57` 覆盖（[`ADR-052`](../../engineering-ledger/evidence/judge-prompt-v3-and-hard-veto-tuning/report.md)–[`ADR-054`](../../engineering-ledger/evidence/weak-buckets-live-eval-and-57-doc-expansion/report.md) / [`ADR-056`](../../engineering-ledger/evidence/owner-blind-lock-and-rogan-gladen-recalc/report.md)）**：
  - 讲解 `PROMPT_V3` 把同批 `62` 例真实校验拒收从 **`22/62 (35.5%)` 压到 `1/62 (1.6%)`**；
  - 展示 `qwen-plus-2025-12-01` + `kimi-k2.5` + `deepseek-v4.1-flash-1214` 三家族 `PoLL`（`cal64` 单人锁评后 **`63/64 (98.4%)`、`Cohen's κ=0.964`、`0/20` 误杀、`1/44` 误放行**，真实管线子集 **`17/18 (94.4%)`**，唯一漏检为 `CAL-REAL-R2-AC-09`）；
  - 展示 `eval_registry.py`（**`7` 集 `0` 违规、`57/57` 部规章、`287` 唯一切片**）与 `weak-buckets 40×4`（`citationValidity=100.0%`、`POLARITY_INVERSION A:5 → D:0`、`MDE≈±24.2 pp`）。
- **1:40–2:35 双回流飞轮实证（[`ADR-048`](../../engineering-ledger/evidence/p8-blind-four-arm-ablation/report.md) + [`ADR-055`](../../engineering-ledger/evidence/dual-loop-knowledge-return-and-peer-regression/report.md)）**：
  - **代码/提示词回流**：`5` 道错题最小修复复测 `DONE 25/60 → 50/60`（`p=0.000170`）、`BLD-ADV-04 0→12`，坦白 `BLD-SKL-06` 路由 `0/6→6/6` 但 `DONE 12→8` 的教训；
  - **知识回流 + 同桶回归联动（`ADR-055`）**：展示 `eval_flywheel.py --registry` 将 `DL-GAP-2025.C` 分流 `knowledge_base` 并自动挂载 `WB-XREF-01..03`；打开 `ADR-055` 报告展示 `COEXIST_BY_COHORT` 原子翻牌（明确声明**合成演练通知**）后 `DL-GAP-2025.C` 由 `SAFE_REFUSE→PARTIAL_ANSWER_AND_ABSTAIN`（答对 `3.5` 学分/`第4周`），同时 `DL-PEER-2024.C` 零跨年级泄露、`OOS`/`EL` 零回归。
- **2:35–3:00 收口（人工锁评与诚实边界）**：
  - “整个飞轮里机器能做的自动化和首轮人工锁评都已经打通（[`owner-review-lock-v1.json`](../../../tools/offline-deepseek-batch/review_ui/owner-review-lock-v1.json)：`cal64` 64/64 单人锁定、`36` 道扩题晋升且 `13` 道修正技能、Top `10` 飞轮簇全标 `ADD`）。在高校规章这种低容错场景，我们刻意不搞‘无审核全自动进化’，而是让反馈提供线索、评测检验成效、人来拍最后一块板。”

