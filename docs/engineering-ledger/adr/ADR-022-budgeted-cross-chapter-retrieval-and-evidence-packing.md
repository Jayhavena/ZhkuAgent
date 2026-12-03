# ADR-022 预算内跨章补充检索与 Token 受限证据打包

## 1. Context & Constraints

- **业务目标**：补齐 Milestone 4 的 P1-B。PR 4 全量手册压测暴露两类残余缺陷：
  1. **跨章 Top-8 挤占（X05/X07）**：复合问题包含多个子问时，宽泛主检索的 Top-8 会被高相似度干扰条款占满，第二、第三子问对应的条款被挤出窗口，`all_hit_at_8=0/5`；仅靠放宽窗口无法保证「每个子问都有一条可引用原文」。
  2. **长条款但书被截断（Layer B Wall P95=25,589.75 ms）**：长条款整段证据可使 Prompt 超过 7,600 字符，显著抬高 prefill 长度与生成尾延迟；而按字符盲截会切掉尾部「但书 / 除外 / 不得」等限制条件，直接改变适用结论。
- **问题证据**：同一确定性离线夹具上的 10 例基线/候选消融（`RuleAgentBudgetedRetrievalAndPackingTest#baselineVsCandidateCrossChapterAndPackingBenchmark`，24+ 条真实手册风格跨章条款）：
  - **独立 ground-truth 检索检查**：跨章 `cross_chapter_all_hit_at_8` 从 `0.0000`（0/5）升到 `1.0000`（5/5：`X05`、`X07`、`X08`、`X10`、`X12`）；
  - **规划器自报覆盖**：`baseline_subq_coverage=0.6875`（11/16）→ `planner_subq_coverage=1.0000`（16/16，来自 `uncovered_subquestions_after`）；
  - **Prompt 与 Token**：Prompt 字符从 `48,260` 降到 `35,656`（`-26.12%`），总 Token（含补检索的向量与重排 Token）从 `34,714` 降到 `26,954`（`-22.35%`）。
- **硬约束**：
  - **公共契约不变**：`schemaVersion=3`、`RuleAgentContract.DEFAULT_BUDGET.maxEvidenceFragments=8` 与既有 `ResultEnvelope` / `Evidence` 记录类型均不改；
  - **`topK` 严格封顶 8**：`HybridOnlinePipelineConfig` 构造期即校验 `1..8`，任何补充合并结果都不得超过 `min(8, topK)`；不得用「放宽证据上限」换取覆盖率；
  - **零 Flyway DDL**：不新增 `V30`，`V1`–`V29` 完全不动，新增审计字段只写入既有 `task_audit_events.detail_json`；
  - **不增加 LLM 规划调用**：分解、覆盖判定与打包必须确定性、零额外模型调用，否则单轮预算与尾延迟继续恶化；
  - **单问题与无补检索范围精确声明**：
    - **所有按确定性规划器拆得 `<= 1` 个子问的查询**（`SubquestionRetrievalPlanner.decompose(...)` 产出的子问数 `<= 1`，不含因句中 `？ ? ； ; \n` 分隔符被拆出 `>= 2` 片段的输入）：补充检索触发 `0` 次额外调用（`supplementary_queries_count == 0`）；若单一条目内部夹带分隔符并被拆成多片段，会按规划器规则视为多子问，因此本保证严格绑定 `decompose(...) <= 1` 这一可判定边界；
    - **普通长度单子问查询**（`decompose <= 1` 且 `raw_evidence_chars <= maxPackedEvidenceChars`；默认 `3,600` 字符，基准配置 `2,200` 字符，由 `S01`/`S02` 验证）：打包是严格 no-op（`packing_applied == false`、`dropped_span_count == 0`、Prompt 与 span map 字节一致、`single_question_regression == 0`）；
    - **超长单子问查询**（超过 `maxPackedEvidenceChars`，如 `L01`–`L03` 与 `RuleAgentTraceInspectCliTest`）：打包会**有意**裁剪低相关填充 span，但保留 Tier 1 开头/适用范围、Tier 2 全部但书与多条目（含跨无编号续句的）冒号列举、Tier 3 高查询相关 span；`DeterministicCitationVerifier` 只对模型实际看到的同一份 `packed.spans()` 做核验。若回放打包前的旧响应并引用已裁剪的填充 span，会按设计被拒绝为 `UNKNOWN_SPAN_ID`。
  - **原文可核验**：打包只能丢弃整段 span，不能改写、拼接或摘要；所有保留 span 的 UTF-16 `[startInclusive, endExclusive)` 必须与源文逐字匹配。诚实口径必须拆开：独立夹具但书检查 `40/40`、实际发布 `Evidence` 偏移核验 `72/72`（基线 `69/69`）、打包器自报分类计数 `97`（不得表述为「97/97 逐条偏移核验」）；
  - **离线门禁零公网**：默认测试只用确定性夹具与 H2 / 一次性 PG16，不读取真实 `DASHSCOPE_API_KEY`，在线质量标 `PENDING_ONLINE_EVAL`。

