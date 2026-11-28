# ADR-006: 阿里云百炼 `qwen3.7-text-rerank` API 精排与无事务 RRF 优雅降级

- **状态**：Accepted（PR 2 离线代码与回环合同已落地；**PR 3 已完成真实 PG16 + 公网 `qwen3.7-text-embedding-flash` + `qwen3.7-text-rerank` 回填与 14 题口语转述扩展实测**）
- **日期**：2026-11-28
- **关联代码**：`RulePassageReranker.java`、`DashScopeRerankConfig.java`、`DashScopeHttpRulePassageReranker.java`、`PgHybridRuleRetriever.java`、`DashScopeEmbeddingConfig.java`、`DashScopeHttpEmbeddingClient.java`

## 1. Context & Constraints

- **业务目标**：双路 RRF（`k=60`）仅消费“词法名次 + 向量名次”，对多义词条或条款号与正文相关性差异的精细语义分辨力有限（实测 `E4` 在 `exact_clause_number` 类上 `Recall@5=1.0000` 但 `Recall@1=0.2500`，部分精确条款被 RRF 排到第 2–4 位）；需要 Cross-Encoder 级精排把真正包含门槛条件、条款号与但书的完整父条款推到 Top-1。
- **硬约束**：
  1. 开发与运行宿主位于 **WSL2 单机环境**，需同时支撑 PG16、Spring Boot、浏览器/自动化测试工具，无独立常驻 GPU 推理服务；
  2. 外调精排接口属于不可控外部网络 HTTP I/O（延迟、429 限流、5xx 或未配置 `DASHSCOPE_API_KEY`），**严禁在 DB 事务内调用**，且绝不能因重排器不可用阻断检索主链；
  3. 仅允许通过环境变量名读取 `DASHSCOPE_API_KEY`，严禁在日志、配置打印或异常信息中泄露明文密钥，非回环地址强制 HTTPS。

## 2. Options Considered

| 候选方案 | 精排语义能力与指令控制 | 硬件/延迟与可用性 | 运维复杂度 | 可逆性 |
| --- | --- | --- | --- | --- |
| **方案 A（选型）：百炼 `qwen3.7-text-rerank` API（支持 `instruct`）+ 事务外调用 + 超时/429/缺密钥自动降级 RRF** | 支持 `instruct` 显式指令加权“资格条件/学分阈值/精确条款号/但书”，兼容 `OPENAI_COMPATIBLE` 与 `DASHSCOPE_NATIVE`（`qwen3-rerank`） | 零本地 GPU/常驻内存占用；公网端到端效果当前为 `PENDING_ONLINE_EVAL`；降级后即刻回落 `E4` RRF（`P50=9.18ms`、`P95=20.23ms`） | **极低**：纯 JDK `HttpClient` + `DashScopeRerankConfig` 环境变量注入 | **极高**：`RulePassageReranker` 接口可随时切换实现或关闭开关 |
| **方案 B（弃选）：WSL2 本地常驻部署开源 Cross-Encoder（如 BGE-Reranker ONNX/PyTorch 服务）** | 中文相关性精排效果良好，但不支持 `instruct` 级指令偏置 | 需额外常驻 1.5–4GB 内存及 Python/ORT 服务进程；无 GPU 时单次 10–20 段精排 CPU 延迟可达数百毫秒至秒级 | **高**：需在 Java 仓库外另管 Python 模型服务生命周期、健康检查与容器打包 | **高**：接口后面替身即换 |
| **方案 C（弃选）：纯 RRF（`k=60`）无重排阶段** | 仅看名次倒数和，实测 `E4` 整体 `Recall@5=1.0000`、`Recall@1=0.7619`，但 `exact_clause_number` 类 `Recall@1=0.2500`（如 `P01` 排第 3） | 无外调成本与网络失败面 | **最低**：无外部依赖 | **极高**：即保留 `NoOpRulePassageReranker` |

## 3. Decision

采用 **方案 A**：定义精排端口 [`RulePassageReranker`](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/RulePassageReranker.java)，由 [`DashScopeHttpRulePassageReranker`](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/DashScopeHttpRulePassageReranker.java) 与 [`DashScopeRerankConfig`](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/DashScopeRerankConfig.java) 实现，同时保留 `NoOpRulePassageReranker` 供纯离线与降级基线使用：

