# ADR-046 非受控“培养方案/门数”缺口的部分作答与核验改写提示对齐（P5b）

## Context & Constraints

1. **P5b 核心问题（来自 ADR-043 Revisit Trigger 第 1 项）**：[ADR-043](ADR-043-gray-zone-corroborated-rerank-abstain-gate.md) 通过独立双条款灰区佐证校准修复 `0.75` 重排误杀后，`SKL-01`（“每学期选够 4 学分公选课，是不是就等于修满公选课的全部学分要求且知道能选几门了？”）在 `B / C / D` 三臂已全部越过 `FAST_ABSTAIN_LOW_RERANK` 并把目标条款 `clause-0299` 与 `clause-0297` 送入上下文，但生成端仍因缺少“各专业人才培养方案要求 / 具体应选门数”试图输出 `NEED_CLARIFICATION` 追问非受控信息，被 [`DeterministicCitationVerifier`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java) 拦下并最终全部收口于 `WEAK_CLARIFICATION_TO_EVIDENCE_GAP`（终态 `SAFE_REFUSE_OR_CONFLICT`、`0/3` 引用金标）。
2. **`SKL-02` 同源退化与 `v1` 改写提示陷阱**：同一机制也影响 [ADR-040](ADR-040-slot-negation-tool-query-and-4arm-ablation.md) 开发集中的 `SKL-02`（“我这学期有一门专业选修课挂科了，是不是一定能直接参加补考而不用重修？”）——其在 ADR-040 修复后 `A / B / C` 三臂仍停留在 `WEAK_CLARIFICATION_TO_EVIDENCE_GAP`，仅 `D` 臂达标 `PARTIAL_ANSWER_AND_ABSTAIN`（`1/4`）。此外，本任务初版提示词 `v1` 在线上首轮复测 `SKL-02.{B,C,D}` 时还暴露出一个二次放大缺陷：无条件要求 `NEED_CLARIFICATION` 失败后“改用 `decision=ANSWER` + `PROCESS_GUIDE`”，促使模型在 2 轮改写中把原文或题干里的 `"不用重修"` / `"一定能"` 塞入 `unaddressed_gaps`，触发 `DeterministicCitationVerifier.containsGapEligibility` 报 `VERIFIER_REJECTED:INVALID_CONCLUSION_TYPE`（`3/4 ERROR`）。
3. **强制约束与编号说明**：
   - 保持 [`HybridSlotGapAnalyzer`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridSlotGapAnalyzer.java) 的 4 个受控槽位（`cohort | courseType | educationLevel | assessmentStatus`）、[`StudentFollowUp`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/StudentFollowUp.java) 与 [`DeterministicCitationVerifier`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java) 全部确定性核验不变量（含 `verifyClarification` 与 `containsGapEligibility`）零放松；
   - 保持 `elective-credit/SKILL.md`（`version: "2.0.0"`）不升版本、不修改前端、不改动数据库 Schema；
   - 按下一阶段任务包第 0 节预分配编号：P5a（`TOOL-01.D`）已于 [ADR-042](ADR-042-graduation-consequence-and-study-prohibition-prompt-alignment.md)（提交 `48d9bc4`）关闭，故本任务 P5b 直接采用 **ADR-046**，跳过 `ADR-045`。

## Options Considered

| 方案 | 收益 | 代价 / 风险 |
| --- | --- | --- |
| 方案 A：在 `HybridSlotGapAnalyzer` 与 `StudentFollowUp` 中新增受控槽位（例如 `major` / 专业培养方案）并扩充候选值枚举 | 表面可对缺培养方案学分的问题发起结构化追问 | 全校各年级、各专业人才培养方案并不在《学生手册》通用校规内且持续微调，无法穷举闭合且补充条件后仍无对应校规条款；同时会把本可一次性给出通用限额 + 明确缺口的单轮问答拖成多轮往返，违背诚实部分作答边界 |
| **方案 B（采用）：保持 4 个受控槽位与核验底线不变，协同对齐主提示词、核验改写提示与技能参考卡** | 在零放松核验规则的前提下，把明确不在手册内的“培养方案总额 / 具体门数 / 考核情形前置条件”直接引导为 `decision="ANSWER"`（忠实引文 + `PROCESS_GUIDE` / 资格结论）+ `unaddressed_gaps` 中性描述，最终单轮收口为 `PARTIAL_ANSWER_AND_ABSTAIN`（实测 `SKL-01` `9/9` 达标且 `SKL-02` `4/4` 全过） | 主系统提示词略微增厚，需依 [ADR-042](ADR-042-graduation-consequence-and-study-prohibition-prompt-alignment.md) 先例将合成 402 预扣单测预算由 `2500L` 同步调至 `3000L`；按 [ADR-019](ADR-019-qualification-publishing-constraint.md) 边界，原始 `unaddressed_gaps` 落盘审计而学生端展现固定模板 `TEMPLATE_PARTIAL_EVIDENCE_GAP` |
| 方案 C：放宽 `DeterministicCitationVerifier` 的 `verifyClarification`（允许无词表候选的追问）或关闭 `containsGapEligibility` | 无需迭代提示词即可通过生成核验 | 直接破坏安全护栏：会放行向用户反问无意义私有条件，甚至放任缺口列表夹带未经证实的资格否定/肯定幻觉，绝对不可接受 |

## Decision

保持 [`HybridSlotGapAnalyzer`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridSlotGapAnalyzer.java)、[`StudentFollowUp`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/StudentFollowUp.java) 与 [`DeterministicCitationVerifier`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java) 所有核心判定不变量不变，按 `v2` 方案完成四项协同调整：

