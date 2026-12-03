# 预算内跨章补充检索与 Token 受限证据打包实证

2026-12-03，Milestone 4（P1-B），Java 21、Spring Boot、H2 2.3（PostgreSQL 兼容模式）与专用一次性 PostgreSQL 16（`pgvector/pgvector:0.8.6-pg16-bookworm`）。PR 4 残余的跨章 Top-8 挤占（X05/X07）与长条款 Prompt 膨胀（Layer B Wall P95=25,589.75 ms）需要一个不改公共契约、不加 LLM 规划调用、不新增 DDL 的收口方案。本包验证：确定性子问分解 + 预算保护补充检索能否把遗漏子问补回，以及 span 级分层打包能否在保留但书原文的前提下压低 Prompt 长度。

## 测试身份（Restated Source Identity）

| 项 | 值 |
| --- | --- |
| `base_commit` | `ec52467dc40f8c7ca58e12bbe878959c66ccf539` |
| `tracked_knowledge_diff_sha256` | `21199f47ea98b33d776a45a5ade32e16f9b399d879c9b5cd3db42c6e332a9968` |
| `SubquestionRetrievalPlanner.java` | `3acb5e93a81810e3fa76059da600cf6bd6a7ceabe9463f12deabe8c5b105af96` |
| `EvidenceContextPacker.java` | `62fad8cbfb82f2b5edd0280d115cb7f478fa841170d616a166d3615c8d89bcca` |
| `RuleAgentBudgetedRetrievalAndPackingTest.java` | `597fd1e3d8eacc10e05366b85f39d3a54fb427707c52441a01b8326181667fda` |

**基线口径**：唯一 measured baseline 是同一确定性夹具、同一检索器、同一 10 例问题集下 `supplementary=false, packing=false` vs `supplementary=true, maxSup=2, packing=true, maxPackedEvidenceChars=2200` 的同 harness 消融。语料为 24+ 条真实手册风格的跨章条款。它不是真实 1,281 切片库，也不是在线模型基线；所有未调用公网供应商的项均标 `PENDING_ONLINE_EVAL`。

