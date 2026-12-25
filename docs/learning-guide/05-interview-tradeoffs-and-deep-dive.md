# 第 5 讲：终极面试实战手册

> 对齐基线：**`ADR-001`～`055`（共 `54` 份有效 ADR**，跳过 `ADR-045`；配套：[双版简历与 4 个现场演示剧本](../preparation/t08/resumes-and-demo-scripts.md) · [可追溯口径账本](../preparation/t08/claims-ledger.md) · [学习指南入口](./00-README.md) · [集中人工审阅清单](../../tools/offline-deepseek-batch/review_ui/owner-review-bundle-v1.md)）。
>
> **读完你能做到**：① 用 60 秒或 3 分钟按“**数据飞轮 2.0 三层框架**”自然讲清项目（含真实盲测成绩与不利项）；② 随手翻出 12 大架构选型的代价和重构线；③ 接住跨模块连环追问与 `ADR-018`～`055` 闭环复盘。
>
> **建议时间**：45 分钟。**用法提示**：不要死背长段落。每题先看**提词骨架**自己说一遍，卡壳了再点开“口语示范”对照。

---

## 0. 30 秒速览

**一句话核心定位**：

> **ZhkuAgent 不是“怎么把大模型接进数据库”，而是“用确定性工程边界把 AI 关进笼子，再靠双回流评测飞轮持续进化”。**

先把四道防线装进脑子里：

| 防线 | 核心做法 | 最关键的机制 |
|---|---|---|
| ① 调度与并发层 | 慢活绝不进数据库事务 | `REQUIRES_NEW` 短事务 A/B + `V29` 名额行锁 + 120s 租约 + `SKIP LOCKED` 回收 + 110s 死线 + SSE 心跳与 `ConversationRunGuard` 反脏写 + `V27` 取消落盘 |
| ② 检索门控与技能层 | 找全找准，不够线就不叫 AI | 父子切片护但书 + `V30` 增量翻牌 + `V31` 并行双路 + `V32` 表格双视图 + `0.75 / [0.65,0.75)+>=0.60` 灰区门控 + `0.39` 动态截尾 + `0.90/0.75/0.20` 冲突追问 + 6 技能包耦合路由 + `ref-k` 翻页 |
| ③ 生成核验层 | AI 只选编号，程序逐字核验 | `spanIds` 服务端回填 + `0.08ms` 纯代码确定性核验 + `PromptTokenBudget` (`12,000`/`1,500`) + XML 围栏 + 1 次重写 + `SCOPE` Fail-Safe |
| ④ 撤回与双回流评测层 | 不误导、撤稿即收回、闭环自检 | `v3` 合同校验 + `409 TASK_EXPIRED` + `57/57` 规章注册表 + **五步归因漏斗（`ADR-049`）** + **三家族 `PoLL`（`ADR-053`）** + **双回流飞轮（`ADR-055`）** |

**8 组拿得出手的真实实测数字**（全部来自 `docs/engineering-ledger/`，详见 [口径账本](../preparation/t08/claims-ledger.md)）：

1. **向量迭代扫描 & 父子切片**（`ADR-004/005`）：严苛年级过滤 `Recall@5` 从 `0.0000 → 1.0000`（P50 `3.52ms`）；但书完整率 **`0.0000 → 1.0000`**，跨年级串台 **`24 → 0`**。
2. **`V29` 原子名额锁 & SSE 反脏写**（`ADR-020/023`）：全局上限 `3`、8 轮 × 10 线程超发 **`8/8 → 0/8`**（`p50=15ms / p95=24ms`）；SSE `dirty_db_writes=0`、`leaked_active_streams=0`、`cancel_release_ms=6`。
3. **确定性核验 & `spanIds` 回填**（`ADR-008/016`）：平均 **`0.08ms`**，虚假引用 **`0`**；Q14 首过 **`1/3 → 3/3`**、重写 **`2 → 0`**，5 对总 Token **`21,800 → 13,949`**。
4. **灰区重排门控**（`ADR-043`）：`0.75` 主线 + `[0.65, 0.75)` 独立第二条款 `>=0.60`，救回 `TOOL-02.{B,C,D}`（金标 `0/3 → 3/3`），守住历史负例 **`9/9`** 秒拒，对话 Token 比直降 `0.65` 少 **`28.1%`**。
5. **6 技能包耦合路由 & P5b 修复**（`ADR-046/047`）：离线路由 `35/80 (43.75%) → 80/80 (100.0%)`（收尾后 **`82/82`**）；`SKL-01` `0/3 → 9/9`、对话 Token **`-42.6%`**。
6. **P8 30 题盲测 & T7 闭环**（`ADR-048`）：`360` 次盲测全臂 `invalidCitations=0`，`C` 组综合最优（`DONE 82/90=91.11%`、`judge_PASS 45/90=50.00%`、唯一 Pareto 最优 `pass^3=30.0%`）；5 题闭环 `DONE 25/60 → 50/60`（`p=0.000170`）、`BLD-ADV-04 0→12`。*诚实不利项*：`grade_PASS 13.33%–14.44%`（`ADR-053` `semanticVerdict` 消掉 `109/115 = 94.8%` 假阴性）、`MISSING_EXCEPTION 36–37`、`D` 对抗 `1/12`、`BLD-SKL-06 DONE 12→8`。
7. **T5/T6 工具链、三家族 `PoLL` 与 `57/57` 覆盖**（`ADR-049`～`054`）：五步漏斗回放 P8 **`0` 未归因**；`PROMPT_V3` 把真实拒收 **`22/62 (35.5%) → 1/62 (1.6%)`**；三家族 `PoLL`（`qwen+kimi+deepseek`）**`64/64` 零缺失、`59/64 (92.2%)`、`κ=0.811`、`0/16` 误杀**；`weak-buckets 40×4` `citationValidity=100.0%`、`POLARITY_INVERSION A:5→D:0`；跨家族扩题 `151` 道使规章覆盖 **`24/57 → 57/57 (100.0%)`**（`287` 切片、`0` 违规）。
8. **双回流飞轮 PG16 演练**（`ADR-055`，`SYNTHETIC_DEMO_NOTICE`）：`COEXIST_BY_COHORT` 入库（`1,281→1,282`、`superseded=0`），`DL-GAP-2025.C` `SAFE_REFUSE→PARTIAL_ANSWER_AND_ABSTAIN`（答对 `3.5` 学分/`第4周`），`DL-PEER-2024.C` 零跨年级泄露、`OOS`/`EL` 零回归；关联反馈后飞轮分流 `2` 条 `knowledge_base` 并挂接 `WB-XREF/OOS-01..03`。

---

## 1. 项目介绍稿（骨架先行 + 分节短句）

### 版本 A：3 分钟完整口语版（适合项目深挖开场）

拆成 5 段提词卡，每段都有**提词骨架**，照着骨架用自己的话说就行。

#### ① 30 秒：痛点与定位

**提词骨架**：
- 场景：高校严谨校规查证（学籍、选课重修、学位授予、处分解除、请假缓考）。
- 三大痛点：条款号写法混用（“第 24 条 / 第二十四条”）；条款末尾常有“但……除外”反转结论；不同年级规定打架。
- 核心目标：普通 RAG 答错一个数字或年级就误导毕业，所以目标是**用确定性工程边界把 AI 关进笼子里**。

<details>
<summary>展开：口语示范（30 秒）</summary>

“我做的项目叫 ZhkuAgent，解决高校场景下的严谨校规查证问题。学校的学生手册特别琐碎：‘第 24 条’和‘第二十四条’混用、条款末尾经常藏着一句‘但……除外’把前面结论整段推翻，而且不同年级的规定还会打架。普通 RAG 直接把文字塞给大模型，一旦错一个学分数字或者串一个年级，就会直接误导学生退选课甚至影响毕业。所以我们最核心的目标不是调大模型的花活，而是**用确定性工程边界把 AI 的不确定性关进笼子里**。”

</details>

#### ② 30 秒：防线一与二——异步短事务可靠性 + 检索/门控/技能路由

**提词骨架**：
- 防线一（底座可靠性）：虚拟线程 + `8/16` 双信号量 + 短事务 A/B + `V29` 名额行锁（超发 `8/8→0/8`）+ 120s 租约 + `SKIP LOCKED` + 110s 死线 + SSE 心跳与 `ConversationRunGuard` 反脏写。
- 防线二（检索与技能）：父子切片护但书 → `V30` 增量翻牌 → `V31` 并行双路 → `V32` 表格双视图 → RRF + 重排留 8 → `0.75` / `[0.65,0.75)+>=0.60` 灰区门控 + `0.39` 动态截尾 + `0.90/0.75/0.20` 冲突追问 → 6 技能包双意图耦合路由（`82/82`）与受控 `ref-k` 翻页（`LIMIT 256`）。

<details>
<summary>展开：口语示范（60 秒，防线一 + 防线二）</summary>

“第一道防线在并发与可靠性：Hikari 连接池就 10 个左右，绝不让外部模型调用占连接。我用 `REQUIRES_NEW` 拆出短事务 A/B，叠加 `V29` `rule_agent_capacity_lock` 行锁表把全局/主体并发超发从 `8/8` 压到 `0/8`；SSE 流式加了心跳和线程级反脏写栅栏，实测 `dirty_db_writes=0`；加上 120s 租约、`SKIP LOCKED` 回收和 110s 共享死线，断电和取消都能干净收口。

