# ADR-047 扩充四套校园高频技能包与双技能耦合冲突路由（P6）

## Context & Constraints

1. **现有技能覆盖短板**：基线 `5f01e8f` 下 [`knowledge/src/main/resources/skills/`](../../../knowledge/src/main/resources/skills) 仅有 `exam-retake` 与 `elective-credit` 2 个技能包，覆盖面偏窄；且 [`StudentSkills.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/StudentSkills.java) 原自动路由只要同时命中 `>= 2` 个技能包便无条件返回空并标记 `ambiguous = true`，导致“处分未解除影响拿学位吗？”“受过警告处分还能转专业吗？”等真实校园因果/前提耦合提问在 `auto` 模式下全部失去技能指引与关联工具支持。
2. **硬边界与兼容性约束**：
   - 保持 `exam-retake`（`2.0.0`）与 `elective-credit`（`2.0.0`）的 `SKILL.md` 与 `references/` 内容摘要不变，不破坏既定任务摘要与存量测试；
   - 保持 [`SkillTool.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/SkillTool.java) 三项服务端固定查询白名单、`StudentSkillPack` 安全校验阈值（主文件 `<= 8192 B`、单引用 `<= 2048 B`、禁止符号链接与模型自由传参）以及 [`DeterministicCitationVerifier`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java) 全部核验不变量不变；
   - 保持“延长学习年限”等非技能交叉引用测试问题（[`CrossReferenceFollowTest`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/CrossReferenceFollowTest.java)、[`StudentCheckProjectionTest`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/StudentCheckProjectionTest.java)）继续不误触发技能；
   - 严格隔离盲测数据，仅依据 2025 版《学生手册》语料切片 [`chunks_2025.jsonl`](../../../artifacts/deepseek-batch-20261204/inputs/chunks_2025.jsonl) 核对规则边界。

## Options Considered

| 方案 | 收益 | 代价 / 风险 |
| --- | --- | --- |
| 方案 1：仅靠 `excludes` 强行互斥拆分 6 个技能包，维持 `matches.size() > 1` 一律退回普通检索 | 实现改动最小、零冲突表维护成本 | 无法解决单句因果耦合场景（如“处分未解除影响拿学位吗？”同时涉及处分与学位条件），若一方排除另一方还会造成单意图的漏召回 |
| **方案 2（采用）：新增 4 套基于 2025 手册的技能包 + 在 `StudentSkills` 引入受限双技能耦合优先级消解与超限（`>2`）回退，并加固 `StudentCheckProjection` 摘要校验** | 兼顾 6 大场景独立精度、15 类双技能耦合问题的确定性择主与备查工具携带，以及无关联双问/超 2 技能混问的 `100%` 安全回退 | 需在 `StudentSkills` 维护明确的耦合组合白名单及回归用例，后续新增第 7+ 个技能包时须同步审查耦合矩阵 |
| 方案 3：在线调用 LLM 路由器在 6 个技能包中做多分类或支持同时注入多份 `SKILL.md` 正文 | 表面泛化更灵活 | 每次请求增加额外 LLM 往返延迟与 Token 消耗，且多份指引叠加会挤占 `PromptTokenBudget` 的有效证据配额，违反克制提示词原则 |

## Decision

采用**方案 2**，分四项协同交付 P6：

1. **新增 4 套校园高频技能包（每套含 `SKILL.md`、`references/*.md` 与 `>= 10` 条含 `>= 3` 负例的 `evals/routing.json`）**：
   - [`graduation-degree`](../../../knowledge/src/main/resources/skills/graduation-degree/SKILL.md)（`1.0.0`，关联 `zhku-tools: "graduation-credits"`）：覆盖毕业资格、结业/肄业边界、学士学位授予条件与不授予情形、处分与论文作假联动限制及 7 天学位复核时限；
   - [`major-transfer-status`](../../../knowledge/src/main/resources/skills/major-transfer-status/SKILL.md)（`1.0.0`，排除 `延长学习年限`）：覆盖转专业条件与第八/十七条禁用取消情形、休学/创业休学/复学/续休与应征入伍保留学籍期限、学业警示（24 学分）与退学红线（30 学分/旷课超 1/3）；
   - [`discipline-sanction`](../../../knowledge/src/main/resources/skills/discipline-sanction/SKILL.md)（`1.0.0`）：覆盖五类处分期限与通报批评升级、评奖/助学金/学生干部连带限制、处分解除以及听证（3 个工作日）与申诉（10 日校级 / 15 日复查 / 15 日省厅）时限；
   - [`attendance-leave-exam`](../../../knowledge/src/main/resources/skills/attendance-leave-exam/SKILL.md)（`1.0.0`，关联 `zhku-tools: "retake-rules"`）：覆盖请假审批与 6 周/8 周/总学时 1/3 休学退学边界、缺课/缺交作业 1/3 取消考核资格、缓考考前一周审批与未批缺考/旷考只能重修规则。