## 2. Options Considered

| 候选方案 | 覆盖率与正确性 | 资源、延迟与契约影响 | 运维复杂度与可逆性 |
| --- | --- | --- | --- |
| **方案 A（弃选）**：盲目放大 `topK > 8`，或放宽 `RuleAgentContract.DEFAULT_BUDGET.maxEvidenceFragments=8` | 窗口变大可能多容纳一条干扰条款，但高相似度噪声会同步增加；无法保证「每个子问各有一条」；违反公共契约 | 直接破坏 `schemaVersion=3` 的证据上限语义，前端与引用核验的上限假设失效；Prompt 反而更长 | 低实现成本、高契约成本；回退需同步改契约与所有消费方 |
| **方案 B（弃选）**：LLM 子问拆解 + 生成前文本摘要 | 拆解质量依赖模型且不可复现；摘要属改写，会破坏逐字引用与但书原文 | 每轮多一次规划调用与一次摘要调用，放大 Token、P95 与 429 风险；离线门禁无法覆盖 | 高：新增调用点、Prompt 版本与评测集；失败模式不可确定性复现 |
| **方案 C（选型）**：确定性子问分解（`decompose <= 1` 不补查）+ 原子额度作用域与 HTTP 子截止窗口内的按需补充检索（最多 2 条查询，`enterSupplementaryScope(minRemainingAfterAcquire=1, maxCallsInScope=2)` + `capWindow(...)`，配额保护合并保序且 `<= topK`）+ 跨批次版本冲突合并 + span 级 Token 受限证据打包（Tier 1 开头/适用范围 → Tier 2 强制但书、多条目及无编号续句冒号列举 → Tier 3 查询相关 → Tier 4 填充） | 分解、覆盖与合并全部确定性；独立 ground-truth 跨章 `all_hit 0/5→5/5`、规划器覆盖 `0.6875→1.0000`；打包只删整 span，独立夹具但书 `40/40` 逐字保留、发布 `Evidence` 偏移 `72/72` 通过 | 补充检索最多 2 次（向量+重排），由原子额度作用域预留 1 次生成调用，并由子截止窗口限制传输/重排 HTTP 与退避超时（PG 连接/SQL 仍由外层截止与 Hikari/JDBC 超时兜底）；打包为纯 CPU 线性扫描；无新 DDL、无新契约 | 低：4 个配置项均可一键关闭回退；新增两个包级类，无迁移；子截止超时只降级不取消外层 `AgentRunContext` |
| **方案 D（弃选）**：维持 PR 4 现状（不做补充检索、不做打包） | 单问题可用，但跨章复合问题 `all_hit_at_8=0/5`，长条款 Prompt 达 7,600+ 字符 | 零新增代码，但尾延迟与覆盖率缺陷保留 | 零成本、零收益；已由方案 C 的同 harness 基线量化 |

## 3. Decision

采用 **方案 C**：在既有在线混合管线内增加「确定性分解 → 预算守卫 → 配额保护合并 → span 级分层打包」四段，全部在单轮预算与公共契约内完成；终审修复进一步补齐原子调用额度作用域、HTTP 子截止窗口与 `DashScopeHttpRulePassageReranker` `SubBudgetExceededException→TIMEOUT` 映射、跨批次版本冲突合并、以及含无编号补述句的多条目冒号列举前瞻保护。

### 3.1 改动清单（7 个修改 + 2 个新增生产文件；3 个测试文件）