第二道防线在检索与智能体能力：入库按编章节条父子切片护但书，并配 `V30` 增量差量翻牌（未变语料 `embed()=0`）和 `V32` 表格双视图；查询走 `V31` 虚拟线程双路并行（`hnsw.iterative_scan` + `AcademicLexicalTokenizer` + `pg_trgm`）各捞 32 条 RRF 折叠再重排留 8。出门用 `0.75` 主线加 `[0.65,0.75)+独立第二条款>=0.60` 灰区门控和 `0.39` 动态截尾；没说年级且触发 `0.90/0.75/0.20` 冲突时零模型追问并强制 `RE_RETRIEVE`。上层接了 6 套校园 `SKILL.md` 和双技能耦合消解（路由 `82/82`），以及只允许选 `ref-k` 的受控交叉引用翻页工具。”

</details>

#### ③ 30 秒：防线三与四——`spanIds` 核验 + 前端实时撤回

**提词骨架**：
- 防线三（生成与核验）：`PromptTokenBudget` (`12,000`/`1,500`) + XML 数据围栏 → `PassageSpanIndexer` 编 `P<n>-S<n>` → 模型只填 `spanIds` → 服务端回填 + `0.08ms` 纯代码核验 → 1 次重写 → `SCOPE` Fail-Safe。
- 防线四（前端撤回）：`schemaVersion=3` 精确校验、断网 `pending/recover` 不重发、每次 `GET /{taskId}` 锁外实时复核原文，撤稿即返 `409 TASK_EXPIRED` 清空旧答案。

<details>
<summary>展开：口语示范（30 秒，防线三 + 防线四）</summary>

“第三道防线在生成与核验：打包证据时用 `PromptTokenBudget`（`12,000`/`1,500`）保护但书和表头，再套 XML 数据围栏。`PassageSpanIndexer` 先编 `P1-S1` 句段号，AI 只填 `spanIds` 不自己抄原文，服务端回填 UTF-16 偏移后用平均 `0.08ms` 的纯 Java `DeterministicCitationVerifier` 核验白名单、逐字对齐与年级隔离。不过只重写 1 次，再不过走 Fail-Safe 只摆原文。

第四道防线在前端：按 `schemaVersion=3` 严格数键，断网走原键 `recover()` 不重发；每次刷新或轮询 `GET /{taskId}` 都锁外复核原文校验和，教务处一撤稿前端立刻收到 `409 TASK_EXPIRED` 并收回旧结论。”

</details>

#### ④ 60 秒：P4～P8 真实在线实证（好的坏的都摆桌面）

**提词骨架**：
- `ADR-043` 灰区门控：`TOOL-02.{B,C,D}` 金标 `0/3→3/3`，历史负例 `9/9` 秒拒，比直降 `0.65` 省 `28.1%` 对话 Token。
- `ADR-044` P4 翻页消融（`108` 次）：**主假设 H1 不成立**（首轮已捞回 `24/24`，`ADDED=0`、净胜 `0<2`，chat Token `+14.4%`），但 `0/294` 无效引文、`XREF-NEG-03` 记 `UNRESOLVED_EXTERNAL` 且 `0` 额外调用。
- `ADR-046/047`：`P5b` `SKL-01` `0/3→9/9`、`P6` 6 包路由 `80/80`（收尾 `82/82`）。
- `ADR-048` P8 30 题盲测（`360` 次）+ 5 题闭环（`60` 次）：全臂 `invalidCitations=0`；`C` 组综合最优（`DONE 82/90`、`judge_PASS 45/90`、`P50 9,187ms`）；`D` 组 `SUPPORTED 68/90` vs `A 59/90`（`p=0.0490`）；5 题闭环 `DONE 25→50`、`BLD-ADV-04 0→12`。

<details>
<summary>展开：口语示范（60 秒）</summary>

“我们在全量 `1,281` 切片和真实百炼上跑了整套对照实验：先用 `0.75/[0.65,0.75)+>=0.60` 灰区门控把 `TOOL-02` 三臂金标从 `0/3` 救到 `3/3`，同时守住 `9/9` 负例秒拒、对话 Token 比直降 `0.65` 省了 `28.1%`。`P5b` 修好 `SKL-01` 非受控槽位卡壳（`0/3→9/9`），`P6` 把 6 套技能包耦合路由做到 `80/80`（收尾后 `82/82`）。在 `P4` 我们专门做了 `108` 次受控翻页消融，结果**主假设 H1 没成立**：首轮混合检索已经把正例 `24/24` 全召回了，`ADDED=0`、净胜 `0<2`，旁枝 `FINISH` 反而多花 `14.4%` 对话 Token，但 `ref-k` 护栏做到了 `0/294` 无效引文和库外 `0` 额外调用。

最后 `P8` 在 `30` 题独立盲测上跑了 `360` 次：全臂 `invalidCitations=0`，`C` 组综合最好（`DONE 91.11%`、`judge_PASS 50.00%`、`P50 9,187ms`），`D` 组跨章引用召回拉到 `88.00%`、证据支撑率 `68/90` 显著优于裸基线 `59/90`（`p=0.0490`）。导出 `5` 道错题最小修复后复测 `60` 次，`DONE` 从 `25/60` 升到 `50/60`、`BLD-ADV-04` 从 `0/12` 升到 `12/12`。”

</details>

#### ⑤ 30 秒：诚实边界与待人工审阅项

**提词骨架**：
- 不利结果：P4/P8/`weak-buckets` 三次复现翻页 `ADDED=0`、`D` 组对抗 `1/12`；P8 `MISSING_EXCEPTION 36–37`、`n=30/40` `MDE≈±24–28 pp`；`BLD-SKL-06` 回归后 `DONE 12→8`。
- 待办红线：**T5/T6 工具链、三家族 `PoLL` 与 `ADR-055` 双回流演练均已落地**，但 **`56/64` 校准样本仍为 `PENDING_OWNER_BLIND_LOCK`**、`151` 扩题为 **`AUTO_VERIFIED_CANDIDATE`**，另有 2C2G 长稳压测和微信真机待验。

<details>
<summary>展开：口语示范（30 秒）</summary>

“我也把短板摊在台面上：一是 `cross-ref-follow` 翻页在 P4、P8 和 `weak-buckets` 三次都复现 `ADDED=0`，`D` 组对抗题还掉到 `1/12`；二是 `n=30` 和 `n=40` 样本量下统计功效有限（`MDE≈±24–28 pp`），P8 里每臂漏但书 `MISSING_EXCEPTION` 有 `36–37` 次；三是修 `BLD-SKL-06` 时踩过提示词互扰（`DONE 12→8`），所以我们在 `ADR-055` 把‘修单题必测同类任务’做进了飞轮。另外 **`T5/T6` 工具链、三家族 `PoLL` 和双回流演练虽然都已跑通**，但 `56/64` 校准样本和 `151` 道扩题还等着集中人工锁评，不能说成多人金标；云主机长稳和微信真机也还在待办里。”

</details>

---

### 版本 B：60 秒电梯快答版（适合一面快问开场）

**提词骨架**：
1. **定位**：Java 21 / Spring Boot + PG16 + Vue 3 高校校规查证 Agent，按“**知识底座 → 查证 Agent → 运营进化**”搭成微型闭环数据飞轮。
2. **三件关键事**：① 短事务 A/B + `V29` 名额行锁（超发 `8/8→0/8`）+ SSE 反脏写栅栏（`dirty_db_writes=0`）+ `V30` 增量翻牌；② 灰区双条款重排门控（`0.75/[0.65,0.75)+>=0.60`）+ `6` 技能包耦合路由（`82/82`）+ `spanIds` 回填与 `0.08ms` 程序核验（`invalidCitations=0`）；③ 评测闭环：`57/57` 规章注册表 + T6 五步漏斗 + 三家族 `PoLL`（`64/64`, `κ=0.811`, `0/16` 误杀）+ `ADR-055` 双回流演练。
3. **诚实收口**：`360` 次盲测 `C` 组唯一 Pareto 最优（`DONE 91.11% / judge_PASS 50.00%`），5 题闭环 `DONE 25→50`；同时坦白三次复现翻页 `ADDED=0`、`n=30/40 MDE≈±24–28 pp` 以及 `56/64` 校准样本待人工锁评。

<details>
<summary>展开：口语示范（60 秒）</summary>

“ZhkuAgent 是一个面向高校严谨校规查证的 Java 21 / Spring Boot + PG16 + Vue 3 系统。用数据飞轮视角分三层：第一层是**知识底座**，短事务 A/B、`V29` 名额行锁（超发 `8/8→0/8`）、SSE 反脏写栅栏（`dirty_db_writes=0`）和 `V30` 增量原子翻牌保稳，父子切片护但书加表格双视图。第二层是**查证 Agent**，用灰区双条款重排门控、`6` 套技能包耦合路由（`82/82`）、`spanIds` 服务端回填与 `0.08ms` 纯代码核验守住 `invalidCitations=0`。第三层是**运营进化**，我们跑了 `360` 次盲测（`C` 组唯一 Pareto 最优，`DONE 91.11%`、`judge_PASS 50.00%`）、5 题闭环（`DONE 25→50`），还补齐了 `57/57` 规章注册表、五步归因漏斗、`qwen+kimi+deepseek` 三家族 `PoLL`（`64/64`、`κ=0.811`、`0/16` 误杀），以及 `ADR-055` 库外拒答→原子翻牌→零跨年级泄露双回流演练。短板我也直说：翻页三次复现 `ADDED=0`、`n=30/40` 统计功效有限（`MDE≈±24–28 pp`），`56/64` 校准样本和 `151` 候选扩题还等集中人工锁评。”

</details>

---

## 2. 全局 12 大架构选型代价总表（`ADR-001`～`055`）

面试官问“为什么选这个、有什么缺点、以后怎么改”时，直接翻这张表：

