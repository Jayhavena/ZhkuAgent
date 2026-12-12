# ADR-031 在线客户端防呆加固、Token 预扣预算与 ArchUnit 架构边界守卫

## 1. Context & Constraints

在对参考开源项目 [blackirlsama/EchoFrame](https://github.com/blackirlsama/EchoFrame) 完成代码级剖析后，我们识别出可直接移植到 `ZhkuAgent` 单机轻量架构中的高性价比工程加固点，同时剥离其重型多租户/分布式中间件（Kafka、ClickHouse、Milvus、Canal、RocketMQ 等）。

当前约束：
- `ZhkuAgent` 保持单机 Spring Boot + PG16 部署形态，严禁新增外部中间件或新增 `V35+` 数据库 DDL 迁移；`RuleAgentContract`（`schemaVersion=3`）与前端（`agent/frontend/`）均保持零破坏兼容。
- 此前 [`DashScopeHttpTransport`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DashScopeHttpTransport.java) 默认允许 `HttpClient` 自动跟随重定向且未对响应体设置字节上限；[`DeterministicCitationVerifier`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java) 与对话响应 `ObjectMapper` 未显式拦截重复键与尾部多余 token；[`RuleAgentProviderCallBudget`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentProviderCallBudget.java) 仅约束 HTTP 调用次数而无 token 软上限预扣/结算，且对 402 欠费或账单级额度耗尽缺少短期冷却熔断；模块依赖分层依赖人工审查而无自动化守护。
- 本次加固与回归在同一孤立 worktree 中完成，不修改原主仓库工作区，且不调用公网 DashScope API（`online_api_calls = 0`）。

## 2. Options Considered

| 方案 | 能力与安全边界 | 引入复杂度与外部依赖 | 可逆性与兼容风险 |
| --- | --- | --- | --- |
| 方案 A（采纳）：传输防重定向+有界响应体、strict JSON、Token 预扣/结算+账单冷却熔断、test 域 ArchUnit | 三端 HTTP 禁 302、聊天/重排 512 KiB 与传输默认 4 MiB 防 OOM；重复键/尾随 token 拒绝；token 软上限预扣按实退差；402/账单 marker 5 分钟冷却不误伤 429 重试；7 条 ArchUnit 自动化守卫 | 仅新增 1 个 `test` 作用域 ArchUnit 依赖与 2 个轻量类，无新中间件与 DDL | `RuleAgentTokenBudget.fromEnvironment` 未配置时默认 `unlimited()`，保留全部既有构造器，可随时零成本回退 |
| 方案 B：维持现状仅补充人工 Code Review 检查单 | 零代码变动 | 零新增代码 | 无法阻止异常大响应 OOM、302 鉴权头泄露、402 欠费风暴、token 超支或跨层依赖腐化 |
| 方案 C：引入 EchoFrame 重型编排组件（MySQL 租约锁 + 3 池 Hook/Transform + SSE 游标事件回放） | 支持插件生命周期扩展与分布式事件重放 | 需要改动 `RuleAgentContract`、新增表结构并重构 `RuleAgentTaskStore` 与 SSE 契约 | 与 `ZhkuAgent` 既有 `V24`–`V34` 短事务 CAS + `SseConversationStreamer` 严重重叠，属于过度设计 |

## 3. Decision

采纳**方案 A**，分两大支柱轻量化落地 EchoFrame 验证有效的设计模式：

1. **百炼传输层与客户端防呆加固**：
   - [`DashScopeHttpTransport`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DashScopeHttpTransport.java) 新增 `newHardenedHttpClient(Duration)` 强制 `HttpClient.Redirect.NEVER` 防止 302 泄露 `Authorization` 请求头；新增 `DEFAULT_MAX_RESPONSE_BYTES`（4 MiB）与 `BoundedUtf8BodySubscriber` 在超限拷贝前 `subscription.cancel()` 并抛出不重试的 `ResponseTooLargeException`；[`DashScopeHttpEmbeddingClient`](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/DashScopeHttpEmbeddingClient.java)、[`DashScopeHttpRulePassageReranker`](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/DashScopeHttpRulePassageReranker.java)（512 KiB）与 [`DashScopeHttpRuleChatClient`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DashScopeHttpRuleChatClient.java)（512 KiB）全部切换至加固客户端并在普通 `IOException` 重试前拦截 `ResponseTooLargeException`。
   - [`DeterministicCitationVerifier`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java) 与 [`DashScopeHttpRuleChatClient`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DashScopeHttpRuleChatClient.java) 均启用 `STRICT_DUPLICATE_DETECTION` 与 `FAIL_ON_TRAILING_TOKENS`。
   - [`DashScopeHttpRuleChatClient`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DashScopeHttpRuleChatClient.java) 仅对 HTTP `402` 或显式欠费/额度耗尽响应体（`Arrearage`、`AllocationQuota`、`InsufficientBalance`、`insufficient_quota`、`FreeTierOnly`、`QuotaExhausted`）触发 5 分钟冷却熔断（`ErrorKind.QUOTA_COOLDOWN` -> `ReasonCode.MODEL_RATE_LIMIT`），绝不误伤瞬时 429 限流重试；瞬时 429/5xx 支持读取数字 `Retry-After` 并钳位至 `[0, 60]` 秒；同步提取 `prompt_tokens_details.cached_tokens` / `prompt_cache_hit_tokens` 写入 `TokenUsage`、审计 `tokenUsageJson`（`cached_prompt_tokens` / `chat_cached_prompt_tokens` / `calls[].cached_prompt_tokens`）。
   - 新增 [`RuleAgentTokenBudget`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentTokenBudget.java) 执行请求前保守估算预扣（`promptEstimate + maxTokens`）、收到 200 正数 `total_tokens` 按实退差、缺失 `usage`/超时/非 200 保守保留预扣、`callBudget` 发送前拒绝时 `refundBeforeDispatch()` 全额退还；通过 [`RuleAgentOnlineHttpConfiguration`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/web/RuleAgentOnlineHttpConfiguration.java)、[`HybridOnlineRuleAgentFactory`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentFactory.java) 与 [`HybridOnlineRuleAgentPipeline`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java) 透传并落盘 `detail.token_budget`，未配置时默认 `unlimited()` 保持向后兼容。
2. **test 作用域 ArchUnit 架构边界守护与测试顺序隔离修复**：
   - 在 `knowledge/pom.xml` 仅 `test` 作用域引入 `com.tngtech.archunit:archunit-junit5:1.3.0`，在 [`ArchitectureBoundaryTest`](../../../knowledge/src/test/java/com/zhku/knowledge/ArchitectureBoundaryTest.java) 固化 7 条分层依赖守卫规则。
   - 在全量离线无 `-Dtest` 回归中暴露既有测试顺序隐患：前置 Spring Boot 测试在共享 Surefire JVM 内配置 `logging.level.root=ERROR`，导致文件系统排序较后的 3 个 `ListAppender` 单测（[`ObservationProjectionTest`](../../../knowledge/src/test/java/com/zhku/knowledge/observability/ObservationProjectionTest.java)、[`TelemetryFailureLogPrivacyTest`](../../../knowledge/src/test/java/com/zhku/knowledge/observability/TelemetryFailureLogPrivacyTest.java)、[`FeedbackAdminControllerTest`](../../../knowledge/src/test/java/com/zhku/knowledge/governance/web/FeedbackAdminControllerTest.java)）漏采日志；为 3 个测试显式补充局部 `Level.INFO` 与 `finally` 还原。

## 4. Rejected Rationale

EchoFrame 引入的多项企业级与强耦合架构经代码对比后明确放弃（🔴 建议放弃）或降维替换（🟡）：
- 放弃 Kafka/ClickHouse/Milvus/Canal/RocketMQ 数据面管线与多租户 SaaS 控制面：`ZhkuAgent` 单机 PG16 + `pgvector` 已在 `ADR-003..005` 闭环验证；
- 放弃 MySQL `GET_LOCK` 应用租约与三池（`Hook`/`Transform`）动态管线：`ZhkuAgent` 已通过 `ADR-018`/`ADR-020` 的 PG 短事务 `FOR UPDATE SKIP LOCKED` 与确定性 `RulePublicationGate` 实现更高可审计性；
- 放弃整套 SSE 序号游标事件总线重写：`ADR-023` 的 `SseConversationStreamer` 已覆盖心跳、断流释放与反脏写栅栏，仅按实证先吸收低成本传输/预算/架构守卫高 ROI 项。

## 5. Revisit Trigger

1. 若接入受控在线评测（`DASHSCOPE_API_KEY`）且真实供应商账单出现未覆盖的新配额错误码，需在真实样本上校验 `BILLING_QUOTA_MARKERS` 并补齐 `REAL_ONLINE_API` 实测级回填；
2. 若后续引入真实分布式多实例部署，需将进程级 `RuleAgentTokenBudget` 升级或映射到共享存储配额（复用现有 `RuleAgentQuotaRepository` 模式）；
3. 若业务需要故意跟随跨主机安全重定向，需经安全评审并通过白名单主机校验后再调整 `Redirect.NEVER`。

## 6. Evidence Links

- [实证包与完整复现命令](../evidence/provider-client-hardening-and-archunit/report.md)
- [指标明细](../evidence/provider-client-hardening-and-archunit/metrics.json)
- [测试用例清单](../evidence/provider-client-hardening-and-archunit/cases.json)