- **生产文件（修改 7）**：
  1. [`HybridOnlinePipelineConfig.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlinePipelineConfig.java)
  2. [`RuleAgentOnlineHttpConfiguration.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/web/RuleAgentOnlineHttpConfiguration.java)
  3. [`RuleAgentRunDeadline.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentRunDeadline.java)
  4. [`HybridOnlineRuleAgentPipeline.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java)
  5. [`RuleAgentProviderCallBudget.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentProviderCallBudget.java)
  6. [`PgHybridRuleRetriever.java`](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/PgHybridRuleRetriever.java)
  7. [`DashScopeHttpRulePassageReranker.java`](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/DashScopeHttpRulePassageReranker.java)
- **生产文件（新增 2）**：
  1. [`SubquestionRetrievalPlanner.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/SubquestionRetrievalPlanner.java)
  2. [`EvidenceContextPacker.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/EvidenceContextPacker.java)
- **测试文件（新增 1 + 修改 2）**：
  1. [`RuleAgentBudgetedRetrievalAndPackingTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/RuleAgentBudgetedRetrievalAndPackingTest.java)（新增，6 个用例）
  2. [`HybridOnlineRuleAgentPipelineTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipelineTest.java)（+4：跨章合并保序、7/8 席版本冲突、补检索额度作用域与子窗口、冒号多条目保护）
  3. [`RuleAgentTraceInspectCliTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/RuleAgentTraceInspectCliTest.java)（断言改为「实际打包后 Prompt」，确认省略标记不被当作原文）

### 3.2 配置：4 个新属性，全部可一键回退

`HybridOnlinePipelineConfig` 新增 `supplementaryRetrievalEnabled`、`maxSupplementaryQueries`、`evidencePackingEnabled`、`maxPackedEvidenceChars` 四个字段，并提供 `withSupplementaryRetrieval(...)` / `withEvidencePacking(...)` 链式覆盖：

| 属性 | 默认值 | 合法范围 | 作用 |
| --- | --- | --- | --- |
| `zhku.rule-agent.online.supplementary-retrieval-enabled` | `true` | 布尔 | 补充检索总开关 |
| `zhku.rule-agent.online.max-supplementary-queries` | `2` | `0..3` | 每次执行最多补检索条数 |
| `zhku.rule-agent.online.evidence-packing-enabled` | `true` | 布尔 | 证据打包总开关 |
| `zhku.rule-agent.online.max-packed-evidence-chars` | `3600` | `600..32768` | 打包后证据字符预算 |

`topK` 构造期校验 `1..8`（`IllegalArgumentException`），`candidateLimit` 仍限定 `topK..50`；`RuleAgentOnlineHttpConfiguration` 在 `resolvePipelineConfig(Environment)` 中解析上述 4 个属性并注入，Spring 装配测试验证属性确实生效（关闭后 `supplementary_queries_count=0`、`packing_applied=false`）。

### 3.3 确定性子问分解（`SubquestionRetrievalPlanner`）

1. **切分**：按 `？ ? ； ; 换行` 切分，最多保留 4 个子问片段；字符数 `<4` 的短尾语并回邻句，避免语气词被当作独立检索意图。
2. **术语**：教务领域词表（`国家奖学金`、`缓考`、`重修`、`处分` …）+ `AcademicLexicalTokenizer.extractQueryTerms`，再做嵌套词消解（去掉被更长术语包含的短词）与同义词归一（`旷考→缺考`、`挂科→不及格`、`留校查看→留校察看` 等）。
3. **覆盖判定**：单子问直接返回「无需补检索」；多子问时，先取「区别于其他子问」的区分性术语，再要求同一段落命中全部（或至少一半且全集出现在候选集合中），避免把不同章节的词拼成一条规则。比较类问句（`分别`、`区别`、`对比`、`各自`）放宽为半数命中。
4. **补充查询构造**：非首个子问自动继承首问锚点术语（如「获奖后受处分」补上「国家奖学金」），防止补检索被泛化为无关违纪条款；已补充条件按既有中文描述追加。
5. **配额保护合并**：先保留主检索第 1 名与已覆盖子问的最佳主证据，再为未覆盖子问预留最多 2 条新条款；最终顺序保持主检索原有相对顺序，补充条款追加在后；结果严格 `min(8, topK)`。若补充未带来任何新条款，原样返回主检索，避免无意义重排。

### 3.4 预算双预留、原子额度作用域与优雅降级（`HybridOnlineRuleAgentPipeline` / `RuleAgentProviderCallBudget` / `RuleAgentRunDeadline`）

