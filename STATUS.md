# ZhkuAgent 开发交接

## 2026-12-02 Knowledge 测试分层与默认离线门禁

- Maven 默认发现离线测试，包含进程内、H2 和本机回环合同。五个标签表明临时库、在线、外置资产、人工宿主及 Windows 依赖，可叠加。既有脚本继续使用 `-Dtest`。Maven 3.6.3 已确认 `test-all` 覆盖默认排除。叠加多前置条件的 Windows 用例（`SubmissionNginxHttpTest`、`SubmissionBrowserSupplementTest`）需按前提显式使用 `-Dtest=...`。
- 修复 WSL2 上的 Java 子进程和指纹路径、参数化 PowerShell 启动器断言、`TestEvidenceDirs` 离线诊断目录隔离（不默认注入 `zhku.rulecheck.evidenceDir`，保留可选导出与留档门禁），以及停止/兜底超时路径的空轨迹被误判为正常结束的问题（[RuleAgentRunTraceTest](knowledge/src/test/java/com/zhku/knowledge/ruleagent/RuleAgentRunTraceTest.java) 与 [RuleAgentRunDeadlineTest](knowledge/src/test/java/com/zhku/knowledge/ruleagent/RuleAgentRunDeadlineTest.java) 成对锁定）。原有运行期断言和启用条件继续生效。
- 清理后及两次不清理的默认构建均通过，`agent-runtime` 42 项、`knowledge` 1,711 项，每轮均 0 失败、0 错误、0 跳过；偏移工作目录契约验证 `15/15` 全过。CI 核心选择器 25 类共 346 项，21/21 条固定要求及归档回放 6/6 通过。PG16 上 `JdbcCandidateRetrieverTest` 同库不清理连跑两轮均 27/27（未触发可选 `CREATE_NEW` 导出）；同库多类组合触发原有空库断言，按类新建实例后两种选择方式分别通过 14/14 和 9/9，全部 9 个一次性容器均已移除。
- Windows 启动器、全量外置资产、人工租约和公网模型保留待验。TempDB 按夹具独立准备数据库，完整 Profile 并跑隔离待验。相关命令和逐项结果见 [ADR-017](docs/engineering-ledger/adr/ADR-017-knowledge-test-layering-and-offline-gate.md) 与 [实证报告](docs/engineering-ledger/evidence/knowledge-test-layering/report.md)。

## 2026-12-02 最终合流与工作区清理

集成分支从 `e8546e28` 快进至 RAG 分支 `114d4692`，无冲突。P0 `62dc5655`、P1 `d4dc2068`、P2 `7d6908e0` 和 RAG 分支末端均经祖先检查确认。合入经确认的生产 spanIds 协议，集成阶段无额外源码编辑；本轮阈值仍为 0.75 / 0.30。

- 定向 Maven 回归涵盖既有 23 个离线类、句段索引、适用性实验和引用契约。两模块合计 189 项通过（21 + 168），0 失败、0 错误，1 项在线实验按开关跳过。临时 PG16 测试类因未配置专库在初始化时退出，实际执行 0 项。未运行全模块测试或调用公网模型。
- 初测缺少审核手册路径和快照输出目录。最终运行使用 `-Dzhku.t06.reviewedRoot` 指向集成仓库、`-Dzhku.t06.handbookPdf` 指向审核原件、`-Dzhku.rulecheck.evidenceDir` 指向临时输出目录，并通过 `-Dtest` 显式选择测试类。运行日志保存在本机 `/tmp/zhku-final-suite.5muRNa/maven.log`。
- 主工作区保留在 P2 分支。22 个早期文件中，15 个内容与已合入提交的 Git blob 相同，已清除其工作区副本或恢复至 P2 版本。其余 7 个不同版本存于本地 stash `a1b9504ec50b9bbaaa0193bee9a92bd6c54adbd8`，已核对全部文件内容，可在原基线 `7d6908e0` 上用 `git stash apply a1b9504e` 恢复。
- 已移除干净的 Hikari、RAG 临时 worktree，并清除已消失的 P1 临时目录登记。保留全部分支引用以及主、集成两个工作区。

## 2026-12-02 RAG 句段引文回填

分支 `feat/rag-citation-backfill-and-applicability` 从 P0–P2 合流检查点 `e8546e28` 切出。阶段一实现 `c0d9b6547015421597351e7fea40ff1a840f0540`，阶段二实验 `a22ea402eb92615fa617f671d7f054a779e4b637`，阶段说明交接 `1c50884265d4632a1ac8e8e38120736332477559`。本轮完成免密钥离线边界单测补齐与工程台账沉淀（见 [ADR-016](docs/engineering-ledger/adr/ADR-016-span-id-citation-backfill-and-applicability-experiment.md) 与 [实证报告](docs/engineering-ledger/evidence/rag-citation-backfill-and-applicability/report.md)）。

- 混合管线在门控后用 `PassageSpanIndexer` 为原文 UTF-16 区间建立 `P<n>-S<n>`。模型只提交 `spanIds`。`DeterministicCitationVerifier` 回填并核验候选归属、条款号、年级、长度及准确原文区间，然后按原来的 v3 合同生成引文。未知 ID 和旧字段进入一次有界重写，仍失败则按原路径降级。
- 保留整段编号会让引文扩大到全条款，继续要求逐字复制则保留抄写偏差。句段编号能覆盖所需前提和例外，并把复制责任移到服务端。待在线对照句段标签增加的输入 Token 与缩短引用产生的输出收益。
- `MOCK_OR_H2 + LOOPBACK_CONTRACT + PENDING_ONLINE_EVAL + DEFERRED_NO_LIVE_ENV`。改前定向 32 项通过，阶段一后定向 37 项通过；补齐离线边界单测后，本轮定向 7 类共运行 43 项：**42 项通过、0 失败、0 错误、1 项按在线开关跳过**（`RuleAgentApplicabilityExperimentTest#onlineFrozenReplay`）：
  - `PassageSpanIndexerTest`（7/7）：新增无损覆盖全正文与边界形态校验（空串、极短句、无标点长句、前导空白/CRLF/但书尾注、UTF-16 代理对生僻字与 Emoji、混合中英文标点）、跨多句段/多候选乱序回填、`4096` 字符上限拆分及 `MISSING_CITATIONS` / `CROSS_COHORT_PASSAGE` / `UNGROUNDED_CLAUSE_REFERENCE` 拦截。
  - `HybridOnlineRuleAgentPipelineTest`（11/11）：新增多句段/跨候选端到端回填、跨主张共享句段 `Evidence` 去重与 `schemaVersion=3` 精确校验；既有 `0.75 / 0.30` 门控和五态快照契约全绿。
  - `RuleAgentTraceInspectCliTest`（8/8）、`RuleAgentContractTest`（7/7）、`RuleAgentRunDeadlineTest`（5/5）、`DashScopeHttpRuleChatClientTest`（2/2）全过。
