# 在线客户端防呆加固、Token 预扣预算与 ArchUnit 架构边界守卫实证

2026-12-12，依托对 [EchoFrame](https://github.com/blackirlsama/EchoFrame) 代码主链路的手术刀式拆解，在不改动数据库 Schema（`V1`–`V34` 保持原样）、不改写 `RuleAgentContract`（`schemaVersion=3`）与前端（`agent/frontend/`），且完全隔离原工作区（独立 Git worktree 分支）的前提下，完成两项高 ROI 轻量化改造与 CI 离线门禁实测验证。

**口径与基线说明**：本次全部 HTTP 消融运行在同一 JVM 与本地 `127.0.0.1` JDK `HttpServer` 上，使用合成测试凭据且 `online_api_calls = 0`；配额冷却（`Duration.ZERO` vs `5m`）与 token 预算（`unlimited()` vs `bounded(400)`）均为同夹具实测消融（`MEASURED_SAME_HARNESS_LOOPBACK_ABLATION`），不冒充公网 DashScope RTT 或真实模型问答准确率指标。

## 实测对比汇总

| 验证项 | 基线 / 反事实 | 候选实现实测输出 | 验证级别 |
| --- | --- | --- | --- |
| 账单配额冷却消融（`quotaCooldown`） | `Duration.ZERO`：5 次 HTTP 402 全数外发（`5` 次 HTTP） | `5m` 冷却：首轮 402/403 `Arrearage`/429 `insufficient_quota` 立即熔断（`1` 次 HTTP），窗口内拦截后续 `4` 次，拨快伪时钟 `5m` 后恢复 200；瞬时 429 `rate limit`（`Retry-After: 0`）正常退避重试不误伤，`Retry-After: 120` 钳位 `60s` | `LOOPBACK_CONTRACT` |
| Token 预扣/结算消融（`RuleAgentTokenBudget`） | `unlimited()`：5 次 150-token 对话全部外发（`5` HTTP、`consumed=750`、`rejected=0`） | `bounded(400)`：前 2 次按实结算 `consumed=300`（`inflight=0`、`remaining=100`），第 3..5 次预检拦阻（`2` HTTP、`rejected=3`）；200 缺 `usage` 或超时保留预扣；`callBudget` 发送前拒绝退还 pre-dispatch 预扣；未配置 `token-allowance` 默认 `unlimited()` | `LOOPBACK_CONTRACT + MOCK_OR_H2` |
| 禁重定向与有界响应体（三客户端） | 默认客户端可能跟随 302 或将超大体读入堆 | 302 重定向在 Chat/Embedding/Rerank 均 `redirectedHits=0`；Chat/Rerank 分块超 512 KiB、Embedding 头声明超 4 MiB、Transport 1024 B 边界均在拷贝前取消流且单次拦截（`hits=1`、无重试/切备用） | `LOOPBACK_CONTRACT` |
| 严格 JSON & 前缀缓存 Telemetry | 默认 Jackson 允许重复键覆盖与尾部多 token | `DeterministicCitationVerifier` 与对话客户端拒绝重复键/尾随 token；OpenAI `cached_tokens=80` 与 DashScope `prompt_cache_hit_tokens=64` 穿透管线写入 `tokenUsageJson` 与 `detail.token_budget`；`QUOTA_COOLDOWN` -> `MODEL_RATE_LIMIT` | `MOCK_OR_H2 + LOOPBACK_CONTRACT` |
| ArchUnit 架构边界守护 | 仅靠约定约束分层 | `ArchitectureBoundaryTest` `7/7` 全过，守护 `agent-runtime`、契约核验、`ruleagent` 核心、检索与三 HTTP 客户端边界，Zero production footprint | `OFFLINE_CONTRACT_CHECK` |
| 共享 JVM 测试顺序隔离 | `RuleAgentLaunchCompatibilityTest` 等将 `ROOT` 设为 `ERROR` 后导致后续 3 个 `ListAppender` 用例随机失败 | 为 `ObservationProjectionTest`、`TelemetryFailureLogPrivacyTest`、`FeedbackAdminControllerTest` 增加局部 `Level.INFO` 锁定与 `finally` 还原，混跑 reproducer `42/42` 全过 | `MOCK_OR_H2` |
| 全量默认离线 CI 门禁 | clean 全量门禁 | 定向 10 类 `61/61`；clean 默认离线门禁 `agent-runtime` **5 suites / 42** + `knowledge` **247 suites / 1,961** = **2,003**（0 失败/错误/跳过）；核心回归 **350 / 21 criteria**；8 切片全过（`violations=0`）；护栏全检 **7,328 files / 0 violations** | `MOCK_OR_H2 + LOOPBACK_CONTRACT` |

## 复现命令

```bash
# 1. 定向架构边界 + 加固回归 10 类（61/61）
mvn -B -pl knowledge -am -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=ArchitectureBoundaryTest,RuleAgentClientHardeningAndTokenBudgetTest,DashScopeHttpRuleChatClientTest,DashScopeHttpDeadlineTest,RuleAgentProviderBudgetAndTailLatencyTest,HybridOnlineRuleAgentPipelineTest,DeterministicCitationVerifierTest,PersistentStudentTaskConfigurationTest,DashScopeHttpEmbeddingClientTest,DashScopeHttpRulePassageRerankerTest test

# 2. ADR-017 默认离线全门禁（clean 后 42 + 1,961 = 2,003）与三大 Python 门禁
mvn -B -pl knowledge -am -Dzhku.eval.sliceReportOut="$PWD/target/slice-eval-report.json" -Dzhku.eval.enforceThresholds=false clean test
PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/verify_core_regression.py --reports knowledge/target/surefire-reports --summary target/core-regression-summary.json
PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/verify_offline_gate.py --agent-runtime-reports agent-runtime/target/surefire-reports --knowledge-reports knowledge/target/surefire-reports --min-agent-runtime 42 --min-knowledge 1700 --summary target/offline-gate-summary.json
PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/verify_slice_eval_gate.py --report target/slice-eval-report.json --thresholds knowledge/src/test/resources/eval/slices/baseline-thresholds.json --summary target/slice-eval-gate-summary.json
PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/verify_repo_guardrails.py --repo-root . --summary target/repo-guardrails-summary.json
```

## 未验证边界（诚实声明）

- 未发起真实公网百炼 API 调用（`online_api_calls = 0`），真实账号欠费/配额耗尽响应文案、公网网络抖动与端到端模型质量均标 `PENDING_ONLINE_EVAL`；
- 本次未修改 Flyway DDL 或 SQL 查询逻辑，未启动真实 PostgreSQL 16 临时容器；
- `RuleAgentTokenBudget` 为单 JVM 应用级内存预算，跨实例共享配额需结合后续分布式配额需求在 `RuleAgentQuotaRepository` 上扩展。
