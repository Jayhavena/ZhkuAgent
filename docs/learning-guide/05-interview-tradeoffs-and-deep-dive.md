# 第 5 讲：终极面试实战手册

> **读完你能做到**：① 用 60 秒或 3 分钟自然讲清这个项目；② 随手翻出 8 大架构选型的代价和重构线；③ 接住跨多个模块的连环追问。
>
> **建议时间**：45 分钟。**用法提示**：不要死背长段落。每题先看**提词骨架**自己说一遍，卡壳了再点开“口语示范”对照。

---

## 0. 30 秒速览

**一句话核心定位**：

> **ZhkuAgent 不是“怎么把大模型接进数据库”，而是“用确定性工程边界，把 AI 的不确定性关进笼子里”。**

先把四道防线和四个实测数字装进脑子里：

| 防线 | 核心做法 | 最关键的机制 |
|---|---|---|
| ① 调度层 | 慢活绝不进数据库事务 | `REQUIRES_NEW` 短事务 A/B + 120s 租约 + `SKIP LOCKED` 回收 + 110s 死线 + 取消落盘 |
| ② 检索门控层 | 找全找准，不够线就不叫 AI | 父子切片护但书 + 向量迭代扫描 + 词法 + RRF + 重排降级 + `0.75 / 0.30` 与 `0.90 / 0.75 / 0.20` |
| ③ 生成核验层 | AI 只选编号，程序逐字核验 | `spanIds` 服务端回填 + `0.08ms` 纯代码五项核验 + 1 次重写 + `SCOPE` Fail-Safe |
| ④ 前端撤回层 | 不误导、不重发、撤稿即收回 | 3 号合同逐字段校验 + 断网 `pending/recover` + 每次读取复核原文 `409` 撤回 |

**5 个拿得出手的实测数字**（全部来自 `docs/engineering-ledger/` 真实记录）：

1. **向量迭代扫描**（`ADR-004`）：严苛年级过滤下，`Recall@5` 从 `0.0000` 恢复到 **`1.0000`**，P50 耗时 `3.52ms`。
2. **父子切片护但书**（`ADR-005`）：但书完整率从定长滑窗的 `0.0000` 提到 **`1.0000`**，跨年级串台从 `24` 降到 **`0`**。
3. **重排全集评测**（`ADR-006`）：35 题评测 `Recall@1` 和 `MRR` 都做到 **`1.0000`**，P50 `323.05ms`。
4. **确定性核验**（`ADR-008`）：38 题分层黄金集，平均耗时 **`0.08ms`**，虚假引用和跨年级泄露都是 **`0`**。
5. **`spanIds` 服务端回填**（`ADR-016`）：真实 DashScope + 一次性 PG16.15 配对实测，Q14 三次首过 **`1/3 → 3/3`**、重写 **`2 → 0`**，5 对总 Token **`21,800 → 13,949`**、生成耗时 **`84,708 → 27,259 ms`**；阶段二适用性 Prompt 判 **`NO-GO`**，生产保持阶段一。

---

## 1. 项目介绍稿（骨架先行 + 分节短句）

### 版本 A：3 分钟完整口语版（适合项目深挖开场）

拆成 5 段提词卡，每段都有**提词骨架**，照着骨架用自己的话说就行。

#### ① 30 秒：痛点与定位

**提词骨架**：
- 场景：高校严谨校规查证（学籍、选课重修、学位授予）。
- 三大痛点：条款号写法混用（“第 24 条 / 第二十四条”）；条款末尾常有“但……除外”反转结论；不同年级规定打架。
- 核心目标：普通 RAG 答错一个数字或年级就误导毕业，所以目标是**用确定性工程边界把 AI 关进笼子里**。

<details>
<summary>展开：口语示范（30 秒）</summary>

“我做的项目叫 ZhkuAgent，解决高校场景下的严谨校规查证问题。学校的学生手册特别琐碎：‘第 24 条’和‘第二十四条’混用、条款末尾经常藏着一句‘但……除外’把前面结论整段推翻，而且 2022 级、2023 级、2024 级的规定还经常打架。普通 RAG 直接把文字塞给大模型，一旦错一个学分数字或者串一个年级，就会直接误导学生退选课甚至影响毕业。所以我们最核心的目标不是调大模型的花活，而是**用确定性工程边界把 AI 的不确定性关进笼子里**。”

