# ADR-008: 第一层确定性引用忠实度核验与 Fail-Safe 仅原文安全降级

- **状态**：Accepted（PR 3 已在真实 PG16 + 百炼三模型及前端 `schemaVersion=3` JS 契约联合验证通过）
- **日期**：2026-11-28
- **关联代码**：[`DeterministicCitationVerifier.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java)、[`HybridOnlineRuleAgentPipeline.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java)、[`DashScopeHttpRuleChatClient.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DashScopeHttpRuleChatClient.java)、[`HybridOnlinePipelineConfig.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlinePipelineConfig.java)

## 1. Context & Constraints

- **业务目标**：校园教务规定查证属于高严谨场景——哪怕仅出现一次虚假条款号、数字篡改（如将 24 学分写成 20 学分）、跨年级混用规定或无中生有引用，都会直接误导学生选课与学籍处理。必须建立不依赖大模型自身“自觉”的硬性防幻觉防线，同时保证输出严丝合缝匹配前后端 `schemaVersion=3` 封闭契约（所有 `Evidence` 具有真实 UTF-16 偏移与 `content_checksum`）。
- **硬约束**：
  1. 绝不信任生成模型自检：核验不能使用同源或二次 LLM 主观打分替代客观字符串/元数据检查；
  2. 重写与故障必须严格有界：单次任务模型调用不得超过 `RuleAgentContract.DEFAULT_BUDGET`（最多 5 次）与合理端到端超时，避免无限自纠循环拖垮延迟或预算；
  3. 当重写后仍校验失败或上游模型遇到超时/429/鉴权/断网时，严禁放行未证实的自然语言 `claims`，且必须以合法 `schemaVersion=3` `FAILED` 快照收口，仅通过 `EvidenceRole.SCOPE` 向用户展示检索原文；
  4. 实测 token 消耗与分段耗时（`retrieval_ms`、`rerank_ms`、`llm_ms`、`verify_ms`）必须以真实数据写入 `task_audit_events`，严禁伪造或估算指标。

## 2. Options Considered

| 候选方案 | 防幻觉确定性与零捏造保障 | 延迟、Token 成本与失败收口 | 契约兼容性与可控性 | 可逆性 |
| --- | --- | --- | --- | --- |
| **方案 A（选型）：确定性 Java 代码核验器（4 项硬不变量）+ 最多 1 次结构化反馈重写 + `EvidenceRole.SCOPE` Fail-Safe 降级** | **确定性零捏造**：强制核验片段白名单与条款号一致性、逐字/空白无关原文精确对齐、跨年级禁止混引污染、statement 提及条款号回溯；实测 38 题 `fabricated_citation_count=0`、`cross_cohort_leak_count=0` | `verify_ms` 均值仅 **0.08 ms**；仅在校验不通过时触发最多 1 次带具体错误码反馈重写（累计 Token 精确汇总）；持久化失败或超限立即转 Fail-Safe | 原生还原真实 `startInclusive/endExclusive` UTF-16 跨度与 DB `checksum`，通过 [`rule-agent-contract.js`](../../../agent/frontend/src/api/rule-agent-contract.js) 5 态全量验证 | **极高**：`maxRewriteAttempts` 与核验规则纯模块化配置 |
| **方案 B（弃选）：LLM-as-a-Judge 第二模型自检/互检** | 概率性判断，存在同源盲区与数字/条款微调漏检风险，无法从代码层消除 `fabricated_citation` 与 UTF-16 偏移错位 | 每次回答固定翻倍 LLM Token 与 `~3.5s` 延迟；无原文字符偏移还原能力 | 需额外代码才能从文本提取偏移量 | **高**：可叠加在 Layer-1 之后作软抽检 |
| **方案 C（弃选）：仅依赖 Prompt 约束（`temperature=0` + JSON Schema）无后置核验，失败即抛 500 异常** | 无法拦截罕见 JSON 幻觉或引号改写、异年级数字误引；一旦发生即污染前端展示 | 虽无重写成本，但模型超时或格式漂移时直接丢失已检索到的有效校规原文 | 抛 500 无法满足前端 `FAILED + PROCESSING_FAILURE` 优雅展示规范 | **高** |

## 3. Decision

采用 **方案 A**，在 [`DeterministicCitationVerifier.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java) 与 [`HybridOnlineRuleAgentPipeline.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java) 中实现“受控生成 -> 确定性核验 -> 1 次有界重写 -> Fail-Safe 降级”全闭环：

1. **受控 JSON 生成与独立 HTTP 客户端**：[`DashScopeHttpRuleChatClient.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DashScopeHttpRuleChatClient.java) 默认使用 `qwen-plus`（`temperature=0.0`，`response_format=json_object`），断言非数据库事务线程执行、分类映射 `TIMEOUT` / `RATE_LIMITED` / `AUTH_FAILURE` 等错误类型，并解析真实 `prompt_tokens` / `completion_tokens` / `total_tokens` 累积回传给 [`RuleAgentTaskStore.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentTaskStore.java)；
2. **第一层毫秒级确定性核验（4 项硬不变量）**：
   - `UNKNOWN_PASSAGE_ID` / `CLAUSE_NO_MISMATCH`：每条 `claim` 至少 1 条引文，且 `passage_id` 必须属于当轮白名单 `P1..Pn`，`clause_no` 经 `AcademicLexicalTokenizer.normalizeClauseNo()` 严格比对一致；
   - `QUOTE_TOO_SHORT` / `QUOTE_NOT_IN_PASSAGE`：`quote` 至少包含 8 个非空白字符（短条文按全文长上限），通过 `findVerbatimSpan()` 先做精确子串匹配，失败后按空白无关紧凑序列回推原始片段的精确 UTF-16 `[startInclusive, endExclusive)` 与原字面量；
   - `CROSS_COHORT_PASSAGE` / `CLAIM_COHORT_CONTAMINATION`：已声明年级下禁止引用非 `ALL`/非本年级片段，禁止结论中夹带未经引用原文支撑的异年级年份数字；
   - `UNGROUNDED_CLAUSE_REFERENCE`：扫描 `statement` 中所有 `第X条`，要求必须能回溯到该条主张所绑定的已核验片段条款号或原文内容；
