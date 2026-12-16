# ZhkuAgent 受控 v2 单机试点运维手册（Pilot-S3a）

> 适用入口：`knowledge-0.1.0-rc.1-persistent.jar`（主类 `com.zhku.knowledge.controlled.PersistentRuleCheckLocalHost`）与启动脚本 [start-persistent-rule-check.ps1](../../knowledge/scripts/start-persistent-rule-check.ps1)（Windows 包装器 [start-persistent-rule-check.cmd](../../knowledge/scripts/start-persistent-rule-check.cmd)）。  
> 相关底座文档：[本机 Docker 就绪与恢复](../local-docker-readiness.md)、[持久化学生入口说明](../manual/persistent-student-entry.md)。

---

## 1. 目标架构与硬边界

- **单机双库隔离（PG16 + pgvector）**：
  - **身份库** `zhkuagent_rulecheck_identity`：持久命名 Docker 卷 `zhkuagent-rulecheck-identity-data`（默认回环端口 `55440`），保存 `preview_identity` 与 `preview_persistent_login`。
  - **规章 / 任务 / 配额库** `zhkuagent_rulecheck_e2e`：持久命名 Docker 卷 `zhkuagent-rulecheck-rules-data`（默认回环端口 `55441`），保存 `Flyway V1–V34` 表、`rule_agent_task*` 与 `rule_agent_daily_quota` / `rule_agent_task_rate_event`（V34 配额账本）。
- **硬红线**：
  1. 严格绑定 `127.0.0.1` 回环地址，**严禁占用或指向用户共享演示库端口 `54329`**。
  2. **试点期严禁开启 `-EphemeralRuleDb`**（`--tmpfs` 仅保留给一次性隔离自动化测试兼容）；否则停机或重启会清空 V34 配额账本与历史任务。
  3. 单机维护不引入 Redis / MQ / 微服务；配额、频控、幂等与任务租约锁全部复用 PostgreSQL 16。
  4. **严禁把真实密钥、学生隐私数据、整本 PDF 或 `.dump` 备份文件提交入库。**

---

## 2. 环境变量与推荐小规模试点参数

### 2.1 通用必填项（`start-persistent-rule-check.ps1` 会自动生成/托管双库连接与随机口令）

| 变量名 | 说明与校验边界 | 默认值 / 试点取值 |
| --- | --- | --- |
| `ZHKU_RULECHECK_ROOT` | 仓库/只读审核资料根目录 | 脚本默认取仓库根（或 `-AssetsRoot`） |
| `ZHKU_RULECHECK_PORT` | 宿主 HTTP 监听端口（`1024..65535`，禁止 `54329`） | 脚本默认 `58130` |
| `ZHKU_DB_URL` | 仅允许 `jdbc:postgresql://127.0.0.1:<port>/zhkuagent_rulecheck_e2e` | 脚本默认端口 `55441` |
| `ZHKU_DB_PASSWORD` | 规章库口令，**仅从进程环境读取**（禁止 `-D` 参数或配置文件写入） | 脚本生成一次并落盘于 `tmp/rule-check-identity/state.json` |
| `ZHKU_RULECHECK_IDENTITY_DB_URL` | 仅允许 `jdbc:postgresql://127.0.0.1:<port>/zhkuagent_rulecheck_identity` | 脚本默认端口 `55440` |
| `ZHKU_RULECHECK_IDENTITY_DB_USER` | 身份库用户名（`[A-Za-z_][A-Za-z0-9_]{0,62}`） | 脚本自动生成一次并固化 |
| `ZHKU_RULECHECK_IDENTITY_DB_PASSWORD` | 身份库口令（仅进程环境，停机保留） | 脚本自动生成一次并固化 |
| `ZHKU_STUDENT_EXECUTION_MODE` | `SIMULATED`（离线模拟）或 `ONLINE`（公网模型） | `-ExecutionMode SIMULATED` / `ONLINE` |

### 2.2 `ONLINE` 受控在线模式必填与推荐值（缺任一项启动直接 Fail-Fast）

| 变量名 | 校验约束（宿主 + Spring 配置强一致） | 推荐小规模试点值 |
| --- | --- | --- |
| `ZHKU_RULE_AGENT_MODE` | 必须为 `ONLINE` | `ONLINE` |
| `DASHSCOPE_API_KEY` | 必须为有效真实密钥，严禁写入命令行/日志/仓库 | 进程/系统环境变量注入 |
| `ZHKU_RULE_AGENT_AUTHORIZATION_ID` | 非空，**禁止 `LOCAL_TEST_ONLY`** | 当批次受控审批编号 |
| `ZHKU_RULE_AGENT_CALL_ALLOWANCE` | 全站每日供应商调用硬上限，范围 `1..5000` | `300` |
| `ZHKU_RULE_AGENT_ACTOR_DAILY_TASKS` | 单用户每日最多创建任务数，必须 `>= 1` | `20` |
| `ZHKU_RULE_AGENT_ACTOR_WINDOW_TASKS` | 单用户滑动窗口最多创建任务数，必须 `>= 1` | `5` |