</details>

#### ② 30 秒：防线一与二——异步短事务调度 + 混合检索与门控

**提词骨架**：
- 主链路模块：`knowledge` 下的 `ruleagent` 和 `retrieval/structured`，配前后端 `schemaVersion=3` 合同。
- 防线一（调度）：虚拟线程 + 双信号量（8 并发 / 24 准入）+ 短事务 A/B + 120s 租约 + 15s `SKIP LOCKED` 回收 + 110s 死线 + V27 取消落盘。慢活绝不占 10 连接的 Hikari 池。
- 防线二（检索）：450 字父子切片护但书 → 向量（1024 维 + `hnsw.iterative_scan`）加词法（`simple` + `pg_trgm`）各捞 32 → RRF 折叠回父条款 → 重排留 8（带 5 分钟主备冷却和 RRF 降级）→ `0.75/0.30` 门控、双路全挂报 `FAILED`、冲突 `0.90/0.75/0.20` 追问并强制重检。

<details>
<summary>展开：口语示范（60 秒，防线一 + 防线二）</summary>

“核心主链在 `knowledge` 的 `ruleagent` 和 `retrieval/structured`。第一道防线在异步调度：我们的 Hikari 连接池一共就 10 个左右，绝不允许几秒到十几秒的外部调用占着数据库连接。所以我用 `REQUIRES_NEW` 拆成前置防重短事务、短事务 A 抢单并签 120 秒租约、事务外虚拟线程执行、短事务 B 带三重暗号和取消栅栏写回。并发用双层信号量限制 8 并发、24 准入，工作区戴 110 秒共享死线，多实例靠 PG16 的 `FOR UPDATE SKIP LOCKED` 每 15 秒回收超时租约。

第二道防线在检索与门控：入库按编章节条做父子切片，超过 450 字才拆子块并把‘但书’粘在主句上。检索在事务外算向量，进只读短事务开 `hnsw.iterative_scan = relaxed_order` 防严苛年级过滤漏召回，配合 PG 原生 `simple tsvector + pg_trgm` 两路各取 32 条，RRF 折叠回完整父条款，再交百炼重排留 8 条（支持 5 分钟冷却切备选和退回 RRF）。出门前设了硬门控：第 1 名低于 0.75 整轮零模型快拒，单条低于 0.30 剔除，两路全挂直接报 `FAILED`；没说年级且触发 `0.90 / 0.75 / 0.20` 版本冲突时，零模型直接追问，用户答完下一轮强制重检。”

</details>

#### ③ 30 秒：防线三与四——`spanIds` 核验 + 前端实时撤回

**提词骨架**：
- 防线三（生成与核验）：`PassageSpanIndexer` 先编 `P<n>-S<n>` 句段号 → 模型只填 `spanIds` 不自己抄原文 → 服务端回填正文与 UTF-16 偏移 → 纯 Java 代码核验五项 → 最多 1 次重写 → `SCOPE` Fail-Safe（最多 3 条原文）。
- 防线四（前端与读接口）：逐字段核对合同、断网锁进 `pending` 用原键 `recover()` 不重发、每次 `GET` 实时重查原文校验和，后台撤稿前端立刻 `409` 收回旧结论。

<details>
<summary>展开：口语示范（30 秒，防线三 + 防线四）</summary>

“第三道防线在生成与核验：为了解决模型自己抄长引文容易漏字的问题，我们在门控后用 `PassageSpanIndexer` 给原文编好 `P1-S1` 句段号，让模型输出三态 JSON 时只填 `spanIds`。服务端精准拼接回填原文和 UTF-16 偏移，再用纯代码做白名单、条款号归因、跨年级污染核验。不过只给 1 次重写机会，再不过或调用超时就走 `Fail-Safe`，只放最多 3 条 `SCOPE` 原文让学生自己核对。