| 模块 | 最终选型 | 换来什么 | 付出什么代价 | 什么时候必须重构（触发条件） |
|---|---|---|---|---|
| **1. 任务调度与名额锁**（`ADR-001/015/018/020`） | PG16 任务表 + `REQUIRES_NEW` 短事务 CAS + `V29` 名额行锁 + `SKIP LOCKED` + `V28` 孤儿补捞 | 零 MQ/Redis 中间件，全局/主体并发超发 `8/8→0/8`（`p50=15ms`） | PG 承担行锁竞争与巡检写压力；跨机取消不立刻断网 | 日均 > 50,000 单、行锁 `p95 > 100ms` 或需跨机强实时中断时引入独立 MQ |
| **2. 并发执行与外调额度**（`ADR-014/021/031`） | 虚拟线程 + `8/16` 双信号量 + 110s 死线 + 统一 CAS 额度 + `402` 5m 冷却 + Token 预扣 | 429 消融 `72→6` HTTP、`402` `5→1`、禁重定向防大包 | 超 `24` 准入直接拒单；单机内存配额重启靠 `V34` 落库 | 多实例水平扩容时升级分布式配额网关 |
| **3. SSE 生命周期**（`ADR-023/026`） | 单线程心跳看门狗 + 按次发送超时 + `ConversationRunGuard` 栅栏 + `V31` TTFT 审计 | `dirty_db_writes=0`、`cancel_release_ms=6`、`leaked_active_streams=0` | 虚拟线程按次包装增加代码复杂度，需严格维持锁序 | 公网反代/CDN 长连接超时或需断线续传时引入事件游标 |
| **4. 词法与向量检索**（`ADR-003/004/025/026`） | 原生 `pg_trgm` + `AcademicLexicalTokenizer` + `EmbeddingTextFormatter` + `hnsw.iterative_scan` + `V31` 并行双路 | 免定制 Docker 镜像；Cat4 `Recall@5 0→1.0`；小数/条款号精确保护 | Java 端维护词表；超稀疏条件迭代扫描仍可能变慢 | 切片 > 100,000 且词法 P95 > 80ms 时拆出 ES；按租户分区建局部 HNSW |
| **5. 切片、增量翻牌与表格**（`ADR-005/024/028`） | 父子切片（450 字保但书）+ `V30` 增量差量过滤与原子翻牌 + `V32` 表格双视图 | 但书完整率 `1.0000`；未变批次 `embed()=0`；表格保留表头/脚注与按行引文 | 改切片须递增 `chunking_version` 重建；无网页审批后台 | 教务处需高频自助发布表格通知时补 `governance/` 审批 UI |
| **6. 精排、灰区门控与截尾**（`ADR-006/009/013/027/043`） | 百炼重排（5m 冷却切备选/RRF）+ `0.75` 主线 / `[0.65,0.75)+>=0.60` 灰区 + `0.39` 动态截尾 + `0.50`/8 RRF 地板 | `TOOL-02` `0/3→3/3`、`9/9` 负例秒拒、较 `0.65` 省 `28.1%` 对话 Token | 灰区仍会被高频词对抗题（`OOS-ADV-01`）穿透 | 更换重排模型族时须重新冻结分数分布校准三阈值 |
| **7. 生成、预算与核验**（`ADR-008/016/019/027/039/042/046`） | `PromptTokenBudget` (`12,000`/`1,500`) + XML 围栏 + `spanIds` 回填 + `0.08ms` 确定性核验 + 1 次重写 + Fail-Safe | 全链路 `invalidCitations=0`；`dev20` `ERROR 1→0`；`SKL-01` `0/3→9/9` | 挡不住逻辑前提外推；提示词与正则耦合易互扰（`BLD-SKL-06` `12→8`） | 引入受控二审或结构化条件抽取压降 `MISSING_EXCEPTION` |
| **8. 跨轮记忆与技能路由**（`ADR-033/034/047`） | `V35` 显式账号记忆 + 直接上题声明 + `6` 套 `SKILL.md` + 双技能耦合消解（`>2` 回退） | 离线路由 `35/80→82/82`；盲测 `memory_followup` `judge_PASS 7/15→11/15` | 不做对话向量库自动召回；仅覆盖 6 大高频域 | 技能包 > 15 个或跨 3 意图高频共现时评估轻量分类路由器 |
| **9. 受控翻页工具**（`ADR-035/041/044/054`） | 预覆盖确定性早停（`EVIDENCE_SUFFICIENT`）+ `ref-k` 白名单翻页（`LIMIT 256`） | P4 护栏 `0/294` 无效引文、库外 `0` 额外调用；早停降 Token `45.1%` | **三次复现 `ADDED=0`**（P4/P8/`weak-buckets` `AMBIGUOUS=19`）；P8 `D` 组对抗 `1/12` | 首轮召回已覆盖时默认跳过规划；仅在确认缺口再触发 `ref-k` |
| **10. 契约与实时撤回**（`ADR-012`） | 前后端 `v3` 精确字段校验 + `V26` 审计隔离 + `GET` 锁外实时复核 `409 TASK_EXPIRED` | 零静默契约漂移；撤稿即收回旧结论；Token 防重计 | 前后端强耦合；终态停轮询后被动感知需用户交互 | 强实时撤回需求下加 `sourceId` SSE 失效通知触发 `refresh()` |
| **11. 架构守卫与分层门禁**（`ADR-017/029/031/054`） | 五正交 JUnit 标签 + Surefire 默认排除 + ArchUnit `7/7` + `eval_registry.py` + 仓库护栏 | 默认离线 `2,145` 项全绿、`7` 集 `0` 违规、`57/57` 规章覆盖 | 离线门禁不能替代真 PG16、在线模型与人工评审 | 保持离线/实库/在线三层边界，禁止合流成未分层全量跑 |
| **12. 双回流评测与 `PoLL` 评审团**（`ADR-030`～`038`、`048`～`055`） | `30` 题盲测 + **五步漏斗（`ADR-049`）** + `PROMPT_V3/V4` + **三家族 `PoLL`（`ADR-053`）** + `eval_stats.py` + **6 信号三分流飞轮（`ADR-055`）** | 拒收 **`22/62→1/62`**、`PoLL 64/64`（`κ=0.811`、`0/16` 误杀）、消 **`109/115`** 假阴性、PG16 演练零跨年级泄露 | **`56/64` 校准样本与 `151` 候选扩题待人工锁评**；`n=30/40 MDE≈±24–28 pp` | 完成 `owner-review-bundle-v1.md` 锁评，并在 `HELDOUT_V2 (≥88)` 扩样压降 `MDE` |

---

## 3. 5 条跨模块综合连环追问剧本

### 剧本 1：全链路一致性——“从点击提交到资料被撤回”

串联模块：`rule-task-workflow.js` → `RuleAgentTaskController` → `RuleAgentTaskStore` → `JdbcRuleAgentTaskStateRepository`

#### L1 原理：从提交问题到后台撤回校规、前端收回旧答案，中间靠哪几道防线保证不错乱、不重复、不留旧结论？

**考点**：把前端防重、Owner 隔离、数据库暗号和读时实时复核串成一条线。

**答题骨架**：
1. 提交前：前端生成 `clientRequestId`；门卫查角色、Session 绑定 `Owner(actorId, sessionNonce)` 和 `PreviewIdentityRepository`。
2. 建单防重：`uq_rule_agent_task_idempotency` 唯一约束防连点；执行层靠短事务 A/B 的 `version + runId` CAS 锁住写回。
3. 展示校验：前端 `validateRuleAgentSnapshot` 逐字段验合同，轮询检查 `version` 单调不倒退。
4. 撤回防线：每次刷新或轮询 `GET /{taskId}`（以及点原文），控制器都在锁外调 `currentEvidence()` 重新查库比对每条证据；撤稿就返回 `409 TASK_EXPIRED`，前端清历史、`reset()`、置 `evidenceUnavailable=true`。

<details>
<summary>展开：口语示范</summary>

“前端发请求前就生成了固定的 `clientRequestId`。进门后控制器先校验登录态、`Owner(actorId, sessionNonce)` 和 `PreviewIdentityRepository`。建单时靠数据库唯一约束 `uq_rule_agent_task_idempotency` 防连点，撞车后回滚重读原小票；后台执行靠短事务 A/B 的 `version + runId` CAS 锁住写回；前端拿到快照先过 `validateRuleAgentSnapshot` 精确验键，轮询也校验 `version` 不能倒退。最关键的是最后一步撤回：就算答案已经存进 `snapshot_json`，只要前端刷新、轮询 `GET /{taskId}` 或点开原文，控制器都在锁外遍历证据调用 `currentEvidence()`，重新核对库里的 `sourceId、chunkId、revision、checksum`、起止偏移和原文。后台一撤稿就返回 `409 TASK_EXPIRED`，前端收到 404 或 409 立刻清掉本地历史和旧答案，设置 `evidenceUnavailable=true`。”

</details>

**扣分雷区**：以为只在提交那一刻校验一次有效性，刷新旧任务时直接把存好的 `snapshot_json` 吐出去。

#### L2 施压：断网后学生点了“放弃等待”，然后又问了一个新问题；1 分钟后网络通了，旧问题其实已在后台算完。两个任务怎么做到不打架？

**考点**：`state.pending` vs `state.abandonedRequest` 的作用，以及原请求键隔离和代数锁。

**答题骨架**：
1. 点“放弃”调 `abandonPending()`：把旧请求挪进 `state.abandonedRequest`（**保留原 `clientRequestId`**），再清空 `state.pending`。
2. 新问题用全新的 `clientRequestId` 正常建新单；如果学生又想找回刚才那笔旧单子，仍可用 `abandonedRequest` 里的老键调 `recover()` 查回小票。
3. 前端 `history` 和 `state.ticket` 都按 `taskId` 隔离；切任务或换号还有 `generation` 和 `session.state.epoch` 两把代数锁，丢弃慢返回的旧回调。