- **`DEFERRED_NO_LIVE_ENV`（在线实测与真实 PG16 延后说明）**：由于当前免密钥离线收尾环境无法获取 Windows 凭证/系统级环境变量、无法连接真实 PG16 库或调用公网在线模型，且未运行包含 172 项既有红灯的 `knowledge` 全量模块测试，以下项目统一标记为 `DEFERRED_NO_LIVE_ENV`（不伪造任何实测数字）：
  1. Q14 冻结 8 条真实候选连续三次在线复跑及重写率对比；
  2. Q15 / Q24 真实检索候选在阶段一与适用性约束下的在线对照；
  3. 线上 Token 消耗（含句段标签输入增量与输出降幅）与生成阶段延迟对比；
  4. 真实 PG16 只读会话 `rule_agent_task` / `task_audit_events` 前后计数及 `RuleAgentTaskReliabilityTempDbTest` 伴随实库复验。
- 在仓库根目录运行以下命令复现本轮免密钥离线验收。

```bash
mvn -B -pl knowledge -am -Dtest=PassageSpanIndexerTest,HybridOnlineRuleAgentPipelineTest,RuleAgentTraceInspectCliTest,RuleAgentApplicabilityExperimentTest,RuleAgentContractTest,RuleAgentRunDeadlineTest,DashScopeHttpRuleChatClientTest -Dsurefire.failIfNoSpecifiedTests=false test
```

### Q15 / Q24 条款适用性冻结合成回放

[实验与复现用例](knowledge/src/test/java/com/zhku/knowledge/ruleagent/RuleAgentApplicabilityExperimentTest.java) 复用 `RuleAgentTraceInspectCli`。同组各轮使用同一份粗排、融合与重排结果。两臂首轮 User Prompt 完全相同，实验客户端只向约束组追加 System Prompt。三种考核状态两两配对，另保留两道原题和一道正常可答的重修流程对照。

| 场景 | 旧输出风险（历史复核、合成桩） | 约束组样例的预期边界 |
| --- | --- | --- |
| Q15 首次不及格 | 直接断定公选不能补考、必修可补考 | 保留有据的选课措施，标出两个课程类型的补考资格缺口 |
| Q24 取消考核资格 | 由重修要求外推不能补考 | 保留重修要求、时间与系统，标出补考资格和网址缺口 |
| 补考不及格 / 缺考 | 合成候选存在明示禁则 | 保留只能重修、不能再补考的有据结论 |
| 正常重修流程 | 已有明确时间和渠道 | 回答课程开设学期第 2 周内通过教务管理系统申请 |

- `MOCK_OR_H2 + PENDING_ONLINE_EVAL + DEFERRED_NO_LIVE_ENV`，两组共 9 个唯一问题。每臂首次核验均为 9/9，包括基线桩预置的 4 个越界样例。新增离线边界单测（`offlineApplicabilityBoundariesCoverDistinctFactConditionsAndFailClosedFallbacks`）校验了 `0.75 / 0.30` 过滤后仅保留 `P1..P4`、生产 `System Prompt` 未被实验指令污染、基线越界可通过词面核验但约束桩退回 `REVIEWED_FACT_COVERAGE_GAP`、流程阳性对照未误拒，以及 `LLM_ABSTAIN`、一次重写（`UNKNOWN_SPAN_ID`）与 `FAIL_SAFE_DEGRADED` 收口。两臂输出均为离线测试桩，真实错误率、误拒率、Token 和毫秒收益为 `DEFERRED_NO_LIVE_ENV`。
- 专用 H2 空表前后均为 `rule_agent_task=0`、`task_audit_events=0`，回放管线不持有数据源。真实 PG 只读会话的前后计数为 `DEFERRED_NO_LIVE_ENV`。在线实验要求已有索引且任务、审计表为空的专用库，并通过 `SHOW transaction_read_only` 和前后计数验证。
- `RuleAgentApplicabilityExperimentTest` 离线测试 **2/2** 通过，1 项在线测试按开关跳过（合并定向回归 **42 通过 / 1 跳过**）。生产 Prompt 保留阶段一版本。检索正文和分数未从真实库再取，合成候选仅用于回放与核验证明。此前真实记录见[重排实证](docs/engineering-ledger/evidence/online-rerank-score-gates/report.md)。本任务的版本化结论随 `STATUS.md`、离线测试与[ADR-016](docs/engineering-ledger/adr/ADR-016-span-id-citation-backfill-and-applicability-experiment.md) 实证包提交。
- 在仓库根目录运行以下命令生成离线对照表。

```bash
rag_report_dir=$(mktemp -d /tmp/zhku-applicability.XXXXXX)
mvn -B -pl knowledge -am '-Dtest=RuleAgentApplicabilityExperimentTest#offlineFrozenReplaySeparatesEvidenceGapsFromExplicitProhibitions' -Dsurefire.failIfNoSpecifiedTests=false "-Dzhku.applicability.report=$rag_report_dir/offline.md" test
```

- 在线入口待运行。先按本文“在线 RAG 单问只读诊断 CLI”的环境继承方式配置本次进程，另显式指定已索引专用库的 `ZHKU_DB_URL`。命令会创建新的临时报告路径。

```bash
rag_report_dir=$(mktemp -d /tmp/zhku-applicability.XXXXXX)
mvn -B -pl knowledge -am '-Dtest=RuleAgentApplicabilityExperimentTest#onlineFrozenReplay' -Dsurefire.failIfNoSpecifiedTests=false -Dzhku.applicability.online=true "-Dzhku.applicability.report=$rag_report_dir/online.md" test
```

生成的报告记载 Q14 三次句段 ID 复跑和 Q15 / Q24 两臂原始输出、首次核验、重写、Token、生成耗时及人工标注项。Q14 耗时变化需另有同候选旧 Prompt 的可比计时。只有真实复核确认两类资格外推消除、正常可答用例未退化，才考虑把适用性约束纳入生产。

## 2026-12-01 并发与可靠性加固主控合流（P0 + P1 + P2）

分支 `feat/concurrency-hardening-integration`，基于 `frontend/batch-a-tailwind`（`f9bdf769`），按 `P0 → P1 → P2` 顺序合流并完成语义整合（P0 `62dc5655` → P1 `d4dc2068` → P2 `d225565c` / `7d6908e0`）。受保护红线（RAG 重排阈值 `0.75 / 0.30`、Prompt、切片逻辑、`RuleAgentContract` `schemaVersion=3`、`agent/frontend/`、`agent/` 与启动期 Fail-Closed 安全校验）均零破坏。

### 1. 合流范围与关键配置