第四道防线在前端和读接口：前端按 `schemaVersion=3` 精确数键，断网不自动重发而用原请求键查 `recover`，每次 `GET` 查询还实时核对数据库原文校验和，教务处一撤回过时校规，前台立刻 `409` 收回旧结论。”

</details>

#### ④ 60 秒：Baseline-First 量化实测

**提词骨架**：
- 强调方法：不是拍脑袋调参，每项改动都先冻结老基线做同库对照，记进工程账本（`ADR-001`～`017`）。
- 报出 5 组关键数字：
  - `hnsw.iterative_scan`：严苛年级过滤 `Recall@5` `0.0000 → 1.0000`（P50 `3.52ms`）。
  - 父子切片护但书：但书完整率 `0.0000 → 1.0000`，串台 `24 → 0`。
  - 重排实测（35 题）：`Recall@1` 和 `MRR` `1.0000`（P50 `323.05ms`）。
  - 确定性核验（38 题）：平均 `0.08ms`，虚假引用 `0`、跨年级泄露 `0`。
  - `spanIds` 回填（5 对同快照回放，含 Q14 三对及 Q15/Q24 原题各一对）：Q14 首过 `1/3 → 3/3`、重写 `2 → 0`，5 对总 Token `21,800 → 13,949`，生成 `84,708 → 27,259 ms`。

<details>
<summary>展开：口语示范（60 秒）</summary>

“这些设计我们都在工程台账（Engineering Ledger）里做了 Baseline-First 对照实验。在真实 PG16 消融里，打开 `hnsw.iterative_scan` 让严苛年级过滤题的 Recall@5 从 `0.0000` 恢复到 `1.0000`，P50 只要 `3.52ms`；父子切片把但书完整率从滑窗的 `0.0000` 提到了 `1.0000`，跨年级串台从 24 次降到 0；接上重排后 35 题评测 `Recall@1` 和 `MRR` 都做到了 `1.0000`，P50 `323ms`；纯代码核验平均只花 `0.08 毫秒`，38 题实测里虚假引用和跨年级泄露全都是 0。最新 `ADR-016` 的 `spanIds` 回填也在真实百炼加一次性 PG16.15 上做了配对实测：Q14 三次首过从 `1/3` 到 `3/3`、重写从 2 次降到 0，五对总 Token 从 `21,800` 降到 `13,949`，生成耗时从 `84,708` 毫秒降到 `27,259` 毫秒；但阶段二适用性 Prompt 实测反而变差，明确判了 `NO-GO`，生产继续用阶段一。”

</details>

#### ⑤ 30 秒：诚实边界与下一步

**提词骨架**：
- 已完成的真实在线实测：`spanIds` 服务端回填在真实 DashScope + 一次性 PG16.15 上完成配对实验（`1393d202`）：Q14 三次首过 `1/3 → 3/3`、重写 `2 → 0`，5 对总 Token `21,800 → 13,949`、生成耗时 `84,708 → 27,259 ms`。
- 阶段二 `NO-GO`：适用性 Prompt 在 9 对 Q15/Q24（18 次运行）上错误肯定 `2/9 → 3/9`、错误否定 `2/9 → 3/9`、漏答 `0/9 → 1/9`、总 Token `17,472 → 20,766`，生产保持阶段一，阶段二只留诊断。
- 剩余边界：9 个适用性变体复用了冻结锚点检索，未做逐变体新鲜检索和多轮 `RE_RETRIEVE`；真实 HTTP 并发/尾延迟压测仍待做（`PENDING_ONLINE_EVAL`）；确定性核验保词面和年级隔离，不保逻辑前提外推；H2 不能替代 `REAL_PG16` 的向量/并发验证，多类 `tempdb` 仍需按类隔离的 PG16 实例。

<details>
<summary>展开：口语示范（30 秒）</summary>

