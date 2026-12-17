# ADR-040 槽位否定词消歧、跨章工具查询隔离与四组真实消融实证

## Context & Constraints

在全量 2025 版学生手册（1,281 切片 / 1,233 叶子向量）与真实百炼模型（`qwen-plus`、`qwen3.7-text-rerank`、`qwen3.7-text-embedding-flash`）上运行四组对照实验（2 道示例题 `43db327a207ef316db32f3f7` + 9 道定向难题 `dba5f8a9b28000afecf44d8d`，基准提交 `c715a8a5`）时，实测暴露两处代码缺陷与一处调度器权衡：

1. **口语“是不是”误判为否定词**：[`HybridSlotGapAnalyzer`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridSlotGapAnalyzer.java) 中 `UNSAFE_SINGLE_COURSE_DECLARATION` 直接匹配 `"不是"`，导致 `SKL-02`（“我这学期有一门专业选修课挂科了，是不是一定能直接参加补考而不用重修？”）在 A/B/C/D 四组均丢失 `courseType=PROFESSIONAL` 并触发多余的 `SLOT_GAP_CLARIFICATION` 追问；
2. **跨章工具查询词弱且受单门课条件污染**：[`SkillTool`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/SkillTool.java) 中 `graduation-credits` 固定查询词 `"毕业要求 未取得学分 补修"` 未覆盖手册实际条款措辞（总学分、毕业资格、结业），且 [`HybridOnlineRuleAgentPipeline.searchSkillTool`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java) 将单门课的 `assessmentStatus=ABSENT`（“旷考”）与 `courseType` 拼接到跨章总则查询末尾，导致 `TOOL-01.D` 两次补查均返回 `NO_NEW_EVIDENCE`（10 次调用 / 34,859 Token / 29.6 秒）。

约束条件：严禁放宽“不是XX课”的否定拦截与核验器安全底线；不修改数据库 Schema 与合同 `schemaVersion=3`；工具查询词须保持服务端固定白名单，不得由模型自由改写。

## Options Considered

| 方案 | 收益 | 约束 |
| --- | --- | --- |
| 放宽 `HybridSlotGapAnalyzer` 全部否定拦截；允许模型自由生成工具检索词 | 减少拦截、提高工具召回自由度 | 存在把“不是公选课”误当正选声明、以及模型注入任意查询词的越界风险 |
| 用 `(?<!是)不是` 精确排除“是不是”；优化 `graduation-credits` 固定词并按工具白名单隔离 `assessmentStatus`/`courseType` | 零削弱“不是XX课”否定防线；保持服务端固定工具查询；消除跨章总则条件污染 | 需同步更新 `StudentSkillToolsTest` 中固定查询词断言并补充单测 |

## Decision

1. 在 [`HybridSlotGapAnalyzer`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridSlotGapAnalyzer.java) 将 `"不是"` 改为 `"(?<!是)不是"`，排除口语疑问“是不是”，保留真正否定“不是XX课”的拦截。
2. 在 [`SkillTool`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/SkillTool.java) 将 `graduation-credits` 固定查询词更新为 `"毕业要求 毕业资格 总学分 未达到毕业要求 结业"`。
3. 在 [`HybridOnlineRuleAgentPipeline`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java) 新增 `toolSearchConditions()`：跨章固定工具保留 `cohort` 与 `educationLevel`，仅 `retake-rules` 保留 `courseType`，对 `graduation-credits` / `elective-credits` 剥离 `assessmentStatus` 与无关 `courseType`。
4. 沉淀 9 题定向四组消融集 [`experiment-ablation-hard-v1.jsonl`](../../../tools/offline-deepseek-batch/review_ui/experiment-ablation-hard-v1.jsonl)（与 48 题冻结集及 20 题开发集零重复），并更新/新增 [`StudentProfilePolicyTest`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/StudentProfilePolicyTest.java)、[`StudentSkillToolsTest`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/StudentSkillToolsTest.java)、[`SkillToolLoopTest`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/SkillToolLoopTest.java) 单测。

## Rejected Rationale

直接移除 `"不是"` 拦截或允许模型动态拼装工具查询文本均会破坏原有安全性与可控性边界，直接弃选。

## Revisit Trigger

1. **0.75 重排快拒误杀**：实测 `SKL-01` 与 `TOOL-02`（连同此前开发集 `RFE-002`）均已把正确条款排入重排 Top-5，却因最高重排得分低于 `0.75` 直接 `FAST_ABSTAIN_LOW_RERANK`；后续须按 ADR-013 连同库外负例重新校准阈值。
2. **D 组规划器过度触发**：`DEMO-01.D` 与修复后的 `TOOL-03.D`（首轮 Top-1 已完整作答）均打满 2 次规划/2 次补查，使总 Token 增至 C 组的 2.16 倍（+107%–116%）、耗时增加 3.5–3.9 秒，后续须优化 `SkillToolLoop` 的早停与收益门控。
3. **`TOOL-01` 跨章结业/毕业语义与资格核验错位**：`TOOL-01` 在 B/C/D 组均因模型将“必要条件/按结业处理”改写为“影响毕业/不能毕业”触发核验拦截，需结合实测轨迹再评估。

## Evidence Links

- [验收报告](../evidence/slot-negation-tool-query-and-4arm-ablation/report.md)
- [指标](../evidence/slot-negation-tool-query-and-4arm-ablation/metrics.json)
- [逐题对照记录](../evidence/slot-negation-tool-query-and-4arm-ablation/cases.json)
