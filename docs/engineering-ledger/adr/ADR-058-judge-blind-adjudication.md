# ADR-058 同源证据的双人盲评与争议仲裁

## Context & Constraints

ADR-057 的 RFE-001 两次票型相同，但仅有一次保留完整支撑与覆盖数组。当前仅允许离线准备。缺席人工不能由模型代签。

## Options Considered

| 方案 | 好处 | 风险 |
| --- | --- | --- |
| 直接采用多数票 | 即时出结论 | 用待测机器当裁决依据 |
| 复用单人双侧对比 | 已有界面 | 同一个人评两侧不能衡量不同人的一致性 |
| 双份随机盲表、分歧第三审 | 可逐项复核、保留来源 | 需管理员隔离文件并核实人员 |

## Decision

采用第三项。锁定题面、原票和输入映射，分别收取两份意见。逐项差异和不可判进入第三人独立复核。记录原始一致率、κ、耗时、拒判与全负例检出，条件误差率无分母时留空。没有同源原票只做人工分析。有效引文版本与回答正文分别投影。

## Rejected Rationale

多数票和单人左右对照均无法提供独立双人意见。旧记录缺失的版本不能从参考要点反填。保留既有锁评与发布机制，候选提示暂不启用。

## Revisit Trigger

人员身份与隔离需要审计时引入受控服务。取得独立复核集、确认量表及分歧成本后再决定是否启用候选提示和修改门禁。

## Evidence Links

[报告](../evidence/judge-blind-adjudication/report.md) · [指标](../evidence/judge-blind-adjudication/metrics.json) · [案例](../evidence/judge-blind-adjudication/cases.json)