### 2.3 关键可选变量与禁止混用边界

| 变量 / JVM 属性 | 说明与默认值 |
| --- | --- |
| `ZHKU_RULE_AGENT_ACTOR_WINDOW_SECONDS` | 滑动窗口秒数（必须 `>= 1`），未配置默认 `60`；推荐 `60` |
| `ZHKU_RULE_AGENT_QUOTA_ZONE_ID` | 日配额自然日时区（合法 `ZoneId`），未配置默认 `Asia/Shanghai` |
| `-Dzhku.t06.handbookPdf` | 显式覆盖 2025 手册 PDF 路径；未设置时优先读取 `knowledge/data/raw/2025版学生手册2025.9.2.pdf`，再回退历史外部目录并强制校验 SHA-256 |
| `ZHKU_RULECHECK_TASK_BATCH_DIRECTORY` / `PACKAGE_SHA256` / `SUMMARY_SHA256` | 封存任务回放参数；**严禁与 `ONLINE` 模式同时设置**，否则直接拒启 |

---

## 3. 日常启停、持久化卷管理与异常恢复

### 3.1 检查、启动、状态查看与停止（Windows 普通终端）

```powershell
# 1. 启动前环境与命名卷/端口只读体检
.\knowledge\scripts\start-persistent-rule-check.cmd -Action Check

# 2. 启动受控在线试点（自动复用/创建 zhkuagent-rulecheck-identity-data 与 zhkuagent-rulecheck-rules-data）
.\knowledge\scripts\start-persistent-rule-check.cmd -Action Start -ExecutionMode ONLINE

# 3. 查看运行状态、容器与卷挂载状态
.\knowledge\scripts\start-persistent-rule-check.cmd -Action Status

# 4. 优雅停止（向宿主 stdin 发送 STOP，停容器但保留两套命名卷与 state.json）
.\knowledge\scripts\start-persistent-rule-check.cmd -Action Stop
```

> 安全提醒：`tmp/rule-check-identity/state.json` 保存两套容器创建时固化的用户名/口令与卷映射（已在 `.gitignore` 中忽略）。**任何排错均禁止 `docker volume rm` 删除命名卷**；重建容器必须复用 `state.json` 中的原始凭据。

### 3.2 优雅停机与非正常强杀后的目录锁恢复

- **正常 `-Action Stop` 行为**：宿主退出时触发 `Reviewed2025ControlledCatalogue.close()`，按外键顺序仅清理受控试点目录自身行（`citation_audit` -> `retrieval_index_entry` -> `retrieval_index_run` -> `embedding_profile` -> `knowledge_chunk` -> `knowledge_source`），**完整保留 V34 `rule_agent_daily_quota`、`rule_agent_task_rate_event` 以及历史任务记录**，确保下次 `-Action Start` 可顺利复装目录而不丢失配额与业务数据。
- **非正常强杀/断电恢复**：若进程未走 `STOP` 直接崩溃，下次启动 `Reviewed2025ControlledCatalogue.installOnIsolatedDatabase` 会拒绝非空表并报 `受控资料导入只允许空临时库`。恢复步骤：
  1. 先执行 `docker exec` 或备份保留当前卷快照，严禁删卷；
  2. 在 `zhkuagent_rulecheck_e2e` 内核对 `knowledge_source` 是否仅残留上轮 `controlled-2025-local` 未退出目录记录，按需清理该受控目录行（保留 `rule_agent_*` 表）或使用 `pg_restore` 恢复至停机前干净备份后重启。

---

## 4. PG16 + pgvector 离线备份与恢复

### 4.1 自动化离线一致性演练（Pilot-S3a 已实跑验证）

仓库新增 [verify_pgvector_backup_restore.py](../../knowledge/scripts/verify_pgvector_backup_restore.py)，用于在零残留临时 PG16 容器内完整验证 `Flyway V1–V34` + `pgvector` 1024 维 HNSW 近邻召回 + V34 配额账本的 `pg_dump` / `pg_restore` 等价性：

```bash
python3 -B knowledge/scripts/verify_pgvector_backup_restore.py --summary /tmp/pilot-s3a-backup-restore-summary.json
```