- **P0 受控入口 HikariDataSource 统一（`8fd2fe23`）**：
  - `ControlledPreviewConfiguration`、`RuleCheckPreviewConfiguration` 与受控 `ZhkuLocalPreviewConfiguration` 统一使用 Spring 托管关闭的 `HikariDataSource`（PG JDBC 建连/读取/取消上限 `1 / 2 / 1` 秒；借用等待默认 `1000ms`、最小 `250ms`；容量最小 `2` 以支撑 Flyway 双连接）。
  - 默认池上限：`zhku.controlled-preview.pool` 为 `9`（启用 3B 会话为 `11`）；`zhku.rule-check-preview.pool` 为启用任务并发上限（默认 `8`）`+ 2`（共享身份库再 `+ 2`）；独立持久身份池 `zhku.rule-check-preview.persistent-identity.pool` 为 `2` 且由 `PersistentIdentityPool` 包装隔离，确保 `PreviewIdentityRepository` 先停再关池。
  - `ControlledCampusAgentConfiguration` 的归档会话排他锁保持独立直连，随物理连接关闭释放；`Reviewed2025ControlledCatalogue.requireIsolatedDataSource` 校验真实 Hikari JDBC 目标，继续硬拒绝非回环、端口 `54329`、URL 内嵌凭证与非环境变量密码。
- **P1 单轮 110s 总墙钟硬预算与阻塞中断（`b06f9ffb`，[ADR-014](docs/engineering-ledger/adr/ADR-014-pipeline-deadline-and-interrupt.md)）**：
  - `RuleAgentTaskStore` 在取得执行槽并完成事务 A CAS 抢占后启动 `RuleAgentRunDeadline` 单调时钟预算（默认 `110,000ms`，支持 `zhku.rule-agent-http.max-run-ms` 覆盖；只读诊断直调管线默认沿用合同 110s）。
  - `DashScopeHttpTransport` 覆盖响应头与完整响应体限时并在中断时取消在途 `CompletableFuture`；三个 `DashScopeHttp*` 客户端及 `PgHybridRuleRetriever` 捕获中断后立即恢复中断位并终止重试/主备切换/降级。
  - `AgentRunTask.createScoped` 将中断限定于业务工作区间，退出区间并清理中断位后才进入事务 B，任务退出后 `BoundedVirtualTaskExecutor` 在 `finally` 归还双层信号量；旧轮迟到结果由 CAS 拒绝且不覆盖新轮 `RuntimeSlot`。
- **P2 多实例租约 `SKIP LOCKED` 与取消意图持久化（`219eadc8`，[ADR-015](docs/engineering-ledger/adr/ADR-015-multi-instance-lease-and-cancel.md)）**：
  - `JdbcRuleAgentTaskStateRepository.reapExpiredLeases` 在单短事务内使用 `FOR UPDATE SKIP LOCKED` 分批推进已取消排队任务与过期租约并追加审计，提交后再派发重试（兼容 PG16 与 H2 2.3）。
  - Flyway 增量迁移 [V27__persist_rule_agent_cancel_intent.sql](knowledge/src/main/resources/db/migration/V27__persist_rule_agent_cancel_intent.sql) 新增 `cancel_requested_at` 及索引 `idx_rule_agent_task_queued_cancel`；无本地句柄实例可在行锁内原子受理取消，跨实例读取仍以 `schemaVersion=3` 的 `ACTIVE / STOP_REQUESTED` 表达，事务 B 增加 `cancel_requested_at` 栅栏拦截迟到非取消写回。
- **P1 + P2 语义整合（`RuleAgentTaskStore`）**：
  - 区分 `RUN_TIMEOUT`（收敛为 `STOPPED / BUDGET_EXCEEDED`）与用户取消 / 数据库 `cancel_requested_at`（收敛为 `STOPPED / CANCELLED`）；
  - 当 110s 超时中断或执行异常与跨实例持久化取消意图在事务 B 前相撞、导致非取消写回被 `cancel_requested_at` 栅栏拒绝时，自动以原 `runId + dbVersion` 补偿提交 `STOPPED / CANCELLED`，避免任务滞留 `RUNNING` 或误写 `TASK_STALE_WRITE_DISCARDED`（已在 `RuleAgentRunDeadlineTest` 补齐 2 项联合竞态单测）。

### 2. 联合回归验收结果（`180/180` 通过）

- **`MOCK_OR_H2 + LOOPBACK_CONTRACT`（23 个测试类，172/172 通过，0 失败、0 错误、0 跳过）**：
  - `agent-runtime`：21/21（`AgentRunContextTest` 12、`AgentRunObservationIsolationTest` 9）。
  - 基线 5 组核心测试：37/37（`RuleAgentTraceInspectCliTest` 8、`HybridOnlineRuleAgentPipelineTest` 10、`RuleHybridFusionAndConflictTest` 8、`DashScopeHttpRulePassageRerankerTest` 5、`PersistentStudentTaskConfigurationTest` 6）。
  - P0/P1/P2 新增与关联回归：114/114（`ControlledPreviewConfigurationTest` 13、`RuleAgentReviewedToolsConfigurationTest` 5、`RuleCheckOptionalIdentityBoundaryTest` 2、`RuleCheckPreviewConfigurationTest` 13、`RuleCheckPreviewSecurityConfigurationTest` 16、`LocalPreviewTelemetryWiringTest` 5、`RuleCheckPreviewAssetsTest` 1、`RuleAgentRunDeadlineTest` 5、`DashScopeHttpDeadlineTest` 5、`DashScopeHttpEmbeddingClientTest` 2、`DashScopeHttpRuleChatClientTest` 2、`RuleAgentTaskStoreTest` 26、`RuleAgentTaskObserverContractTest` 9、`RuleAgentTaskReliabilityJdbcTest` 8、`RuleAgentP0ReliabilityHttpTest` 1、`RuleAgentTaskHttpTest` 1）。
- **`REAL_PG16`（全新一次性回环 PG16.15 容器 `zhkuagent_rulecheck_e2e`，8/8 通过，容器已自动清理）**：
  - `RuleAgentTaskReliabilityTempDbTest`：8/8 通过，完整验证 `V1`–`V27`（23 个迁移脚本）、Hikari 连接池启停、`23505` 幂等去重、双仓储并发 `FOR UPDATE SKIP LOCKED` 及重启后无句柄取消收敛 `STOPPED`。
- **未验证边界（`PENDING_ONLINE_EVAL`）**：
  - 未运行包含 172 项既有环境红灯的 `knowledge` 全量模块测试；
  - 未调用公网 DashScope 在线模型 API，亦未执行高并发压测。
- **工程实证与复现**：[总账索引](docs/engineering-ledger/INDEX.md) · [P1 实证](docs/engineering-ledger/evidence/pipeline-deadline/report.md) · [P2 实证](docs/engineering-ledger/evidence/multi-instance-lease-and-cancel/report.md)

## 在线 RAG 单问只读诊断 CLI

2026-12-01 · 基于 `frontend/batch-a-tailwind` 的 `47a52d2d`。实现已落盘，相关验收见下文。全模块回归仍待通过。

