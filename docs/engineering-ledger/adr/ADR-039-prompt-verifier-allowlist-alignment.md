# ADR-039 受控提示词与资格核验白名单口径对齐

## Context & Constraints

ADR-019 上线窄口径资格发布约束后，核验器 [`DeterministicCitationVerifier`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java) 仅对 14 类学籍与考核资格动作（补考、缓考、重修、免修、结业换证、学位授予/授位、转专业、休学、复学、退学、毕业、评优）执行资格许可/禁则校验，并将“不安排重修”视为资格禁则。但在 2026-12-17 首次在真实临时 PG16（全量 2025 版学生手册 1,281 切片 / 1,233 条叶子向量）与真实阿里云百炼 API（`qwen-plus`、`qwen3.7-text-rerank`、`qwen3.7-text-embedding-flash`）上运行 20 题开发集基线（提交 `f7b84a16`，运行 `fd9019563e9aa00c52889f81`）时，暴露出两处提示词与核验器口径错位：

1. `CONSTRAINED_SYSTEM_PROMPT` 未写明 `ELIGIBILITY_AFFIRM / ELIGIBILITY_DENY` 仅覆盖上述 14 类动作，导致模型对“学分上限、开课人数、学时违规”等一般选课规定首轮误标为 `ELIGIBILITY_DENY`，造成前 6 道进入生成的题中 4 题被迫触发 2 轮重写（`RFE-004/005/006/007`，重写率 66.7%），且 `RFE-007` 连续两轮被 `UNSUPPORTED_ELIGIBILITY_CONCLUSION` 拒答报错，在第 7 题触发 10% 异常熔断；
2. 提示词与核验器在“不安排重修”上直接冲突：提示词将“不安排重修”归入 `PROCESS_GUIDE`，核验器将其判为资格禁则并拒绝 `PROCESS_GUIDE`，导致 v1 中间对照在 `RFE-014` 报 `INVALID_CONCLUSION_TYPE`。

约束条件：严禁放宽 ADR-019 对 14 类学籍与考核资格的任何确定性核验不变量；不改动数据库 Schema、合同 `schemaVersion=3` 或检索/重排门控；所有效果必须在同一临时 PG16 与同一真实百炼模型下完成修复前后配对实测。

## Options Considered

| 方案 | 收益 | 约束 |
| --- | --- | --- |
| 放宽核验器白名单或降级 `ELIGIBILITY_DENY` 校验 | 立刻减少拦截 | 削弱 ADR-019 零无依据资格结论底线，存在放过越界许可/禁则风险 |
| 把选课学时/开课人数/学分上限扩写进资格正则白名单 | 保留 `ELIGIBILITY_*` 标签 | 正则维护面膨胀，仍需区分学籍资格与一般教学规则，且不解决“不安排重修”冲突 |
| 保持核验器规则不变，仅对齐受控系统提示词与重写反馈边界 | 零削弱安全底线；消除首轮误标与二轮循环重写，同时修复 `RFE-007` 与 `RFE-014` | 需通过单测锁定两类边界并在同库实测验证无回归 |

## Decision

保持 [`DeterministicCitationVerifier`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java) 中 14 类学籍/考核资格动作的确定性核验不变量完全不变，同步对齐两处模型指引：

1. 在 [`HybridOnlineRuleAgentPipeline`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java) 的 `CONSTRAINED_SYSTEM_PROMPT` 中显式列出 `ELIGIBILITY_AFFIRM / ELIGIBILITY_DENY` 的 14 类资格动作范围，明确选课分类、学时、学分上限、开课人数等一般教学/选课规定一律使用 `PROCESS_GUIDE` 且 `applicability_condition` 填空字符串；同时将“不安排重修”从 `PROCESS_GUIDE` 示例移除，明确不办理缓考、不安排重修等明示资格禁则须使用 `ELIGIBILITY_DENY` 并填引文支撑的 `applicability_condition`。
2. 在 [`DeterministicCitationVerifier.VerificationResult#toSpanFeedbackMessage`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java) 的重写反馈中同步给出上述两类边界指引，避免首轮误标后二轮继续误标触发 Fail-Safe。
3. 在 [`PassageSpanIndexerTest`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/PassageSpanIndexerTest.java) 增加回归单测，锁定一般选课上限走 `PROCESS_GUIDE`、公选课“不安排重修”走 `ELIGIBILITY_DENY` 及重写反馈文案。

## Rejected Rationale

放宽核验器校验会破坏 ADR-019 建立的“零越界资格结论”硬底线，属于用安全换速度，直接弃选。向资格正则无限扩充非学籍类教学条款会造成规则脆弱且偏离 ADR-019 的窄口径设计初衷，同样弃选。

## Revisit Trigger

1. 若后续在 48 题冻结集或真实学生流量中，发现其他高频规则类别与核验器标签边界错位（如本次 v2 仍有 1 题 `RFE-011` 报 `UNSUPPORTED_ELIGIBILITY_CONCLUSION`、4 题触发重写），再基于真实轨迹补充单测并审慎评估是否扩展。
2. 本次实测同时观察到 `RFE-002`（“研究生是否适用选修课要求”）正确条款排在重排第 4 位却触发 `0.75` 整轮快拒；后续调优 `abstainRerankThreshold` 须按 ADR-013 连同库外负例一并消融，不在本 ADR 中混改。

## Evidence Links

- [验收报告](../evidence/prompt-verifier-allowlist-alignment/report.md)
- [指标](../evidence/prompt-verifier-allowlist-alignment/metrics.json)
- [逐题对照记录](../evidence/prompt-verifier-allowlist-alignment/cases.json)