**本次 PG16 实跑校验结论（2026-12-10）**：
- 镜像：`pgvector/pgvector:0.8.6-pg16-bookworm`（`passed: true`，`cleanupConfirmed: true`，零容器残留）；
- 迁移与体积：Flyway 最新版本 `34`（共 `30` 条迁移记录），自定义格式备份 `backupBytes = 119347`；
- 恢复后源/目标双库完全一致：`flyway_schema_history(30)`、`knowledge_source(1)`、`knowledge_chunk(3)`、`embedding_profile(1)`、`retrieval_index_run(1)`、`retrieval_index_entry(2)`、`rule_agent_daily_quota(2)`、`rule_agent_task_rate_event(2)` 全部一致；扩展 `pg_trgm` + `vector` 与索引 `idx_retrieval_index_entry_embedding_1024_hnsw` 存在；`SET LOCAL hnsw.iterative_scan = relaxed_order` 下 `<=>` Top-1 命中同一 `chunk_id`（`top1Distance = 0.1999999881`，`top1DistanceDelta = 0.0`）；V34 配额（`GLOBAL_PROVIDER_CALL:GLOBAL = 42`、`ACTOR_DAILY_TASK = 7`）完全一致。

### 4.2 试点期人工 `pg_dump` / `pg_restore` 实操命令

> 口令通过当前进程环境注入（`-e PGPASSWORD` 只传变量名，不传明文）；备份文件放至仓库外本机安全目录，严禁提交 Git。

```bash
# 备份规章/任务/配额库（身份库同理，替换容器名与库名/用户名）
export PGPASSWORD="<当前规章库口令>"
docker exec -e PGPASSWORD zhkuagent-rulecheck-rules \
  pg_dump -h 127.0.0.1 -U zhkuagent -d zhkuagent_rulecheck_e2e -Fc --no-owner --no-privileges \
  > /safe/backups/rules-$(date +%F-%H%M).dump

# 在全新空白 PG16 容器中恢复校验
docker exec -i -e PGPASSWORD <target-container> \
  pg_restore -h 127.0.0.1 -U zhkuagent -d zhkuagent_rulecheck_e2e --no-owner --no-privileges --exit-on-error \
  < /safe/backups/rules-YYYY-MM-DD-HHMM.dump
```

---

## 5. HTTP 错误码与启动 Fail-Fast 排查与回滚

### 5.1 运行期常见 HTTP 错误码对照

| HTTP 状态 | 典型 `code` | 含义与处置建议 |
| --- | --- | --- |
| `401` | `AUTHENTICATION_REQUIRED` / `AUTHENTICATION_FAILED` / `AUTH_REVOKED` | 未登录、账号口令错误或 `auth_revision` 已被撤回/改密；引导重新登录 |
| `403` | `ACCESS_DENIED` / `ROLE_DENIED` | 缺少 CSRF token、角色非 `USER`，或访问了 Pilot-S1 封锁的遗留路由 `/rule-check*` / `/tasks/runtime` |
| `409` | `TASK_CONFLICT` / `TASK_EXPIRED` / `LOGIN_EXISTS` | 幂等键载荷冲突、`expectedVersion` 过期或注册重名；前端按最新状态重取或新建任务 |
| `422` | `NEEDS_CONFIRMATION` / `NEW_TASK_REQUIRED` | 高风险动作需确认或任务已终态要求新建任务 |
| `429` | `ACTOR_DAILY_QUOTA_EXCEEDED` / `TASK_RATE_LIMITED` / `TASK_CAPACITY` / `LOGIN_RATE_LIMIT` | 命中单用户日任务上限、提交窗口频控、全站执行队列/日配额或登录限流；核对 V34 表或等待自然日/窗口重置 |
| `503` | `TASK_SERVICE_UNAVAILABLE` / `IDENTITY_UNAVAILABLE` | 规章库或身份库不可达/连接预算耗尽；检查 Docker 容器运行态与 `host-err.log` |

### 5.2 启动阶段 Fail-Fast 常见原因

1. **`在线宿主额度必须为1至5000` / `缺少启动环境：ZHKU_RULE_AGENT_*`**：核对 `ONLINE` 模式 6 项变量及正整数范围。
2. **`查证数据库端口非法或指向原库` / `禁止使用共享演示库端口 54329`**：确保三端口互异且均不为 `54329`。
3. **`查证数据库密码仅来自进程环境`**：禁止使用 `-Dzhku.db.password` 或将其写入属性源。
4. **`指定PDF原件变化` / `NoSuchFileException`**：检查 `knowledge/data/raw/2025版学生手册2025.9.2.pdf`（或 `-Dzhku.t06.handbookPdf`）是否存在且 SHA-256 匹配。
5. **`容器实际用户名/密码与状态文件不一致`**：核对 `tmp/rule-check-identity/state.json`，禁止删卷强起。

