# ADR-016: 句段稳定 ID 服务端引文回填与条款适用性冻结对照实验

- **状态**：阶段一已完成在线配对实测。阶段二 NO-GO，约束保留为只读诊断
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
  - WSL2 下复用本机审核手册与已有向量缓存，降低整库重建的网络成本。在线回放和可靠性回归分别使用带 pgvector 的一次性 PG16 容器。Windows 用户级凭证只注入运行进程，工程台账保存条款依据与汇总指标。

## 2. Options Considered

| 候选方案 | 引文稳定性与防幻觉能力 | 适用性越界控制与误拒风险 | 契约兼容性、Token 与延迟影响 | 可逆性 |
| --- | --- | --- | --- | --- |
| **方案 A（选型）：原文句段稳定 ID（`P<n>-S<n>`）+ 模型仅选 `spanIds` + 服务端精确回填 UTF-16 区间 + 保留 `DeterministicCitationVerifier`；阶段二适用性约束保留为诊断臂** | 移除模型逐字抄写环节；混合/旧格式、未知 ID、跨年级与未归因条款号仍由核验器 Fail-Closed 拦截 | 先用离线桩固定核验与降级边界，再用真实条款完成在线成对复审 | 原生生成精确 `[startInclusive, endExclusive)` 与原文切片，完全兼容 `schemaVersion=3`；在同一冻结候选上配对测量输入句段编号开销、输出长度和生成耗时 | **极高**：`PassageSpanIndexer` 与实验测试均独立模块化，阶段一与实验测试可分别 `git revert` |
| **方案 B（弃选）：维持模型逐字抄写 `quote`，仅在 Prompt 强化提示或放宽核验器模糊匹配** | Prompt 无法从根本上阻止长句微漏字；放宽模糊匹配则会破坏 `ADR-008` 确定的逐字保真与精确 UTF-16 偏移不变量 | 无助于解决词面核验通过但适用前提越界的问题 | 重写概率仍高，且放宽对齐后有把改写文本误当作原文引用的风险 | **中**：放宽核验会引入安全退化风险 |
| **方案 C（弃选）：仅按整条父条款编号（`P1..Pn`）整段回填，并直接将阶段二适用性约束合入生产 `SYSTEM_PROMPT`** | 整条父条款常含多项不相关内容，单条 `Evidence` 过宽且易触及 `4096` 字符或字节配额限制 | 在无真实在线 A/B 对照的情况下直接修改生产 Prompt，存在误拒正常可答题或改变既有澄清路由的不可控风险 | 前端展示整段超长原文不利于精准高亮定位 | **低**：直接改生产 Prompt 需上线后才能暴露回归 |

## 3. Decision

采用 **方案 A**（阶段一实现提交 `c0d9b654`，阶段二只读实验提交 `a22ea402`，并补充离线边界单测及真实在线与实库对照）：

1. **确定性句段切分与服务端回填**：
   - 新增 [`PassageSpanIndexer.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/PassageSpanIndexer.java)，按中文句末标点及编号项边界切分保留候选为 `P<n>-S<n>`，将短标题、标点与不足 8 个非空白字符的尾段合并至相邻句段，确保切分结果可逆、无字符改写且覆盖全部正文；`mergeAdjacent` 合并同候选连续句段时遵守 `MAX_QUOTE_CHARS=4096` 上限，不越过跨候选或非连续间隔。
   - [`HybridOnlineRuleAgentPipeline.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java) 在门控后构造句段索引并渲染带 `[P<n>-S<n>]` 前缀的 User Prompt，要求模型仅输出 `spanIds`；同时保持对已有 `0.75 / 0.30` 门控与 `schemaVersion=3` 对外协议零修改。
   - [`DeterministicCitationVerifier.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java) 新增 `verifyWithSpans` 入口：若在 span 模式下收到旧格式字段（`citations` / `passage_id` / `clause_no` / `quote`）或非数组 `spanIds` 返回 `INVALID_SPAN_CITATIONS`，收到未知 ID 返回 `UNKNOWN_SPAN_ID`；回填后仍执行全部原有确定性校验（空引用、条款号一致、跨年级隔离、statement 条款号归因、Exact Span UTF-16 对齐与 `4096` 上限），继续沿用 1 次有界重写与 `FAIL_SAFE_DEGRADED`。
2. **阶段二适用性边界对照保留为只读实验**：
   - [`RuleAgentApplicabilityExperimentTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/RuleAgentApplicabilityExperimentTest.java) 复用 `RuleAgentTraceInspectCli` 与 `0.75 / 0.30`、`32 -> 8` 配置冻结候选，仅在实验客户端追加 `CANDIDATE_INSTRUCTION`。三道原题各检索一次，保留八条有序候选。Q14 三次和 Q15/Q24 原题各一次，对照冻结旧引文回放（固定 `e8546e28` Prompt 与当前核验器旧反馈）与阶段一句段协议。Q15/Q24 九个问题各用同一冻结快照对照阶段一和适用性约束。