“当然边界也很清楚：`spanIds` 服务端回填已经在真实百炼加一次性 PG16.15 上做完配对实测，Q14 三次首过从 `1/3` 到 `3/3`、重写从 2 次降到 0，五对总 Token 从 `21,800` 降到 `13,949`，生成耗时从 `84,708` 毫秒降到 `27,259` 毫秒。阶段二的适用性 Prompt 也真跑了 9 对 Q15/Q24 共 18 次，结果错误肯定和错误否定都从 `2/9` 升到 `3/9`，漏答从 `0/9` 到 `1/9`，总 Token 还涨到 `20,766`，所以明确判 `NO-GO`，生产继续用阶段一。剩下没做完的是逐变体新鲜检索、多轮 `RE_RETRIEVE` 和真实 HTTP 并发尾延迟；另外纯代码核验只保词面和年级，不保逻辑前提外推，H2 也不能替代真 PG16 的向量和并发验证。”

</details>

---

### 版本 B：60 秒电梯快答版（适合一面快问开场）

**提词骨架**：
1. **定位**：Java 21 / Spring Boot + PG16 + Vue 3 高校校规查证系统，核心是防幻觉、防年级串台、防慢请求拖死数据库。
2. **三件关键事**：① 短事务 A/B + `SKIP LOCKED` 租约 + `V27` 取消落盘，把 AI 隔离在事务外；② 单库 PG16 父子切片 + `hnsw.iterative_scan` + 词法混合召回 + 重排门控 `0.75/0.30` 与冲突尺 `0.90/0.75/0.20`；③ `spanIds` 回填 + `0.08ms` 程序核验 + `SCOPE` Fail-Safe + 前端实时 `409` 撤回。
3. **数据收口**：默认离线门禁 `agent-runtime 42 + knowledge 1,712 = 1,754` 项全绿（0 失败/错误/跳过）；`ADR-016` 真实配对实测把 Q14 首过 `1/3 → 3/3`、重写 `2 → 0`，5 对总 Token `21,800 → 13,949`；PG16 真库消融关键题 Recall@1 为 `1.0000`，虚假引用为 `0`；阶段二适用性 Prompt 实测 `NO-GO`，生产保持阶段一。

<details>
<summary>展开：口语示范（60 秒）</summary>

“ZhkuAgent 是一个面向高校严谨校规查证的 Java 21 / Spring Boot + PostgreSQL 16 + Vue 3 系统。为了解决大模型幻觉、多年级规定打架以及慢 AI 请求拖死数据库的问题，我重点做了三件事：

第一，用短事务 A/B、乐观锁 `version/runId`、`SKIP LOCKED` 租约回收和 `V27` 取消意图落盘，把检索和模型调用全程隔离在数据库事务外，断电、重启、跨机器取消都不丢不错。第二，在单台 PG16 里落地护但书的父子切片、`hnsw.iterative_scan` 迭代向量检索和原生词法混合召回，接百炼精排后用 `0.75/0.30` 门控和 `0.90/0.75/0.20` 冲突检测把关。第三，引入 `spanIds` 服务端回填和 `0.08ms` 纯代码确定性核验，核验不过走 Fail-Safe 只摆原文，再配前端逐字段合同和读时实时 `409` 撤回。目前默认离线门禁 `42 + 1,712 = 1,754` 项全绿，`ADR-016` 也在真实百炼加一次性 PG16 上做完配对实测：Q14 首过从 `1/3` 到 `3/3`、重写从 2 次到 0，五对总 Token 从 `21,800` 降到 `13,949`；PG16 真库消融关键题 Recall@1 达到 1.0000，虚假引用为 0。阶段二适用性 Prompt 我们真跑了 9 对共 18 次，结果反而变差，所以明确判 `NO-GO`，生产继续用阶段一。”

</details>

---

## 2. 全局 8 大架构选型代价总表

面试官问“为什么选这个、有什么缺点、以后怎么改”时，直接翻这张表：

