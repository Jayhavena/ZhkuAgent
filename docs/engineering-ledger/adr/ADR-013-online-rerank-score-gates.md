# ADR-013 在线重排整轮拒答与逐条截断

## 1. Context & Constraints

在 WSL2 上复用现有 PG16 手册索引与在线百炼模型。目标是在生成前拦截低相关问题并缩短生成上下文。每路粗召回 32，重排输出 8 条。控制改动范围并保留可即时配置回退的路径。验收使用只读诊断，避免污染任务与审计数据。

## 2. Options Considered

| 方案 | 效果与资源 | 运维与回退 |
| --- | --- | --- |
| 0.18 整轮门槛，关闭逐条截断 | 15 道校准题的 4 道库外题中快拒 1 道，保留 112 个候选席位 | 两项配置即可复现基线 |
| 0.75 整轮门槛，关闭逐条截断 | 冻结回放快拒 4/4，候选减至 88。独立 Q24 仍可引用重修流程 | 可以独立关闭逐条截断 |
| 0.75 整轮门槛，0.45 逐条截断 | 冻结回放快拒 4/4，候选减至 67。独立 Q24 丢失 1 条旧引用 | 两项独立配置，无需调整索引 |
| 0.75 整轮门槛，0.30 逐条截断 | 独立 Q24 恢复 0.3234 的重修条款，生成结果包含申请时间与渠道 | 逐条下限仍可独立设为 0 |

## 3. Decision

实现可配置的双阈值，在混合在线管线中以 0.75 和 0.30 为默认值。Top 1 达标后才按逐条下限筛选，分数恰好等于相应下限时保留。截断清空候选时走无证据快拒。启用逐条截断时，管线以截断后列表判定版本冲突。RRF 降级继续使用原有相对分冲突检测。

配置见 [HybridOnlinePipelineConfig.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlinePipelineConfig.java)，线上绑定见 [RuleAgentOnlineHttpConfiguration.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/web/RuleAgentOnlineHttpConfiguration.java)，执行见 [HybridOnlineRuleAgentPipeline.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java)。

## 4. Rejected Rationale

旧整轮门槛会把更多无关问题交给生成模型。0.45 逐条截断在独立 Q24 丢失重修程序，因此改为 0.30，以保留这条已验证的有效证据，同时继续筛除分数低于 0.30 的候选。关闭逐条截断作为配置回退。

## 5. Revisit Trigger

若独立题中可直接回答的证据被丢弃，或备选模型生效时已知可答题异常快拒，复核两项门槛。Q24 已用冻结重排输入和真实在线生成复核。Docker 就绪后补跑同库全链路，另需覆盖主备模型的边界题和真实跨版本冲突。

## 6. Evidence Links

[报告与复现命令](../evidence/online-rerank-score-gates/report.md) · [统计](../evidence/online-rerank-score-gates/metrics.json) · [逐题记录](../evidence/online-rerank-score-gates/cases.json)