### 5.3 紧急回滚步骤

1. 执行 `start-persistent-rule-check.cmd -Action Stop` 优雅停机（**保留命名卷**）；
2. 若涉及数据损坏，从停机前最近一次 `.dump` 用 `pg_restore` 恢复至新容器挂载；
3. 将代码切回上一个稳定提交并重新运行 `mvn -B -pl knowledge -am -DskipTests package`，再次 `-Action Check` 后启动。

---

## 6. 当前诚实边界与 TempDB 实库扫雷汇总

- **`JdbcStructuredRuleIngestor` 事务模型暂不拆分**：保持“入库 + 向量索引同事务”现状，待接入外部 PDF 全量切分压测时再按需评估解耦。
- **仍待后续推进的验证项**：2025 版学生手册 PDF 全量切片与 `chunks_2025.jsonl` 导出、P0-6（48 题报告集与 `scope-lock.json` 冻结）、真实公网 DashScope 模型精度/延迟评测（`PENDING_ONLINE_EVAL`）。
- **纯 `@Tag("tempdb")` 全量 80 类 PG16 扫雷结果（2026-12-10，[run_tempdb_suite.py](../../knowledge/scripts/run_tempdb_suite.py)）**：
  - 总计跑完 **80/80** 类（含自动路由至 `zhkuagent_run_archive_e2e` 的 27 个归档/会话集成类与 1 个双 PG 类），**80/80 容器清理确认（`cleanupConfirmed=true`，零容器残留）**；
  - **59/80 类全部通过**（共通过 **330** 项单项测试，涵盖 `KnowledgeSchemaTest`、`RetrievalSchemaTest`、`RuleAgentQuotaTempDbTest`、`RuleAgentTaskReliabilityTempDbTest`、`RuleCheckDualPostgresRememberMeRestartTest`、核心混合检索及 14 个归档测试）；
  - **21/80 类既有遗留失败**（本次未改生产/测试业务语义，完整保留给后续单分类治理）：
    - **A 类（4 类）**：Pilot-S1 封锁 `/rule-check*`（`denyAll()` 返回 403）导致遗留路由测试失败（`RuleCheckBrowserHttpTest`、`RuleCheckOriginalHttpTest`、`RuleCheckPreviewHttpTest`、`RuleCheckRegisteredAccountHttpTest`）；
    - **B 类（6 类）**：依赖预置演示表/已导入公共选修数据而未在独立空容器执行 Flyway（`PublicElectiveGroundedAnswerAcceptanceTest`、`PublicElectiveKeywordSearchAcceptanceTest`、`PublicElectiveRetakeSharedCorpusTest`、`JdbcElectiveRetakeEvidenceFinderIntegrationTest`、`JdbcCreditLimitEvidenceFinderIntegrationTest`、`AnonymousTelemetryTest`）；
    - **C 类（1 类）**：`CampusRunArchiveSchemaIntegrationTest` 硬编码最高迁移版本为 `21`（实际已升至 `34`）；
    - **D 类（8 类）**：`ControlledCampusTestFixtures$Running.remainingConnections()` 在 `context.close()` 关闭 Spring `HikariDataSource` 后再次借连触发 `受控连接退出未确认`（5 个进程内测试 + 3 个派生子进程重启/演示测试）；
    - **E 类（1 类）**：`RuleCheckPersistentLoginSecurityHttpTest` 并发持久登录恢复出现 `[503, 200]` 竞态；
    - **F 类（1 类）**：`RuleHybridRetrievalAblationTempDbTest` `e4Report.conflictPositiveRecall()` 实测 `0.5`（断言 `1.0`）。
- **遗留 A/B 类 `@Tag("tempdb")` 测试收口（2026-12-16）**：继 Pilot-S3b 修复上述 C/D/E/F 共 11 类后，本次移除 2 个仅测已封锁 `/rule-check*` 老路由的测试类（`RuleCheckOriginalHttpTest`、`RuleCheckBrowserHttpTest`，全仓 `tempdb` 总量更新为 **79** 类），保留活跃 `/auth/*` 会话隔离用例，并为 6 个 B 类测试补齐 `ZhkuFlywayTestSupport` 自动建表与审核语料初始化；定向实测本次治理的 **8/8 类（38 项测试）**及前序 **30/30 类（141 项测试）**在独立 PG16 容器全部通过（`cleanupConfirmed=true`）。