| 模块 | 最终选型 | 换来什么 | 付出什么代价 | 什么时候必须重构（触发条件） |
|---|---|---|---|---|
| **1. 任务调度**（`ADR-001`、`015`） | PG16 任务表 + `REQUIRES_NEW` 短事务 CAS + `SKIP LOCKED` 巡检 | 零 MQ/Redis 中间件，单 ACID 事务锁死状态、防重、审计一致 | PG 承担行更新和 15s 巡检写入；重启后孤立 `QUEUED` 靠 TTL；跨机取消不立刻断网 | 日均 > 50,000 单、积压持续 > 1,000，或需实时跨机中断时，引入独立 MQ / Worker 池 |
| **2. 并发执行**（`ADR-014`） | Java 21 虚拟线程 + 双信号量（8 并发 / 24 准入）+ 110s 共享死线 | 低内存占用的高 I/O 等待，严防打穿 10 连接 DB 池与 API 限流 | 超过 24 准入直接拒单；逼近 110s 时差 2 秒出结果也会被截断成 `BUDGET_EXCEEDED` | 多实例水平扩容，或改异步 MQ 削峰；JDBC 卡顿时补语句级超时 |
| **3. 词法检索**（`ADR-003`） | PG16 原生 `pg_trgm` + Java `AcademicLexicalTokenizer` + `simple` GIN | 免编译定制 Docker 镜像；精准搞定 `第24条↔第二十四条` 与教务同义词 | `lexical_tokens` 冗余存储，词典在 Java 端维护；`ts_rank_cd` 无全局 IDF 长度归一 | 有效切片 > 100,000 且词法 P95 > 80ms，或扩到长新闻导致 MRR 跌 > 10% 时拆出 ES |
| **4. 向量过滤**（`ADR-004`） | `vector(1024)` 部分 HNSW + 前置硬过滤 + `hnsw.iterative_scan=relaxed_order` | 消灭稀疏过滤漏召回（Recall@5 `0 → 1.0`），P50 仅 `3.52ms` | 某个过滤值占比极稀疏（< 1%）时，迭代扫描仍可能触达 `max_scan_tuples` 耗时上升 | 单一条件占比 < 1% 且耗时 > 50ms 时，按 `doc_family_id` / 年级拆分部分索引或表分区 |
| **5. 切片入库**（`ADR-005`） | 编 / 章 / 节 / 条父子切片（450 字保但书）+ 离线 Git CLI Diff | 但书完整率 `1.0000`；复用 `git diff` + SHA-256 零后台开发成本 | 改切片需递增 `chunking_version` 重建；非技术人员无法在网页直接上传对比 | 教务处需每周高频自助发动态通知时，在 `governance/` 上补轻量审批 UI |
| **6. 精排服务**（`ADR-006`、`009`、`013`） | 百炼 `qwen3.7-text-rerank` API（5m 主备冷却 + RRF 降级）+ `0.75/0.30` 门控 | 零本地 GPU/内存，支持教务 `instruct`；35 题 `Recall@1` 达 `1.0000` | 公网往返 ~323ms 延迟 + Token 成本；换备选或退回 RRF 时需校准/绕过静态分数线 | `0.75/0.30` 在切备选模型时误杀正常题；或需全内网断网部署时替换本地重排节点 |
| **7. 生成核验**（`ADR-008`、`016`） | `spanIds` 服务端回填 + `0.08ms` 五项程序核验 + 1 次重写 + `SCOPE` Fail-Safe | 消灭手抄漏字与虚假条款号/年级污染（38 题 0 捏造；Q14 首过 `1/3 → 3/3`、重写 `2 → 0`） | 纯代码挡不住“引文全对但适用前提外推错”的逻辑幻觉；单段限 4096 字符 | 阶段二适用性 Prompt 已实测 `NO-GO`，生产保持阶段一；须待反事实用例满足“错误肯定/否定归零、明确可答项无误拒，且引用核验与生成预算可接受”再评估；需跨多条推算时挂低频异步 NLI 二审 |
| **8. 契约展示**（`ADR-012`） | 前后端 `v3` 精确字段校验 + `V26` 审计隔离 + `GET` 实时复核撤回 | 零静默契约漂移；Token 防重计；后台撤稿前端立刻 `409` 收回 | 前后端发版强耦合；轮询 `GET /{taskId}` 每次都要调 `OriginalReader` 核库 | 接多端独立演进时升 `schemaVersion=4`；读库高并发时加批量核查或版本水印短缓存 |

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
2. **中游不挡，成本和串台暴增**：没有 `0.75/0.30` 和冲突检测，库外题和打架条款全进 Prompt，废 Token 又逼着 AI 瞎猜年级。
3. **下游不核验，最后破防**：条文都找对了，模型仍可能张冠李戴条款号或混入异年级数字；`spanIds` + `0.08ms` 程序核验压出 0 捏造。

