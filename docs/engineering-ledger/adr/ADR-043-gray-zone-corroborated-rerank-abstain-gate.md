# ADR-043 独立双条款佐证的灰区重排快拒校准

## Context & Constraints

在全量 2025 版学生手册（`1,281` 切片 / `1,233` 条叶子向量）与真实百炼三模型（`qwen3.7-text-embedding-flash`、`qwen3.7-text-rerank`、`qwen-plus` `temperature=0.0`）下，[ADR-013](ADR-013-online-rerank-score-gates.md) 确立的单标量 `0.75` 重排快拒线（`FAST_ABSTAIN_LOW_RERANK`）在 [ADR-040](ADR-040-slot-negation-tool-query-and-4arm-ablation.md) 与 [ADR-042](ADR-042-graduation-consequence-and-study-prohibition-prompt-alignment.md) 中持续产生三例正例误杀：`RFE-002`（Top-1 `0.7375`）、`TOOL-02.C`（Top-1 `0.7302`）和 `SKL-01.C`（Top-1 `0.6764`）均已把正确条款排入 Top-5，却因不足 `0.75` 在生成前被直接拒答。

与此同时，若简单把单标量快拒阈值降到 `0.65`，同一套向量与重排器下 9 题历史库外/不可答负例中的 `Q10`（`0.7102`）、`Q12`（`0.6946`）与 `Q13`（`0.6638`）将直接绕过 `FAST_ABSTAIN_LOW_RERANK` 并触发多余大模型生成调用，且 `Q10/12` 的最高分已高于正例 `SKL-01.C`（`0.6764`）。观测三题正例与这批负例的 Top-K 结构发现关键分布差异：三题误杀正例在首个灰区片段之外还稳定命中至少一条内容与章节均独立的佐证条款（`RFE-002` `0.6765`、`TOOL-02.C` `0.6759`、`SKL-01.C` `0.6602`），而 `Q10`（`0.4687`）、`Q12`（`0.3169`）、`Q13`（`0.5510`）的第二独立条款均明显低于 `0.60`。

约束条件：严禁破坏 [ADR-019](ADR-019-deterministic-citation-verifier.md) 与 [ADR-042](ADR-042-graduation-consequence-and-study-prohibition-prompt-alignment.md) 确立的系统提示词和确定性核验规则；不引入额外模型调用；须防御同一长条款多切片及跨版本重复条款（2025 全量切分中存在 `48` 组同父条款号）伪造双条款佐证；须遵循 [ADR-013](ADR-013-online-rerank-score-gates.md) 连同正负样本做同一配置、同一语料的三臂消融校准。

## Options Considered

| 方案 | 收益 | 代价 / 风险 |
| --- | --- | --- |
| 维持单标量 `0.75` 快拒线不动 | 历史 9 题负例 `9/9` 快速拦截，零对话 Token 泄漏 | `RFE-002`、`SKL-01`、`TOOL-02`（含 B/C/D 全臂）继续 `0/3` 被检索门控误杀，无法进入作答与核验阶段 |
| 直接将单标量快拒阈值下调至 `0.65` | 代码改动极小；可放行 `RFE-002`、`TOOL-02`、`SKL-01` | 历史负例 `Q10`（`0.7102`）、`Q12`（`0.6946`）、`Q13`（`0.6638`）`3/9` 穿过快拒进入生成（拦截率由 `100%` 跌至 `66.7%`），整批对话 Token 多耗 `+39.1%`（相对双条款灰区 `29,445` vs `21,165`） |
| 两层机制：保留 `0.75` 主线，并开辟 `[0.65, 0.75)` 灰区（要求同批候选存在至少 1 条独立不同条款 `rerank_score >= 0.60` 方可免除快拒） | 正例 `RFE-002`、`SKL-01`、`TOOL-02` `3/3` 越过快拒；9 题历史负例保持 **`9/9`（`100%`）** `FAST_ABSTAIN_LOW_RERANK`；较 `0.65` 方案总调用 `-15.9%`、对话 Token `-28.1%`、耗时 `-19.6%`；按 `chunkId/校验和/正文/(docFamilyId, clauseNo, hierarchyPath)` 严防长条多片与跨版自证 | 若对抗问题故意夹带多个真实高频规定主题（如 `OOS-ADV-01`、`OOS-ADV-03`），仍会命中两条以上独立高分条款并流向槽位澄清或生成核验阶段，需依赖下游防线及后续提示词/核验迭代 |

## Decision

采用**两层独立双条款佐证灰区重排门控（`0.75` 主线 + `top1 >= 0.65` 且独立第二条款 `>= 0.60`）**，保持提示词、核验器与技能配置完全不变（单一变量）：