1. **收紧主系统提示词的 `NEED_CLARIFICATION` 边界与 `unaddressed_gaps` 措辞纪律**（[`HybridOnlineRuleAgentPipeline.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java#L142-L170) `CONSTRAINED_SYSTEM_PROMPT`）：
   - 明确仅当提问缺失**尚未声明且属于 4 个受控槽位**（`courseType | cohort | educationLevel | assessmentStatus`），且证据中至少可列举 2 个互斥合法取值时才允许 `NEED_CLARIFICATION`；
   - 若已命中通用校规/限额但涉及各专业人才培养方案、具体学分总额/选课门数、个人修读记录或是否首次考核等手册外条件，强制使用 `decision="ANSWER"`，十四类确定动作继续按原文映射到 `ELIGIBILITY_AFFIRM / ELIGIBILITY_DENY`，通用限额与规定采用 `PROCESS_GUIDE` 忠实转述；
   - 强制要求 `unaddressed_gaps` 仅作中性缺口描述（如“未说明某情形能否/是否允许某动作”），**严禁写入“一定能”或直接复述“可申请重修 / 只能重修 / 不能补考”**，从而与 `containsGapEligibility()` 规则天然对齐。
2. **区分核验改写失败分支，堵死二次改写误入 `INVALID_CONCLUSION_TYPE`**（[`DeterministicCitationVerifier.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java#L172-L182) `VerificationResult#toSpanFeedbackMessage`）：
   - 对 `UNSUPPORTED_CLARIFICATION` / `INVALID_CLARIFICATION` 区分“禁用/非受控维度（命中 `INVALID_CLARIFICATION` 或 `不支持的澄清条件维度`）→ 严禁重复无效追问，改用 `ANSWER`”与“受控槽位取值未对齐 → 按证据候选改写”；
   - 同时指引十四类资格动作与通用限额区分 `ELIGIBILITY_AFFIRM/DENY` 与 `PROCESS_GUIDE`，并在改写阶段重申 `unaddressed_gaps` 中性表述禁令，避免把模型二次推向违禁缺口文案。
3. **补充 `elective-credit` 技能参考卡边界约束**（[`credit-checks.md`](../../../knowledge/src/main/resources/skills/elective-credit/references/credit-checks.md#L1-L4)）：
   - 新增第 4 条：各专业毕业总学分、具体选修门数及学生个人已修学分不在通用学生手册规定范围，禁止针对所属专业或培养方案发起 `NEED_CLARIFICATION`，应部分作答后提示查阅本专业人才培养方案（技能总体积约 520B 远低于 2,048B 预算且 `SKILL.md` 仍为 `2.0.0`）。
4. **单测与合成预算先例对齐**：
   - 在 [`PassageSpanIndexerTest`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/PassageSpanIndexerTest.java#L897-L1019) 新增 2 项回归单测（验证非受控培养方案缺口一次性输出 `PARTIAL_ANSWER_AND_ABSTAIN`、核验反馈同时覆盖 `请勿重复无效追问`/`一定能`禁令、以及受控违规追问和 `unaddressed_gaps` 夹带 `"不用重修"` 仍被确定性拦截）；
   - 在 [`RuleAgentClientHardeningAndTokenBudgetTest`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/RuleAgentClientHardeningAndTokenBudgetTest.java#L554-L593) 按 [ADR-042](ADR-042-graduation-consequence-and-study-prohibition-prompt-alignment.md) 先例把合成 402 预扣异常测例的单任务预算由 `2500L`（预期余量 `2260L`）上调至 `3000L`（预期余量 `2760L`）。

## Rejected Rationale

- 拒绝新增 `major / 培养方案` 受控槽位（方案 A）：专业培养方案不属于全校统一《学生手册》静态规范边界，强行追问专业名后系统依然拿不到对应培养方案学分表，反而把原本可直出的通用限额回答降级为无下文的多轮追问，得不偿失；
- 拒绝放宽 `DeterministicCitationVerifier`（方案 C）：`verifyClarification` 与 `containsGapEligibility` 是守住“零编造、禁外推、不越权”的核心确定性门卫，历史上 `v1` 之所以在 `SKL-02` 上报错恰恰证明核验器成功拦截了改写期污染，修提示词与改写引导才是正道。

## Revisit Trigger

1. 若后续 30 题四组正式盲测（P8 / T7）中再次出现因其他非 4 槽位且非全校通则（例如学院自定分流名额、个性化修读进度等）触发的 `WEAK_CLARIFICATION_TO_EVIDENCE_GAP`，再评估是否需要提炼通用“校规外缺口类型清单”示例；
2. 当前按 [ADR-019](ADR-019-qualification-publishing-constraint.md) 边界，`unaddressed_gaps` 原文仅存入内部审计字段而学生端固定渲染 `TEMPLATE_PARTIAL_EVIDENCE_GAP`（`SKL-01` 学生可见文已覆盖“每学期最高 4 学分 + 各专业培养方案要求”并拒绝学分换算门数，“门数未规定”经由模板兜底）；若后续产品需要在可见回答中直接拼装白名单安全缺口要点，需单独立项修订 ADR-019 渲染合同；
3. 后续扩充自动审计脚本时，需按题路由陷阱检查词表（避免如本次 `summarize_p5b.py` 的 `"门课"` 子串在 `SKL-02` 上误匹配原文 `clause-0307` 中的 `"该门课程"`）。

## Evidence Links

- [P5b 验收与定题对比报告](../evidence/non-controlled-gap-partial-answer-alignment/report.md)
- [聚合指标与门禁摘要](../evidence/non-controlled-gap-partial-answer-alignment/metrics.json)
- [逐题逐次运行明细（含 ADR-043/ADR-040 基线、v1 诊断与 v2 实证）](../evidence/non-controlled-gap-partial-answer-alignment/cases.json)