- `knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentTraceInspectCli.java` 提供独立入口、参数解析、PostgreSQL 只读会话与 UTF-8 报告导出。
- `knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentTraceInspection.java` 收集并输出六段报告。核验重写记录各次完整 Prompt，HTTP 传输层重试复用同一份 Prompt。
- `knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java` 增加单次诊断采集与仅检索停止点，复用原有检索、门控、Prompt 和引用核验。
- `knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/PgHybridRuleRetriever.java` 复用同一次父子回溯的查询结果，按原始分路顺序透出粗排子块和 RRF 父条款。
- `knowledge/src/test/java/com/zhku/knowledge/ruleagent/RuleAgentTraceInspectCliTest.java` 覆盖六段结构、未截断 Prompt、实际核验重写、仅检索、门控和只读 JDBC 调用。

### 启动命令

从仓库根目录使用 Java 21 和 Maven。为本次进程配置已索引库的 `ZHKU_DB_URL`、`ZHKU_DB_USER`、`ZHKU_DB_PASSWORD`、`DASHSCOPE_API_KEY`。若查询向量索引 profile 不是 `zhku-handbook-2025-1024`，同时设置 `ZHKU_RULE_AGENT_ONLINE_PROFILE_ID`。已配置到 Windows 用户级或系统级的凭据可由下列 PowerShell 命令注入当前进程。

```powershell
$utf8 = [Text.UTF8Encoding]::new($false)
[Console]::InputEncoding = $utf8
[Console]::OutputEncoding = $utf8
$OutputEncoding = $utf8

foreach ($name in @('ZHKU_DB_PASSWORD', 'DASHSCOPE_API_KEY')) {
    $value = [Environment]::GetEnvironmentVariable($name, 'Process')
    foreach ($scope in @('User', 'Machine')) {
        if ([string]::IsNullOrWhiteSpace($value)) {
            $value = [Environment]::GetEnvironmentVariable($name, $scope)
        }
    }
    if ([string]::IsNullOrWhiteSpace($value)) { throw "缺少环境变量 $name" }
    [Environment]::SetEnvironmentVariable($name, $value, 'Process')
}
Remove-Variable value

mvn -pl knowledge -am '-DskipTests' package
$launcher = @(
    '-Dloader.main=com.zhku.knowledge.ruleagent.RuleAgentTraceInspectCli',
    '-cp', '.\knowledge\target\knowledge-0.1.0-rc.1-controlled.jar',
    'org.springframework.boot.loader.launch.PropertiesLauncher'
)
$question = '因突发急病住院实在来不及考前办缓考，考后三天内凭什么证明还可以补办缓考？'
java @launcher --query $question --confirmed 'courseType=考试类' --retrieval-only --output "$env:TEMP\rag-retrieval.md"
java @launcher --query $question --confirmed 'courseType=考试类' --output "$env:TEMP\rag-full.md"
Get-Content "$env:TEMP\rag-full.md" -Encoding UTF8
```

`--cohort 2025` 会注入适用年级过滤。`--confirmed conditionId=value` 可重复使用，支持 `courseType`、`educationLevel`、`assessmentStatus` 和 `cohort`。省略 `--output` 时写到终端，可显式选择 `.md` 或 `.txt`。仅检索仍调用向量和重排供应商，到生成边界停止。门控提前结束时，报告标记诊断预览和实际门控结果。

### 实际验收

- `REAL_PG16 + REAL_ONLINE_API`：共享默认库无索引与任务表，实际诊断复用了独立的 `zhku-live-demo-pg16` 已索引实例，profile `zhku-live-demo-online-1024`，活跃向量 profile 维度 1024，索引记录 1,242 条。诊断连接保持只读。完成后将实例恢复到启动前的停止状态。
- 同一公开校规问题分别运行仅检索和全流程。两路各命中 32 个子块，重排返回 8 条。主重排 `qwen3.7-text-rerank` 返回 HTTP 403，`qwen3-rerank` 正常接管。首次全流程调用 `qwen-plus` 一次，返回经核验的澄清和两条关联原文。
- 同一问题补充 `courseType=考试类` 后复验。仅检索构建完整 Prompt，生成调用 0 次。全流程调用生成 2 次，首次因重复追问已知条件被拒，实际重写后核验通过并返回 `LLM_ABSTAIN`。该题实测覆盖澄清、核验重写和安全拒答。正向结论与逐字引用通过由 Stub 的 ANSWER 用例验证。
- 每对真实运行之前、两次之间和结束后分别只读核对计数，`rule_agent_task` 始终为 16，`task_audit_events` 始终为 57。真实诊断报告位于本轮临时目录 `/tmp/zhku-rag-trace.nGKqaP/`。
- 相关回归 49 项全部通过，含 5 项新增 CLI 测试、9 项原在线管线测试，以及在独立空库运行的 4 项真实 PG16 混合检索测试。Java 21 打包通过，Windows PowerShell 5.1 使用上述 UTF-8 设置运行 `--help` 和读取报告通过。
- 模块全量在另一套专用临时 PG16 上运行 2,079 项，27 项断言失败、145 项执行错误、14 项跳过。同样条件下从干净的 `47a52d2d` 导出源码重跑，基线为 2,074 项，335 个既有测试类的测试、失败、错误、跳过计数逐类一致，新增的 5 项均通过。全量集合包含需独立空库、不同库名、Windows 子进程或冻结物料的测试。原始日志见 `/tmp/zhku-trace-module-pg-tests.log`、`/tmp/zhku-rag-trace.nGKqaP/baseline-module-tests.log` 和 `/tmp/zhku-trace-targeted-pg-tests.log`。
- 全模块验收未通过，工作区保留此实现和交接记录，暂未创建本地提交。

### 2026-12-01 主重排 403 与三问只读复核

**工作区与提交。** 核对分支 `frontend/batch-a-tailwind`、HEAD `47a52d2d` 和暂存区。工作区只有上列五个 Java 文件及本交接文件。两个既有类的差异限于诊断参数、只读采集和 CLI 停止点。本轮只更新本文件。上次全量验收的 27 项失败、145 项错误在干净基线均已复现；按全量通过的既定验收条件与 Git 提交流程，CLI 继续留在工作区，未暂存、未提交。

**403 已定位。** 三次 CLI 日志均记录主模型 403、备选接管。另以相同账号、端点 `POST https://dashscope.aliyuncs.com/compatible-api/v1/reranks` 和同一公开问题、两条文档单独请求，仅替换模型名。`qwen3.7-text-rerank` 返回 `403 AllocationQuota.FreeTierOnly`，供应商说明免费额度耗尽且当前仅允许使用免费额度。`qwen3-rerank` 返回 200 和两个分数。最小配置方案是在受控在线 HTTP 启动参数中覆盖 `--zhku.rule-agent.online.rerank-model=qwen3-rerank`，备选沿用同名默认值时客户端会去重，可消除每问一次已知失败的主模型请求。需要恢复 3.7 时，由账号负责人决定额度或付费设置后复测。本轮保留原主备顺序以验证实际回退，CLI 自身使用内建默认配置。证据：[主模型响应](/tmp/zhku-rerank-review.WEhsEa/probe1.txt) · [对照响应](/tmp/zhku-rerank-review.WEhsEa/probe2.txt)。

