# ADR-041 技能补查循环早停、主题预覆盖剪枝与证据可视窗口扩展

## Context & Constraints

在全量 2025 版学生手册（`1,281` 切片 / `1,233` 条叶子向量）与真实百炼模型（`qwen-plus`、`qwen3.7-text-rerank`、`qwen3.7-text-embedding-flash`）的同库四组对照实测（[ADR-040](ADR-040-slot-negation-tool-query-and-4arm-ablation.md) 与本阶段基线）中，`SkillToolLoop`（D 组受控补查规划器）暴露出严重的过度触发问题：

1. **已满足前提的“毕业”词误触发循环**：[`SkillToolLoop.eligible`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/SkillToolLoop.java) 仅用单正则匹配 `"毕业|结业|学位|影响|后果|学分不够|学分不足"`，将仅以“已修满毕业规定学分”为前提背景的单主题问题（如 `TOOL-03` 问放弃重修后成绩档案保留）强行拉入规划循环，导致打满 2 次规划 + 2 次补查（`10` 次调用、`33,493` Token、`16,898 ms`，相对 C 组多耗 `+111.4%` Token、多耗 `+3,755 ms`）；
2. **首轮已覆盖专题仍盲目调用并打满 `LIMIT`**：规划器看不到工具专题是否已被首轮检索覆盖，也没有基于已命中条文的确定性剪枝，导致：
   - `DEMO-01.D` 首轮 Top-8 已含 `clause-0175`（第十条）、`clause-0297`（第八条）与 `clause-0217`（第五十二条），却仍调用 `elective-credits` 与 `graduation-credits`，不仅多耗 `+149.6%` Token（`32,165` vs `12,884`），还将有效条文挤出前 8 席导致终态由 `PARTIAL_ANSWER_AND_ABSTAIN` 退化为 `ANSWER`；
   - `TOOL-01.D` 首轮 Top-1 已命中 `clause-0181`（第十六条）、Top-8 已含 `clause-0217` 与 `clause-0175`，仍打满 2 次规划 + 2 次工具（`10` 次调用、`32,998` Token），且补充检索反而把 `clause-0175` 挤出 `effectiveTop8`（召回从 `3/3` 降至 `2/3`）；
3. **规划器视窗过窄与缺少克制指引**：[`SkillToolLoop.request`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/SkillToolLoop.java) 原将每条证据硬截为前 `160` 个码位且不含出处标题与条款号，`SYSTEM` 提示词也未将 `finish` 设为默认动作并列明个人数据/边缘细节/前提背景的停手边界。

约束条件：严禁放宽模型参数注入限制（工具查询词仍由服务端固定白名单控制）；严禁削弱 [`DeterministicCitationVerifier`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java) 任何核验不变量；保持 `SkillTool` 查询定义与 `StudentSkillPack` 摘要不变；不改动数据库 Schema 与 `schemaVersion=3` 对外契约；修前后必须在同一临时 PG16 与同一真实百炼模型下完成无查询向量缓存的同题配对实测。

## Options Considered

| 方案 | 收益 | 代价 / 风险 |
| --- | --- | --- |
| 直接删除 `SkillToolLoop` 或将 D 组默认关闭 | 彻底消除过度规划开销 | 丧失首轮确实漏招跨章条款时的可控 Plan-and-Retrieve 能力，无法服务真实跨章复合问题 |
| 仅微调规划 `SYSTEM` 提示词，不改入口过滤与程序预覆盖剪枝 | 改动极小 | 模型仍可能受工具描述诱导而多调用；已覆盖专题仍要多打一次 LLM 规划请求且存在高延迟尾风险 |
| 入口剥离已满足毕业学分前提 + 服务端保守的按工具专题确定性剪枝（`EVIDENCE_SUFFICIENT`）+ 扩展视窗（`420/260` 码位加出处头）+ 克制优先提示词 | 在零削弱真实跨章补查的前提下，于进入 LLM 前拦截已满足前提与已全覆盖专题，避免多余规划与无意义补查挤出首轮核心条文 | 需小心控制剪枝词表保守度（仅在明确出现“按结业处理/每学期公选上限/补考+重修触发条件”时才剪枝），并同步更新脱敏轨迹白名单 |

## Decision

保持 [`SkillTool`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/SkillTool.java) 查询定义、[`StudentSkillPack`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/StudentSkillPack.java) 摘要及核验器底线完全不变，对 [`SkillToolLoop`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/SkillToolLoop.java) 与 [`feedback_trace.py`](../../../knowledge/scripts/feedback_trace.py) 实施四项协同收紧：

