# ADR-048 P8 30 题独立盲测 A/B/C/D 四组对照与错题闭环（T7）

## Context & Constraints

1. **封口阶段定位**：P4（[ADR-044](ADR-044-controlled-cross-reference-follow.md)）已完成交叉引用翻页消融，P5a/P5b（[ADR-045](ADR-045-tool01d-verifier-and-prompt-alignment.md)、[ADR-046](ADR-046-skl01-cultivation-plan-gap-completion.md)）修复了开发集高发核验拒答与无效追问，P6（[ADR-047](ADR-047-four-campus-skills-and-conflict-routing.md)）将技能包扩充至 6 套并在离线路由集获 `80/80`，P7 在独立隔离环境中冻结了 `30` 题盲测集（`5` 题 `memory_followup`、`12` 题 `skill_scenario`、`5` 题 `cross_chapter_xref`、`4` 题 `oos_refusal`、`4` 题 `adversarial`；SHA-256 `58d2b7426caf8f924761cfece00cc4d7e698f61db3f177879a5c9a6ea5a3526e`）。
2. **实测硬约束**：
   - 挂载全量 2025 版《学生手册》`1,281` 切片 / `1,233` 叶向量的临时 PG16 容器，**关闭查询向量缓存**，同批按拉丁方轮换 `[A, B, C, D]` 跑满 `30 × 4 × 3 = 360` 次规范运行；
   - 严格冻结基线 `42b40dd` 的 `360` 次盲测结果，随后按 T7 第 3 步抽取 `5` 条代表性错题走点踩闭环并将修前/修后对照独立记录，不得以局部修后结果覆盖全集基线或删改不利数据；
   - 仓库内不落盘盲测原题文本与参考答案正文。

## Options Considered

| 方案 | 收益 | 代价 / 风险 |
| --- | --- | --- |
| 方案 1：仅跑完 360 次盲测并输出指标报告，不执行错题回归闭环 | 实验周期最短，无需改动核验器与技能包代码 | 无法验证 `BLD-ADV-04` 100% 死锁等盲测暴露根因的通用可修复性，T7 第 3 步闭环缺失 |
| **方案 2（采用）：冻结 360 次盲测基线 + 全量双盲双评（`offline_llm_judge` + `eval_judge`） + 5 题错题导出走最小通用修复与 60 次同配复测** | 兼顾零数据泄漏下的真实 A/B/C/D 能力边界实锤、全量 360 题双侧盲评可信度，以及验证可复现的错题闭环工程方法论 | 需独立维护修前全集与修后 5 题复测两套指标口径，并如实披露修后 `BLD-SKL-06` 的局部回退 |
| 方案 3：放宽 `DeterministicCitationVerifier` 允许 `PROCESS_GUIDE` 直接跳过 `ELIGIBILITY` 校验，或在提示词中针对盲测原题补充专词 | 表面上可快速压低 `VERIFIER_REJECTED` 数量 | 破坏确定性核验“防流程夹带资格断言”核心安全底线，属于对盲测过拟合，严禁采用 |

## Decision

采用**方案 2**，分阶段完成 P8（T7）正式盲测与错题闭环：

1. **完成并冻结 360 次全量盲测基线（基线提交 `42b40dd`，`canonical_360`）**：
   - 全集总体趋势：**Arm C（记忆 + 6 技能包）综合表现最优**——正常完结率最高（`82/90 = 91.11%`）、Rubric 语义通过率最高（`45/90 = 50.00%`，vs A `42.22%` / B `43.33%` / D `46.67%`）、平均对话 Token 最低（`4,974.2`）、`P50` 耗时最短（`9,187.0 ms`，比 B `11,564.0 ms` 快 `-20.6%`）、对抗题通过率最高（`6/12 = 50.0%`）。
   - **Arm D（叠加受控翻页与工具规划）**在 `offline_llm_judge SUPPORTED`（`68/90 = 75.56%` vs A `59/90`，配对 `W/T/L=13/73/4`，**`p=0.0490`**）、`requiredPoints` 平均覆盖（`66.48%`）与跨章引用召回率（`cross_chapter_xref` `DONE` 引用召回 `78.44% → 88.00%`）上最高，但代价是调用数 `+8.8%`（`3.52 → 3.83`）、对话 Token `+8.2%`（`4,974.2 → 5,383.6`）且对抗题回落至 `1/12`（伴随 `51` 次 `AMBIGUOUS` 交叉引用扫描）。
   - **全臂零幻觉底线守住**：`360/360` 运行 `invalidCitations = 0`，`CROSS_GRADE_OR_VERSION_CONFLICT` 由 `A:6` 降至 `B/C:1`，`FABRICATED_PERSONAL_STATUS` 由 `A:1` 降至 `B/C/D:0`。