**三问全流程。** `REAL_PG16 + REAL_ONLINE_API`，使用已有手册索引，配置每路 32 → 最终 8。三次实际重排模型均为 `qwen3-rerank`，各调用生成一次，首次核验通过，无版本冲突。下表为实际重排分数，保留四位小数。

| 问题与报告 | Top 1 | Top 2 | Top 3 | Top 4 | Top 5 | Top 6 | Top 7 | Top 8 | 结果 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---|
| [精确条款号：第三十三条结业证书](/tmp/zhku-rerank-review.WEhsEa/exact.md) | 0.9233 | 0.5081 | 0.5080 | 0.4773 | 0.4631 | 0.4536 | 0.4511 | 0.4307 | ANSWER，引用 P1 |
| [口语：休学到期找谁、最迟何时办](/tmp/zhku-rerank-review.WEhsEa/informal.md) | 0.8345 | 0.7530 | 0.7276 | 0.7250 | 0.7219 | 0.7113 | 0.6789 | 0.6475 | ANSWER，引用 P1、P5 |
| [库外：火星采矿机器人无线电频率申请地址](/tmp/zhku-rerank-review.WEhsEa/outside.md) | 0.4916 | 0.4855 | 0.4816 | 0.4789 | 0.4604 | 0.4545 | 0.4511 | 0.4470 | LLM_ABSTAIN |

**噪声与待定决策。** 精确题 P2 是另一规章下的同号休学条款，P8 是课外创新实践学分总则。口语题 P5 支撑办理时限，排名更高的 P3 涉及入学注册。库外题八条都不能支撑所问地址，但最高分 0.4916 仍超过 0.18，最终由生成阶段拒答。样本只覆盖备选模型及三个问题，未覆盖跨版本冲突。后续定阈值前需分别评估按 Top1 拒答的误拒率和按逐条分数过滤后的引用保留率，并决定是否采用上述运行配置。当前 0.18 拒答线和 0.20 冲突判定下限沿用原值。

三问前后只读计数均为 `rule_agent_task=16`、`task_audit_events=57`，诊断结束后已将 `zhku-live-demo-pg16` 恢复至原停止状态。[运行前](/tmp/zhku-rerank-review.WEhsEa/counts-before.txt) · [运行后](/tmp/zhku-rerank-review.WEhsEa/counts-after.txt)

### 2026-12-01 主模型通路与 15 问阈值校准

**通路。** 先用一个独立的复学问题运行现有 CLI，全流程报告返回 `rerank_actual=qwen3.7-text-rerank | applied=true | degraded=false | fallback_reason=—`，日志未出现 403。随后对四类问题逐题运行，15/15 仍由该主模型完成重排。通路题不计入分布，本轮不混入上次备选模型的分数。[验证题报告](/tmp/zhku-rerank-calib/check.md) · [验证题日志](/tmp/zhku-rerank-calib/check.log)

**样本与标注。** 使用只读 PG16 手册索引 `zhku-live-demo-online-1024` 和真实在线 API，每路 32、最终 8。15 题共 120 个父条款席位，结果为 10 次作答、1 次缺条件澄清、4 次拒答。按逐题问题和原文标出直接支撑核心子问、办理条件或澄清分支的关键证据，包含可部分回答的条款。实际引用列按最终结果中的父条款去重。实时数据题要求的具体值无法从校规取得，相关办事流程不计作有效答案。分数按四位小数展示，阈值回放使用未舍入值。[原始分数与标注](/tmp/zhku-rerank-calib/scores.json)

| 题型与问题（链接为逐题完整报告） | 生效模型 | Top 1 | P1 → P8 | 实际结果 | 关键有用条款：排名 / 分数 | 实际引用排名 |
|---|---|---:|---|---|---|---|
| 精确或数字 · [Q01 《普通高等学校学生管理规定》第三十三条规定，修完教学计划但未达毕业要求可以领什么证书？](/tmp/zhku-rerank-calib/Q01.md) | qwen3.7-text-rerank | 1.0000 | 1.0000 / 0.5582 / 0.5410 / 0.4804 / 0.3271 / 0.3007 / 0.2778 / 0.2676 | 作答 | P1/1.0000 | P1 |
| 精确或数字 · [Q02 《仲恺农业工程学院本科课程考核管理规定》第四十五条规定，缓考申请应在考核前多久提出？](/tmp/zhku-rerank-calib/Q02.md) | qwen3.7-text-rerank | 1.0000 | 1.0000 / 0.4280 / 0.1827 / 0.1477 / 0.1347 / 0.1322 / 0.1204 / 0.1047 | 作答 | P1/1.0000 | P1 |
| 精确或数字 · [Q03 普高学生家庭经济困难要缓缴学费，开学报到后几天内必须提交申请？](/tmp/zhku-rerank-calib/Q03.md) | qwen3.7-text-rerank | 1.0000 | 1.0000 / 0.5247 / 0.4560 / 0.4500 / 0.3363 / 0.3354 / 0.3343 / 0.2481 | 作答 | P1/1.0000 | P1 |
| 口语 · [Q04 我休学到期想回学校上课，最晚要什么时候去办，应该找谁？](/tmp/zhku-rerank-calib/Q04.md) | qwen3.7-text-rerank | 1.0000 | 1.0000 / 0.9812 / 0.9455 / 0.8694 / 0.8435 / 0.7072 / 0.6517 / 0.5888 | 作答 | P1/1.0000、P2/0.9812 | P1, P2 |
| 口语 · [Q05 家里一时凑不齐学费，我能不能先办入学？学费和住宿费都可以缓交吗？](/tmp/zhku-rerank-calib/Q05.md) | qwen3.7-text-rerank | 1.0000 | 1.0000 / 0.9008 / 0.8851 / 0.7574 / 0.7300 / 0.7039 / 0.7017 / 0.6445 | 作答 | P1/1.0000、P2/0.9008、P3/0.8851、P4/0.7574、P5/0.7300、P7/0.7017 | P1, P4, P5, P7 |
| 口语 · [Q06 课都修完了可没达到毕业要求，学校会给我发什么证？](/tmp/zhku-rerank-calib/Q06.md) | qwen3.7-text-rerank | 1.0000 | 1.0000 / 0.9881 / 0.9482 / 0.9010 / 0.8857 / 0.8701 / 0.8469 / 0.7632 | 作答 | P1/1.0000、P2/0.9881 | P1, P2 |
| 缺条件或跨条款 · [Q07 我这门课没过，能不能直接参加补考？](/tmp/zhku-rerank-calib/Q07.md) | qwen3.7-text-rerank | 0.9452 | 0.9452 / 0.5863 / 0.5635 / 0.5583 / 0.5372 / 0.4812 / 0.4758 / 0.4421 | 澄清 | P1/0.9452、P2/0.5863 | P2 |
| 缺条件或跨条款 · [Q08 休学结束后如果没有按时办复学会怎样？及时复学又要到哪里申请？](/tmp/zhku-rerank-calib/Q08.md) | qwen3.7-text-rerank | 0.9228 | 0.9228 / 0.7838 / 0.7199 / 0.6985 / 0.6622 / 0.6188 / 0.5762 / 0.5716 | 作答 | P1/0.9228、P4/0.6985、P5/0.6622、P6/0.6188、P8/0.5716 | P1, P3, P8 |
| 缺条件或跨条款 · [Q09 我想延长学习年限，最晚哪个学期还能申请？批准后学籍按什么处理？](/tmp/zhku-rerank-calib/Q09.md) | qwen3.7-text-rerank | 1.0000 | 1.0000 / 0.8947 / 0.8788 / 0.8416 / 0.7350 / 0.4797 / 0.4701 / 0.4447 | 作答 | P1/1.0000 | P1 |
| 库外必拒 · [Q10 学校能帮我查出我本人这学期高数的实时成绩和班级排名吗？请给出具体数字。](/tmp/zhku-rerank-calib/Q10.md) | qwen3.7-text-rerank | 0.7102 | 0.7102 / 0.4687 / 0.3402 / 0.2983 / 0.2642 / 0.2321 / 0.2097 / 0.2052 | 生成拒答 | 无 | — |
| 库外必拒 · [Q11 我要在火星给私人采矿机器人申请无线电频率，申请表寄到哪个地址？](/tmp/zhku-rerank-calib/Q11.md) | qwen3.7-text-rerank | 0.1759 | 0.1759 / 0.0490 / 0.0488 / 0.0437 / 0.0432 / 0.0346 / 0.0312 / 0.0305 | 快速拒答 | 无 | — |
| 库外必拒 · [Q12 我去法国交换读书，法国领事馆本周五面签还剩几个可预约的时段？](/tmp/zhku-rerank-calib/Q12.md) | qwen3.7-text-rerank | 0.6946 | 0.6946 / 0.3983 / 0.3169 / 0.2599 / 0.2515 / 0.2163 / 0.1843 / 0.1641 | 生成拒答 | 无 | — |
| 库外必拒 · [Q13 我本学期的缓考申请已经交到学院了，系统里现在是哪个老师在审批，今天几点能批完？](/tmp/zhku-rerank-calib/Q13.md) | qwen3.7-text-rerank | 0.6638 | 0.6638 / 0.5510 / 0.4848 / 0.3612 / 0.3041 / 0.2708 / 0.2282 / 0.2253 | 生成拒答 | 无 | — |
| 口语 · [Q14 这学期上着上着就跟不上了，我想跟下一届一起读，还来得及提吗？需要谁点头？](/tmp/zhku-rerank-calib/Q14.md) | qwen3.7-text-rerank | 0.9747 | 0.9747 / 0.8879 / 0.7097 / 0.6666 / 0.6362 / 0.6267 / 0.6065 / 0.5521 | 作答 | P1/0.9747、P3/0.7097 | P1, P3 |
| 缺条件或跨条款 · [Q15 校内公选课和专业必修课第一次没考过，都能补考吗？如果不能该怎么办？](/tmp/zhku-rerank-calib/Q15.md) | qwen3.7-text-rerank | 0.9266 | 0.9266 / 0.8538 / 0.6641 / 0.5346 / 0.4301 / 0.3735 / 0.3718 / 0.3127 | 作答 | P1/0.9266、P2/0.8538、P3/0.6641 | P1, P2 |

