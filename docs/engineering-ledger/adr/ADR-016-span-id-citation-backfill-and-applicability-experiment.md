# ADR-016: 句段稳定 ID 服务端引文回填与条款适用性离线对照实验

- **状态**：阶段一已实现并完成离线核验；阶段二保留为只读诊断实验（生产 `SYSTEM_PROMPT` 暂不变更）；在线/实库实测统一标记 `DEFERRED_NO_LIVE_ENV`
- **日期**：2026-12-02
- **关联代码**：[`PassageSpanIndexer.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/PassageSpanIndexer.java)、[`DeterministicCitationVerifier.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java)、[`HybridOnlineRuleAgentPipeline.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java)、[`RuleAgentApplicabilityExperimentTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/RuleAgentApplicabilityExperimentTest.java)

## 1. Context & Constraints

- **业务目标**：
  1. 消除 Q14 同类长条款下模型逐字抄写 `quote` 漏字导致的 `QUOTE_NOT_IN_PASSAGE` 重写与 `FAIL_SAFE_DEGRADED` 误降级，并尝试压低生成输出长度；
  2. 围绕 Q15 / Q24 验证大模型在“首次考核不及格”“取消考核资格”“补考不及格”“缺考”等不同考核状态下是否将针对某情形的禁则或重修规定越界外推为无关情形的补考结论。
- **硬约束**：
  - 严禁修改既定重排门控阈值（`0.75 / 0.30`）、粗排与融合参数（`32 -> 8`）、文档切片逻辑、数据源/安全过滤器链、`RuleAgentContract`（`schemaVersion=3`）、`agent/` 与 `agent/frontend/`。
  - 必须完整保留 `DeterministicCitationVerifier` 终检防线（片段白名单、条款号一致、跨年级隔离、statement 条款归因、UTF-16 偏移与 `4096` 字符上限），不得因引入服务端回填而削弱核验。
  - 阶段二适用性约束未经真实在线复核确认“消除越界且未误杀正常可答题”前，不得合并进生产 `SYSTEM_PROMPT`。
  - 当前免密钥离线收尾环境无法获取 Windows 凭证、连接真实 PG16 或调用公网 DashScope API，严禁读取密钥或伪造实测数据，所有在线/实库实测项统一记为 `DEFERRED_NO_LIVE_ENV`。

## 2. Options Considered

| 候选方案 | 引文稳定性与防幻觉能力 | 适用性越界控制与误拒风险 | 契约兼容性、Token 与延迟影响 | 可逆性 |
| --- | --- | --- | --- | --- |
| **方案 A（选型）：原文句段稳定 ID（`P<n>-S<n>`）+ 模型仅选 `spanIds` + 服务端精确回填 UTF-16 区间 + 保留 `DeterministicCitationVerifier`；阶段二适用性约束暂留离线实验桩** | 彻底消除长句抄写漏字与换行偏差；混合/旧格式、未知 ID、跨年级与未归因条款号仍由核验器 Fail-Closed 拦截 | 先通过只读离线实验验证“首次不及格 / 补考不及格 / 缺考”等边界在核验与降级桩下的表现，未经线上实测前不污染生产 Prompt | 原生生成精确 `[startInclusive, endExclusive)` 与原文切片，完全兼容 `schemaVersion=3`；输入增加句段编号开销与输出缩短收益待真环境实测（`DEFERRED_NO_LIVE_ENV`） | **极高**：`PassageSpanIndexer` 与实验测试均独立模块化，阶段一与实验测试可分别 `git revert` |
| **方案 B（弃选）：维持模型逐字抄写 `quote`，仅在 Prompt 强化提示或放宽核验器模糊匹配** | Prompt 无法从根本上阻止长句微漏字；放宽模糊匹配则会破坏 `ADR-008` 确定的逐字保真与精确 UTF-16 偏移不变量 | 无助于解决词面核验通过但适用前提越界的问题 | 重写概率仍高，且放宽对齐后有把改写文本误当作原文引用的风险 | **中**：放宽核验会引入安全退化风险 |
| **方案 C（弃选）：仅按整条父条款编号（`P1..Pn`）整段回填，并直接将阶段二适用性约束合入生产 `SYSTEM_PROMPT`** | 整条父条款常含多项不相关内容，单条 `Evidence` 过宽且易触及 `4096` 字符或字节配额限制 | 在无真实在线 A/B 对照的情况下直接修改生产 Prompt，存在误拒正常可答题或改变既有澄清路由的不可控风险 | 前端展示整段超长原文不利于精准高亮定位 | **低**：直接改生产 Prompt 需上线后才能暴露回归 |