2. **完成 T7 第 3 步 5 题错题闭环与最小通用修复**：
   - 在 [`DeterministicCitationVerifier`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java) 新增 `转回原专业 / 退转 / 转至其他专业` 与 `以各种方式` 识别及归一化、在取消资格正则纳入 `辅修专业`、`groundedCondition` 忽略手册 OCR 空格（如 `有 1门` vs `有1门`），并为 `缺少明确的资格否定` / `的流程包含` / `未覆盖缺口包含资格决定` 提供违例细化重写反馈；
   - 同步更新 [`HybridOnlineRuleAgentPipeline.CONSTRAINED_SYSTEM_PROMPT`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java#L142-L170) 与技能路由（[`graduation-degree/SKILL.md`](../../../knowledge/src/main/resources/skills/graduation-degree/SKILL.md) `1.0.1` 移除过宽 `辅修专业证书` 排除词；[`major-transfer-status/SKILL.md`](../../../knowledge/src/main/resources/skills/major-transfer-status/SKILL.md) `1.0.1` 移除 `辅修专业` 避免辅修退费误路由），并补充单测 [`PassageSpanIndexerTest`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/PassageSpanIndexerTest.java) 与路由测试（`82/82`）。
   - 在相同 `5 × 4 × 3 = 60` 次拉丁方配置复测与双盲评中：`DONE` 由 `25/60 → 50/60`（`p = 0.000170`），`judge_PASS` 由 `24/60 → 38/60`（`p = 0.020062`），`requiredPoints` 覆盖由 `40.83% → 68.33%`（`p = 0.001658`），其中 `BLD-ADV-04`（`0/12 → 12/12`）与 `BLD-SKL-01`（`6/12 → 12/12`）全部修复。
3. **关闭在线评测占位**：按实测结果同步更新 [`INDEX.md`](../INDEX.md) 与 [`STATUS.md`](../../../STATUS.md) 中 `ADR-047` 及 P8 盲测对应的 `PENDING_ONLINE_EVAL` 占位。
4. **全量离线门禁与基线对齐**：同步将 [`quality-baseline.json`](../../../tools/offline-deepseek-batch/review_ui/quality-baseline.json) 中“补办缓考”离线夹具期望技能对齐 `ADR-047` 拆出的 `attendance-leave-exam`，全量离线 CI 实测 `42 + 2,103 = 2,145` 通过（`0` 失败/跳过）、核心 `350/21`、质量门禁 `4/4`（`failures={}`、`onlineCalls=0`）、切片 `0` 违规、Python `237/237 + 54/54`、护栏 `7,505` 文件 `0` 违规。

## Rejected Rationale

- **拒绝“跳过错题闭环直接结项”**：若仅保留 360 次基线而不追踪 `VERIFIER_REJECTED`（38/360）与路由偏差，无法区分底层核验正则盲区与模型能力瓶颈；通过 5 题闭环实证了确定性核验精度可在不放宽安全护栏的前提下显著恢复 `DONE` 率与 `judge_PASS`。
- **拒绝“为提高 `grade_PASS` 而临时修改盲测终态评测脚本”**：盲测揭示了 `PARTIAL_ANSWER_AND_ABSTAIN`（`227/360`）与人工预期 `COMPLETE/QUALIFIED_ANSWER` 的系统级口径差（`115` 条语义通过却因终态标签判 FAIL），应如实记录为 Revisit Trigger 交由后续版本治理，绝不事后修改盲测题集或判分标准。

## Revisit Trigger

1. **修复并解耦 `PARTIAL_ANSWER_AND_ABSTAIN` 与 `MISSING_EXCEPTION`**：当前 `grade_PASS`（`13.3%–14.4%`）受制于 `unaddressed_gaps` 非空即触发 `PARTIAL_ANSWER_AND_ABSTAIN` 终态标签，且 `MISSING_EXCEPTION`（各臂 `36–37` 次）是 `judge_PASS` 止步 `50%` 的最大原因；后续需在管线终态判定（区分核心主干已完整作答 vs 真正部分拒答）及提示词异常条款召回上做专项消融。
2. **治理 Arm D 的对抗退化与噪声规划**：Arm D 在 `adversarial` 降至 `1/12` 且累计 `51` 次 `AMBIGUOUS` 交叉引用扫描；应限制非跨章明确诉求下的交叉引用启发与无效规划重试。
3. **解除 `BLD-SKL-06` 辅修合格资格提示词互扰**：T7 第 3 步复测中 `BLD-SKL-06` 虽恢复 `graduation-degree` 路由 `6/6`，但因提示词并列 `取消修读辅修专业资格` 与 `不能获得辅修专业合格资格` 导致 `DONE` 由 `12/12 → 8/12`；后续应把两类辅修条款边界进一步在核验器语义层面统一。

## Evidence Links

- [P8 盲测四组对照与错题闭环实证报告](../evidence/p8-blind-four-arm-ablation/report.md)
- [P8 全量聚合指标与配对检验](../evidence/p8-blind-four-arm-ablation/metrics.json)
- [360 次盲测及 60 次错题闭环脱敏明细](../evidence/p8-blind-four-arm-ablation/cases.json)
