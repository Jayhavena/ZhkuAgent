# Step 4 实证报告：动态截尾、Lost-in-the-Middle 重排、Prompt Token 账本与 XML 安全围栏

2026-12-04，基于 Step 3 提交 `392f6a14` 完成 Step 4 工程加固。

## 改动清单

- 新增生产代码 2 个文件：
  - [PromptTokenBudget.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/PromptTokenBudget.java)（按 UTF-16 码点计算 1/4 token 单位、按整条消息合计取整、先淘汰最早历史再淘汰最弱尾段、固定输入超限标志）
  - [EvidencePromptAssembler.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/EvidencePromptAssembler.java)（XML 数据围栏转义、保留原始 `Pn-Sm` 标签与 UTF-16 `Span`、`reorderLostInTheMiddle` U 形展示排布）
- 修改生产代码 7 个文件：
  - 配置与绑定：[HybridOnlinePipelineConfig.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlinePipelineConfig.java)、[RuleAgentOnlineHttpConfiguration.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/web/RuleAgentOnlineHttpConfiguration.java)、[RuleAgentTraceInspectCli.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentTraceInspectCli.java)
  - 输出预算护栏：[RuleChatClient.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleChatClient.java)、[DashScopeHttpRuleChatClient.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DashScopeHttpRuleChatClient.java)
  - 管线与诊断：[HybridOnlineRuleAgentPipeline.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java)、[RuleAgentTraceInspection.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentTraceInspection.java)
- 新增测试 2 个文件：
  - [EvidencePromptAssemblerAndBudgetTest.java](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/EvidencePromptAssemblerAndBudgetTest.java)（32 项）
  - [RuleAgentCutoffAndPromptHardeningTest.java](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/RuleAgentCutoffAndPromptHardeningTest.java)（17 项）

## 验证结果

| 验证项 | 命令 | 结果与退出码 |
| --- | --- | --- |
| Step 4 定向离线（7 类） | `mvn -B -pl knowledge -am -Dtest=EvidencePromptAssemblerAndBudgetTest,RuleAgentCutoffAndPromptHardeningTest,HybridOnlineRuleAgentPipelineTest,RuleAgentBudgetedRetrievalAndPackingTest,RuleAgentTraceInspectCliTest,RuleAgentReviewPayloadBudgetTest,RuleAgentOnlineFactoryTest -Dsurefire.failIfNoSpecifiedTests=false test` | `130/130` 通过（32 + 17 + 20 + 6 + 8 + 1 + 46；`P1B_COMPARISON_METRIC baseline_total_prompt_chars=51891 candidate_total_prompt_chars=39287 candidate_all_hit_at_8=1.0000`），退出码 `0` |
| 洁净默认离线全门禁 | `rm -rf agent-runtime/target/surefire-reports knowledge/target/surefire-reports && mvn -B -pl knowledge -am test` | `agent-runtime 42/42`（5 套件）+ `knowledge 1,879/1,879`（236 套件）= `1,921/1,921` 通过，退出码 `0` |
| 核心回归与离线门禁校验 | `verify_core_regression.py` + `verify_offline_gate.py` | 核心 `25` 类 `348/348`、`21` 条固定要求通过；离线门禁 `1,921 >= 1,742`（min 42+1700）通过，退出码 `0` |

## 独立 Review 裁决摘要（Codex `gpt-6.2-sol`）

8 项审查发现均经逐行核实并全量采纳修复：
1. **High**：`PassageCutoff` 分离分数地板后冲突窗口（`conflictWindow`）与条数上限后保留窗口（`kept`），主/补检索均在完成跨年级冲突澄清检查后再裁剪 `rrfFallbackMaxPassages`，避免 `cap=1` 吞掉版本冲突。
2. **Medium**：将第 468/512/597/651/666 行生成后 Fail-Safe（含 `PROMPT_BUDGET_EXCEEDED`、`ChatClientException`、`completeVerifiedAnswer` 降级与 `VERIFIER_REJECTED`）统一改为传入当轮预算保留段落 `postAssemblyFailSafePassages`，杜绝被淘汰段落流入 `SCOPE` 证据。
3. **Medium**：在 `RuleChatClient.maxOutputTokens()` 与 `DashScopeHttpRuleChatClient` 透出 `config.maxTokens()`，构造期拦截 `reservedOutputTokens < maxOutputTokens()`。
4. **Medium**：在 `HybridOnlinePipelineConfig`、`RuleAgentOnlineHttpConfiguration` 与 `RuleAgentTraceInspectCli` 全面绑定 5 个 Step 4 运行属性，保证运维将 `rerank-relative-drop-ratio` 与 `min-passage-rerank-score` 设为 `0` 时完整恢复 Step 4 前候选集。
5. **Low**：采用 `score >= Math.nextDown(topScore * ratio)` 修复双精度 1-ULP 误差（保证 `0.80 * 0.39 = 0.312`、`0.75 * 0.40 = 0.30` 平手保留），并补充 `0.312` vs `0.3119` 回归测试。
6. **Low**：`PromptTokenBudget.fitUnits` 按未舍入 1/4 token 单位累加整条用户消息后统一向上取整，消除逐块取整导致的临界 1 token 偏差并新增精确边界用例。
7. **Low**：新增逐轮 `prompt_budget_rounds` 审计明细，未外发的第 2 轮超限拦截只标记 `prompt_budget_over_limit=true` 而不覆盖首轮已发送请求的 `context_chars` 与 `evidence_prompt_order`；并在 `RuleAgentTraceInspection` 预览中输出 `prompt_budget_estimated_tokens` 与 `prompt_budget_over_limit`。
8. **Low**：拆解 RRF 相对地板（`cap=8`）与条数上限（`floor=0.0, cap=3`）独立测试，并在增补字符 `"𠮷"` 位于后续句段 `P2-S2` 之前与内部且混合 `<`、`>`、`&` 的场景下断言非零 UTF-16 偏移与原文回填精确性。

## 未验证边界（`PENDING_ONLINE_EVAL`）

- 本轮全部重排与生成均为纯内存确定性桩，未调用公网 DashScope API，在线准确率、真实 `prompt_tokens` 分布及真实大模型在 U 形排布上的召回-生成增益标为 `PENDING_ONLINE_EVAL`；
- 当前任务输入未启用独立历史对话列表（`historyTurns = List.of()`），历史淘汰与围栏扣减逻辑已通过 `PromptTokenBudget` 与 `EvidencePromptAssembler` 单测覆盖，在线多轮历史注入场景待后续接入实测。