| 验证组件 | 实测观测结果 |
| --- | --- |
| 跨章覆盖（10 例消融，独立 ground-truth） | 跨章 `all_hit_at_8`：`0.0000`（0/5）→ `1.0000`（5/5：`X05`、`X07`、`X08`、`X10`、`X12`）。该指标由夹具目标条款集合独立判定，不是规划器自报。 |
| 规划器自报覆盖 | `baseline_subq_coverage=0.6875`（11/16）→ `planner_subq_coverage=1.0000`（16/16，来自 `uncovered_subquestions_after`）；`uncovered_subquestions_after` 合计 `5 → 0`。 |
| Prompt 与 Token（10 例消融） | `total_prompt_chars=48,260 → 35,656`（`-26.12%`）；`total_prompt_tokens=32,173 → 23,770`（`-26.12%`）；含补检索 embedding+rerank 的 `total_grand_tokens=34,714 → 26,954`（`-22.35%`）。 |
| 长条款打包（L01–L03） | 三例 `prompt_chars` 分别 `7,666→4,542`、`7,692→4,568`、`7,710→4,551`；`dropped_spans=52/51/51`；打包器自报但书分类计数分别为 `10/10/11`。 |
| 实际发布 `Evidence` 偏移核验（全 10 例） | 候选 `verified_published_evidence_offsets=72/72`（基线 `69/69`）：每条发布 `Evidence` 均来自真实管线 `DeterministicCitationVerifier.verifyWithSpans(..., packed.spans(), ...)`，并与 `originalPassage.content().substring(start, end)` 在 UTF-16 下逐字相等。 |
| 独立 ground-truth 夹具但书检查 | 候选 `fixture_proviso_checks=40/40`（`1.0000`）：`X05 3/3`、`X07 7/7`、`X08 4/4`、`X10 2/2`、`X12 2/2`、`L01 6/6`、`L02 6/6`、`L03 6/6`、`S01 3/3`、`S02 1/1`。 |
| 打包器自报分类计数 | `packer_preserved_proviso_spans=97`，是 10 次候选运行 `auditDetail.preserved_proviso_span_count` 之和。它只表示打包器的分类结果，**不是**逐条偏移核验，不能写成「97/97 逐条偏移核验」。 |
| 单问题保证（`decompose <= 1` 子问） | `supplementary_queries_count=0`、`single_question_extra_calls=0`：当 `SubquestionRetrievalPlanner.decompose(...)` 拆得 `<= 1` 个子问时（不含句中带 `？ ? ； ; \n` 触发拆分的复合/多句输入），补充检索触发 `0` 次额外调用。 |
| 单问题保证（普通长度） | `decompose <= 1` 且 `raw_evidence_chars <= maxPackedEvidenceChars`（默认 `3,600`，基准 `2,200`）时打包严格 no-op：`packing_applied=false`、`dropped_span_count=0`、Prompt 与 span map 字节一致，`S01`/`S02` 的 claims 文本与基线逐字一致，`single_question_regression=0`。 |
| 单问题保证（超长） | `L01`–`L03` 与 `RuleAgentTraceInspectCliTest` 超过预算时，打包**有意**裁剪低相关填充 span，同时保留 Tier 1 开头/适用范围、Tier 2 全部但书与多条目（含无编号补述句）冒号列举、Tier 3 高查询相关 span；核验器只对模型实际看到的同一份 `packed.spans()` 校验。回放打包前旧响应并引用被裁剪填充 span，会按设计拒绝为 `UNKNOWN_SPAN_ID`。 |
| 契约上限 | `max_top_k_observed=8`；24 个主+补候选合并后 `top_k_candidates.size()==8`，主检索第 1 名保序。 |
| 预算守卫（粗粒度） | 额度 `2 < 预留 3` → `INSUFFICIENT_CALL_BUDGET`、`sup_queries=0`、`budget.rejected=0`、主对话 `RESOLVED`；截止 `3,000 ms < 预留 15,000 ms` → `INSUFFICIENT_DEADLINE_BUDGET`、`sup_queries=0`、主对话 `RESOLVED`。 |
| 原子额度作用域（复审 #1） | 额度 `5`、主检索耗 `2` 后，补检索作用域 `enterSupplementaryScope(minRemainingAfterAcquire=1, maxCallsInScope=2)` 内第 3 次外发被拒：`consumed=5`、`remaining=0`、`rejected=1`、`supplementary_queries=1`、`supplementary_degraded=true`，chat 仍成功调用 `1` 次并 `RESOLVED`。 |
| 子截止窗口（复审 #1 + 终审） | 外层 `16,000 ms`、配置 embedding/rerank 超时 `20,000 ms` 时，`capWindow(...)` 经由 `DashScopeHttpTransport` / `limit()` 将供应商 HTTP 与退避超时压到 `<=1,500 ms`；`SubBudgetExceededException`（含 `DashScopeHttpRulePassageReranker` 路径）统一置 `TIMEOUT` 与 `timeout_rejected=true`，外层 `AgentRunContext.isStopRequested()==false`，chat 调用 `1` 次并 `RESOLVED`。注意 `capWindow()` 不约束 PG 连接获取或 SQL 执行，两者由外层整轮截止与 Hikari/JDBC 超时兜底。 |
| 跨批次版本冲突（复审 #2） | 补检索新增的异版本同条款只落在合并 Top-8 第 `7`、`8` 席（0-based `6`、`7`，超出 `RuleVersionConflictDetector` 默认 top-5 窗口）时仍回 `WAITING_USER`，`chat_calls=0`，澄清 `conditionId=cohort`。 |
| 多条目冒号列举（复审 #3 + 1-span 前瞻） | `EvidenceContextPacker` 对 `有下列情形之一…：` 后所有连续枚举/分号续行条目以及下一句仍为编号条目间的无编号补述句整体保护；预算 `1` 字符下 `（一）…（二）；` 中间补述句与 `（三）…` 全部保留。 |
| 供应商超时归因（复审 #3 + 终审） | `PgHybridRuleRetriever` 与 `DashScopeHttpRulePassageReranker` 对 HTTP 超时与 `SubBudgetExceededException` 均保留 `"TIMEOUT"`；管线据此置 `timeout_rejected=true` 并停止后续补检索。未在本轮新增独立 PG16 故障注入。 |
| 打包单元契约 | `HybridOnlineRuleAgentPipelineTest#evidencePackingPreservesOriginalExceptionsAndOffsetsAcrossGaps`：`raw=1,629 → packed=589`，`dropped_span_count=65`，`preserved_proviso_span_count=1`，`estimated_prompt_tokens_saved=693`，`proviso_budget_overflow=false`。 |
| 紧预算但书 + 冒号续行 | 800 字符预算下 `S1` + `S14` + `S15` 全部逐字通过真实核验器，`Evidence` 为互不相邻的独立条目；省略标记独立成行且不携带引用标签。 |
| 补检索失败降级 | `supplementary_degraded=true`、`sup_added=0`、`degradation_reason` 含 `SUPPLEMENTARY_` 与 `RetrieverUnavailableException`，主答案仍 `RESOLVED` 且 claims 非空。 |
| 装配与环境属性 | Spring `RuleAgentOnlineHttpConfiguration` 正确解析 4 个 `zhku.rule-agent.online.*` 属性；关闭组实测 `supplementary_queries_count=0`、`packing_applied=false`，任务仍 `RESOLVED`。 |
| 离线门禁与核心回归 | 定向 6 类 **53/53**（预算/打包 6、混合管线 20、截止 6、P1-A 额度 5、Trace CLI 8、装配 8）；`RuleAgentApplicabilityExperimentTest` 4 个离线用例运行、2 个在线用例按 `@EnabledIfSystemProperty` 跳过（该组合计 59 项、实际运行 57 项、0 失败/错误）；clean 后默认门禁 agent-runtime **5 suites / 42** + knowledge **227 suites / 1,759** = **1,801**，0 失败/错误/跳过（`passed=true`，`ADR_017_DEFAULT_OFFLINE_GATE`）；核心回归 **348 项 / 21 条**通过（`passed=true`）。 |
| PG16 `--preset core`（`REAL_PG16`） | **4/4 类 25/25**，`cleanupConfirmed=true`：`KnowledgeSchemaTest` 1/`18,016 ms`、`RetrievalSchemaTest` 1/`17,845 ms`、`RuleAgentTaskReliabilityTempDbTest` 19/`22,254 ms`、`RuleHybridRetrievalTempDbTest` 4/`18,076 ms`；`V1`–`V29` 全量迁移通过，`V30` 不存在，`schemaVersion=3` 不变。 |