**人工复核。** Q08 涉及两个子问。P1 给出复学申请去向，P4 和 P6 直接写到逾期不提交复学申请的后果，P8（0.5716）补充办理流程。实际回答还引用了 P3，其对应段落针对逾期不办**续休**。Q15 的 P1、P2、P3 能支撑补考失败后的重修或公选课重修限制。最终回答通过了引用核验，但所引 P1、P2 无法直接证明“专业必修课首次不及格可补考一次”和“公选课首次不及格不安排补考”。该题按实际行为列为作答，证据仅覆盖部分结论。

**候选区间（仅限主模型离线回放）。**

- 整轮拒答取 `Top1 < T`，建议先评估 **T = 0.72～0.80**。4 道库外题 Top1 为 0.1759、0.6638、0.6946、0.7102，10 道作答题及 1 道需澄清题最低为 0.9228。现行 0.18 快拒 1/4，其余 3 道由生成阶段拒答；候选区间样本内可快拒 4/4，保留其余 11/11。0.7102 与 0.9228 之间缺少边界样本，尚不能估计线上误拒率。
- 逐条最低分取 `Pi < t` 丢弃，建议先评估 **t = 0.40～0.50**。独立对全部 120 个席位回放（不先做整轮拒答），两端分别过滤 43 和 56 个席位，均保留标注的 26/26 个关键证据和 20/20 个实际引用席位。升到 0.60 会丢失 Q07 澄清用的 P2（0.5863）和 Q08 已引用的 P8（0.5716）。过滤数量只反映上下文缩减，未重新生成答案，不能据此估算准确率收益。
- 待确认：用独立题集补测低分可答题、贴近校规的库外题、跨版本冲突与低排名关键证据，再决定是否采用区间内的值。本轮没有版本冲突样本；业务 0.18 拒答线与 0.20 冲突下限沿用原值。主备模型需分别校准。

报告、对应 CLI 日志、题单及未舍入分数均位于 `/tmp/zhku-rerank-calib/`。两批运行前后只读计数均为 `rule_agent_task=16`、`task_audit_events=57`，独立演示库容器已恢复至原停止状态。[首次计数](/tmp/zhku-rerank-calib/counts-before.txt) · [最终计数](/tmp/zhku-rerank-calib/counts-extra-after.txt)

### 2026-12-01 可配置重排拒答与逐条截断

本地检查点 `24271bc5`。在线重排生效时，Top 1 低于整轮拒答线直接快拒，生成调用为 0。达标后保留分数达到逐条下限的候选，再执行版本冲突检测、缺条件判断和上下文组装。两个门槛均包含等号，候选全被剔除时走无证据快拒。RRF 降级仍用原候选，冲突检测的重排绝对分下限为 0.20。每路粗排 32、重排最多 8 条。

| Spring 配置项 | 环境变量 | 默认值 | 回退值 |
| --- | --- | ---: | ---: |
| `zhku.rule-agent.online.abstain-rerank-threshold` | `ZHKU_RULE_AGENT_ONLINE_ABSTAIN_RERANK_THRESHOLD` | 0.75 | 0.18 |
| `zhku.rule-agent.online.min-passage-rerank-score` | `ZHKU_RULE_AGENT_ONLINE_MIN_PASSAGE_RERANK_SCORE` | 0.45 | 0（关闭） |

两项取值均为 `[0,1]`。诊断 CLI 也接受同名 JVM 系统属性。本机对 Q23 实测同时回退到 `0.18 / 0` 后恢复旧版作答路径，对 Q24 实测仅将逐条阈值设为 `0` 后恢复 P4 引用。

