# 单轮硬超时与槽位释放

基线为 `f9bdf769`。在干净源码上分别注入 30 秒阻塞检索桩和部分响应体回环夹具，保留两秒观察窗。旧调度在观察窗内没有触发运行中断，旧生成客户端在响应体读取超时用例中没有返回。基线调度用例使用旧版默认构造器，旧版缺少短执行预算入口。独立的既有定向回归在基线通过 57 项。

500 毫秒候选预算到期后，阻塞任务被中断，第二个任务取得执行许可，最终两层许可归还。独立用例验证用户取消、租约回收后旧轮次 CAS 丢弃、请求响应体读取限时，以及向量、重排、生成在途 HTTP 中断后恢复中断标记且只外发一次。观察窗用于判定资源能否及时退出，未据此估算生产延迟分位。

- 整轮定时器负责主动唤醒仍在等待的虚拟线程。
- HTTP 传输等待完整响应体并取消在途 future，单次超时与退避受同一截止点约束。
- 中断窗口关闭后再进行原有 CAS 写回，旧轮 CAS 被拒后不会更新新轮内存轨迹。

最终定向验收通过 105 项。新增 8 项连续复跑 5 轮，40 次执行全部通过。另跑 `agent-runtime` 全模块，42 项通过。既有 shutdown hook 用例在 Linux 硬编码 `java.exe`，干净基线复现入口缺失。用 Java 21 副本在 `bin/` 增加 `java.exe` 指向 `java`，并设置 Surefire 的 `-Djvm` 后执行完整模块，实际子进程退出和清理断言均通过。验收来自阻塞桩、内存仓储、H2 和回环 HTTP。真实 PG16、DashScope 公网链路和供应商侧取消效果为 `PENDING_ONLINE_EVAL`，全模块套件未运行。

## 一键复现

从仓库根目录用 Java 21 与 Maven 执行。

```bash
zhku_deadline_evidence_dir="$(mktemp -d)"
mvn -B -pl knowledge -am \
  -Dsurefire.failIfNoSpecifiedTests=false \
  "-Dzhku.rulecheck.evidenceDir=$zhku_deadline_evidence_dir" \
  -Dtest=RuleAgentRunDeadlineTest,DashScopeHttpDeadlineTest,RuleAgentTaskStoreTest,HybridOnlineRuleAgentPipelineTest,DashScopeHttpEmbeddingClientTest,DashScopeHttpRulePassageRerankerTest,DashScopeHttpRuleChatClientTest,AgentRunContextTest,AgentRunObservationIsolationTest,RuleAgentTaskObserverContractTest,RuleAgentTraceInspectCliTest,PersistentStudentTaskConfigurationTest,RuleHybridFusionAndConflictTest \
  test
```

将 `-Dtest` 缩为 `RuleAgentRunDeadlineTest,DashScopeHttpDeadlineTest` 可重复执行新增验证。
