# ADR-014 单轮执行截止点与 HTTP 中断

## Context & Constraints

一次混合查证包含向量、重排主备切换、生成和可能的核验重写。各调用独立限时，在同一轮叠加时会持续占用有界执行槽。需要在 Java 21 和现有 WSL2 单机栈中约束整轮在途时间，并保护 PostgreSQL 短事务的运行身份和审计。部署沿用现有 JVM 与数据库镜像，维护者只需配置应用属性。离线夹具使用合成请求和回环端点。

## Options Considered

| 方案 | 能力 | 资源与延迟 | 运维与恢复 |
| --- | --- | --- | --- |
| 共享单调截止点、定时中断及完整响应限时 | 覆盖当前执行与 HTTP 重试、备选切换；CAS 按原身份收尾 | 一个共享调度线程，每轮一个可撤销定时项；执行许可到实际退出时归还 | 应用内完成；可调执行预算或回退提交 |
| 沿用各客户端固定限时及租约回收 | 保留分段降级；响应体阻塞仍依赖外部停止，整轮预算可能叠加 | 复用原资源；阻塞的工作线程持续持有许可 | 配置简单，恢复取决于租约和回收周期 |
| 每轮再提交一个独立 worker，由外层限时等待 | 外层可及时返回；仍须跟踪内层是否真正退出 | 增加任务句柄及资源归属；过早归还外层许可会放大在途量 | 需要跨线程协调中断和 CAS 写回 |

## Decision

`knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentTaskStore.java` 在取得执行许可和 CAS 抢占后开启单调截止点，默认使用 `RuleAgentContract.DEFAULT_BUDGET` 的 110 秒。HTTP 宿主用 `zhku.rule-agent-http.max-run-ms` 覆盖。同步调用链上的检索、重排、生成和重试共享同一截止点，直接运行混合管线的诊断入口使用合同默认值。

`RuleAgentRunDeadline.java` 与 `DashScopeHttpTransport.java` 分别负责在途线程中断和完整 HTTP 响应限时。租约超时或用户取消通知对应轮次。退出工作区间时撤销定时项、关闭中断窗口，事务 B 继续依据原 `runId` 与版本 CAS。执行器在任务实际退出后归还许可。

## Rejected Rationale

固定超时和租约轮询无法防止同一轮累计等待，也无法为响应体卡死提供足够及时的停止。额外 worker 会令许可的所有权跨执行层，且仍需要真实的 HTTP 取消与原轮次写回协议。

## Revisit Trigger

若生产观测发现超时后本地 HTTP 等待仍显著占用许可，或 CAS 写回成为主要槽位占用，按阶段分别测量调度延迟、传输取消和写回耗时。若阻塞集中在 JDBC 驱动，再评估语句级限时和取消。

## Evidence Links

[指标](../evidence/pipeline-deadline/metrics.json) · [用例](../evidence/pipeline-deadline/cases.json) · [一键复现与边界](../evidence/pipeline-deadline/report.md)