- **粗粒度快速跳过**：常量 `MIN_SUPPLEMENTARY_REMAINING_MS = 15_000`、`MIN_SUPPLEMENTARY_CALL_BUDGET = 3`。一次补检索可能消耗向量 + 重排两次调用，因此进入前至少为生成阶段保留 1 次调用与 15 秒。
- **原子额度作用域（复审修复 #1）**：真正的下限由 `RuleAgentProviderCallBudget.enterSupplementaryScope(minRemainingAfterAcquire=1, maxCallsInScope=2)` 在同一 CAS 作用域内保证。作用域内最多消耗 2 次调用，且每次扣减都要求剩余额度高于 `minRemainingAfterAcquire`，因此无论补检索重试、并发分支还是异常路径如何消耗，都必须留下 1 次给最终生成；该预留不是预先扣减，作用域关闭后恢复外层规则。
- **子截止窗口（复审修复 #1）**：补检索期间用 `RuleAgentRunDeadline.capWindow(...)` 安装子截止点；`DashScopeHttpTransport` 与 `RuleAgentRunDeadline.limit()` 取「整轮余量 / 子窗口余量 / 配置超时」的最小值，因此 20 秒 embedding / rerank 超时与退避均会被压到子窗口内。子窗口耗尽抛 `SubBudgetExceededException` 时，**不取消外层 `AgentRunContext`**，embedding 与 `DashScopeHttpRulePassageReranker` 均映射为 `"TIMEOUT"` 并置 `timeout_rejected=true`。注意 `capWindow()` 约束供应商 HTTP 传输与退避超时，而 PG 连接借用与 SQL 执行仍受外层整轮截止点与 Hikari/JDBC 超时约束（`ADR-011` 实测 PG16 查询通常 `1.2–3.7 ms`，但在池拥塞或慢 SQL 极端情形下可能耗费子窗口之外的时间）。
- **每条补检索前检查**：不足粗粒度门槛时写入 `supplementary_skipped_reason=INSUFFICIENT_DEADLINE_BUDGET` / `INSUFFICIENT_CALL_BUDGET` 并停止补检索，主生成继续。
- **补检索异常降级**：抛异常时只置 `supplementary_degraded=true`、写 `degradation_reason=SUPPLEMENTARY_*`，主证据与主答案不受影响；补检索结果 `fullyDegraded` 或 `CALL_BUDGET_EXHAUSTED` / `TIMEOUT` 时立即停止后续补检索。
- **跨批次版本冲突（复审修复 #2）**：每条补充查询的结果在过滤后单独检测同条款异版本，再与最终合并 Top-8 的冲突列表合并。只要合并结果中仍有 `>= 2` 个冲突版本存活（即使只落在第 7、8 席，超出 `RuleVersionConflictDetector` 默认 top-5 窗口），也必须回到年级澄清并禁止外发 chat，避免补充条款绕过 cohort clarification。
- **供应商超时归因（复审修复 #3 + 终审修复）**：`PgHybridRuleRetriever` 与 `DashScopeHttpRulePassageReranker` 对 HTTP 超时与 `SubBudgetExceededException` 均保留 `"TIMEOUT"` 归因，管线据此置 `timeout_rejected=true` 并停止继续补检索，不再把重排子预算超时漏记为 `IO_OR_PARSE_ERROR:SubBudgetExceededException`。
- **审计字段**：`subquestion_count`、`supplementary_retrieval_enabled`、`supplementary_retrieval_triggered`、`supplementary_queries_count`、`supplementary_queries`、`supplementary_added_passages`、`supplementary_degraded`、`uncovered_subquestions_before/after`、`packing_*` 等，全部写入既有 `detail_json`。

### 3.5 span 级分层证据打包（`EvidenceContextPacker`）

仅当原始证据字符数超过预算且开关开启时生效，按四层选择整段 span：

1. **Tier 1 强制层**：每个段落开头 span（`start==0`）与命中「适用范围 / 适用对象 / 适用年级 / 基本条件」的 span；
2. **Tier 2 但书层**：命中 `但 / 除外 / 除非 / 不适用 / 不予 / 不得 / 禁止 / 取消 / 收回 / 撤销 / 另行规定 / 有下列情形之一 / 按…处理` 等模式的 span；若但书 span 以冒号结尾，则把同段落紧随其后的枚举条目一并纳入（漏掉条目会改变限制含义）。
   - **多条目冒号列举保护（复审修复 #3 + 1-span 前瞻）**：`有下列情形之一…：`（例如 `有下列情形之一的除外：`）之后的连续 `(一)/(二)/(三)` 条目、以分号相连的续行、以及同一编号条目内部末尾为句号但下一句仍以编号开头的多句结构（通过 1-span 前瞻 `nextFollowedByEnumerated` 识别），全部视为同一限制整体，即使中间续句或后续条目自身不含但书关键词也一并保留，直到出现非枚举段落边界。