- **事务隔离护栏**：`rerank()` 入口与 `PgHybridRuleRetriever.retrieve()` 均显式断言 `!TransactionSynchronizationManager.isActualTransactionActive()`，确保检索和重排永远不占用数据库事务连接；
- **教务指令定制与双向协议**：默认模型 `qwen3.7-text-rerank`（`OPENAI_COMPATIBLE` `/compatible-api/v1/reranks`，同时兼容 `qwen3-rerank` `DASHSCOPE_NATIVE`），传入 `DEFAULT_INSTRUCT` 优先排高资格条件、学分/数值门槛、精确条款号与“但/除外”例外；输入文本使用父子回溯后的 `[hierarchyPath]\ncontent` 完整条款；
- **全故障域降级回 RRF**：`enabled=false`、缺少 `DASHSCOPE_API_KEY`（`MISSING_API_KEY:*`）、`HTTP != 200`（`HTTP_429`/`HTTP_503`）、连接/读超时（`3s/5s` `TIMEOUT`）或返回体为空时，记录带 `X-Trace-Id` 的告警日志并直接截断返回上游 RRF Top-N，对外通过 `rerankApplied` / `rerankDegraded` / `rerankFallbackReason` 如实披露；
- **配置与密钥约束**：`DashScopeRerankConfig` 仅保存环境变量名 `apiKeyEnvVar`，`describe()` 不输出密钥值，构造器强制拒绝非 `127.0.0.1`/`localhost` 的明文 `http://` 端点。

## 4. Rejected Rationale

- **为什么否决 WSL2 本地常驻 BGE-Reranker**：在单兵开发与本地受控演示模式下引入常驻 Python/模型推理服务，会显著增加 WSL2 内存压力、端口管理与打包脚本复杂度，且缺乏教务 `instruct` 指令偏置能力。
- **为什么否决永远只用纯 RRF**：离线 PG16 消融实证 `E4` 在 `Recall@5=1.0000` 的前提下仍有 `exact_clause_number` 首命中被公共词频向量拉到第 2–4 位的现象（`P01` 排第 3）；保留一个轻量可降级的精排槽位能在不影响离线可靠性的前提下补足 Top-1 精度。

## 5. Revisit Trigger

当满足任一条件时重新评估或切换方案：

1. **PR 3 在线实测验收触发**：在真实 `DASHSCOPE_API_KEY` 环境下跑完 `E5_hybrid_plus_rerank_online` 对照评测后，若 `qwen3.7-text-rerank` 相对 `E4` 的 `Recall@1` / `MRR` 提升不足 **+0.05** 或 P95 延迟超过 **800ms**，则将默认开关调整为仅在低置信度/高风险查询时按需触发重排；
2. 校方要求完全内网离线部署（断绝公网百炼 API）且机器配备独立 GPU/NPU 节点时，实现一个新的本地推理 `RulePassageReranker` 替换 HTTP 适配器即可。

## 6. Evidence Links

- 回环合同测试（协议体、`instruct`、429/503/超时/缺密钥降级、非 HTTPS 拒绝）：[`knowledge/src/test/java/com/zhku/knowledge/retrieval/structured/DashScopeHttpRulePassageRerankerTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/retrieval/structured/DashScopeHttpRulePassageRerankerTest.java)
- 事务隔离与 RRF 融合测试：[`knowledge/src/test/java/com/zhku/knowledge/retrieval/structured/RuleHybridFusionAndConflictTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/retrieval/structured/RuleHybridFusionAndConflictTest.java)
- PR 3 真实 PG16 + 公网在线 `E5` 消融回填（21 原探针 + 14 题口语转述合并 35 题：`Recall@1=1.0000`、`Recall@5=1.0000`、`MRR=1.0000`、`跨年级串台=0`、`冲突误报=0`，35 题 P50=`323.05 ms` / P95=`410.15 ms`，远低于第 5 节 `800ms` 阈值且相对 `E4_real` 提升 `+0.2000` `Recall@1`）：[`knowledge/src/test/java/com/zhku/knowledge/retrieval/structured/RuleHybridOnlineAblationTempDbTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/retrieval/structured/RuleHybridOnlineAblationTempDbTest.java)
- 实证数据报告：[`docs/engineering-ledger/evidence/pr02-hybrid-retrieval/metrics.json`](../evidence/pr02-hybrid-retrieval/metrics.json)、[`docs/engineering-ledger/evidence/pr02-hybrid-retrieval/online_ablation_cases.json`](../evidence/pr02-hybrid-retrieval/online_ablation_cases.json)、[`docs/engineering-ledger/evidence/pr02-hybrid-retrieval/report.md`](../evidence/pr02-hybrid-retrieval/report.md)
- 本地与公网复现命令：
  ```bash
  # 本地回环合同测试
  ./mvnw -pl knowledge -Dmaven.repo.local=/mnt/c/Users/nangua/.m2/repository -o test \
    -Dtest=DashScopeHttpRulePassageRerankerTest,RuleHybridFusionAndConflictTest

  # 公网真实 PG16 + 百炼 E5 消融回填评测
  DASHSCOPE_API_KEY="$YOUR_KEY" ZHKU_DB_PASSWORD="$TEMP_PW" ./mvnw -pl knowledge \
    -Dmaven.repo.local=/mnt/c/Users/nangua/.m2/repository -o test \
    -Dzhku.online.eval=true -Dzhku.ablation.writeLedger=true \
    -Dzhku.db.url=jdbc:postgresql://127.0.0.1:55441/zhkuagent_rulecheck_e2e \
    -Dtest=RuleHybridOnlineAblationTempDbTest
  ```