1. **入口前提消歧（`eligible`）**：新增 `SATISFIED_GRADUATION_PREMISE`，对单子问场景先剥离“（已经/已）修满/修够/达到/满足毕业（规定/要求）学分（要求）”这类已满足前提后再匹配 `LINKED`；既拦截 `TOOL-03` 类单主题问题，又保留“修满学分但挂科是否影响毕业”的真实跨章路由；
2. **保守的按工具确定性预覆盖剪枝与 `EVIDENCE_SUFFICIENT` 早停**：在 `next(...)` 任何预算检查与模型请求之前调用 `remainingTools(evidence)`，除过滤已执行过的工具外，若已有保留证据已明确包含对应专题的核心条文（`graduation-credits` 要求同时含毕业要求/资格与“结业/按结业处理/未（没有）达到毕业要求”；`retake-rules` 要求含“补考 + 重修 + 不及格/不合格/缺考/旷考/取消考核（考试）资格”；`elective-credits` 要求含“公共选修课/公选课 + 学分 + 每学期/不得超过/最高/上限”），则不向模型开放该工具；当 `candidates` 为空时直接以 `skill_loop_stop = "EVIDENCE_SUFFICIENT"` 早停（0 次规划与 0 次额外补查），并同步将 `EVIDENCE_SUFFICIENT` 纳入 [`feedback_trace.py`](../../../knowledge/scripts/feedback_trace.py) 的 `STOPS` 白名单；同时在 `parse(...)` 中优先校验 `DUPLICATE` 后再核对 `candidates`（越权返回 `NOT_ALLOWED`）；
3. **扩展规划器证据可视窗口与出处头**：在 `request(...)` 中为前 3 条证据提供最多 `420` 码位、第 4–8 条提供最多 `260` 码位，并在每条节选前拼接去重后的 `[sourceTitle / hierarchyPath / clauseNo]` 上下文头，使长条款（如 371 字的第四十七条）和章节归属对规划器完全可见；
4. **克制优先规划提示词**：重写 `SYSTEM` 提示词，明确默认输出 `{"action":"finish"}`，仅在核心条款明显缺失且工具可直接补齐时检索，列明核心规定已覆盖、缺少个人/专业方案私有数据、已满足前提背景及无需边缘学期上限时的四类停手规则；
5. **回归单测锁定**：在 [`SkillToolLoopTest`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/SkillToolLoopTest.java) 新增 4 项单测（覆盖前提剥离、全覆盖 `EVIDENCE_SUFFICIENT` 零规划停手、半覆盖剪枝并省去尾随第 2 轮规划、长条款与出处头可见性），并在 [`test_export_weekly_bad_cases.py`](../../../knowledge/scripts/tests/test_export_weekly_bad_cases.py) 锁定 `EVIDENCE_SUFFICIENT` 轨迹投影。

## Rejected Rationale

直接禁用或移除 `SkillToolLoop` 会倒退回纯首轮检索，失去针对跨章补查的可解释 Plan-and-Retrieve 能力，不符合架构路线图（T2/T7）目标；仅改提示词而不加入口前提过滤与服务端预覆盖剪枝，无法稳定阻止模型受工具描述诱导发起多余规划与补查，且多出一次无谓的 `plan_1`/`plan_2` LLM 往返延迟。因此选择“入口前提消歧 + 服务端保守剪枝 + 视窗/提示词克制”的组合方案。

## Revisit Trigger

1. **`DEMO-01.D` 单次 `elective-credits` 余量观测**：本次实测 `DEMO-01.D` 已剪枝 `graduation-credits`、恢复 `PARTIAL_ANSWER_AND_ABSTAIN` 并减少 `30%` 调用 / `28.5%` Token，但 `plan_1` 仍触发 1 次 `elective-credits`（`calls=7` vs C 组 `4`）。若后续 30 题盲测（T7）表明此类“已命中课程修读总要求、未问每学期选课上限”的问题仍频繁多调 `elective-credits`，再评估补充面向提问意图的轻量门控。
2. **跨章语义核验错位（ADR-040 遗留第 3 项）**：`TOOL-01.D` 虽已借由本次早停将 `effectiveTop8` 金标召回从 `2/3` 恢复至 `3/3`（`clause-0181`、`clause-0217`、`clause-0175` 全在榜）且调用从 `10→4`、Token `-53.6%`，但生成阶段仍因 `VERIFIER_REJECTED:INVALID_CONCLUSION_TYPE` 报错，留待后续专门任务解决，不在本 ADR 中混改核验器规则。
3. **`0.75` 重排阈值校准（ADR-040 遗留第 1 项）**：`SKL-01`、`TOOL-02`、`RFE-002` 快拒问题仍需按 ADR-013 连同完整库外负例集另行校准。

## Evidence Links

- [验收报告](../evidence/skill-tool-loop-early-stop/report.md)
- [指标](../evidence/skill-tool-loop-early-stop/metrics.json)
- [逐题对照记录](../evidence/skill-tool-loop-early-stop/cases.json)