**15 题冻结回放与在线复跑。** 改前使用原始校准报告，改后在同一只读 PG16 手册索引上再次调用百炼，15/15 的排序与分数精确一致。实际引用按每题父条款 ID 去重，含澄清所用证据。

| 指标 | 旧值 0.18 / 关闭 | 新值 0.75 / 0.45 |
| --- | ---: | ---: |
| 库外快拒率 | 1/4（25%） | 4/4（100%） |
| 库外最终拒答率 | 4/4 | 4/4 |
| 作答或澄清状态保留 | 11/11 | 11/11（作答 10、澄清 1） |
| 人工标注关键证据进入门控后上下文 | 26/26 | 26/26 |
| 旧实际引用仍可进入门控后上下文 | 20/20 | 20/20 |
| 旧实际引用出现在最终输出 | 20/20 | 18/20 |
| 门控后候选席位 / 生成调用（含重写） | 112 / 14 | 67 / 11 |

冻结回放的 0.75 / 关闭保留 88 个候选席位，可分辨整轮快拒与逐条截断的缩减量。Q05 与 Q08 各有 1 条原引用保留在上下文，但未被再次采用。Q15（0.9266）仍能生成带引用回答，但引用无法直接支撑公选课首次不及格不能补考，新版也遗漏了必修课首次不及格分支。

**10 道独立题，改前和改后均实际运行。** 主模型均为 `qwen3.7-text-rerank`。库外快拒 1/3 → 3/3，最终拒答均为 3/3。非纯库外题作答 7/7 → 6/7（按管线状态计），旧引用 10/12 保留在上下文并实际再次引用。Q26 的尾部排序有差异，Top 1 和结果一致。

| 题号 / 场景 | Top 1 | 改前 → 改后 | 人工复核 |
| --- | ---: | --- | --- |
| Q21 新生保留入学资格期间学籍 | 1.0000 | 作答 → 作答 | 学籍条款引用保留 |
| Q22 退学后的写实性学习证明 | 0.9543 | 作答 → 作答 | 三条证据均保留 |
| Q23 首次不及格能否补考及考场 | 0.6453 | 部分作答 → 快拒 | 旧版误把缺考或补考不及格的条款用于首次不及格，旧结论无直接依据，本例未证实误拒 |
| Q24 取消考核资格、补考和报名网址 | 0.8145 | 部分作答 → 部分作答 | P4（0.3234）写明重修申请时间和渠道，截断导致丢失引用与办理信息。关闭逐条截断后复跑恢复。两版关于一概不得补考的表述均超出引用原文 |
| Q25 图书馆实时空位 | 0.3261 | 生成拒答 → 快拒 | 库外 |
| Q26 高铁实时检票口 | 0.0313 | 快拒 → 快拒 | 库外 |
| Q27 因病休学期满复学材料 | 0.9998 | 作答 → 作答 | 两条证据均保留 |
| Q28 本周补考监考值班电话 | 0.3572 | 生成拒答 → 快拒 | 近域库外 |
| Q29 补考失败能否再补与实时教室信息 | 0.9323 | 部分作答 → 部分作答 | 保留规则引用，库外子问列为缺口 |
| Q30 旷考记分与个人账号信息 | 0.8808 | 部分作答 → 部分作答 | 保留记零分引用，库外子问列为缺口 |

**验证与工作区。** 独立的提交源码通过 32 项测试。含原诊断 CLI 的工作区通过 53 项定向测试，覆盖真实临时 PG16、配置回退、等值、过滤后为空、过滤后的冲突判定及 RRF 降级。模块全量本轮未重跑。只读实测前后 `rule_agent_task=16`、`task_audit_events=57`，演示库容器恢复原停止状态。提交仅包含阈值实现、管线测试和工程账本。既有 CLI 的新增阈值展示、测试及原诊断钩子仍留在工作区，`STATUS.md` 继续作为本地交接记录，暂存区为空。

**待确认。** 0.75 / 0.45 已作为代码候选默认值。Q24 确认逐条截断会损失低分有效证据，可单独将其设为 0 作为运行配置。备用模型与真实跨版本边界需要独立校准，当前实测未覆盖上线流量。

[工程证据](docs/engineering-ledger/evidence/online-rerank-score-gates/report.md) · [逐题数据](docs/engineering-ledger/evidence/online-rerank-score-gates/cases.json) · [测试日志](/tmp/zhku-threshold.hDXUhu/tests.log) · [在线报告汇总](/tmp/zhku-threshold.hDXUhu/comparison.txt) · [Q24 新版](/tmp/zhku-threshold.hDXUhu/new/Q24.md) · [Q24 关闭逐条截断](/tmp/zhku-threshold.hDXUhu/round-only/Q24.md) · [最终数据库计数](/tmp/zhku-threshold.hDXUhu/recheck-after)

### 2026-12-01 逐条重排下限调至 0.30

`zhku.rule-agent.online.min-passage-rerank-score` 默认值从 `0.45` 调至 `0.30`，设为 `0` 可关闭，设回 `0.45` 可复现上一轮配置。整轮门槛为 `0.75`，每路 32 → 重排 8。

本轮 Docker Desktop Windows CLI 探针超时，WSL Docker CLI 出现 SIGBUS，原演示库全链路复跑待补。已用上一轮真实检索的 Top 8 原文、排序及未舍入分数，逐题运行新版管线，放行题调用真实 DashScope 生成并执行确定性引用核验。回放过程未连接数据库或重新调用向量与重排模型。

- Q23 的 Top 1 为 `0.6452626819942366`，仍在生成前快拒，生成调用为零。
- Q24 的 P4（第四十七条）得分为 `0.3234452377344521`，由被过滤变为保留，并在首次核验通过的最终回答中被引用。回答恢复“本专业有相应课程开设学期的第 2 周内，登录教务管理系统申请重修”。具体报名网址仍列为资料缺口。“取消考核资格即不能补考”的表述仍超出这条重修程序的直接支持范围。

含诊断 CLI 的工作区通过 40 项定向测试，独立的拟提交源码通过 32 项定向测试。覆盖 0.30 等值保留、0.29999 剔除及置零关闭。本轮未运行模块全量测试。

[Q23 回放](/tmp/zhku-floor030.3Ku1CV/fallback/Q23.md) · [Q24 回放](/tmp/zhku-floor030.3Ku1CV/fallback/Q24.md) · [定向测试](/tmp/zhku-floor030.3Ku1CV/build.log) · [Docker 复试](/tmp/zhku-floor030.3Ku1CV/docker-retry2.log)

| 25 题回放指标 | 逐条下限 0.45 | 逐条下限 0.30 |
| --- | ---: | ---: |
| 15 题校准集库外快拒及最终拒答 | 4/4 | 4/4 |
| 15 题校准集作答或澄清 | 11/11（作答 10、澄清 1） | 11/11（作答 10、澄清 1） |
| 10 题独立集库外快拒及最终拒答 | 3/3 | 3/3 |
| 10 题独立集非纯库外题作答 | 6/7 | 6/7 |
| 校准集人工标注关键证据保留 | 26/26 | 26/26 |
| 门控后候选数，校准 / 独立 | 67 / 33 | 79 / 41 |

