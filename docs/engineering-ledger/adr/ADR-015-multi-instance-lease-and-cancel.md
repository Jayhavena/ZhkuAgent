# ADR-015 多实例租约回收与取消意图

## 1. Context & Constraints

多个后端实例共用 PG16，定时巡检可能选中同一批过期租约。取消请求也可能落到没有内存句柄的实例，或在工作节点重启后送达。WSL2 单机使用既有 PG16 镜像，保留 H2 快速回归、短事务、任务 Owner 隔离和 `schemaVersion=3`。单人维护继续复用现有数据库和进程内执行器，数据库写入验收使用专用临时库。

## 2. Options Considered

| 方案 | 效果 | 资源与延迟 | 运维与可逆性 |
| --- | --- | --- | --- |
| 短事务内跳锁批处理，任务行保存取消时间戳 | 多实例分别认领可用行，事务 B 与取消串行化 | 批次有上限，少量额外状态读取 | 增加一个可空列和索引，应用回退可保留列 |
| 巡检继续只读扫描和逐条 CAS，以审计事件承载取消意图 | CAS 防止双写，候选仍重复；每次写回要核验事件与当前运行的关系 | 多次事务和事件表查询 | 沿用表结构，回滚方便 |
| 引入消息队列和跨节点取消命令 | 可主动通知远端执行节点，仍需持久化任务终态 | 增加常驻服务、投递和补偿路径 | 增加本机资源与部署负担，回退需处理在途消息 |

## 3. Decision

在 [JDBC 任务仓储](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/JdbcRuleAgentTaskStateRepository.java) 用 `FOR UPDATE SKIP LOCKED` 分批取行，在同一短事务内推进状态和追加审计。仓储返回后才由 [任务 Store](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentTaskStore.java) 派发重试。H2 2.3 与 PG16 使用同一 SQL。

[V27](../../../knowledge/src/main/resources/db/migration/V27__persist_rule_agent_cancel_intent.sql) 新增 `cancel_requested_at`。取消请求在任务行锁内复核 Owner、运行 ID 和快照版本，原子保存意图、回执和首次取消审计。运行终态继续由事务 B 提交。若取消先提交，事务 B 的条件更新只接受取消终态。孤立的已取消排队任务以及已取消的过期运行由巡检收尾，重试次数保持原值。运行终止后清除意图，历史保留在审计和幂等回执中。

## 4. Rejected Rationale

- 只读扫描加 CAS 在最早候选被锁时会堵住一整个有界批次。把意图写到审计表额外要求事件与主行写回间的同步协议。
- 外部队列可以缩短远端取消通知时间，但本次只需保证意图持久化、写回栅栏和终态收敛。引入队列还需要治理投递、消费及数据库三者的一致性。

## 5. Revisit Trigger

若跨节点取消必须在外部调用返回前实时打断，评估主动通知或执行期探测。若需要恢复巡检提交后、重派前崩溃留下的普通排队任务，评估数据库驱动的任务认领。若监控发现巡检持续用满批次并造成回收积压，重新评估批次与索引。

## 6. Evidence Links

[复现命令及报告](../evidence/multi-instance-lease-and-cancel/report.md) · [指标](../evidence/multi-instance-lease-and-cancel/metrics.json) · [用例](../evidence/multi-instance-lease-and-cancel/cases.json)