3. **在线与实库实证**：
   - Q14 首次通过 **1/3 → 3/3**，生成调用 **5 → 3**，重写 **2 → 0**，两臂 Fail-Safe 均为 0。旧引文的两次拒绝均发生在 P3 第十二条（`QUOTE_NOT_IN_PASSAGE`）。
   - 五对同候选回放，旧臂为固定 `e8546e28` Prompt 与当前核验器旧反馈的冻结旧引文回放（`QUOTE_NOT_IN_PASSAGE` 仅比 `e8546e28` 多一处标点差异 `、` → `。`，不影响首次核验与未重写样本）；冻结旧引文回放 → 句段 ID 的输入、输出、总 Token 分别为 **18,101 → 12,811**、**3,699 → 1,138**、**21,800 → 13,949**。生成耗时 **84,708 → 27,259 ms**，含成功重写的响应耗时。
   - 九对适用性复核，阶段一 → 约束臂的错误肯定 **2/9 → 3/9**，错误否定 **2/9 → 3/9**，明确可答项误拒 **0/9 → 0/9**，另有流程细节漏答 **0/9 → 1/9**。首次核验 **9/9 → 8/9**。生产沿用阶段一 Prompt。
   - PG16 回放 **1/1**，事务只读前后均为 `on`，`rule_agent_task` 和 `task_audit_events` 各 **0 → 0**。独立 PG16 可靠性测试 **8/8**，默认离线门禁 **42 + 1,712**。各套验收均无失败、错误或跳过。

## 4. Rejected Rationale

- **否决方案 B**：逐字复制仍有随机抄写误差，Q14 旧臂三轮中有两轮需重写。放宽 `DeterministicCitationVerifier` 的匹配规则会破坏 `ADR-008` 的引文保真约束。
- **否决方案 C**：整条父条款粒度过粗，既不利于精准摘引也容易挤占单轮 `maxEvidenceBytes` 配额；同时本轮真实复核中，适用性约束未消除资格外推，且增加两类错误与一次重写，低于上线门槛。

## 5. Revisit Trigger

1. 针对首次考核不及格、取消资格、补考不及格和缺考扩充已人工标注的反事实用例，覆盖不同检索结果与多轮重检。只有错误肯定和错误否定归零、明确可答项无误拒、引用核验与生成预算可接受时，才重新评估阶段二上线。
2. 对引用协议，在更多长条款和不同运行时段重复配对，分别检查重写、Fail-Safe、输入和输出 Token、生成延迟。若线上出现但书分离或单句接近 `4096` 字符上限，复核 `PassageSpanIndexer` 的切分边界。

## 6. Evidence Links

- 实证数据包：[`metrics.json`](../evidence/rag-citation-backfill-and-applicability/metrics.json) · [`cases.json`](../evidence/rag-citation-backfill-and-applicability/cases.json) · [`report.md`](../evidence/rag-citation-backfill-and-applicability/report.md)
- [一次性 PG16 与真实 DashScope 一键复现](../evidence/rag-citation-backfill-and-applicability/report.md#4-复现)。默认离线门禁在仓库根目录执行 `mvn -B -pl knowledge -am test`。
- 离线定向复现（当前 `23eef008` + Task A 工作树：7 类 **45** 项，**44** 通过、0 失败、0 错误、**1** 项在线开关跳过；`114d4692` 历史离线收口基线为 43 项，42 通过、1 跳过）：
  ```bash
  mvn -B -pl knowledge -am \
    -Dtest=PassageSpanIndexerTest,HybridOnlineRuleAgentPipelineTest,RuleAgentTraceInspectCliTest,RuleAgentApplicabilityExperimentTest,RuleAgentContractTest,RuleAgentRunDeadlineTest,DashScopeHttpRuleChatClientTest \
    -Dsurefire.failIfNoSpecifiedTests=false test
  ```