<details>
<summary>展开：口语示范</summary>

“看 `rule-task-workflow.js` 就很清楚：点‘放弃等待’调 `abandonPending()` 时，它**不会丢掉旧的 `clientRequestId`**，而是把它挪进 `state.abandonedRequest`，再清空 `state.pending`。这样学生可以用全新的 `clientRequestId` 提新问题，互不影响；如果回头想查断网那笔旧请求，点查询依然能用 `abandonedRequest` 里的老键调 `GET /requests/{action}/{requestId}` 把老 `taskId` 找回来。前端 `history` 和 `state.ticket` 都用 `taskId` 隔离，同时还有 `generation` 和 `session.state.epoch` 两个代数锁，老请求的延迟回调对不上当前代数就会直接丢弃。”

</details>

**扣分雷区**：分不清 `abandonPending()` 和 `reset()`，误以为放弃等待会删掉服务端任务，或者以后再用老键查不回来了。

#### L3 拷打：如果要求后台撤回校规后，所有开着页面的浏览器 **3 秒内被动自动收起旧结论**（不用等用户刷新或点原文），现在差在哪？怎么最低成本改？

**考点**：知道当前终态会 `stopPolling()` 停掉轮询；能给出轻量推送或唤醒方案，且不破坏 v3 合同。

**答题骨架**：
1. 现状：任务一旦进入 `RESOLVED / FAILED` 等终态，前端立刻 `stopPolling()` 停轮询，不操作页面就不会再发请求。
2. 低成本弱实时：`visibilitychange`（切回标签页时自动调一次 `GET /{taskId}`）或极低频版本水印检查。
3. 3 秒强实时：加一条按 `sourceId` / `doc_family_id` 订阅的轻量 SSE 失效广播，前端只订阅当前结果引用的 `sourceId`；撤稿时推送失效事件，前端收到就顺手调一次 `refresh()` 走现有 `409` 撤回流程，不改 v3 合同。

<details>
<summary>展开：口语示范</summary>

“现在前端只要任务进了 `RESOLVED` 或 `FAILED` 等终态就会 `stopPolling()` 停掉轮询，所以用户不动页面确实感知不到后台撤稿。如果只需要切换窗口时兜底，可以监听 `visibilitychange` 自动触发一次 `refresh()`；真要求 3 秒内自动收起，最低成本是在网关加一条轻量的 SSE 失效广播：前端展示终态结果时订阅自己引用的 `sourceId` 列表，教务处一撤回就推一条失效通知，前端收到顺手调一次 `refresh()` 触发标准的 `409` 撤回流程，完全不用改现有的 v3 合同。”

</details>

**扣分雷区**：错说“现在已经用了 WebSocket 实时推”（实际代码走短轮询 `queuePoll(800)`）。

---

### 剧本 2：高并发与慢上游雪崩防护——“百炼接口突然卡成 30 秒”

串联模块：`RuleCheckPreviewConfiguration` (Hikari) → `BoundedVirtualTaskExecutor` → `DashScopeHttpRulePassageReranker` → `RuleAgentRunDeadline` → `RuleAgentLeaseReaper`

#### L1 原理：全校抢选修课时百炼开始抽风（429 限流 + 卡 30 秒不返回），系统靠哪 5 道防线按顺序顶住压力？

**考点**：按请求流向串起背压、DB 池隔离、主备冷却、共享死线、租约回收。

**答题骨架**：
1. **入口背压**：`BoundedVirtualTaskExecutor` 最多 `8 + 16 = 24` 准入，第 25 个快速拒绝转 `TASK_EXECUTION_UNAVAILABLE`，同时最多 8 个跑外调。
2. **DB 池绝对保护**：Hikari 主池约 `8 + 2` 连接（建连/读/取消 `1/2/1s`），所有外调都在事务外且入口代码断言无活跃事务，所以 DB 连接几乎不阻塞。
3. **重排降级**：主重排失败切备选 `qwen3-rerank`，遇 403/404 设 5 分钟冷却，双挂秒退 RRF。
4. **110s 共享死线**：`RuleAgentRunDeadline` 管总时长，`DashScopeHttpTransport` 连**完整响应体**也限时并在超时时 `exchange.cancel(true)` 掐断流。
5. **120s 租约兜底**：机器真卡死或崩溃，120s 后由活节点每 15 秒 `SKIP LOCKED` 回收重跑。

<details>
<summary>展开：口语示范</summary>

“按请求流向一共五道防线：第一道是双层信号量背压，总准入只有 `8+16=24`，第 25 个直接快速失败，最多 8 个并发往外发 HTTP；第二道是数据库连接池保护，P0 统一配置了约 10 连接的 Hikari 池（超时 `1/2/1s`），并且规定检索和模型调用严禁进事务、入口硬断言，所以百炼卡 30 秒期间 DB 活跃连接几乎为 0，轮询和登录照常跑；第三道是重排主备切换，遇 403/404 直接设 5 分钟冷却，双挂就优雅降级回 RRF；第四道是 110 秒共享死线，`RuleAgentRunDeadline` 加 `DashScopeHttpTransport` 连完整响应体读取一起限时，到点立刻 `exchange.cancel(true)` 掐断流；第五道是 120 秒租约配 15 秒 `SKIP LOCKED` 巡检，哪台节点真卡死也有别的节点接盘。”

</details>

**扣分雷区**：漏掉 `DashScopeHttpTransport` 连**完整响应体**都限时；说不清 P0 为什么要把 DB 池和外调分离。

#### L2 施压：一个线程调 `DashScopeHttpRuleChatClient` 卡了 109.9 秒，刚拿到 200 JSON 准备解析时，110 秒死线响了并打断它。接下来 1 秒内发生了什么？信号量会泄漏吗？数据库落成什么态？

**考点**：`checkActive()` 检查点、清中断位进事务 B、精确落盘状态、`finally` 归还信号量。

**答题骨架**：
1. 核验前和 `finalizeContext` 前密集调 `RuleAgentRunDeadline.checkActive()`，检测到 `RUN_TIMEOUT` 立刻抛 `CancellationException`，绝不放行超时结果。
2. 退出 `deadline.start()` 的 `try` 块，进事务 B 前执行 `Thread.interrupted()` 清掉自己闹钟的中断位，保证拿 Hikari 连接写库不报错。
3. 走 `RuleAgentTaskStore.completeWithFailure`：`RUN_TIMEOUT` 映射为 `ReasonCode.BUDGET_EXCEEDED`（第 868–874 行 `stopped = true`），事务 B 写入 **`TaskStatus.STOPPED` + `AgentRunState.CANCELLED` + `ReasonCode.BUDGET_EXCEEDED`**。
4. `BoundedVirtualTaskExecutor` 在外层 `finally` 归还两层信号量，零泄漏。

<details>
<summary>展开：口语示范</summary>

“就算第 109.9 秒拿到了响应体，管线进核验器前和收尾前都会调 `RuleAgentRunDeadline.checkActive()`，一旦发现超了 110 秒且停止原因是 `RUN_TIMEOUT`，立刻抛 `CancellationException`，绝不把超时结果发出去。退出工作区间准备进事务 B 写库前，`RuleAgentTaskStore` 会先调 `Thread.interrupted()` 把自己闹钟打的中断位清掉，保证拿 Hikari 连接写库不报错。随后在 `completeWithFailure` 里，因为 `RUN_TIMEOUT` 会映射成 `ReasonCode.BUDGET_EXCEEDED`，代码里第 868～874 行 `stopped = true`，通过事务 B 原子落盘为 **`TaskStatus.STOPPED` + `AgentRunState.CANCELLED` + `ReasonCode.BUDGET_EXCEEDED`**。最后执行器在 `finally` 里同时归还 `concurrencyPermits` 和 `admissionSlots`，信号量和数据库连接都是零泄漏。”

</details>

**扣分雷区**：以为被中断后直接抛异常退出，导致信号量泄漏或状态卡死在 `RUNNING`。

#### L3 拷打：并发默认才 8（排队 16），单轮死线却给到 110 秒。上游真的慢到 100 秒时，单机每分钟吞吐不到 5 单，这个参数是不是太保守了？

**考点**：理解 8 并发背后的硬件和配额约束；说明上游整体变慢时的正确调优方向。

**答题骨架**：
1. 8 并发是算过账的：对应 P0 主连接池 `8 + 2 = 10` 个连接和百炼账号限流；平时一轮只需 1.5～4 秒，8 并发每分钟能扛 120～300 单。
2. 110 秒不是常态耗时，而是给极端“5 次模型尝试 × 20 秒 + 重试”留的安全上限（在 120 秒租约之内）。
3. 上游真全量慢到 100 秒时，调大并发到 200 只会彻底打爆百炼 429 雪崩；正确做法是缩短单次超时并加断路器快速 Fail-Safe，把槽位让出来。

<details>
<summary>展开：口语示范</summary>

“这个数字是算过硬件账的。默认 8 并发是跟 Hikari 主连接池（`8+2=10`）以及百炼账号 RPM/TPM 限流严丝合缝配齐的。平时百炼健康时一轮端到端就 1.5～4 秒，8 并发每分钟能处理 120～300 轮，足够校园受控场景。110 秒死线不是常态耗时，是为了包住极端情况下最多 5 次模型尝试加检索重排的余量，同时卡在 120 秒租约里面。如果上游真的大面积慢到百秒级，把并发放大到几百只会把百炼彻底打成 429 雪崩；正确的解法反而是缩短单次 HTTP 超时并加断路器快速降级 Fail-Safe，别让慢请求占着坑位。”

