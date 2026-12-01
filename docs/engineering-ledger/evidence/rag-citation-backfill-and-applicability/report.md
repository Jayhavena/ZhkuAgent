# RAG 句段 ID 引文回填与条款适用性边界离线收尾实证报告

2026-12-02 · 分支 `feat/rag-citation-backfill-and-applicability`（基于 `e8546e28`，阶段一 `c0d9b654`，阶段二实验 `a22ea402`，交接更新 `1c508842`）。

## 1. 组件改动与离线边界验证拆解

| 组件 / 阶段 | 改动与验证范围 | 离线实测结论 |
| --- | --- | --- |
| 阶段一 · 句段切分与服务端回填 | `PassageSpanIndexer` 按中文句末标点与编号项切分稳定 `P<n>-S<n>`；`HybridOnlineRuleAgentPipeline` 生成 `[P<n>-S<n>]` 提示词；`DeterministicCitationVerifier.verifyWithSpans` 拒绝旧引文字段与未知 ID，按 `spanIds` 精确还原 UTF-16 区间后复跑全部既有确定性不变量。 | `PassageSpanIndexerTest` **7/7** 通过（含无损覆盖多种边界形态、UTF-16 代理对安全、跨 3 候选乱序/合并/去重、`4096` 字符上限拆分、空/跨年级/未归因拦截及 Q14 合成抄写偏差对照）；`HybridOnlineRuleAgentPipelineTest` **11/11** 通过（含多句段/跨候选端到端回填与 `Evidence` 去重，`schemaVersion=3` 与 `0.75/0.30` 门控不变）。 |
| 阶段二 · Q15/Q24 适用性只读实验 | `RuleAgentApplicabilityExperimentTest` 复用 `RuleAgentTraceInspectCli` 与冻结候选，只在实验客户端追加 `CANDIDATE_INSTRUCTION`，生产 `SYSTEM_PROMPT` 保持阶段一版本不变。 | 离线运行 **2/2** 通过、在线入口 `onlineFrozenReplay` 按开关 **跳过 1 项**；验证 `0.75/0.30` 过滤、基线/约束桩边界差异、流程阳性对照未误拒、`ABSTAIN`/一次重写/`FAIL_SAFE_DEGRADED`，以及 H2 空表 `rule_agent_task=0`、`task_audit_events=0`。 |
| 关联回归 | `RuleAgentTraceInspectCliTest`（**8/8**）、`RuleAgentContractTest`（**7/7**）、`RuleAgentRunDeadlineTest`（**5/5**）、`DashScopeHttpRuleChatClientTest`（**2/2**）。 | 7 个定向测试类共执行 **43 项**，**42 项通过、0 失败、0 错误、1 项按开关跳过**。 |

## 2. 未验证边界与延后原因（`DEFERRED_NO_LIVE_ENV`）

由于本次免密钥离线收尾环境无法读取 Windows 凭证与系统级环境变量，也未连接真实 PostgreSQL 16 实例或调用公网 DashScope 在线模型，且严格遵守红线未运行包含 172 项既有红灯的 `knowledge` 全量模块测试，以下真实环境验证项统一标记为 `DEFERRED_NO_LIVE_ENV`（绝不估算或伪造数字）：

1. **Q14 连续三次在线复跑**：`DEFERRED_NO_LIVE_ENV`（冻结 8 条真实候选下使用 `spanIds` 的实际首次核验通过率与重写次数）。
2. **Q15 / Q24 真实候选在线对照**：`DEFERRED_NO_LIVE_ENV`（使用真实检索父条款在阶段一 Prompt 与适用性约束 Prompt 下的实际错误肯定/否定及误拒率）。
3. **线上 Token 与生成耗时对比**：`DEFERRED_NO_LIVE_ENV`（输入增加句段标签与输出省去抄写引文后的真实 `completion_tokens` 与生成毫秒数对比）。
4. **真实 PG16 只读前后计数及伴随回归**：`DEFERRED_NO_LIVE_ENV`（真实 PG16 `SHOW transaction_read_only`、`rule_agent_task`/`task_audit_events` 前后计数及 `RuleAgentTaskReliabilityTempDbTest` 实库伴随复验）。

## 3. 一键复现命令

```bash
# 1. 免密钥离线定向回归（预期 43 项运行，42 通过，1 项在线测试跳过）
mvn -B -pl knowledge -am \
  -Dtest=PassageSpanIndexerTest,HybridOnlineRuleAgentPipelineTest,RuleAgentTraceInspectCliTest,RuleAgentApplicabilityExperimentTest,RuleAgentContractTest,RuleAgentRunDeadlineTest,DashScopeHttpRuleChatClientTest \
  -Dsurefire.failIfNoSpecifiedTests=false test

# 2. 离线适用性对照表生成（写入临时目录，使用后可删除）
rag_report_dir=$(mktemp -d /tmp/zhku-applicability.XXXXXX)
mvn -B -pl knowledge -am \
  '-Dtest=RuleAgentApplicabilityExperimentTest#offlineFrozenReplaySeparatesEvidenceGapsFromExplicitProhibitions' \
  -Dsurefire.failIfNoSpecifiedTests=false \
  "-Dzhku.applicability.report=$rag_report_dir/offline.md" test
```

待接入可用真实环境（按 `STATUS.md` 注入 `ZHKU_DB_PASSWORD`、`DASHSCOPE_API_KEY` 与已索引只读专用库 `ZHKU_DB_URL`）后，再补跑在线实验入口：

```bash
rag_report_dir=$(mktemp -d /tmp/zhku-applicability.XXXXXX)
mvn -B -pl knowledge -am \
  '-Dtest=RuleAgentApplicabilityExperimentTest#onlineFrozenReplay' \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dzhku.applicability.online=true \
  "-Dzhku.applicability.report=$rag_report_dir/online.md" test
```

## 4. 回退说明

阶段一（`c0d9b654`）、阶段二只读实验（`a22ea402`）与本轮离线边界/台账收尾均无数据库迁移与 `schemaVersion=3` 合同改动，可直接按需执行 `git revert` 回退。
