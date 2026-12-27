# ADR-057 裁判可信度第一阶段

## Context & Constraints

ADR-056 的单人锁评只有两条真实错答。AC-09 在缺一票时获两票通过。P8 还存在执行失败与辅助支持同时出现的记录。企业试点需要区分能否交付、机器意见和人工结论，并限制外发成本。

## Options Considered

| 方案 | 收益 | 代价 |
| --- | --- | --- |
| 两票通过，其余失败 | 全量二元结果 | 缺票会掩盖不确定性 |
| 强制三票一致才给任何结论 | 规则简单 | 明确多数失败也增加人工负荷 |
| 三票一致放行，多数失败，其他单列 | 保留反对票和调用错误 | 需承担复核成本和额外调用 |

## Decision

质量任务按需选择第三种方案。按席计费预算，调用前记账。保留原票与否决原因，按同源快照生成复核候选。禁止回填人工评分。按全题报告交付率与通过率，另报二元覆盖。归档结构不明时阻断。

## Rejected Rationale

两票放行漏掉已知错答。强制失败也须一致会隐藏多数已发现的问题。机器多数失败仍需审阅，尤其在存在反对票时。保留原单席入口以支持成本受限的诊断。

## Revisit Trigger

出现人工确认的错放、评审版本变化、复核积压或调用失败升高时重新校准。取得独立真实负例、双人盲审与仲裁前，不据此调整生产门禁。

## Evidence Links

[报告](../evidence/judge-reliability-foundation/report.md) · [指标](../evidence/judge-reliability-foundation/metrics.json) · [逐题变化及归档统计](../evidence/judge-reliability-foundation/cases.json)