## 改动清单（7 个修改 + 2 个新增生产文件；3 个测试文件）

生产文件（修改 7）：
`HybridOnlinePipelineConfig.java`、`RuleAgentOnlineHttpConfiguration.java`、`RuleAgentRunDeadline.java`、`HybridOnlineRuleAgentPipeline.java`、`RuleAgentProviderCallBudget.java`、`PgHybridRuleRetriever.java`、`DashScopeHttpRulePassageReranker.java`。

生产文件（新增 2）：
`SubquestionRetrievalPlanner.java`、`EvidenceContextPacker.java`。

测试文件：
`RuleAgentBudgetedRetrievalAndPackingTest.java`（新增，6 例）、`HybridOnlineRuleAgentPipelineTest.java`（+4：跨章合并保序、7/8 席版本冲突、补检索额度作用域与子窗口、冒号多条目保护）、`RuleAgentTraceInspectCliTest.java`（改为断言实际打包后的 Prompt）。

## 复审与终审加固（Findings #1、#2、#3、#5）

- **原子调用额度预留**：`enterSupplementaryScope(minRemainingAfterAcquire=1, maxCallsInScope=2)` 在同一 CAS 作用域内把补检索最多消耗限制为 2 次，并保证始终留下 1 次给最终生成。补检索的重试、并发或异常路径都无法再吃掉最后一次 chat 调用。
- **子截止窗口与 Rerank 超时映射**：`RuleAgentRunDeadline.capWindow(...)` 为补检索安装独立子截止点，`DashScopeHttpTransport` / `limit()` 取整轮余量、子窗口余量与配置超时的最小值；子窗口耗尽抛 `SubBudgetExceededException` 不取消外层 `AgentRunContext`，embedding 与 `DashScopeHttpRulePassageReranker` 均映射 `"TIMEOUT"` 并置 `timeout_rejected=true`（PG 连接/SQL 仍受外层截止与 Hikari/JDBC 超时兜底）。
- **跨批次版本冲突合并**：每条过滤后的补充批次单独检测异版本，再并入最终 `VersionConflict` 列表；只要合并 Top-8 中仍有 `>=2` 个冲突版本存活（包括第 7、8 席），就回到 cohort 澄清，避免静默绕过。
- **多条目冒号列举 1-span 前瞻保护**：`EvidenceContextPacker` 对 `有下列情形之一的除外：` 后连续枚举、分号续行以及「下一句仍为编号条目」间的无编号补述句整体保护，即使后续条目或中间补述句不含但书关键词。
- **超时归因保真**：`PgHybridRuleRetriever` 与 `DashScopeHttpRulePassageReranker` 对 HTTP 与子预算超时均保留 `"TIMEOUT"`，管线传播 `timeout_rejected=true` 并停止后续补检索。