3. **Tier 3 查询相关层**：以「子问学术术语命中 ×4 + 区分性术语命中 + 查询词命中」打分，叠加段落原始排名奖励；先保证每个子问至少一条相关 span，再按分数填充；
4. **Tier 4 填充层**：剩余预算内按分数补入。

打包只删除整 span，保留 span 的 ID、段落标签与 UTF-16 区间完全不变；Prompt 组装时，被跳过的区间用独立一行 `（……已省略非关键子项……）` 标记，且该行不携带 `[P< n>-S< n>]` 引用标签，避免模型把省略标记当作原文引用。若 Tier 1+2 已超出预算，则置 `proviso_budget_overflow=true` 并保留强制层（宁可超预算也不截断但书），由上层配置调大预算处理。

### 3.6 验证落点

- [`RuleAgentBudgetedRetrievalAndPackingTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/RuleAgentBudgetedRetrievalAndPackingTest.java)（6 个用例）：
  - `baselineVsCandidateCrossChapterAndPackingBenchmark`（10 例基线/候选基准，含逐例断言、发布 Evidence 偏移核验与独立夹具但书检查）；
  - `supplementaryRetrievalRespectsCallBudgetAndDeadlineGuards`（粗粒度额度 2 < 预留 3、截止 3,000 ms < 预留 15,000 ms、原子作用域内第 3 次补检索被拒而 chat 保留 1 次、1.5 秒子窗口压住 20 秒 embedding 超时、24 候选封顶 8 且主检索第 1 名保序）；
  - `supplementaryVersionConflictAtRanksSevenAndEightTriggersClarification`（补检索异版本只落在第 7、8 席仍回 `WAITING_USER`，且 0 次 chat）；
  - `evidencePackingPreservesApplicabilityAndTrailingProvisosWithoutBreakingSpanOffsets`（800 字符紧预算下 `S1`/`S14`/`S15` 逐字通过真实核验器，`Evidence` 区间精确）；
  - `supplementaryRetrievalDegradesGracefullyWithoutAbortingPrimaryAnswer`（补检索失败仍 `RESOLVED`）；
  - `onlineHttpConfigurationResolvesP1BProperties`（Spring 属性装配，开/关两组）。
- [`HybridOnlineRuleAgentPipelineTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipelineTest.java)：`supplementaryRetrievalRequiresCombinedEvidenceAndKeepsPrimaryRankOne`、`supplementaryVersionsAtRanksSevenAndEightTriggerClarification`、`supplementaryBudgetRejectsRetriesWithoutSpendingReservedCall`、`expiredSupplementaryWindowKeepsOuterRunAndCallBudgetAvailable`、`packingRetainsEveryConsecutiveExceptionListItem`、`evidencePackingPreservesOriginalExceptionsAndOffsetsAcrossGaps`（`raw=1,629 → packed=589`，丢 65 span，保留 1 个但书，估算省 `693` prompt tokens）。
- [`RuleAgentTraceInspectCliTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/RuleAgentTraceInspectCliTest.java)：`fullReportUsesActualPackedPromptsAndRecordsCitationRewrite` 等断言 trace 报告展示的是实际打包后的 Prompt，且不再包含被丢弃的父条款尾部。

**门禁与 PG16 实测**：定向 6 类 `53/53`（`RuleAgentBudgetedRetrievalAndPackingTest` 6 + `HybridOnlineRuleAgentPipelineTest` 20 + `RuleAgentRunDeadlineTest` 6 + `RuleAgentProviderBudgetAndTailLatencyTest` 5 + `RuleAgentTraceInspectCliTest` 8 + `PersistentStudentTaskConfigurationTest` 8）；`RuleAgentApplicabilityExperimentTest` 4 个离线运行、2 个在线跳过（组合计 59、运行 57、0 失败/错误）。clean 后默认门禁 agent-runtime `5` suites / `42` tests + knowledge `227` suites / `1,759` tests = `1,801`（0 失败/错误/跳过）；核心回归 `348` tests / `21` criteria。PG16 `--preset core` `4/4` 类 `25/25`，`cleanupConfirmed=true`：`KnowledgeSchemaTest` 1（`18,016 ms`）、`RetrievalSchemaTest` 1（`17,845 ms`）、`RuleAgentTaskReliabilityTempDbTest` 19（`22,254 ms`）、`RuleHybridRetrievalTempDbTest` 4（`18,076 ms`）。

### 3.7 基准口径与残余边界（必须按此引用）

**测试身份**：`base_commit=ec52467dc40f8c7ca58e12bbe878959c66ccf539`；`tracked_knowledge_diff_sha256=21199f47ea98b33d776a45a5ade32e16f9b399d879c9b5cd3db42c6e332a9968`；未跟踪源文件哈希见 `metrics.json` 的 `untracked_source_file_sha256`（`SubquestionRetrievalPlanner.java`、`EvidenceContextPacker.java`、`RuleAgentBudgetedRetrievalAndPackingTest.java`）。

**四类计数不可混用**：

1. **独立 ground-truth 检索检查**：`cross_chapter_all_hit_at_8` `0.0000`（0/5）→ `1.0000`（5/5），按夹具目标条款集合判定；
2. **规划器自报覆盖**：`baseline_subq_coverage=0.6875`（11/16）→ `planner_subq_coverage=1.0000`（16/16，来自 `uncovered_subquestions_after`）；
3. **实际发布 `Evidence` 的 UTF-16 偏移核验**：候选 `72/72`、基线 `69/69`，逐条来自真实管线 `DeterministicCitationVerifier.verifyWithSpans(..., packed.spans(), ...)`，并与 `originalPassage.content().substring(start, end)` 逐字比对；
4. **独立 ground-truth 夹具但书字符串检查**：候选 `40/40`（`1.0000`），逐例 `X05 3/3`、`X07 7/7`、`X08 4/4`、`X10 2/2`、`X12 2/2`、`L01 6/6`、`L02 6/6`、`L03 6/6`、`S01 3/3`、`S02 1/1`。

另有 **打包器自报分类计数** `packer_preserved_proviso_spans=97`（10 次候选运行的 `auditDetail.preserved_proviso_span_count` 之和），它只说明打包器把多少 span 归类为但书，**不是**逐条偏移核验，禁止写成「97/97 逐条偏移核验」。

**残余边界**：若一次运行在 `PgHybridRuleRetriever` 内部被取消或触及外层硬截止（`CancellationException`）——嵌入已完成但重排尚未返回——该方法不会返回 `TimedRetrievalResult`，而是由管线继续向上抛出 `CancellationException` 并在生成前按 `STOPPED`（`CANCELLED` 或 `RUN_TIMEOUT`）终止整轮任务；因此这次被取消补检索的部分 embedding token 用量不会记入 `calls[]` / `grand_total_tokens`，意味着被取消路径的 Token 统计只是下界。此外，`capWindow()` 约束的是 HTTP 传输与退避超时，不包括 PostgreSQL 连接借用与 SQL 执行本身耗时。

## 4. Rejected Rationale

- **否决方案 A（盲目 `topK > 8` / 放宽契约）**：跨章失败的根因是「高相似度干扰条款挤占窗口」，不是「窗口绝对太小」。把 `topK` 提到 12–16 只会在同一排序里塞进更多干扰项，仍不保证每个子问各有一条，却直接违反 `maxEvidenceFragments=8` 与 `schemaVersion=3` 的证据上限约束，迫使前端、核验器与所有消费方同步修改。用契约换覆盖率是负收益。
- **否决方案 B（LLM 查询规划 + 生成前摘要）**：新增一次规划调用会让每轮多一次外发与 Token，正好与 P1-A 刚收敛的调用额度、单轮截止冲突；规划结果不可确定性复现，离线门禁无法给出稳定断言；摘要属改写，会破坏「逐字引用 + UTF-16 区间核验」的根基，但书一旦被压缩或改写，引用核验与适用性判断同时失真。当前阶段没有任何在线实测数据证明其收益，标 `PENDING_ONLINE_EVAL` 时更不应先付架构成本。
- **否决方案 D（维持现状）**：这是本 ADR 的 measured baseline。5 个跨章用例 `all_hit_at_8=0/5`、3 个长条款 Prompt 达 7,666–7,710 字符，缺陷已被同 harness 量化，没有「保持不动」的正当理由。
- **不把确定性模拟延迟冒充在线模型延迟**：基准中的 `simulated_gen_p95_ms=2,077 → 1,292` 来自本地确定性 harness 模型 `150 + prompt_chars / 4`，只反映「Prompt 变短 → prefill 变短」的方向性，不代表真实百炼 `qwen-plus` 的 P95/P99；`metrics.json` 与 `report.md` 均显式标注这一点，在线延迟一律 `PENDING_ONLINE_EVAL`。
- **不把夹具覆盖率冒充全量手册准确率**：24+ 条手册风格条款只用于验证分解、合并与打包的确定性契约；未在 1,281 切片真实库上跑在线模型，跨章召回与答案正确率不得由本包推断。
- **不把打包器分类计数冒充偏移核验**：`97` 只是 `preserved_proviso_span_count` 的聚合；真正的偏移证据是发布 `Evidence` 的 `72/72`（基线 `69/69`）与独立夹具但书 `40/40`。把三者混写会制造无法复现的「97/97 逐条核验」假象，故明确拒绝这种表述。
- **不以「外层取消后仍能统计 Token」冒充完整账本**：`PgHybridRuleRetriever` 在嵌入完成、重排返回前被取消时不会返回 `TimedRetrievalResult`，该次补检索的部分 embedding token 无法入账；本 ADR 选择如实披露该下界，而不是用估算值补齐。

## 5. Revisit Trigger

- 在真实 DashScope 在线评测（全量 1,281 切片手册）中，若多子问且存在**隐含跨章引用**（问句未出现章节名或同义术语）的问题仍被词法/同义词分解漏判，且实测覆盖率低于可接受阈值时，评估受控的 LLM 规划器或更强术语扩展，但必须先给出同 harness 的收益/延迟/Token 消融。
- 当「纯强制但书」长度频繁超过 `3,600` 字符（`proviso_budget_overflow=true` 在真实流量中占比不可忽略）时，重新评估默认 `max-packed-evidence-chars`、段落级而非 span 级的预算分配，或「但书分层摘要 + 原文链接」的混合方案。
- 当单轮真实 P95 仍高于既定时延 SLA，且补充检索被观测为主要贡献时，下调 `max-supplementary-queries` 或改为「仅对未覆盖子问中排序最高的一条补检索」。
- 当补检索的并发/重试模式发生变化（例如同一子问并行多查询），需要重新验证 `enterSupplementaryScope(1, 2)` 的预留下限与子截止窗口是否仍覆盖最坏路径。
- 当 `topK` 需要超过 8（例如引用核验要求同时展示更多并列条款）时，必须先单独评审 `RuleAgentContract` 与 `schemaVersion` 演进，不能由本 ADR 的合并逻辑私自突破。
- 当出现多实例或按租户隔离的检索预算需求时，补充检索的额度与截止预留需要与 P1-A 的应用级 `RuleAgentProviderCallBudget` 一起重新评估分布式实现。

## 6. Evidence Links

- [实证报告](../evidence/budgeted-cross-chapter-retrieval/report.md) · [指标 JSON](../evidence/budgeted-cross-chapter-retrieval/metrics.json) · [用例对照](../evidence/budgeted-cross-chapter-retrieval/cases.json)
- 一键复现（不涉及任何密钥；PG16 使用一次性临时库，避开共享演示库）：

```bash
# 1. P1-B 定向 6 类套件（实测 53/53；另加适用性实验 4 个离线用例运行 / 2 个在线跳过）
mvn -B -pl knowledge -am -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=RuleAgentBudgetedRetrievalAndPackingTest,HybridOnlineRuleAgentPipelineTest,RuleAgentRunDeadlineTest,RuleAgentProviderBudgetAndTailLatencyTest,RuleAgentTraceInspectCliTest,PersistentStudentTaskConfigurationTest,RuleAgentApplicabilityExperimentTest test

# 2. ADR-017 默认离线门禁与核心回归（clean 后实测 42 + 1,759 = 1,801）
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

本 ADR 不新增迁移：`V30` 不存在，`V1`–`V29` 与 `schemaVersion=3` 均保持。回退时关闭 `zhku.rule-agent.online.supplementary-retrieval-enabled` 或 `evidence-packing-enabled` 即恢复 PR 4 行为；`detail_json` 中新增键为向后兼容的追加字段。