</details>

**扣分雷区**：直接回答“我把 `DEFAULT_MAX_CONCURRENT` 调到 500”（违反执行器上限 256，也会打爆 DB 池与 API 额度）。

---

### 剧本 3：检索精度、拒答边界与防幻觉的三道联动

串联模块：`StructuredRuleChunker` → `PgHybridRuleRetriever` → `HybridOnlineRuleAgentPipeline` → `PassageSpanIndexer` → `DeterministicCitationVerifier`

#### L1 原理：为什么不在切书时随便切、生成后直接让大模型顺便检查一遍，非要在“切片—门控—核验”三处都加硬规则？它们怎么配合？

**考点**：三环串联放大效应——上游切丢不可挽回，中游不挡浪费用词且易串台，下游兜死词面和编号。

**答题骨架**：
1. **上游切错，神仙难救**：滑窗把“但作弊除外”切丢后（实测完整率 `0.0000`），后面模型再聪明也会答错。
2. **中游不挡，成本和串台暴增**：没有 `0.75/[0.65,0.75)+>=0.60` 灰区门控（含 `0.39` 动态截尾）和冲突检测，库外题和打架条款全进 Prompt，废 Token 又逼着 AI 瞎猜年级。
3. **下游不核验，最后破防**：条文都找对了，模型仍可能张冠李戴条款号或混入异年级数字；`spanIds` + `0.08ms` 程序核验压出 0 捏造。

<details>
<summary>展开：口语示范</summary>

“因为这三道防线是串联放大的。**上游切错，神仙难救**——定长滑窗把末尾的‘但作弊除外’切丢了（我们实测完整率直接掉成 `0.0000`），后面重排和核验再强，大模型也只能对着半句话给出错误肯定。**中游不挡，成本和误导暴增**——没有 `0.75/[0.65,0.75)+>=0.60` 灰区门控（配 `0.39` 动态截尾）和 `0.90/0.75/0.20` 冲突检测，库外问题和没报年级的打架条文全塞进 Prompt，既烧钱又诱导模型乱选年级。**下游不核验，最后一步破防**——就算 8 条父条款全对，大模型还是有概率编造条款号或写出异年级字样。三环接力，才把真实评测的捏造引用和跨年级泄露压成 0。”

</details>

**扣分雷区**：把三步拆成毫无关系的独立模块，看不出前一步失真对后一步的传导。

#### L2 施压：学生用分号提了 3 个子问（前 2 个手册有规定，第 3 个没有）。同时第 1 条条款共 4500 字，AI 对前两问选了它的前 4 个连续句段（共 3800 字），还选了第 2 条里不连续的 2 个句段。最后怎么打包？会整轮 Fail-Safe 吗？

**考点**：`mergeAdjacent` 4096 上限、不连续句段不强拼、`unaddressed_gaps` 得 `RESOLVED + PARTIAL + INCOMPLETE`、`buildSingleFocusSubquestions` 真实逻辑。

**答题骨架**：
1. **不会 Fail-Safe**，分三块处理：
2. **4500 字条款**：只按选中的连续句段算总长（3800 ≤ 4096），合并成 1 条 `Evidence`，顺利通过（就算连续句段加起来超 4096，也会自动拆成多段且每段 ≤ 4096，只要总证据不超过 8 条 / 32KiB）。
3. **不连续句段**：发现 `current.end() != next.start()` 绝不跨句硬拼，拆成 2 条独立 `Evidence` 同时连到对应 `Claim`。
4. **第 3 问没规定**：写进 `unaddressed_gaps` → 转 `Issue(DATA_GAP / REVIEWED_FACT_COVERAGE_GAP)` → 整轮 `TaskStatus.RESOLVED`、`AgentRunState.INCOMPLETE`、`Coverage.PARTIAL`。*源码实情补充*：当前混合管线把复合问题按单焦点生成，第 2、3 个分号子问在 `buildSingleFocusSubquestions` 里会挂提示“请结合主问结论或单独拆问复核此分支问题”的占位 `Issue`（`DATA_GAP / REVIEWED_FACT_COVERAGE_GAP`）。

<details>
<summary>展开：口语示范</summary>

“不会整轮 Fail-Safe，这里有三个非常精细的处理。第一，4500 字条款不是看全文长度，而是看选中句段合并后的长度：前 4 个连续句段总共 3800 字，低于 `4096` 上限，服务端 `PassageSpanIndexer.mergeAdjacent` 把它们拼成 1 条 `Evidence` 就过了（就算真超过 4096，它也会顺着句段边界拆成两段，只要全轮总证据不超过 8 条 / 32KiB 就行）。第二，第 2 条里不连续的两个句段，`mergeAdjacent` 发现起止不连续绝不强行拼接，而是拆成 2 条独立 `Evidence` 一起绑给该 `Claim`。第三，手册没覆盖的缺口写进 `unaddressed_gaps`，转成 `REVIEWED_FACT_COVERAGE_GAP` 提示，整轮最终是 `TaskStatus.RESOLVED`、`AgentRunState.INCOMPLETE`、`Coverage.PARTIAL`。另外补个源码真实现状：目前 `HybridOnlineRuleAgentPipeline` 在生成时是以首问为主焦点，分号拆出来的第 2、3 个子问结构在 `buildSingleFocusSubquestions` 里会统一挂上提示结合主问或单独拆问的 `DATA_GAP` 占位说明。”

</details>

**扣分雷区**：误以为原文超 4096 字直接拒；误以为不连续句段会被拼成一条带省略号的字符串；不知道 `unaddressed_gaps` 产出 `RESOLVED + PARTIAL + INCOMPLETE`。

#### L3 拷打：按句号切段后，假如第 1 句和第 3 句合起来才说明白一件事，中间第 2 句是废话，模型选了 `["P1-S1", "P1-S3"]` 绑同一条结论，合同和前端展示撑得住吗？

**考点**：`EvidenceRelation` 支持多条证据连向同一条 `Claim`；前端分别高亮。

**答题骨架**：
1. 完全撑得住。`RuleAgentContract` 设计 `Claim` 和 `Evidence` 通过 `EvidenceRelation` 多对多关联。
2. 合同要求每个 `Claim` 至少绑 **1 条**证据（`≥ 1`），不限只有 1 条。
3. `["P1-S1", "P1-S3"]` 会生成两条独立 `Evidence` 和两条 `EvidenceRelation` 同时连到同一个 `claimId`，既不丢失前后文，也不把中间废话混进来。

<details>
<summary>展开：口语示范</summary>

“完全行得通，这正是 `RuleAgentContract` 把 `Claim` 和 `Evidence` 拆开并用 `EvidenceRelation` 做关联的原因。合同强制的是每条 `Claim` 至少绑定 1 条 `Evidence`，完全允许绑多条。模型选 `["P1-S1", "P1-S3"]` 时，服务端 `mergeAdjacent` 会刻意保留间隔，产出两条独立 `Evidence` 并生成两条 `EvidenceRelation` 同时连到同一条 `Claim`。只要总证据数不超过 8 条、总字节不超过 32KiB，前后端合同全过，前端原文面板也会把这两段各自作为证据高亮展示，既没丢上下文，又过滤了中间无关句子。”

</details>

**扣分雷区**：误以为 1 条结论只能绑定 1 条证据。

---

### 剧本 4：多轮澄清的三端联动——“为什么暂停要关掉线程，还要带 `continuationToken`？”

串联模块：`HybridOnlineRuleAgentPipeline` → `RuleAgentTaskStore` → `JdbcRuleAgentTaskStateRepository` → `RuleAgentTaskController`

#### L1 原理：问学生“你是哪一级”时，为什么要彻底结束当前工作线程？学生发 `POST /messages` 回来时又过了哪几关？

**考点**：不能让工作线程阻塞等用户输入；澄清恢复的 5 道检查与 `reRetrieved=true`。

**答题骨架**：
1. **必须退场**：干活名额只有 8 个，学生可能几分钟才回，线程干等会把并发名额占光；所以写完 `WAITING_USER`、发 `continuationToken` 和 5 分钟 `waiting_expires_at` 后立刻归还信号量。
2. **`POST /messages` 过五关**：① 查幂等表防连点；② `prepareClarification` 验 `Owner`、`WAITING_USER`、`expectedVersion`、`continuationToken`、未超时；③ `resolve()` 只收白名单明确值（模糊报 `422 NEEDS_CONFIRMATION`，想改问报 `422 NEW_TASK_REQUIRED`）；④ **事务外**调 `work.revalidate(previousResult)` 确认冲突原文未撤回（失效报 `409 EXPIRED`）；⑤ 查任务总预算（≤ 3 次 run、≤ 12 次模型、≤ 2 轮澄清），然后短事务 CAS 改回 `QUEUED`、分配新 `turnId / runId`、`snapshot_version + 1`、清掉旧 token，带硬过滤重检。

<details>
<summary>展开：口语示范</summary>

“必须结束线程！因为干活信号量只有 8 个，学生想问题或离开几分钟才回复，让虚拟线程挂在那里等，并发名额和 110 秒死线瞬间就爆了。所以事务 B 把任务推进 `WAITING_USER`，生成一次性 `continuationToken` 和 5 分钟有效期后，工作线程直接结束并归还名额。