<details>
<summary>展开：口语示范</summary>

“因为这三道防线是串联放大的。**上游切错，神仙难救**——定长滑窗把末尾的‘但作弊除外’切丢了（我们实测完整率直接掉成 `0.0000`），后面重排和核验再强，大模型也只能对着半句话给出错误肯定。**中游不挡，成本和误导暴增**——没有 `0.75/0.30` 门控和 `0.90/0.75/0.20` 冲突检测，库外问题和没报年级的打架条文全塞进 Prompt，既烧钱又诱导模型乱选年级。**下游不核验，最后一步破防**——就算 8 条父条款全对，大模型还是有概率编造条款号或写出异年级字样。三环接力，才把真实评测的捏造引用和跨年级泄露压成 0。”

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

#### L2 施压：怎么避免调参（比如 `0.45 → 0.30`、加 `spanIds`）变成玄学？如果当前连不上公网大模型也起不了真实 PG16，你怎么证明没把代码改崩？

**考点**：Engineering Ledger + Baseline-First + 诚实分级验证（五种正交 JUnit 标签和默认离线门禁；绝不拿 H2 冒充真 PG16，绝不把 `-Ptest-all` 或旧未分层 `knowledge` 全量 2,079 项说成离线全过）。

**答题骨架**：
1. **调参规矩**：`docs/engineering-ledger/` 要求 Baseline-First——先冻结老基线跑同库/同分数回放，写入 ADR（已到 `ADR-017`）和三件套证据（`metrics.json / cases.json / report.md`）。比如 `0.45 → 0.30` 就是拿 15+10 题冻结分数看到 Q24 `0.3234` 被误删才拍板的。
2. **在线项与边界的诚实态度**：只有真正没跑过的在线/实库项才标 `PENDING_ONLINE_EVAL`；`ADR-016` 的 `spanIds` 回填和阶段二适用性实验已经用真实 DashScope + 一次性 PG16.15 跑完，状态是 `REAL_PG16 + REAL_ONLINE_API`，不能再写成离线待办。
3. **默认离线门禁能验证的范围**：`ADR-017`（`23eef008`）用五种正交 JUnit 标签（`tempdb | online | external-asset | manual-host | windows-only`）加 Maven Profile（`!test` 激活）配置 Surefire 默认排除，把 `mvn -B -pl knowledge -am test` 从旧的 2,079 项未分层红灯（混含离线与外部环境用例：29 失败、344 错误、16 跳过）恢复成当时 `42 + 1,711`、随 `1393d202` 增补后当前 `agent-runtime 42 + knowledge 1,712 = 1,754` 项全绿（0 失败/错误/跳过），覆盖状态机 CAS、死线中断、合同和核验器；CI（`2fc19737`）依次跑 `verify_core_regression.py`（25 类 / 346 项 / 21 条固定要求）、`verify_offline_gate.py`，以及独立的前端 `node --test tests/*.test.mjs`（本机实测 `231/231`）、双入口构建与 `verify_replay_css.py`（`6,685` 字节回放 CSS 与共享 `index-*.css` 校验）。

<details>
<summary>展开：口语示范</summary>

“我们有一套硬规矩叫工程账本（`docs/engineering-ledger/`）加 Baseline-First：凡是动检索、门控、状态机、Schema，必须先冻结老基线做同条件对照，记进 ADR 和三件套证据。像把逐条门槛从 `0.45` 调回 `0.30`，就是拿 15 题校准加 10 题独立集的同一批冻结分数回放，清楚看到 Q24 一条 `0.3234` 的重修流程条款被误杀才调的。