## 基准口径（四类测量必须分开引用）

1. **独立 ground-truth 检索检查**：`cross_chapter_all_hit_at_8` `0.0000`（0/5）→ `1.0000`（5/5），按夹具目标条款集合判定；
2. **规划器自报覆盖**：`baseline_subq_coverage=0.6875`（11/16）→ `planner_subq_coverage=1.0000`（16/16，来自 `uncovered_subquestions_after`）；
3. **实际发布 `Evidence` 的 UTF-16 偏移核验**：候选 `72/72`、基线 `69/69`，逐条来自真实管线 `DeterministicCitationVerifier.verifyWithSpans(..., packed.spans(), ...)`，并与源文 `substring(start, end)` 逐字比对；
4. **独立 ground-truth 夹具但书字符串检查**：候选 `40/40`，逐例见上表。

另有打包器自报分类计数 `97`，只是 `auditDetail.preserved_proviso_span_count` 的聚合，绝不能与上述任何一类偏移核验混写。

## 组件净收益拆解

- **补充检索的净收益**：5 个跨章用例从 0/5 全命中升到 5/5，全 10 例子问覆盖从 11/16 升到 16/16；代价是 X05/X10/X12 三例 Prompt 各增加 1–19 字符，但整体因干扰条款被排除，`prompt_tokens` 仍净降 26.12%。
- **证据打包的净收益**：3 个长条款用例字符数下降约 41%，52/51/51 个非关键 span 被丢弃；独立夹具但书检查 40/40 全保留，发布 Evidence 偏移 72/72 通过。X07/X08 同时受益于补检索换入更短条款与打包，字符数降至 4,521/4,232。
- **`grand_tokens` 的净收益**：补充检索本身要付 embedding+rerank Token，因此降幅从 26.12% 收窄到 22.35%；即使用最保守口径，总成本仍显著低于基线。
- **延迟口径（必须按此引用）**：`simulated_gen_p95_ms=2,077 → 1,292`（`-37.80%`）来自本地确定性 harness 模型 `150 + prompt_chars / 4`，只说明「Prompt 变短 → prefill 变短」的方向性，**不是真实在线 DashScope LLM 延迟**。真实 P95/P99 一律 `PENDING_ONLINE_EVAL`。

## 加固的不变量

- **契约零变更**：`schemaVersion=3`、`RuleAgentContract.DEFAULT_BUDGET.maxEvidenceFragments=8`、`topK` 构造期 `1..8` 校验均未放宽；合并实现显式 `min(8, topK)`。
- **补检索不挤占生成**：粗粒度 `remainingMillis()<15,000` 或共享额度剩余 `<3` 时直接跳过；进入后还有原子作用域预留 1 次与子截止窗口兜底，主生成始终保有至少一次调用与 15 秒。
- **补检索只做增量、不打乱主序**：先保护主检索第 1 名与已覆盖子问的最佳证据，再为未覆盖子问预留名额；补充未带来新条款时原样返回主检索。
- **版本冲突不被补检索绕过**：跨批次冲突并入最终列表，第 7、8 席也触发澄清。
- **打包只删不改**：span 的 ID、段落标签与 UTF-16 区间完全沿用 `PassageSpanIndexer` 的结果；省略标记独立成行、不带引用标签，避免被模型当作原文。
- **但书优先于预算**：强制层（开头/适用范围 + 但书 + 冒号续行）超过预算时置 `proviso_budget_overflow=true` 并保留强制层，宁可控预算也不截断限制条件。