等学生选好年级发 `POST /messages` 进来，要过五关：第一，查防重表；第二，`prepareClarification` 核对 `Owner`、状态 `WAITING_USER`、`snapshot_version == expectedVersion`、`continuationToken` 匹配且没超 5 分钟；第三，`resolve()` 只收允许列表里的明确值，模糊回答抛 `422 NEEDS_CONFIRMATION`，换问题抛 `422 NEW_TASK_REQUIRED`；第四，在锁和事务外调 `work.revalidate(previousResult)` 重新核对上次那几条冲突原文还没被撤回，失效就 `409 EXPIRED`；第五，检查单任务总预算（最多 3 次 run、12 次模型、2 轮澄清），最后短事务 CAS 改回 `QUEUED`，分配全新 `turnId` 和 `runId`、`snapshot_version + 1`、清掉旧 token，记 `TASK_CLARIFICATION_RESUMED`，带年级硬过滤从头重检！”

</details>

**扣分雷区**：回答成“在原线程里 `wait` / `CompletableFuture.get()` 等用户输入”；漏掉 `work.revalidate` 在事务外执行。

#### L2 施压：学生开了 A、B 两个浏览器标签页。先在 A 点“2023 级”提交；10 秒后切到还是老页面的 B 点“2024 级”提交。B 会被怎么处理？如果一共触发 3 次澄清，第 3 次会怎样？

**考点**：双标签页抢同一份 `continuationToken + expectedVersion` 抛 `409`；第 3 次追问被预算墙拦成 `STOPPED / BUDGET_EXCEEDED`。

**答题骨架**：
1. **双标签页**：A 提交时 `submitClarification` 已经把 `continuation_token` 置为 `NULL`、`snapshot_version + 1` 并改离 `WAITING_USER`；B 带着旧 token 和旧 `expectedVersion` 来，直接撞上 `Code.CONFLICT`（HTTP `409 TASK_CONFLICT`）。
2. **第 3 次澄清**：总上限 `maxClarificationTurns = 2`。前两轮问完后，第 3 次运行如果能直接给答案，允许 `RESOLVED`；如果第 3 次还想再发 `WAITING_USER` 追问，`RuleAgentTaskStore.completeOutcome`（第 722–729 行）直接拦截并转成 **`TaskStatus.STOPPED` + `ReasonCode.BUDGET_EXCEEDED`**。

<details>
<summary>展开：口语示范</summary>

“两个都能兜住。先看双标签页：A 提交成功时，短事务 `submitClarification` 已经用 CAS 把 `continuation_token` 清成 `NULL`、`snapshot_version + 1`，状态也离开 `WAITING_USER` 了。B 标签页带的是老 token 和老 `expectedVersion`（且用自己的新 `clientRequestId`），不管是 `prepareClarification` 检查，还是极端并发撞进 CAS 更新 0 行，都会稳定返回 `409 TASK_CONFLICT`，提示刷新最新状态。

再看第 3 次澄清：单任务澄清上限是 `maxClarificationTurns = 2`。前两轮追问完，第 3 次运行如果已经能直接答出结果，允许正常 `RESOLVED`；但如果管线在第 3 次运行还想发一次 `WAITING_USER` 追问，没有第 3 轮额度了，`RuleAgentTaskStore.completeOutcome` 第 722～729 行会直接拦下来，转成 **`TaskStatus.STOPPED` + `ReasonCode.BUDGET_EXCEEDED`**，提示已达到必要澄清次数上限。”

</details>

**扣分雷区**：不知道第 3 次运行允许直接给答案、只禁止再发起第 3 次 `WAITING_USER` 追问。

#### L3 拷打：如果未来要“同一场对话连续追问 5 轮、随时修改刚才选错的年级条件重算”，现有合同和状态机哪里先卡脖子？怎么改？

**考点**：看懂 `RuleAgentTaskStore` 的定位是“单次权威查证工单”；把多轮长对话放到外层 `ConversationStore`，底层依然派发独立查证工单。

**答题骨架**：
1. 卡在两点：① 硬预算（`maxTaskRuns = 3`、`maxClarificationTurns = 2`）和前端双端校验；② 业务定位——底层是“单次权威查证工单”（最多 4 子问、禁止中途换题 `NEW_TASK_REQUIRED`），不是长对话聊天室。
2. 改法：不破坏底层合同，在外层用 `ConversationStore`（`conversation/` 模块）管多轮对话历史和已选条件标签；学生改条件或追问新问题时，会话层组装最新条件快照，往底层发一张新的 `RuleAgentTask` 工单。

<details>
<summary>展开：口语示范</summary>

“首先卡在预算和合同上：后端 `DEFAULT_BUDGET` 卡死了 `maxTaskRuns=3`、`maxClarificationTurns=2`，前端也硬校验了这些字段结构。其次卡在定位上：`RuleAgentTaskStore` 抽象的是‘**单次权威查证工单**’，故意不允许随意改题（`NEW_TASK_REQUIRED`），好让每张工单状态清晰、可审计。如果以后要做连续 5 轮对话、随时点标签改年级重算，我不建议把多轮聊天历史硬塞进 `v3` 的 `ResultEnvelope`，那样合同耦合会炸。更合理的是用外层的 `ConversationStore`（仓库里 `conversation/` 模块已经在做会话抽象）管长会话历史和条件状态，用户每改一次条件或追问一次，会话层就拼出最新完整条件，向底层派发一张新的 `RuleAgentTask` 工单——底层继续保持严格、简单、可审计。”

</details>

**扣分雷区**：想着把 `maxTaskRuns` 改成 100 然后往 `ResultEnvelope` 里硬塞多轮聊天记录。

---

### 剧本 5：单兵工程化、可观测性与百倍扩容

串联模块：`V26` (`rule_agent_task` + `task_audit_events`) → `HybridOnlineRuleAgentPipeline` (`TurnTelemetry`) → `docs/engineering-ledger/` → 全架构演进

#### L1 原理：没接 Prometheus 和 ELK 的情况下，线上某道题很慢或报错了，怎么还原它经历了什么？

**考点**：`V26` 两表、`X-Trace-Id`、`queueWaitMs`、分段耗时、`top_k_candidates` 安全边界、`turn_summary` 账本。

**答题骨架**：
1. 拿前端响应头 `X-Trace-Id` 或 `task_id`，按 `task_id, turn_id, seq` 联合查 `rule_agent_task` 和 `task_audit_events`。
2. 看 `TASK_CLAIMED` 里的 `queueWaitMs`（抢单前真实等待耗时）。
3. 看终态事件 `detail_json`：`intercept_stage`（停在哪一关）、各子阶段毫秒耗时（切槽、向量、SQL、RRF、重排、生成、核验）、`top_k_candidates` 各条分数及是否采用（**严禁存正文**）。
4. 看 `token_usage_json` 的 `scope = "turn_summary"`：三模型实际生效模型名（含降级后模型）、`calls[]` 明细、不重复计费的 `grand_total_tokens`。

<details>
<summary>展开：口语示范</summary>

“全靠 `V26` 打通的数据库结构化追踪。拿到响应头 `X-Trace-Id` 或工单 `task_id`，在 `task_audit_events` 按 `task_id, turn_id, seq` 一查就能还原整条时间线：先从 `TASK_CLAIMED` 看到真实的 `queueWaitMs` 排队等待时间；再看终态事件的 `detail_json`，里面有 `intercept_stage` 一眼定位停在哪个门控，有向量、SQL、RRF、重排、生成、核验每个子步骤的毫秒耗时，还有 `top_k_candidates` 列出前 8 条的余弦距离、词法分、RRF 分、重排分以及是否被采纳——而且严格只存元数据不存正文，守住原文边界；同时 `token_usage_json` 里只有唯一一份 `scope="turn_summary"`，写清了三模型各自实际生效的模型名（哪怕重排切过备选）、每次调用明细和总 Token。”

</details>

**扣分雷区**：不知道 `detail_json` 严禁存条文正文；不知道 `queueWaitMs` 是按抢占前 `updated_at` 算的真值。

#### L2 施压：怎么避免调参（比如 `0.45 → 0.30`、灰区 `0.75/[0.65,0.75)+>=0.60`、加 `spanIds`）变成玄学？如果当前连不上公网大模型也起不了真实 PG16，你怎么证明没把代码改崩？

**考点**：Engineering Ledger + Baseline-First + 诚实分级验证（五种正交 JUnit 标签和默认离线门禁；绝不拿 H2 冒充真 PG16，绝不把 `-Ptest-all` 当成离线全过）。

**答题骨架**：
1. **调参规矩**：`docs/engineering-ledger/` 要求 Baseline-First——先冻结老基线跑同库/同分数回放，写入 ADR（已到 **`ADR-055`**，共 `54` 份有效 ADR，跳过 `ADR-045`）和三件套证据（`metrics.json / cases.json / report.md`）。比如 `0.45 → 0.30` 看的是 Q24 `0.3234` 被误删，`ADR-043` 灰区看的是 `Q10=0.7102 / Q12=0.6946` 高于正例 `SKL-01.C=0.6764`。
2. **在线项与边界的诚实态度**：`ADR-016` 及 `ADR-039`～`055` 均已在真实百炼或临时 PG16（`1,281` 切片）完成实测；`T5` 工具链/三家族 `PoLL`、`T6` 五步漏斗与双回流飞轮演练已落地，待完成的是 [`owner-review-bundle-v1.md`](../../tools/offline-deepseek-batch/review_ui/owner-review-bundle-v1.md)（`56/64` 校准样本锁评 + `151` 候选扩题抽检）、2C2G 云主机长稳流量和微信真机。
3. **默认离线门禁能验证的范围**：`ADR-017` 五种正交 JUnit 标签加 Maven Profile（`!test` 激活）排除外部依赖，`1febd7e` 默认离线门禁实测 **`agent-runtime 42 + knowledge 2,103 = 2,145`** 项全绿（`0` 失败/错误/跳过）；串联 `verify_core_regression.py`（**`350`** 项 / **`21`** 条固定标准）、`eval_quality_gate.py`（**`4/4`**，`onlineCalls=0`）、`eval_registry.py`（`7` 集 `0` 违规、`57/57` 规章）、Python `knowledge/scripts 237` + `offline-deepseek-batch 68`（`ADR-055`）、`verify_repo_guardrails.py`（`0` 违规），以及 `verify_replay_css.py`（回放 CSS `6,685` 字节）。