3. **最多 1 次有界重写与 Audit 溯源**：首轮核验失败时记录 `VERIFICATION_RETRY` 审计事件并将具体 `ViolationCode` + 修复指引拼入下一轮 prompt 重试一次（`HybridOnlinePipelineConfig.DEFAULT_MAX_REWRITE_ATTEMPTS=1`）；两轮 `tokenUsage` 累加写入最终审计；
4. **Fail-Safe 仅原文安全降级**：若重写后仍失败，或 `RuleChatClient` 抛出异常/超时，立即记录 `FAIL_SAFE_DEGRADED` 事件并返回 `TaskStatus.FAILED` + `AgentRunState.FAILED` + `IssueKind.PROCESSING_FAILURE`，`claims` 强制为空，并通过 `safeExcerpt()`（从原文索引 0 直接切片并保护 UTF-16 代理对）与 `EvidenceRole.SCOPE` 仅向前端递交最多 3 条检索原文与 `AnswerSource.VERIFIED_RULE_ONLY`。

## 4. Rejected Rationale

- **为什么否决 LLM-as-a-Judge 替代代码核验**：在线实测证明 `DeterministicCitationVerifier` 均值耗时仅 `0.08 ms`，却能做到对引文偏移、条款号和年级污染的 **100% 确定性拦截**；反观 LLM 自检不仅单次新增 ~3.5s 与数倍成本，而且绝无法确定性地计算/证明字符级 `[startInclusive, endExclusive)` 跨度。
- **为什么否决无核验直接输出或失败直接丢弃原文**：一旦发生网络抖动、限流或模型幻觉，学生依然急需查看校规权威出处以人工核对；通过 `EvidenceRole.SCOPE` 安全附带原始检索条文，既守住了“绝不发布未证实结论”的安全底线，又避免了纯空白报错页面。

## 5. Revisit Trigger

当满足任一条件时重新评估或扩充核验层：

1. 若未来引入**跨条款综合推算规则**（需要模型把多条原文的数字相加/换算后生成不逐字出现的新数字），可基于 `DeterministicCitationVerifier` 保留第二层低频异步 LLM 审计器作为**补充**（而非取代 Layer-1 引文核验）；
2. 若在线运行日志中 `FAIL_SAFE_DEGRADED` 或 `VERIFICATION_RETRY` 在某特定题型上比例超过 **10%**，需针对具体 `ViolationCode` 优化结构化输出提示或补充微调 JSON Schema；
3. 若对接具备更高吞吐 SLA 或更低延迟的本地/专有推理端点，可通过 `RuleChatClient` 接口零侵入替换供应商并在黄金集复跑 `Pass@1` / `Pass^3`。

## 6. Evidence Links

- 在线 38 题黄金集实测包（`layer1_first_pass_precision=1.0000`、`fabricated_citation_count=0`、`cross_cohort_leak_count=0`、`avg_verify_ms=0.08ms`、`Pass@1=1.0000`、`Pass^3=0.9500`）：
  [`metrics.json`](../evidence/pr03-online-eval/metrics.json)、[`cases.json`](../evidence/pr03-online-eval/cases.json)、[`report.md`](../evidence/pr03-online-eval/report.md)
- 离线核验、1 次有界重写、持久化违规与超时 Fail-Safe 降级及前端 `schemaVersion=3` 5 态快照 JS 校验测试：
  [`HybridOnlineRuleAgentPipelineTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipelineTest.java)、[`DashScopeHttpRuleChatClientTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/DashScopeHttpRuleChatClientTest.java)、[`rule-agent-contract.js`](../../../agent/frontend/src/api/rule-agent-contract.js)
- 一键复现命令：
  ```bash
  # 离线核验拦截 + 重写 + Fail-Safe + 百炼 Chat HTTP 合同测试
  ./mvnw -pl knowledge -Dmaven.repo.local=/mnt/c/Users/nangua/.m2/repository -o test \
    -Dtest=HybridOnlineRuleAgentPipelineTest,DashScopeHttpRuleChatClientTest

  # 在线 38 题分层黄金集端到端实测
  DASHSCOPE_API_KEY="$YOUR_KEY" ZHKU_DB_PASSWORD="$TEMP_PW" ./mvnw -pl knowledge \
    -Dmaven.repo.local=/mnt/c/Users/nangua/.m2/repository -o test \
    -Dzhku.online.eval=true -Dzhku.ablation.writeLedger=true \
    -Dzhku.db.url=jdbc:postgresql://127.0.0.1:55442/zhkuagent_rulecheck_e2e \
    -Dtest=RuleAgentOnlineGoldenEvalTempDbTest
  ```