1. **配置契约与启动透传**：在 [`HybridOnlinePipelineConfig`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlinePipelineConfig.java) 新增 `abstainGrayZoneMinTop1`（默认 `0.65`，属性 `zhku.rule-agent.online.abstain-gray-zone-min-top1`）与 `abstainGrayZoneMinTop2`（默认 `0.60`，属性 `zhku.rule-agent.online.abstain-gray-zone-min-top2`），校验 `[0.0, 1.0]` 区间并保留 18 参兼容构造器及 `withAbstainGrayZone`；同步绑定 [`RuleAgentOnlineSupport`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentOnlineSupport.java)、[`RuleAgentTraceInspectCli`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentTraceInspectCli.java) 与 [`ControlledPilotDockerServer`](../../../knowledge/src/main/java/com/zhku/knowledge/controlled/ControlledPilotDockerServer.java)（环境变量 `ZHKU_RULE_AGENT_ONLINE_ABSTAIN_GRAY_ZONE_MIN_TOP1` / `MIN_TOP2`）。
2. **独立条款判定与审计可观测性**：在 [`HybridOnlineRuleAgentPipeline`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java) 实现 `evaluateLowRerankGate` 与 `isSameRuleAs`（仅在 `top1 < abstainRerankThreshold` 时启用灰区：`top1 >= minTop1` 且存在首个非同规则候选项 `rerankScore >= minTop2` 则放行；同规则去重覆盖 `chunkId`、非空 `contentChecksum`、去空白正文及同 `docFamilyId` 下匹配 `clauseNo` 与兼容 `hierarchyPath`），并在运行审计与 [`RuleAgentTraceInspection`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentTraceInspection.java) 报告同步输出 `corroborating_rerank_score` 与 `gray_zone_admitted`。
3. **测试锁定与真库三臂实证**：新增 [`RuleAgentCutoffAndPromptHardeningTest#grayZoneCorroborationAdmitsMultiClausePassagesAndRejectsUncorroboratedOrDuplicateVersions`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/RuleAgentCutoffAndPromptHardeningTest.java) 并扩展 [`RuleAgentTraceInspectCliTest`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/RuleAgentTraceInspectCliTest.java) 与 [`ControlledPilotDockerServerTest`](../../../knowledge/src/test/java/com/zhku/knowledge/controlled/ControlledPilotDockerServerTest.java)；在全量 1,281 切片 PG16 + 无缓存百炼实测中，灰区方案较 `0.75` 恢复 `RFE-002` 与 `TOOL-02.{B,C,D}`（`0/3 → 3/3` 金标全中），较 `0.65` 将历史 9 负例快拒命中率由 `6/9` 拉回 `9/9`（对话 Token `29,445 → 21,165`，`-28.1%`）。

## Rejected Rationale

维持 `0.75` 会持续放任 `RFE-002`、`TOOL-02`、`SKL-01` 被前门控一刀切拒答；直接下调单一阈值到 `0.65` 会让 `Q10/Q12/Q13` 等仅凭单段关键词蹭到 `0.66–0.71` 的库外问题直接涌入大模型阶段，大幅增加无谓对话 Token 与等待延迟。利用双条款交叉佐证区分“真正命中多条校规但主表得分略低于 0.75 的规则型问题”与“仅擦边命中的单点库外误召回”，在不新增模型调用的前提下兼得召回与成本收益。

## Revisit Trigger

1. **`SKL-01` 下游非受控“培养方案”槽位追问循环**：本轮解除 `0.75` 掩盖后，`SKL-01.{B,C,D}` 全部穿过重排门控，却在生成阶段因“各专业人才培养方案”不在 4 个受控槽位中而于 `5/6` 批测中落入 `WEAK_CLARIFICATION_TO_EVIDENCE_GAP`、并于首次 `arm2` 运行第 2 题触发 `VERIFIER_REJECTED:INVALID_CONCLUSION_TYPE`（引致 5/15 `CIRCUIT_OPEN`），后续需专设 Prompt/Skill/Verifier ADR 处理“无法通过固定枚举槽位追问的专业定制规定如何直接作答并说明缺口”。
2. **高仿真混合意图对抗例的原文边界防护（`OOS-ADV-01`）**：`OOS-ADV-01`（`0.7171 / 0.7051`）因自带真实高频毕业关键词得分高于正例 `SKL-01.C`，且在 `arm2-grayzone-full` 复现了未违背数字/条款号正则却超出引文原义的转述（复读用户“`120学分`”作为前提，并由“半年人工复审”外推“`教务系统不自动实时刷新毕业资格状态`”）。后续须在生成提示词或核验器层收敛“不可将用户假定数值当作条文前提、不可断言未写明的系统运行机制”。
3. 若后续更换新版本重排模型或扩充跨章新规导致灰区分布整体偏移，须按同样“正例 + 历史负例 + 对抗负例”三臂协议重新标定 `0.75 / 0.65 / 0.60`。

## Evidence Links

- [验收报告](../evidence/gray-zone-corroborated-rerank-abstain-gate/report.md)
- [指标](../evidence/gray-zone-corroborated-rerank-abstain-gate/metrics.json)
- [逐题对照记录](../evidence/gray-zone-corroborated-rerank-abstain-gate/cases.json)
