# ADR-042 结业/毕业后果转述与非白名单禁令提示词口径对齐

## Context & Constraints

在全量 2025 版学生手册（`1,281` 切片 / `1,233` 条叶子向量）与真实百炼模型下，[ADR-039](ADR-039-prompt-verifier-allowlist-alignment.md)、[ADR-040](ADR-040-slot-negation-tool-query-and-4arm-ablation.md) 与 [ADR-041](ADR-041-skill-tool-loop-early-stop-and-visibility.md) 的 Revisit Trigger 共同暴露出最后一类非阈值类 `VERIFIER_REJECTED` 拦截错位：

1. **非 14 类白名单禁令误标 `ELIGIBILITY_DENY`（`RFE-011`、`RFE-009`、`RFE-012`）**：[`DeterministicCitationVerifier`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java) 对 14 类学籍/考核动作之外的禁止条款（如第十一条“已考核合格的课程，不可重复修读”“学生不得选修……”、第九条“未经选课者，不得参加课程考核或考核成绩无效”）按一般教学规则处理。模型在 `RFE-011` 首轮及重写均输出 `ELIGIBILITY_DENY`，连续触发 `UNSUPPORTED_ELIGIBILITY_CONCLUSION（缺少明确的资格否定）` 报错失败（`RFE-009/012` 亦在首轮误标并被迫重写）。
2. **跨章结业/毕业必要条件转述错位（`TOOL-01` B/C/D 全败）**：`TOOL-01` 首轮 Top-8 已命中第十六条（缺考只能重修，不能再参加补考）、第十条（各类学分达到培养方案要求是取得毕业资格的必要条件）与第五十二条（未达毕业要求按结业处理）。但模型将“按结业处理”误标为 `ELIGIBILITY_DENY`，或在 `PROCESS_GUIDE` 中把第十条/第五十二条改写为原文未写的“不能毕业/会影响毕业”，连续触发 `UNSUPPORTED_ELIGIBILITY_CONCLUSION` 与 `INVALID_CONCLUSION_TYPE`，并在重写时将含“只能重修，不能再参加补考”的复合句误标为 `ELIGIBILITY_AFFIRM`。

约束条件：严禁放宽 [`DeterministicCitationVerifier`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java) 中 `ACTIONS`、`GRADUATION_IMPACT` 或方向/适用条件确定性核验规则；不改动数据库 Schema、合同 `schemaVersion=3` 或重排门槛（留给后续 ADR 单独校准）；须在同一临时 PG16 与同一真实百炼模型上完成配对验收。

## Options Considered

| 方案 | 收益 | 代价 / 风险 |
| --- | --- | --- |
| 将“重复修读/选修/按结业处理”扩进 `ACTIONS` 或放宽 `GRADUATION_IMPACT` 改写检查 | 可直接放行模型既有输出 | 破坏 ADR-019 建立的“毕业影响同方向直接依据”及窄口径资格防线，可能放过拿“修满学分可毕业”或“按结业处理”过度外推个人能否毕业的幻觉 |
| 保持核验器规则 100% 不变，仅对齐受控系统提示词与重写反馈边界（非白名单禁令及必要条件/结业后果走 `PROCESS_GUIDE` 原样转述；“不能补考+只能重修”混句走 `ELIGIBILITY_DENY`） | 零削弱 ADR-019 确定性安全底线；同步消除 `RFE-011` 与 `TOOL-01` 报错并把 `dev20` 重写率从 `25.0%` 压降至 `6.25%` | 依赖提示词约束 `qwen-plus` 遵守原样转述纪律，需以单测和真实全集批测双重回归验证 |

## Decision

保持 [`DeterministicCitationVerifier`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java) 全部资格动作、方向及前提校验规则不变，同步对齐模型指引、重写反馈与回归单测：

1. **受控系统提示词对齐（[`HybridOnlineRuleAgentPipeline`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java) `CONSTRAINED_SYSTEM_PROMPT`）**：
   - 将“不得选修、不可重复修读、不得退选、不得参加考核或成绩无效、取得毕业资格的必要条件、按结业处理、发给结业/肄业证书、应予退学条件”明确纳入 `PROCESS_GUIDE` 适用范围，禁止误标 `ELIGIBILITY_DENY`；
   - 明确仅写“取得毕业资格的必要条件”“准予毕业”“按结业处理”“发给结业/肄业证书”或“授予学士学位条件”的条款须原样转述，严禁在 `claims` 或 `unaddressed_gaps` 自行改写为“不能毕业”“会影响毕业”“不具备毕业资格”或“不授予学位”；
   - 明确同句同时包含“不能再参加补考”等明示禁则与“只能重修”路径时，须标为 `ELIGIBILITY_DENY`（或拆分），切勿标为 `ELIGIBILITY_AFFIRM`。
2. **重写反馈同步（[`DeterministicCitationVerifier.VerificationResult#toSpanFeedbackMessage`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java)）**：在核验失败反馈中同步补充上述三类规则，保留现有 `conclusion_type="PROCESS_GUIDE"` 与“不安排重修”边界提示。
3. **回归单测锁定（[`PassageSpanIndexerTest`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/PassageSpanIndexerTest.java)）**：新增 `nonAllowlistStudyProhibitionsUseProcessGuideAndFeedbackGuidesRewrite` 与 `graduationNecessaryConditionAndCompletionConsequencesKeepProcessGuideWithoutParaphrasedDenial`，正向放行忠实 `PROCESS_GUIDE`/`ELIGIBILITY_DENY`，反向继续锁死改写“不能毕业/会影响毕业”、误标“按结业处理”为 `ELIGIBILITY_DENY` 以及混句误标 `ELIGIBILITY_AFFIRM` 的确定性拦截。

## Rejected Rationale

将“不可重复修读”“按结业处理”等扩写进核验器白名单或放松 `GRADUATION_IMPACT` 规则会在无直接条款依据时把“按结业处理/必要条件”等效成无条件的“不能毕业”，削弱 ADR-019 的安全防线，因此直接弃选。通过“提示词显式列举 + 重写反馈同步 + 反向单测锁死”，零成本实现安全性与首轮通过率的兼得。

## Revisit Trigger

1. 若后续 48 题冻结盲测出现 `TOOL-01` 类已完整回答一般规则但缺个人修读数据的题集对 `outcome` 字段（`ANSWER` vs `PARTIAL_ANSWER_AND_ABSTAIN`）敏感，需另行评估一般后果作答与个人缺口提示的交互口径。
2. `RFE-002`、`SKL-01`、`TOOL-02` 的 `0.75` 重排快拒问题仍在待处理清单，按 [ADR-013](ADR-013-online-rerank-score-gates.md) 连同库外负例在独立 ADR 中专项校准。
3. `dev20` 中 `RFE-008` 仍触发 2 轮并经 `WEAK_CLARIFICATION_TO_EVIDENCE_GAP` 收口，属个人实时学分缺少依据的预期安全行为，暂无须调整。

## Evidence Links

- [验收报告](../evidence/graduation-consequence-and-study-prohibition-prompt-alignment/report.md)
- [指标](../evidence/graduation-consequence-and-study-prohibition-prompt-alignment/metrics.json)
- [逐题对照记录](../evidence/graduation-consequence-and-study-prohibition-prompt-alignment/cases.json)
