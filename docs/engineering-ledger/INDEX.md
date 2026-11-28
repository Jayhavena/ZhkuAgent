# ZhkuAgent 工程决策与实证总账（Engineering Ledger）

本目录按照 [AGENTS.md](../../AGENTS.md) 中的“工程决策与实证沉淀规范”，对核心架构选型 ADR 与真实可复现消融/可靠性实证包进行版本化沉淀。自 PR 3 起，凡涉及架构选型、存储/索引变更、并发模型、文档切片、检索/融合/重排策略或性能/准确率优化的变更，均须同步更新对应 ADR、实证数据包与本总表。

## 1. ADR 与实证总览

| ADR 编号 | 议题 | 所属 PR | 最终选型 | 关键弃选方案 | 核心实证指标（来自真实运行记录） | 验证级别 | 实证包链接 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| [ADR-001](adr/ADR-001-async-task-short-tx-cas-and-lease-reaper.md) | 异步任务并发模型、事务边界与故障恢复 | PR 1 | 短事务 CAS（`REQUIRES_NEW`）+ Java 21 虚拟线程双层信号量 + 租约回收器 | 长 `@Transactional` 包裹外调 HTTP；独立 RabbitMQ/Redis 队列 | 执行期 Hikari 活跃连接=`0`；6 线程同键 `23505` 去重零 `500`；6 线程异键 CAS `1` 胜 `5` 冲突；僵尸回收重试+`TASK_STALE_WRITE_DISCARDED`+耗尽转 `FAILED`；PG16 5 项全通过（`4.603s`） | `REAL_PG16 + SIMULATED_REPLAY` | [pr01-task-reliability](evidence/pr01-task-reliability/report.md) |
| [ADR-002](adr/ADR-002-state-table-plus-append-only-audit.md) | 状态机持久化与可审计回放设计 | PR 1 | 主表 `status + version` 乐观锁 + 只追加 `task_audit_events` | 完整事件溯源（Event Sourcing 重放）；仅应用文本日志 | `V1`–`V25` 含 `V24` 三表落盘；`seq` 严格保序；HTTP 全链路 6 步审计事件精确匹配；`schemaVersion=3` 向后兼容（JDBC 5/5 `0.747s` + HTTP 1/1 `1.959s`） | `REAL_PG16 + SIMULATED_REPLAY` | [pr01-task-reliability](evidence/pr01-task-reliability/report.md) |
| [ADR-003](adr/ADR-003-pg16-chinese-lexical-retrieval.md) | PG16 中文教务词法与条款号检索选型 | PR 2 | 原生 `pg_trgm` + Java 侧条款号双向归一化/教务词表/CJK Bigram `tsvector` + GIN | 自编译 `zhparser`/`pg_jieba` 定制 Docker 镜像；独立部署 Elasticsearch | 仅词法路 `E1` Recall@5=`1.0000`（vs `E0=0.6667`）、MRR=`0.8905`；`exact_clause_number` 组从 `E3=0.2500` 经词法互补在 `E4` 升至 `1.0000` | `REAL_PG16`（`E1`） / `REAL_PG16 + SYNTHETIC_VECTOR`（`E4`） | [pr02-hybrid-retrieval](evidence/pr02-hybrid-retrieval/report.md) |
| [ADR-004](adr/ADR-004-pgvector-filtered-search-iterative-scan.md) | 带年级/状态硬过滤的向量召回防截断方案 | PR 2 | `pgvector 0.8.6` `SET LOCAL hnsw.iterative_scan = relaxed_order` + `vector(1024)` 部分 HNSW + SQL 前置硬过滤 | 标准 HNSW Top-K 后置过滤；放弃索引全表精确扫 | 真实 PG16 `EXPLAIN` 验证命中 `idx_retrieval_index_entry_embedding_1024_hnsw`；240 条高干扰下 Category 4 Recall@5 从 `E2=0.0000` 升至 `E3=1.0000`（`E3` P50=`3.52ms`/P95=`4.75ms`） | `REAL_PG16 + SYNTHETIC_VECTOR` | [pr02-hybrid-retrieval](evidence/pr02-hybrid-retrieval/report.md) |
| [ADR-005](adr/ADR-005-parent-child-chunking-and-gitops-governance.md) | 规则文档切分与多版本/多年级规则治理 | PR 2 | 按“编/章/节/条”父子切片（保护但书）+ `COEXIST_BY_COHORT`/`SUPERSEDE` + GitOps CLI Diff | 定长滑动窗口切片（及按 `一、/二、` 拆块的旧基线）；在线 PDF Diff Web 审批后台 | `E4` 但书完整率 `1.0000`（vs `E0=0.0000`）；跨年级串台 `0`（vs `E0=24`）；冲突误报 `E4: 8→0`（`E1: 4→0`），全集冲突准确率 `0.6190→1.0000`（Cat5 `1.0000`） | `REAL_PG16 + SYNTHETIC_VECTOR` | [pr02-hybrid-retrieval](evidence/pr02-hybrid-retrieval/report.md) |
| [ADR-006](adr/ADR-006-reranker-api-with-rrf-fallback.md) | 精排重排器选型与容错降级 | PR 2 / PR 3 | 百炼 `qwen3.7-text-rerank` API（支持 `instruct`）+ 事务外调用 + 超时/429/缺密钥优雅降级 RRF | WSL2 本地常驻开源 Cross-Encoder（如 BGE-Reranker）；永不精排纯 RRF | PR 3 实测回填：原 21 题 `E5` Recall@1=`1.0000`（vs `E4_real=0.8095`）、MRR=`1.0000`、P95=`410.15ms`；含 14 题口语扩展共 35 题 `E5` Recall@1=`1.0000`、串台 `0`、冲突误报 `0`（35/35 生效、0 降级） | `REAL_PG16 + REAL_ONLINE_API` | [pr02-hybrid-retrieval](evidence/pr02-hybrid-retrieval/report.md) |
| [ADR-007](adr/ADR-007-forced-re-retrieval-and-hybrid-slot-clarification.md) | 强制 `RE_RETRIEVE` 与混合槽位澄清路由 | PR 3 | 前置版本冲突 0-LLM 拦截 + 标准槽位词典/证据分叉双门控 + 澄清恢复强制带条件重检重排 | 全靠 LLM 自由追问并复用首轮 passage；纯静态关键字追问树 | 38 题分层黄金集：`clarification_routing_accuracy=1.0000`、`over_clarification_rate=0.0000`、冲突前置拦截零 LLM=`1.0000`、`RE_RETRIEVE` 覆盖=`1.0000`、`Pass@1=1.0000`、`Pass^3=0.9500`（19/20 核心题 3 轮全过） | `REAL_PG16 + REAL_ONLINE_API` | [pr03-online-eval](evidence/pr03-online-eval/report.md) |
| [ADR-008](adr/ADR-008-deterministic-citation-verifier-and-failsafe-degradation.md) | 第一层确定性引用核验与 Fail-Safe 仅原文降级 | PR 3 | Java 确定性 4 项不变量核验（白名单/逐字对齐/跨年级/条款归因）+ 至多 1 次重写 + `SCOPE` 原文 Fail-Safe | LLM-as-a-Judge 互检；无核验直出 JSON 或失败直接抛 500 | 38 题分层黄金集：`layer1_first_pass_precision=1.0000`、`avg_verify_ms=0.08ms`、`fabricated_citation_count=0`、`cross_cohort_leak_count=0`、`abstention_f1=1.0000`；5 态快照通过前端 `v3` JS 契约全检（5/5） | `REAL_PG16 + REAL_ONLINE_API` | [pr03-online-eval](evidence/pr03-online-eval/report.md) |