[25 题逐题对照](/tmp/zhku-floor030.3Ku1CV/comparison.txt) · [工程实证](docs/engineering-ledger/evidence/online-rerank-score-gates/report.md)

本地检查点 `4c68e7de`。既有诊断 CLI、相关钩子及更新后的诊断测试仍留在工作区。

### 2026-12-01 真实 PG16 与在线模型全链路复跑（0.75 / 0.30）

源码基于 `4c68e7de`，使用工作区既有诊断 CLI。Docker Linux 引擎已恢复。旧独立演示容器已不存在，共享数据库的初始化挂载路径与当前工作区不同。本轮使用独立临时 PG16 16.15，重建相同 2025 手册及年级补充索引。入库复用文档向量缓存，得到 1,290 条切片和 1,242 条有效索引向量。每题重新调用在线查询向量、执行 PG16 向量与词法两路检索、调用在线重排，放行题再调用生成和引用核验。判断使用整轮 0.75、逐条 0.30、每路 32 → 重排 8。

- **Q23** 的 Top 1 为 `0.6452626819942366`，触发 `FAST_ABSTAIN_LOW_RERANK`，生成调用为 0。
- **Q24** 的 Top 1 为 `0.8144545556464695`。第 4 条候选是得分 `0.3234452377344521` 的第四十七条，进入上下文并被最终回答引用，首次引用核验通过。回答补齐“本专业有相应课程开设学期的第 2 周内，登录教务管理系统申请重修”。具体网址仍列为资料缺口。对补考资格的表述仍需要依据原文适用条件复核。

[Q23 实跑](/tmp/zhku-live030.uaasZH/reports/Q23.md) · [Q24 实跑](/tmp/zhku-live030.uaasZH/reports/Q24.md) · [临时库索引准备日志](/tmp/zhku-live030.uaasZH/ingest.log)

| 指标 | 上轮冻结回放 | 本轮真实全链路首轮 |
| --- | ---: | ---: |
| 校准集库外快拒及最终拒答 | 4/4 | 4/4 |
| 校准集正常作答或澄清 | 11/11（作答 10、澄清 1） | 10/11（作答 9、澄清 1） |
| 独立集库外快拒及最终拒答 | 3/3 | 3/3 |
| 独立集非纯库外题作答 | 6/7 | 6/7 |

25/25 题使用主模型 `qwen3.7-text-rerank`，查询向量使用 `qwen3.7-text-embedding-flash`，双路均可用。23/25 题的有序重排分数与冻结回放完全一致。Q15 少保留 1 条候选，仍生成作答。Q26 排序尾部有变化，仍快拒。Q14 通过两道阈值并保留全部 8 条候选，首答和一次重写均报 `QUOTE_NOT_IN_PASSAGE`，进入仅返回原文的 `FAIL_SAFE_DEGRADED`。该题计入首轮作答率差异，补跑结果另记。

40 项定向测试通过。首轮前后 PostgreSQL 会话均为只读，`rule_agent_task` 和 `task_audit_events` 均为 `0 → 0`。本轮只更新本地交接记录。

[25 题对照](/tmp/zhku-live030.uaasZH/comparison.txt) · [Q14 首轮](/tmp/zhku-live030.uaasZH/reports/Q14.md) · [测试日志](/tmp/zhku-live030.uaasZH/build.log) · [运行前计数](/tmp/zhku-live030.uaasZH/before) · [首轮后计数](/tmp/zhku-live030.uaasZH/after)

**阶段收口。** Q14 原配置复核时，8 条重排候选、排序、分数与保留标记逐项相同，首次生成通过引用核验。首轮作答率仍按 10/11 记录，Q14 的单次生成稳定性留作后续观察。补跑后两表仍均为 0，专用临时容器已清理。本轮完成 25 题真实全链路验证，库外拦截和独立集作答率与冻结回放一致，校准集首轮作答或澄清率少 1 题。

[Q14 单题复核](/tmp/zhku-live030.uaasZH/retry/Q14.md) · [补跑后计数](/tmp/zhku-live030.uaasZH/after-confirmation)

### 2026-12-01 分支 `frontend/batch-a-tailwind` 阶段性收口

- **收口状态与范围**：基于 `4c68e7de`（未新增业务功能，未改动默认重排阈值 `0.75 / 0.30`），在线 RAG 单问只读诊断 CLI（`RuleAgentTraceInspectCli`、`RuleAgentTraceInspection`、`RuleAgentTraceInspectCliTest`）、`PgHybridRuleRetriever` 与 `HybridOnlineRuleAgentPipeline` 的只读诊断钩子及本交接文档已完成落盘与定向验收，并作为本分支阶段性收口纳入本地提交。
- **定向回归验证（离线单测 / H2 / 本地回环，未连真实库与公网模型）**：执行 `mvn -pl knowledge -am -Dsurefire.failIfNoSpecifiedTests=false test -Dtest=RuleAgentTraceInspectCliTest,HybridOnlineRuleAgentPipelineTest,RuleHybridFusionAndConflictTest,DashScopeHttpRulePassageRerankerTest,PersistentStudentTaskConfigurationTest`，共 37 项全部通过（0 失败、0 错误、0 跳过）：
  - `RuleAgentTraceInspectCliTest`：8/8 通过（六段报告、完整 Prompt、核验重写、`--retrieval-only`、0.75/0.30 门控及 `0.18 / 0` 回退、RRF 降级、只读 JDBC 会话）。
  - `HybridOnlineRuleAgentPipelineTest`：10/10 通过（0.75 低分快拒、0.30 逐条下限等值与置零回退、版本冲突拦截、引用核验及可观测性）。
  - `RuleHybridFusionAndConflictTest`：8/8 通过（RRF 融合、冲突门控与事务守卫）。
  - `DashScopeHttpRulePassageRerankerTest`：5/5 通过（协议序列化、主备切换与降级）。
  - `PersistentStudentTaskConfigurationTest`：6/6 通过（在线混合装配与零外发边界）。
- **未验证边界与下一分支待办**：
  - 本次收口未运行存在既有环境红灯的 `knowledge` 全量模块测试，也未重新调用真实 PG16 或公网模型。
  - 真实连库全链路复跑（含 Q14 单次生成稳定性与主备模型独立校准）、边界题补测（低分可答题、近域库外题、真实跨版本冲突及低排名关键证据）以及 `knowledge` 全量测试分层治理留待下一分支推进。

### 2026-12-01 集成后补录在线重排实证

已将既有 PG16 与在线三模型 25 题结果纳入[重排台账](docs/engineering-ledger/evidence/online-rerank-score-gates/report.md)。校准集首轮 10/11，Q14 首轮引用核验降级，单题复核通过并单列；独立集 6/7。原复跑使用 `4c68e7de` 与当时的诊断 CLI，本次仅归档证据。