如果当前没有公网 API 和真实 PG16，第一原则是**诚实标注边界**，只有真的没跑过的项才标 `PENDING_ONLINE_EVAL`；像 `ADR-016` 已经用真实百炼和一次性 PG16 跑完配对实测，就不能再写成离线待办。第二，用 `ADR-017` 的默认离线门禁证明没退化：五种正交标签加 `!test` 激活的 Maven Profile 让 Surefire 把实库、在线、外置资产、人工宿主和 Windows 专属测试从默认发现里排除，`mvn -B -pl knowledge -am test` 从当年 `23eef008` 恢复时的 `42 + 1,711` 到增补 `1393d202` 后，当前稳定跑 `agent-runtime 42 + knowledge 1,712 = 1,754` 项，0 失败、0 错误、0 跳过；CI 还会用 `verify_core_regression.py` 核对 25 类 346 项和 21 条固定要求，用 `verify_offline_gate.py` 防止空跑假绿，再单独跑前端 `node --test tests/*.test.mjs`（本机实测 `231/231`）、双入口构建并交给 `verify_replay_css.py` 校验 `6,685` 字节回放 CSS 与共享 `index-*.css`。绝不把 `-Ptest-all` 或旧 `knowledge` 未分层全量 2,079 项说成离线全过。”

</details>

**扣分雷区**：吹说“`-Ptest-all` 或旧 `knowledge` 未分层全量 2,079 项在离线跑全过”；拿 H2 内存库通过冒充真 PG16 的向量检索和并发行为验证。

#### L3 拷打：现在围绕“单校、单人运维、单库 PG16”做了很多减法。如果推广到全省 50 所高校（切片涨 100 倍到 50 万条、并发涨 100 倍），怎么平滑拆开？哪些底线不能丢？

**考点**：结合各 ADR 的重构触发条件，分三阶段演进；守住合规不变量。

**答题骨架**：
1. **阶段一（拆存储与计算扩实例）**：任务库和知识库物理拆分；知识库加只读从库 + 知识版本水印短缓存砍掉轮询读压力；计算节点无状态扩容，用 MQ 接管 `QUEUED` 派发，但**保留短事务 A/B + 取消栅栏**。
2. **阶段二（多租户与检索引擎拆分）**：知识表加学校 `tenant_id` 做强制分区键并建局部 HNSW；词法切片过 10 万且 P95 超 80ms 时把 BM25 切到独立 ES；向量按需迁出。
3. **阶段三（治理与可观测升级）**：给 50 所学校教务处补上 `governance/` 网页审批工作台；审计表按月分区并接入 Micrometer + Prometheus + OTel。
4. **死活不丢的三条底线**：严格版本化合同（升级 `schemaVersion`）、`0.75/0.30` 门控与跨校/跨年级硬隔离、不依赖 AI 的 `DeterministicCitationVerifier + Fail-Safe`。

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

1. **60 秒版本 B** 能不能不卡壳顺下来？
2. **3 组最核心的区分**：`version` vs `snapshot_version`、`TaskStatus` vs `AgentRunState`、`0.75/0.30` vs `0.90/0.75/0.20`，能不能各用一句话答出来？
3. **6 个最常被问的数字**：`8/24` 信号量、`110s` 死线 / `120s` 租约 / `15s` 巡检、`450` 字护但书、`0.75/0.30`、`0.90/0.75/0.20`、`0.08ms` 核验。
4. **3 个诚实边界**：能不能主动说清“`ADR-016` 阶段一已真实在线实测，阶段二适用性 Prompt 判 `NO-GO` 只留诊断”“9 个适用性变体复用冻结检索，逐变体新鲜检索、多轮 `RE_RETRIEVE` 和真实 HTTP 并发尾延迟仍待补”“程序核验管词面和年级、不管逻辑前提外推，H2 也不能替代真 PG16 的向量/并发验证”？
5. **1 个选型代价**：能挑任意一个设计（比如 PG 当队列、前端精确数键、跨机取消不立刻断网），讲清“换了什么收益、付了什么代价、以后什么时候重构”。