## 2. 验证级别图例（Honesty Legend）

| 标签 | 含义 | 适用范围 |
| --- | --- | --- |
| `REAL_PG16` | 在真实一次性 `pgvector/pgvector:0.8.6-pg16-bookworm` 容器上完成 Flyway 全量迁移与 SQL/索引/并发实测 | 数据库 Schema、CAS/幂等/租约回收、PG16 纯词法检索（`E1`）与索引计划核验 |
| `SYNTHETIC_VECTOR` | 使用确定性离线构造向量（如 `DETERMINISTIC_OFFLINE_TOPIC_VECTOR_1024`），非公网 Embedding API 生成 | 需与 `REAL_PG16` 组合标为 `REAL_PG16 + SYNTHETIC_VECTOR`（PR 2 离线矩阵对比 `E0`–`E4`） |
| `REAL_PG16 + SIMULATED_REPLAY` | 身份库、已审核 2025 资料与 HTTP 过滤器全部走真实 PG16 与 Spring Boot，但模型决策为确定性 `ENGINEERING_REPLAY`（`providerCalls=0`） | PR 1 HTTP 整链可靠性、CSRF/权限/取消/容量边界验证 |
| `MOCK_OR_H2` | 使用 H2 PostgreSQL 兼容模式、Mockito 或内存桩替身验证组件契约 | 单测与轻量 JDBC 状态机回归（不替代 `REAL_PG16`） |
| `LOOPBACK_CONTRACT` | 使用 JDK 内置本地回环 `HttpServer` 校验真实 HTTP 请求体、认证头与异常降级状态 | 重排/向量/对话 HTTP 适配器契约与超时/限流故障注入 |
| `REAL_PG16 + REAL_ONLINE_API` | 在真实临时 PG16 容器 + 环境变量注入的真实百炼三模型（`qwen3.7-text-embedding-flash`、`qwen3.7-text-rerank`、`qwen-plus` `temperature=0`）下完成端到端实测 | PR 2 `E5` 在线回填 + 14 题口语扩展、PR 3 38 题分层黄金集评测与 `Pass^3` |
| `PENDING_ONLINE_EVAL` | 尚未调用公网模型供应商 API，严禁填报估算分值（PR 2 原 `E5` 占位现已由 PR 3 `REAL_PG16 + REAL_ONLINE_API` 实测回填关闭） | 作为后续未接入在线实测模块的规范占位符 |