## 未验证边界（诚实声明）

- **确定性夹具 vs 真实全量手册**：基准使用 24+ 条手册风格夹具与内存检索器，只验证分解、合并、打包的确定性契约；未在 1,281 切片真实库与真实在线模型上评测，跨章召回率与答案正确率不得由本包推断，标 `PENDING_ONLINE_EVAL`。
- **模拟延迟 vs 在线延迟**：`simulated_gen_p95_ms` 是本地公式 `150 + prompt_chars/4`，不含网络 RTT、TLS、供应商排队、限流与真实解码；不得作为线上延迟承诺。
- **覆盖率口径**：`all_hit_at_8` 与 `subquestion_coverage` 分别来自独立夹具目标集合与规划器自报字段，不是人工标注的完整答案正确性；未覆盖真实问法中的隐含跨章引用。
- **被取消路径的终止行为与 Token 下界（诚实边界）**：若一次运行在 `PgHybridRuleRetriever` 内部被外部取消或触及外层硬截止（`CancellationException`）——嵌入已完成但重排尚未返回——该方法不会返回 `TimedRetrievalResult`，管线会继续向上抛出 `CancellationException` 并按 `STOPPED`（`CANCELLED` 或 `RUN_TIMEOUT`）终止整轮任务，不再继续主生成；同时这次被取消调用的部分 embedding token 用量不会记入 `calls[]` / `grand_total_tokens`，故取消路径的 Token 统计只是下界。
- **子窗口边界（HTTP vs PG JDBC/Hikari）**：`capWindow()` 通过 `DashScopeHttpTransport` / `RuleAgentRunDeadline.limit()` 约束供应商 HTTP 传输与退避超时，但不约束 PostgreSQL 连接借用与 SQL 执行本身耗时；PG 路仍由外层整轮截止与 Hikari/JDBC 超时兜底。
- **旧响应回放边界**：超长单问题打包后，若回放打包前的旧响应并引用已被裁剪的填充 span，核验器会按设计拒绝为 `UNKNOWN_SPAN_ID`；这是引用安全的正向约束，不是兼容性回归。
- **PG16 范围**：`--preset core` 只证明 `V1`–`V29` 迁移、Schema 与既有任务可靠性/混合检索仍通过，没有在 PG16 上重跑 P1-B 基准，也没有调用真实模型。
- **未覆盖规模**：未做高并发、长稳压测、多实例 active-active；`max-supplementary-queries` 当前默认 2，更大值未评估。
- 未做长时间混沌压测，未在远端 GitHub Actions Runner 复跑。

## 复现

```bash
# 1. P1-B 定向 6 类套件（实测 53/53；适用性实验 4 离线运行 / 2 在线跳过，组合计 59 项、运行 57 项）
mvn -B -pl knowledge -am -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=RuleAgentBudgetedRetrievalAndPackingTest,HybridOnlineRuleAgentPipelineTest,RuleAgentRunDeadlineTest,RuleAgentProviderBudgetAndTailLatencyTest,RuleAgentTraceInspectCliTest,PersistentStudentTaskConfigurationTest,RuleAgentApplicabilityExperimentTest test

# 2. 默认离线门禁与核心回归（clean 后实测 42 + 1,759 = 1,801）
mvn -B -pl knowledge,agent-runtime -am clean test
PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/verify_offline_gate.py \
  --agent-runtime-reports agent-runtime/target/surefire-reports \
  --knowledge-reports knowledge/target/surefire-reports \
  --min-agent-runtime 42 --min-knowledge 1759 --summary target/offline-gate-summary.json
PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/verify_core_regression.py \
  --reports knowledge/target/surefire-reports --summary target/core-regression-summary.json

# 3. 真实 PG16 一次性临时库（实测 4/4 类 25/25）
PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/run_tempdb_suite.py \
  --preset core --summary target/tempdb-adr022-core-summary.json
```

本包不含任何密钥、口令或隐私数据；全部离线项使用确定性夹具，PG16 使用一次性临时库并确认清理。
