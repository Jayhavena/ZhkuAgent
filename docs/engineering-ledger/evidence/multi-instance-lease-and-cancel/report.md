# 多实例租约与取消实证

2026-12-01，基线 `f9bdf769`，Java 21，专用临时 PostgreSQL 16.15 和 H2 2.3。两项 PG 回归先后套到干净基线，排首行被锁时发生等待超时，丢失本地句柄后的取消返回 `CONFLICT`。

| 组件 | 新版观测结果 |
| --- | --- |
| PG 批量跳锁 | 批大小为 1，两个仓储并发时在最早候选解锁前推进下一行。两条过期任务各推进一次 `retry_count` 并各追加一次重试审计。 |
| 持久化取消和收尾 | PG 真实库中过期运行可在新实例受理取消，最终 `STOPPED` 且 `retry_count=0`。H2 同时覆盖孤立的排队任务。 |
| 事务 B 栅栏 | H2 上验证另一实例在结果生成后提交取消，原执行者最终提交 `STOPPED`。HTTP 回归及终态 JSON 回读验证现有 v3 合同。 |

PG16 专用临时库 8 项、离线定向 55 项全部通过。使用确定性工作替身，无公网模型调用，标记 `PENDING_ONLINE_EVAL`。未进行全模块回归、巡检吞吐压测或中断不响应外部调用的线上演练。跨实例取消在工作检查点或租约到期时生效。

## 复现

PG 命令只指向一套全新空的回环专用库，库名 `zhkuagent_rulecheck_e2e`，使用原流程注入 `ZHKU_DB_PASSWORD` 并设置 `ZHKU_DB_URL`。不能使用共享演示库。

```powershell
mvn -pl knowledge -am '-Dsurefire.failIfNoSpecifiedTests=false' '-Dtest=RuleAgentTaskReliabilityTempDbTest' test
mvn -pl knowledge -am '-Dsurefire.failIfNoSpecifiedTests=false' "-Dzhku.rulecheck.evidenceDir=$env:TEMP" '-Dtest=RuleAgentTaskReliabilityJdbcTest,RuleAgentTaskStoreTest,RuleAgentTaskObserverContractTest,RuleAgentP0ReliabilityHttpTest,RuleAgentTaskHttpTest,HybridOnlineRuleAgentPipelineTest' test
```

`V27` 是增量迁移。回退时使用普通 Git revert 恢复应用代码，保留已应用的 Flyway 记录和可空列。若已经接受取消，先等待这些任务进入终态再回退应用，避免旧版本忽略待处理意图。