<details>
<summary>展开：口语示范</summary>

“我们有一套硬规矩叫工程账本（`docs/engineering-ledger/`）加 Baseline-First：凡是动检索、门控、状态机、Schema，必须先冻结老基线做同条件对照，记进 ADR 和三件套证据。现在已经累计到 `ADR-055`（54 份有效 ADR）。像把逐条门槛从 `0.45` 调回 `0.30`，是看到 Q24 一条 `0.3234` 的重修流程条款被误杀；后来做 `ADR-043` 灰区，是因为看到负例 `Q10=0.7102`、`Q12=0.6946` 比正例 `SKL-01.C=0.6764` 还高，单标量分不开才加了独立第二条款 `>=0.60`。

如果当前没有公网 API 和真实 PG16，第一原则是**诚实标注边界**，离线只证明确定性代码契约没退化：默认离线门禁 `agent-runtime 42 + knowledge 2,103 = 2,145` 项全绿，核心回归 `350` 项 / `21` 条固定标准、质量门禁 `4/4`（`onlineCalls=0`）、注册表 `7` 集 `0` 违规、Python `237 + 68`、仓库护栏 `0` 违规，回放 CSS 固定 `6,685` 字节。绝不把 H2 当成真 PG16，也绝不把 `56/64` 待锁评的校准候选冒充多人金标。”

</details>

**扣分雷区**：吹说“`-Ptest-all` 在离线跑全过”；拿 H2 内存库通过冒充真 PG16 的向量检索和并发行为验证。

#### L3 拷打：现在围绕“单校、单人运维、单库 PG16”做了很多减法。如果推广到全省 50 所高校（切片涨 100 倍到 50 万条、并发涨 100 倍），怎么平滑拆开？哪些底线不能丢？

**考点**：结合各 ADR 的重构触发条件，分三阶段演进；守住合规不变量。

**答题骨架**：
1. **阶段一（拆存储与计算扩实例）**：任务库和知识库物理拆分；知识库加只读从库 + 知识版本水印短缓存砍掉轮询读压力；计算节点无状态扩容，用 MQ 接管 `QUEUED` 派发，但**保留短事务 A/B + `V29` 名额锁语义/分布式配额 + 取消栅栏**。
2. **阶段二（多租户与检索引擎拆分）**：知识表加学校 `tenant_id` 做强制分区键并建局部 HNSW；词法切片过 10 万且 P95 超 80ms 时把 BM25 切到独立 ES；向量按需迁出。
3. **阶段三（治理与可观测升级）**：给 50 所学校教务处补上 `governance/` 网页审批工作台；审计表按月分区并接入 Micrometer + Prometheus + OTel。
4. **死活不丢的三条底线**：严格版本化合同（升级 `schemaVersion`）、灰区重排门控（`0.75/[0.65,0.75)+>=0.60`、`0.39` 动态截尾）与跨校/跨年级硬隔离、不依赖 AI 的 `DeterministicCitationVerifier + Fail-Safe`。

<details>
<summary>展开：口语示范</summary>

“因为现在接口和合同边界很干净，扩起来不用推倒重来，我分三步平滑拆：

**第一步先拆任务和知识存储**：把任务状态库和规则知识库物理拆开；知识库几乎只读，挂只读副本再加 1～3 秒版本水印缓存，消掉轮询读压力；计算节点无状态扩容，用外部 MQ 接管 `QUEUED` 派发，解决高频写放大，但**保留短事务 A/B 和 `cancel_requested_at` 栅栏**。

**第二步解决多租户和十万级以上检索**：给知识表加学校 `tenant_id` 作为强制前置分区键，按学校分区并建局部 HNSW 索引防稀疏塌陷；词法 P95 超 80ms 就拆进独立 Elasticsearch 集群，向量按需再拆专用向量库。

**第三步升级治理和监控**：在 `governance/` 上做网页审批工作台让各校教务处自己发通知；审计表按月分区归档并接上 Prometheus + OTel 大盘。无论怎么拆，**三条底线永远不动**：严格契约（升版本不放松校验）、门控与跨校跨年级硬隔离、以及纯代码确定性核验加 Fail-Safe 兜底。”

</details>

**扣分雷区**：脱离当前代码空背“直接上 K8s 微服务全家桶”；为了追求吞吐把确定性核验和事务外隔离拆没了。

---

## 4. 面试前 10 分钟自检清单

上场前对照这 5 条默过一遍：

1. **60 秒版本 B** 能不能按“**知识底座 → 查证 Agent → 运营进化**”不卡壳顺下来？
2. **4 组最核心的区分**：`version` vs `snapshot_version`、`TaskStatus` vs `AgentRunState`、`0.75/[0.65,0.75)+>=0.60` vs `0.90/0.75/0.20`、严格 `verdict` vs 解耦 `semanticVerdict`（`109/115` 假阴性）。
3. **8 个最常被问的数字**：`V29` 超发 `8/8→0/8`、`0.75/[0.65,0.75)+>=0.60` 与 `0.39`、`0.08ms` 核验、`82/82` 技能路由、`360` 次盲测 `invalidCitations=0`、`PROMPT_V3` 拒收 `22/62→1/62`、三家族 `PoLL 64/64` (`κ=0.811`, `0/16` 误杀)、`57/57` 规章覆盖。
4. **4 个诚实边界**：① 翻页三次复现 `ADDED=0`（P4/P8/`weak-buckets` `AMBIGUOUS=19`）且 P8 `D` 组对抗 `1/12`；② `n=30/40` `MDE≈±24–28 pp`、`MISSING_EXCEPTION 36–37`；③ `BLD-SKL-06` 回归后 `DONE 12→8`；④ **`56/64` 校准样本仍为 `PENDING_OWNER_BLIND_LOCK`、`151` 扩题为 `AUTO_VERIFIED_CANDIDATE`、`ADR-055` 通知为合成演练通知**？
5. **1 个选型代价**：能挑任意一个设计（PG 行锁名额表、SSE 反脏写栅栏、`ref-k` 翻页、双条款灰区、`PoLL` 评审团、双回流人工审核红线），讲清“换了什么收益、付了什么代价、什么时候重构”。

---

## 5. `ADR-018`～`055` 架构深挖、评测闭环复盘与演示剧本索引

### 5.1 架构演进深挖（四大块）

1. **可靠性与并发底座（`ADR-018`～`023`、`031`）**：
   - `ADR-018`（`V28`）补捞普通 `QUEUED` 孤儿任务，用 `PermitAwareExecutor` 同步双层信号量防反压漏控；
   - `ADR-020`（`V29` `rule_agent_capacity_lock`）用固定顺序 `GLOBAL → ACTOR:<uuid> → task` 行锁消灭并发超发（`8/8 → 0/8`，`p50=15ms / p95=24ms`）；
   - `ADR-021/031` 打通跨三模型的 `RuleAgentProviderCallBudget` CAS 额度（429 消融 `72 → 6` HTTP）、`402` 5m 冷却（`5 → 1` HTTP）、Token 预扣及 ArchUnit `7/7`；
   - `ADR-023` 用心跳看门狗 + 按次发送超时 + `ConversationRunGuard` 线程栅栏保住 SSE `dirty_db_writes=0`、`cancel_release_ms=6`、`leaked_active_streams=0`。
2. **检索精度、成本与双视图（`ADR-024`～`028`）**：
   - `ADR-024`（`V30`）增量 Embedding 差量过滤与原子翻牌（未变批次 `embed()=0`，3 改 1 仅算 1）；
   - `ADR-025` `EmbeddingTextFormatter` + `AcademicLexicalTokenizer` 保护小数/版本/条款号词元（PG16 `21/21`）；
   - `ADR-026`（`V31`）虚拟线程并行双路检索 + `ttft_ms` 审计表（PG16 `30/30`）；
   - `ADR-027/028`（`V32`）落地 `0.39` 动态相对截尾、`PromptTokenBudget`（`12,000`/`1,500`）、XML 数据围栏以及规章表格双视图（保留表头、脚注和按行 UTF-16 引文）。
3. **记忆、技能路由、受控工具与灰区门控（`ADR-032`～`047`）**：
   - `ADR-033/034/047`：显式账号记忆（`V35`）+ 6 套 `SKILL.md` + 双技能耦合优先级消解（`>2` 包安全回退），离线路由 `35/80 → 80/80`（P8 收尾后 **`82/82`**）；
   - `ADR-039/042/046`：在不放宽 `DeterministicCitationVerifier` 不变量的前提下对齐提示词与重写反馈，`dev20` 零报错（`19→20`）、`TOOL-01.{B,C,D}` `3/3` 恢复、`SKL-01.{B,C,D}` 由 `0/3` 提升至 `9/9`；
   - `ADR-041/044`：预覆盖确定性早停（3 题总 Token `-45.1%`）与 `ref-k` 白名单翻页（`LIMIT 256` 防 `50` 部规章截断）；
   - `ADR-043`：`0.75` 主线 + `[0.65, 0.75)` 灰区独立第二条款 `>=0.60`，救回 `TOOL-02.{B,C,D}`（金标 `0/3→3/3`），守住历史 `9/9` 负例秒拒（较直降 `0.65` 省 `28.1%` 对话 Token）。