## 3. Decision

采用 **方案 A**（阶段一实现提交 `c0d9b654`，阶段二只读实验提交 `a22ea402`，并补充离线边界单测与工程台账收尾）：

1. **确定性句段切分与服务端回填**：
   - 新增 [`PassageSpanIndexer.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/PassageSpanIndexer.java)，按中文句末标点及编号项边界切分保留候选为 `P<n>-S<n>`，将短标题、标点与不足 8 个非空白字符的尾段合并至相邻句段，确保切分结果可逆、无字符改写且覆盖全部正文；`mergeAdjacent` 合并同候选连续句段时遵守 `MAX_QUOTE_CHARS=4096` 上限，不越过跨候选或非连续间隔。
   - [`HybridOnlineRuleAgentPipeline.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java) 在门控后构造句段索引并渲染带 `[P<n>-S<n>]` 前缀的 User Prompt，要求模型仅输出 `spanIds`；同时保持对已有 `0.75 / 0.30` 门控与 `schemaVersion=3` 对外协议零修改。
   - [`DeterministicCitationVerifier.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java) 新增 `verifyWithSpans` 入口：若在 span 模式下收到旧格式字段（`citations` / `passage_id` / `clause_no` / `quote`）或非数组 `spanIds` 返回 `INVALID_SPAN_CITATIONS`，收到未知 ID 返回 `UNKNOWN_SPAN_ID`；回填后仍执行全部原有确定性校验（空引用、条款号一致、跨年级隔离、statement 条款号归因、Exact Span UTF-16 对齐与 `4096` 上限），继续沿用 1 次有界重写与 `FAIL_SAFE_DEGRADED`。
2. **阶段二适用性边界对照保留为只读实验**：
   - [`RuleAgentApplicabilityExperimentTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/RuleAgentApplicabilityExperimentTest.java) 复用 `RuleAgentTraceInspectCli` 与 `0.75 / 0.30`、`32 -> 8` 配置冻结候选，仅在实验桩客户端追加 `CANDIDATE_INSTRUCTION`；生产 `HybridOnlineRuleAgentPipeline.SYSTEM_PROMPT` 维持阶段一版本不变。

## 4. Rejected Rationale

- **否决方案 B**：长句逐字抄写抖动本质是自回归生成对长原文精确复制的固有概率误差，提示词无法清零；而放宽 `DeterministicCitationVerifier` 匹配规则会直接破坏 `ADR-008` 建立的零幻觉防线。
- **否决方案 C**：整条父条款粒度过粗，既不利于精准摘引也容易挤占单轮 `maxEvidenceBytes` 配额；同时在缺乏真实在线模型与 PG16 复核数据的情况下，贸然将适用性约束写入生产 Prompt 违背“实证确认无误杀再合入”的门禁纪律。

## 5. Revisit Trigger

当同时具备可用 DashScope API Key 与已索引专用 PG16 测试库时，按下列条件推进复审与后续决策：

1. 运行 `RuleAgentApplicabilityExperimentTest#onlineFrozenReplay`（`-Dzhku.applicability.online=true`）及 `RuleAgentTaskReliabilityTempDbTest`，闭环当前标记为 `DEFERRED_NO_LIVE_ENV` 的 5 项在线/实库实测。
2. 仅当在线实测与人工复核同时确认“两类资格越界外推全部消除、正常可答题无误拒退化、首次核验通过率与 Token/耗时收益可接受”时，再单起独立提交将适用性约束纳入生产 `SYSTEM_PROMPT`。
3. 若线上长句或复杂条文出现句段切分过碎、但书分离或单段逼近 `4096` 字符上限，按线上报错日志复核 `PassageSpanIndexer` 的切分标点规则。

## 6. Evidence Links

- 实证数据包：[`metrics.json`](../evidence/rag-citation-backfill-and-applicability/metrics.json) · [`cases.json`](../evidence/rag-citation-backfill-and-applicability/cases.json) · [`report.md`](../evidence/rag-citation-backfill-and-applicability/report.md)
- 一键离线复现命令（仓库根目录执行，免密钥、无 Docker、无全模块）：
  ```bash
  mvn -B -pl knowledge -am \
    -Dtest=PassageSpanIndexerTest,HybridOnlineRuleAgentPipelineTest,RuleAgentTraceInspectCliTest,RuleAgentApplicabilityExperimentTest,RuleAgentContractTest,RuleAgentRunDeadlineTest,DashScopeHttpRuleChatClientTest \
    -Dsurefire.failIfNoSpecifiedTests=false test
  ```