2. **受限双技能耦合消解与超限回退（[`StudentSkills.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/StudentSkills.java)）**：
   - 将自动路由探查上限设为 `MAX_COUPLED_SKILLS + 1 = 3`；命中 `1` 个直出，命中 `>= 3` 个判定超出组合上限直接安全回退（`ambiguous = true`）；
   - 命中恰好 `2` 个时由 `resolvePairConflict` 对预设耦合对按主意图优先级择主（如 `discipline-sanction + graduation-degree` → `graduation-degree` 并携带 `graduation-credits`；`discipline-sanction + major-transfer-status` 按是否问申诉/听证分流；`attendance-leave-exam + exam-retake` 按是否问补考/重修/挂科/学分/毕业分流），对无耦合双问（如 `elective-credit + exam-retake`）仍返回 `ambiguous = true` 安全回退。
3. **工具投影摘要校验解耦（[`StudentCheckProjection.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/StudentCheckProjection.java)）**：
   - 将 `@skill` 校验由 `tools.isEmpty()` 改为直接核对 `StudentSkills.digest(skill, version)`，确保无 `zhku-tools` 的技能包（`major-transfer-status`、`discipline-sanction`）在 D 组启用 `cross-ref-follow` 时也能正常投影核查记录而不放宽摘要防篡改约束。
4. **文档与离线门禁对齐**：
   - 同步更新 [`docs/student-memory-skills.md`](../../student-memory-skills.md)、[`exam-retake/evals/routing.json`](../../../knowledge/src/main/resources/skills/exam-retake/evals/routing.json) 与单测 [`StudentSkillsRoutingTest`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/StudentSkillsRoutingTest.java)、[`StudentSkillsTest`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/StudentSkillsTest.java)、[`StudentCheckProjectionTest`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/StudentCheckProjectionTest.java)。

## Rejected Rationale

- **拒绝“仅靠 `excludes` 硬切互斥”**：高校规章天然存在因果耦合（如“处分→能否拿学位/转专业”“请假/旷课→是否休学/退学/处分”），强行互斥会导致单句交叉咨询落入无技能或错误排除；
- **拒绝“在线 LLM 二次选技能或多包同时注入 Prompt”**：在 `StudentSkills` 确定性路由之上再加 LLM 路由既拉高首轮 TTFT，也破坏单次任务绑定单一可审计 `@skill + @digest` 契约，且多份指引并入系统消息会增加 `PromptTokenBudget` 挤占风险。

## Revisit Trigger

1. 若 P8 30 题独立盲测或真实线上任务反馈中，发现 6 大技能包指引在某类边界表达下存在 `keywords` 漏召回或双技能耦合优先级与预期主意图相反，应以真实错误用例驱动迭代对应技能包版本（递增 `version`）与 `resolvePairConflict`；
2. 当前在线模型端到端提升（C vs B 组及 D 组协同增益）标为 `PENDING_ONLINE_EVAL`，待 `antigravity-peter` 在 P8 挂载全量 PG16 与百炼 Key 跑通 30 题 ABCD 四组正式盲测后补全实测指标（ADR-048）。

## Evidence Links

- [P6 技能包扩充与冲突消解实证报告](../evidence/four-campus-skills-and-conflict-routing/report.md)
- [聚合路由消融指标](../evidence/four-campus-skills-and-conflict-routing/metrics.json)
- [80 条路由用例逐题三路对照明细](../evidence/four-campus-skills-and-conflict-routing/cases.json)