4. **评测体系闭环与双回流飞轮（`ADR-049`～`055`）**：
   - `ADR-049`（T6）：互斥五步归因漏斗 `FUNNEL_STEPS` 与导出防泄漏，P8 回放 `A:52/B:51/C:45/D:48`、`0` 未归因异常；
   - `ADR-050/051/052`（T5）：先排雷 `PROMPT_V2` + `hard_veto()`；跑通 `v2-dev (20) + p0_6_r2 (48)` 暴露 `22/62 (35.5%)` 拒收；`PROMPT_V3`（`note <= 180` 字）压至 **`1/62 (1.6%)`**；
   - `ADR-053`：纯标准库 `eval_stats.py` + `semanticVerdict`（消 **`109/115 = 94.8%`** 假阴性）+ 固定快照三家族 `PoLL`（`qwen-plus-2025-12-01` + `kimi-k2.5` + `deepseek-v4.1-flash-1214`，**`64/64`、`κ=0.811`、`0/16` 误杀**）+ 看板 Pareto 图；
   - `ADR-054`：`weak-buckets 40×4 (160)` PG16 实测 + 跨家族（`qwen→kimi`）扩充 `151` 候选 + `eval_registry.py` 接入 PR CI（**`7` 集 `0` 违规、`57/57` 规章、`287` 唯一切片**）；
   - `ADR-055`：`eval_flywheel.py` 第 6 信号 `KNOWLEDGE_GAP_OR_STALE` 分流 `knowledge_base` + `--registry` 自动挂接同桶回归题，并在临时 PG16 上完成合成演练通知 `COEXIST_BY_COHORT` 原子翻牌前后对照。

### 5.2 真实盲测与评测闭环复盘（诚实全貌）

| 阶段 | 核心发现（正向） | 必须直说的不利结果 / 代价 | 后续动作（待人工 / 扩样） |
| --- | --- | --- | --- |
| **P4（`ADR-044`，`108` 次）** | 安全护栏成立：`0/294` 无效引文、`XREF-02/05/08` 剪枝 `9/9`、`XREF-NEG-03` `UNRESOLVED_EXTERNAL 3/3`（`0` 额外调用） | **主假设 `H1` 不成立**：首轮已命中 `24/24`（**`ADDED=0`**、净胜 `0 < 2`）；chat Token `+14.4%` | 后续仅在确认首轮有明确缺口时触发规划 |
| **P8（`ADR-048`，`360` 次盲测）** | 全臂 `invalidCitations=0`；**`C` 组唯一 Pareto 最优**（`DONE 82/90=91.11%`、`judge_PASS 45/90=50.00%`、`pass^3=30.0%`、`P50 9,187ms`）；`D vs A SUPPORTED` `p=0.0490` | **`grade_PASS 13.33%–14.44%`**（`ADR-053` 已消 `109/115` 假阴性）；**`MISSING_EXCEPTION 36–37`**；**`D` 组对抗 `1/12`**；`n=30` `MDE=±28.0 pp` | 在 `HELDOUT_V2 (≥88)` 扩样压降 `MDE`；评估收敛 `Arm D` 默认触发 |
| **T7 第 3 步（`ADR-048`，`n=60`）** | `DONE 25→50`（`p=0.000170`）、`judge_PASS 24→38`（`p=0.020062`）、`BLD-ADV-04 0→12` | **`BLD-SKL-06` 路由 `0/6→6/6` 但 `DONE 12→8`**（提示词互扰）；`BLD-SKL-07` `judge_PASS 3→2` | 已被 `ADR-055` `--registry` 同桶回归联动固化为制度 |
| **T5/T6/`PoLL`/`57/57`（`ADR-049`～`054`, `ADR-056`）** | 拒收 **`22/62→1/62`**；`cal64` 单人锁评后 `PoLL 63/64 (98.4%)`、`κ=0.964`、`0/20` 误杀、`1/44` 误放行（仅 `18` 条真实输出 `17/18=94.4%`）；`weak-buckets 40×4` `POLARITY_INVERSION A:5→D:0`；规章覆盖 **`57/57`** | 单审阅者（非多人双盲）且含 `46/64` 合成样本；余 `115/151` 扩题为 `AUTO_VERIFIED_CANDIDATE`；`weak-buckets` 复现 `Arm D ADDED=0 / AMBIGUOUS=19`、`n=40 MDE≈±24.2 pp` | 后续补第二位独立审阅者双盲复评并扩充真实学生语料 |
| **双回流演练（`ADR-055`，`n=8`）** | `COEXIST_BY_COHORT` 入库（`superseded=0`）；`DL-GAP-2025.C` 拒答转答对（`3.5` 学分/`第4周`）；`DL-PEER-2024.C` 零跨年级泄露、`OOS`/`EL` 零回归 | 通知为 **`SYNTHETIC_DEMO_NOTICE`**；`EvalCorpus.valid()` 仅认 `handbook()` 致离线标 `CITATION_MISMATCH` ×2；原始 CLI 缺反馈字段 | 后续按需放宽 `EvalCorpus` 至已注册 `ACTIVE` 通知族，并用真实官方通知复演 |

### 5.3 4 个 3 分钟现场演示剧本索引

完整逐字演示步骤、真实样例（含 P4 `XREF-03` / `XREF-02` / `XREF-NEG-03`、`ADR-049`～`056` 漏斗/`PoLL`/双回流与锁评记录）、面试官追问标准答复与双版简历数字溯源表，见 **[`docs/preparation/t08/resumes-and-demo-scripts.md`](../preparation/t08/resumes-and-demo-scripts.md)**：

1. **剧本 1：多轮年级冲突追问 + 强制带条件重检**（Part A 跨轮记忆 `MEM-01/02/03` + Part B `RuleVersionConflictDetector` `0.90/0.75/0.20` 前置零模型追问与 `RE_RETRIEVE`）。
2. **剧本 2：跨条文顺藤摸瓜补查**（使用 P4 真实样例 `XREF-03`、`XREF-02`、`XREF-NEG-03`，并诚实回答三次复现 `ADDED=0` 的原因）。
3. **剧本 3：恶意跳过或撤回旧条文时的确定性 `409` 实时收回与 Fail-Safe 保护**（`409 TASK_EXPIRED` + `DeterministicCitationVerifier` 拦截与 `SCOPE` 原文兜底）。
4. **剧本 4：评测工作台（五步漏斗 / `PoLL` / Pareto）与双回流飞轮闭环演示**（展示 `ADR-048`～`056` 实证与演练记录；**如实标出 `cal64` 为单人自审且含 `46/64` 合成样本、余 `115/151` 扩题待抽检、`ADR-055` 使用合成演练通知**）。

### 5.4 数据飞轮 2.0 叙事框架与双回流 Tips（2026-12-20）

> 灵感来源：火山引擎 / 字节跳动数据平台「数据飞轮 2.0」（2026 FORCE 大会解读图文）。偏概念宣发、无新算法细节，但对本项目有两项实用价值：**顶层面试叙事翻译**与**查出“知识回流”空白**。

- **10 秒顶层叙事模板（替代上来就堆缩写）**：
  > “我做的不是简单的 RAG 问答 Demo，而是一个微型闭环的**数据飞轮**：① **知识底座**（339 页手册父子切片、表格双视图、版本隔离与增量原子翻牌 [`ADR-024`](../engineering-ledger/adr/ADR-024-incremental-embedding-diff-and-atomic-publish-flip.md)/[`ADR-028`](../engineering-ledger/adr/ADR-028-regulation-table-dual-view.md)）；② **查证 Agent**（年级记忆 + 6 套技能路由 + 确定性核验，守住 `invalidCitations=0`）；③ **运营进化**（遵循‘**反馈提供线索，评测检验成效**’，由 [`eval_flywheel.py`](../../tools/offline-deepseek-batch/review_ui/eval_flywheel.py) 自动捞取异常、三家族 `PoLL` 评审团打分，人工核实后既改规则/Prompt，也走审核通道更新知识底座，再用同类任务回归验证未改坏别处）。”
- **已落地闭环（[`ADR-055`](../engineering-ledger/adr/ADR-055-dual-loop-knowledge-return-and-peer-regression.md) & [`ADR-056`](../engineering-ledger/adr/ADR-056-owner-blind-lock-and-rogan-gladen-recalc.md)）**：
  1. **核实后的新知识回流底座**：`eval_flywheel.py` 已增第 6 信号 `KNOWLEDGE_GAP_OR_STALE` 分流 `knowledge_base`（强制 `requiresHumanVerification: true`，严禁把 AI 对话直接灌回库），并在临时 PG16 用合成演练通知跑通 `COEXIST_BY_COHORT` 原子翻牌与跨年级零泄露对照；
  2. **修单题必测同类任务**：`eval_flywheel.py --registry` 已自动从 `dataset-registry.json` 挂载同桶回归题 ID，并接入 [`nightly-eval-matrix.yml`](../../.github/workflows/nightly-eval-matrix.yml)；
  3. **`cal64` 单人锁评与 `13` 道 V2 技能纠偏**：`64/64` 锁定（`PoLL κ=0.964`），`36` 道扩题晋升，Top `10` 飞轮簇全标 `ADD`。
- **不照搬的营销红线**：忽略 `PB–EB` 规模、音视频全模态及“7×24 无审核全自动进化”；高校规章低容错场景必须守住**“人工核实后入库 + 单机轻量强核验”**。
- **同步状态**：本手册、[`00-README.md`](./00-README.md)、[`claims-ledger.md`](../preparation/t08/claims-ledger.md) 与 [`resumes-and-demo-scripts.md`](../preparation/t08/resumes-and-demo-scripts.md) 已统一刷新至 **`ADR-056`** 口径（仍待双人独立盲评、真实学生语料与云主机压测）。
