> **历史流水账归档（截至 2026-12-11）**：当前最新状态总览与入口见根目录 [STATUS.md](../../STATUS.md)。

# ZhkuAgent 开发交接

## 2026-12-11 Deploy-S3 Docker 镜像实测、.dockerignore 防泄漏与 GHCR 自动构建（`feat/deploy-s3-docker-ghcr-ci`）

- **0 基线与 PR #25 合入记录**：PR #25（Deploy-S2）已转正并确认 CI（`trial-contracts` / `replay`）全绿，已通过 merge commit 合入 `main` 并清理分支，最新 `origin/main` SHA 为 `ccb3c6ea5f54d74417da082e6e57f8c1c730c5a4`。本任务基于 `ccb3c6ea` 新建独立分支 `feat/deploy-s3-docker-ghcr-ci`，严禁修改或推送 `main`；零改动 Java 业务/测试代码、前端页面/测试/`nginx.conf`、现有 `agent-eval-chain.yml`、`tools/offline-deepseek-batch/` 与 `docs/engineering-ledger/`；两个既有 `Dockerfile`（[knowledge/Dockerfile](../../knowledge/Dockerfile) 与 [agent/frontend/Dockerfile](../../agent/frontend/Dockerfile)）实测一次构建通过，未发现缺陷、保持零改动。
- **1 加固 `.dockerignore` 与沙箱双镜像实测构建/冒烟/防泄漏扫描（`13a40e6`）**：
  - 加固根目录 [.dockerignore](../../.dockerignore) 与前端 [agent/frontend/.dockerignore](../../agent/frontend/.dockerignore)，严格排除 `.git`、`.github`、`.idea`/`.vscode`/`.workbuddy`、`**/target`、`**/node_modules`、`**/dist`、`**/build`、`**/__pycache__`、`data/raw`、`data/local-admin`、`knowledge/data/raw`、`knowledge/data/local-admin`、`artifacts`、`deploy/.env`、`deploy/data`、`deploy/backups`、`docs/evidence`、`**/application-local.yml`、`**/.env*`、`*.pdf`/`**/*.pdf`、`**/chunks_2025.jsonl` 及前端 `tests`；
  - 沙箱实跑后端 `docker build -f knowledge/Dockerfile -t zhkuagent-backend:s3-test .`（退出码 `0`，镜像 `494MB`）与前端 `docker build -f agent/frontend/Dockerfile -t zhkuagent-frontend:s3-test agent/frontend`（退出码 `0`，镜像 `103MB`）；
  - 双镜像容器冒烟实测通过：后端 `--ingest --help` 正常输出 `StructuredHandbookIngestCli` 帮助并退出 `0`（运行身份 `uid=999(zhku)`）；前端注入 `ZHKU_CONTROLLED_BACKEND_HOST=127.0.0.1` 与 `ZHKU_CONTROLLED_BACKEND_PORT=8080` 后执行 `nginx -t` 输出 `syntax is ok` / `test is successful`，`nginx -T` 确认 `proxy_pass http://127.0.0.1:8080;` 与 `try_files $uri $uri/ /index.html;` 渲染完整且 `/usr/share/nginx/html/index.html` 非空；
  - 双镜像全盘防泄漏扫描（`find /` 排查 `*.pdf`、`chunks_2025.jsonl`、`.env`、`.env.*`）均输出 `SCAN_CLEAN`，随后清理全部临时测试镜像与容器（`docker ps -a` / `docker images` 零残留）。
- **2 新增 GHCR 自动构建与推送工作流（`2afdf37`）**：
  - 新增 [.github/workflows/docker-images.yml](../../.github/workflows/docker-images.yml)：覆盖 `pom.xml`、`agent/pom.xml`、`agent-runtime/**`、`knowledge/**`、`agent/frontend/**`、`deploy/**`、`.dockerignore` 与工作流自身的 `pull_request`（仅构建+冒烟+扫描，`push: false`）、`push` 至 `main` 及 `workflow_dispatch`；
  - `permissions` 仅启用 `contents: read` 与 `packages: write`（直接使用内置 `GITHUB_TOKEN`），并行构建 `linux/amd64` 镜像并启用 `type=gha` 缓存，推送前先 `load: true` 跑通同款容器冒烟与全盘防泄漏扫描，合入 `main` 后推送小写 `ghcr.io/jayhavena/zhkuagent-backend` 与 `ghcr.io/jayhavena/zhkuagent-frontend`（标签含 `sha-<short>` 及 `main` 分支 `latest`）。
- **3 更新 `deploy/` 编排与 2C2G 免编译拉取上线指引（`8d3afee`）**：
  - 更新 [deploy/docker-compose.yml](../../deploy/docker-compose.yml)，为 `backend` 与 `frontend` 补齐 `image: ghcr.io/jayhavena/zhkuagent-{backend,frontend}:${ZHKU_IMAGE_TAG:-latest}` 并保留原有 `build:` 配置作为本地源码编译兜底；
  - 更新 [deploy/.env.example](../../deploy/.env.example)（新增可选 `ZHKU_IMAGE_TAG=latest`）与 [deploy/README.md](../../deploy/README.md)（将 `docker compose ... pull` 设为 2C2G 首选免编译路径，注明首次推送 GHCR 后需在 GitHub Packages 设为 Public 或在服务器执行 `docker login ghcr.io`，并保留本机 `build` 兜底与 2G Swap 说明）。
- **4 校验收口与诚实边界（`2026-12-11`）**：
  - `docker compose -f deploy/docker-compose.yml config --quiet` 与 `--env-file deploy/.env.example config --quiet` 均通过，`config --images` 输出 `ghcr.io/jayhavena/zhkuagent-backend:latest`、`ghcr.io/jayhavena/zhkuagent-frontend:latest` 与 `pgvector/pgvector:0.8.6-pg16-bookworm`；
  - 诚实边界：GHCR `push: true` 仅在合入 `main`（或手动 `workflow_dispatch`）时触发，PR 阶段仅验证 `linux/amd64` 构建、容器冒烟与防泄漏扫描（`push: false`）；首次推送至 GHCR 后需由仓库所有者在 GitHub Packages 将两包设为 Public（或以具备 `read:packages` 权限的 Token 登录 GHCR）方可在云服务器直接拉取。

## 2026-12-11 Deploy-S2 可选注册邀请码、前端注册提示与点踩错题联表导出（`feat/deploy-s2-invite-code-and-badcase-join`）

- **0 基线与 PR #24 合入记录**：PR #24（Deploy-S1）CI 全绿（`replay` / `trial-contracts` 均 `pass`），已通过 merge commit 合入 `main` 并清理远端/本地旧分支，最新 `origin/main` SHA 为 `0f06a453d04f56c59f961625021eb09c414c1233`。本任务基于 `0f06a453` 新建独立分支 `feat/deploy-s2-invite-code-and-badcase-join`，严禁修改或推送 `main`；零新增 V35 迁移或自由文本备注列、零改动 `tools/offline-deepseek-batch/`、保持 `/rule-check*` 与 `/tasks/runtime` 的 `denyAll()` 封锁、保持默认无邀请码与 16 位密码最短长度兼容。
- **1 后端可选注册邀请码、可配置密码下限与注册策略接口（`81ac295`）**：
  - [PreviewIdentityRepository](../../knowledge/src/main/java/com/zhku/knowledge/security/PreviewIdentityRepository.java) 新增带 `minPasswordLength` 的构造重载（默认 `16`，合法范围 `8..64`，保留原单参构造不破坏既有调用方），`register` / `authenticate` / `changePassword` 统一按实例长度下限与可打印 ASCII 校验；
  - [RuleCheckPreviewSecurityConfiguration](../../knowledge/src/main/java/com/zhku/knowledge/security/RuleCheckPreviewSecurityConfiguration.java) 与 [RuleCheckPreviewConfiguration](../../knowledge/src/main/java/com/zhku/knowledge/rulecheck/web/RuleCheckPreviewConfiguration.java) 解析并启动期 Fail-Fast 校验 `zhku.rule-check-preview.min-password-length`（`8..64`）与 `zhku.rule-check-preview.register-invite-code`（留空关闭、非空限 128 字符无控制字符且不回显明文）；
  - [RuleCheckAuthController](../../knowledge/src/main/java/com/zhku/knowledge/rulecheck/web/RuleCheckAuthController.java) 支持可选 `inviteCode`（启用时以 `MessageDigest.isEqual` 常量时间比对，缺/错返回 HTTP `403` `INVALID_INVITE_CODE` 与 `Cache-Control: no-store`），并新增只读 `GET /api/zhku/controlled-preview/v2/auth/register-policy` 返回 `{inviteCodeRequired, minPasswordLength}`（由 [PreviewSecurityConfiguration](../../knowledge/src/main/java/com/zhku/knowledge/security/PreviewSecurityConfiguration.java) 放行 `permitAll()` 且跳过失效会话拦截，绝不回传邀请码明文）；
  - [ControlledPilotDockerServer](../../knowledge/src/main/java/com/zhku/knowledge/controlled/ControlledPilotDockerServer.java) 校验并透传 `ZHKU_MIN_PASSWORD_LENGTH` 与 `ZHKU_REGISTER_INVITE_CODE`（邀请码经 `defaultProperties` 内存注入、绝不拼入命令行参数数组或启动日志），并在 [deploy/docker-compose.yml](../../deploy/docker-compose.yml) 与 [deploy/.env.example](../../deploy/.env.example) 完成接线（示例 `ZHKU_REGISTER_INVITE_CODE=change-me-pilot-invite`、`ZHKU_MIN_PASSWORD_LENGTH=8`）；新增单测 [RuleCheckRegisterPolicyAndInviteCodeTest](../../knowledge/src/test/java/com/zhku/knowledge/rulecheck/web/RuleCheckRegisterPolicyAndInviteCodeTest.java)（`4/4`）并扩展 [ControlledPilotDockerServerTest](../../knowledge/src/test/java/com/zhku/knowledge/controlled/ControlledPilotDockerServerTest.java)（`6/6`）。
- **2 前端注册页适配邀请码与清晰账号/密码规则提示（`e121f88`）**：
  - [rule-check.js](../../agent/frontend/src/api/rule-check.js) 新增 `fetchRegisterPolicy()` 请求 `GET /api/zhku/controlled-preview/v2/auth/register-policy`（校验布尔与 `8..64` 整数契约），更新 `register()` 仅在填写非空 `inviteCode` 时附带该字段；
  - [RuleAccount.vue](../../agent/frontend/src/views/RuleAccount.vue) 与 [rule-check.css](../../agent/frontend/src/styles/rule-check.css) 进入注册/账号视图时拉取策略（异常平滑回退默认 16 位无邀请码），按 `inviteCodeRequired` 动态展示必填邀请码输入框与 `INVALID_INVITE_CODE` 中文提示，明确标注账号（小写字母开头 3–32 位）与密码（`{minPasswordLength}`–64 位英文/数字/符号）规则及前置校验；补充 [rule-account.test.mjs](../../agent/frontend/tests/rule-account.test.mjs) 契约测试（前端全量 **245/245** 通过，学生/回放双入口构建及 `verify_replay_css.py` `6,685` 字节零漂移通过）。
- **3 点踩错题联表可读导出与部署文档（`b4bbfa6`）**：
  - 扩展 [export_weekly_bad_cases.py](../../knowledge/scripts/export_weekly_bad_cases.py)（默认参数与原有 7 字段 JSONL 100% 不变）：新增 `--include-details`（`LEFT JOIN rule_agent_task` + `LEFT JOIN LATERAL task_audit_events`，仅选非 PII 列提取 `question`、`finalCoverage`、`failureCode`、`answerSummary`、`citations`、`topKCandidates`、`latencyMs`，严格剥离 `actor_hash`/`owner_actor_id`）、`--markdown-out <path>`（生成结构化错题复盘单）及 `--print-sql` / `--input-json -`（支持无暴露端口的 Docker PG16 容器一行命令导出）；
  - 扩展 [test_export_weekly_bad_cases.py](../../knowledge/scripts/tests/test_export_weekly_bad_cases.py)（`9/9`），并在真实临时 PG16（`pgvector/pgvector:0.8.6-pg16-bookworm` + 真实 V24/V26/V31/V33 迁移表）实跑验证联表 SQL 语法、字段提取、零 PII 与 Markdown 渲染通过（零容器残留）；更新 [deploy/README.md](../../deploy/README.md) 补全邀请码/密码长度配置说明与一行 `docker compose exec` 导出错题命令。
- **4 全量验收与诚实边界（`2026-12-11`）**：
  - `mvn -B -pl knowledge -am clean test`：`agent-runtime` **42/42**（5 suites）+ `knowledge` **1,948/1,948**（245 suites）= **1,990/1,990**（0 失败/错误/跳过）；
  - `verify_offline_gate.py`：**1,990/1,990**（`passed=true`）；`verify_core_regression.py`：**350/350**（21 项标准，`passed=true`）；
  - `python3 -B -m unittest discover -s knowledge/scripts/tests -v`：**226/226** 通过；
  - `python3 -B -m unittest discover -s tools/offline-deepseek-batch/tests -p "test_*.py" -v`：**21/21** 通过；
  - `agent/frontend`：`node --test tests/*.test.mjs` **245/245** 通过，学生/回放 `npm run build` 与 `verify_replay_css.py` 均通过；
  - `docker compose -f deploy/docker-compose.yml config --quiet` 与 `--env-file deploy/.env.example config --quiet` 均通过，`docker ps -a` 零容器残留；
  - 诚实边界：本次未调用公网 DashScope 在线 API（`PENDING_ONLINE_EVAL`），未在目标云主机上跑真实端到端注册与浏览器点击回流；真实 PG16 联表错题导出在临时容器上基于 V24–V33 真实表结构与合成测试行验证通过。

## 2026-12-11 Deploy-S1 全量 2025 手册入库 CLI、容器全量服务端模式与 2C2G Docker Compose 三件套（`feat/deploy-s1-full-handbook-docker`）

- **0 基线与边界声明**：基于最新 `origin/main`（PR #23 合入提交 `0cee684c22530467de4674c8a4f5b7feb993a7f7`）新建独立分支 `feat/deploy-s1-full-handbook-docker`，严禁修改或推送 `main`。仅改动 `knowledge/`、`agent/frontend/nginx.conf`、`agent/frontend/Dockerfile`、`knowledge/Dockerfile`、`deploy/` 及根目录 `STATUS.md`；零触碰注册/密码业务规则、零新增 V35 迁移、零改动 `tools/offline-deepseek-batch/`、保持 `/rule-check*` 与 `/tasks/runtime` 的 `denyAll()` 封锁，工作区零 PDF、零 `.env`、零 `artifacts/`、零残留容器。
- **1 生产可用全量手册入库 CLI 与磁盘向量缓存（`efe2d79`）**：
  - 新增 [DiskEmbeddingCacheClient](../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/DiskEmbeddingCacheClient.java)（基于 `sha256(text.strip())` 落盘 JSONL 缓存，每 20 批原子刷盘，损坏缓存 fail-fast）；
  - 新增 [StructuredHandbookIngestCli](../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/StructuredHandbookIngestCli.java) 与离线单测 [StructuredHandbookIngestCliTest](../../knowledge/src/test/java/com/zhku/knowledge/retrieval/structured/StructuredHandbookIngestCliTest.java)（`5/5`）：支持读取外部 PDF 原件或 `StructuredRuleDocument` JSON、校验 `--expected-sha256`、自动执行 Flyway `V1–V34`、经 [JdbcStructuredRuleIngestor](../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/JdbcStructuredRuleIngestor.java) 幂等写入指定 PG16 与 `profile-id`（默认 `zhku-handbook-2025-1024`），同 `(doc_family, doc_version, source_sha256)` 已有完整向量时自动幂等跳过（输出 `INGEST_SKIPPED`），显式 `--force` 先在库事务外预计算向量再安全替换；禁用命令行密码参数、URL 嵌入凭据及回环 `54329` 端口，零硬编码库名/演示账号/测试补丁文档。
- **2 容器全量服务端模式 `PRELOADED_FULL_HANDBOOK` 与原文定位暗坑修复（`e77ec83`）**：
  - 修改 [RuleCheckPreviewConfiguration](../../knowledge/src/main/java/com/zhku/knowledge/rulecheck/web/RuleCheckPreviewConfiguration.java)、[RuleCheckPreviewSecurityConfiguration](../../knowledge/src/main/java/com/zhku/knowledge/security/RuleCheckPreviewSecurityConfiguration.java)、[PreviewSecurityConfiguration](../../knowledge/src/main/java/com/zhku/knowledge/security/PreviewSecurityConfiguration.java)、[PersistentStudentTaskConfiguration](../../knowledge/src/main/java/com/zhku/knowledge/controlled/PersistentStudentTaskConfiguration.java) 与 [RuleAgentOnlineHttpConfiguration](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/web/RuleAgentOnlineHttpConfiguration.java)：
    - 新增显式 `PRELOADED_FULL_HANDBOOK` 模式（强约束 `ONLINE` + `hybrid` + `reviewed-tools-enabled=false` + 独立非 `controlled-2025-local` 的 `profile-id`），跳过 10 条公选课入库与 `knowledge/src` 源码目录依赖，启动时通过 `preloadedHandbookProfileGuard` 校验目标 `profile-id` 处于 `ACTIVE` 且有效 1024 维向量数达标；
    - 通过 `NotOnlineHybridCondition` 阻止旧单范围 `ruleCheckOriginalEvidenceService` 在 `ONLINE` + `hybrid` 下抢占 `ruleAgentHybridOriginalLocator`，根治全量手册父子回溯条款访问 `/tasks/{taskId}/originals/{token}` 报 `EXPIRED` 的冲突；
    - 打通 `PersistentStudentTaskConfiguration` 的 `HybridOnlinePipelineConfig` 环境变量覆盖；
    - 仅在显式 `zhku.rule-check-preview.container-deployment=true` + `PRELOADED_FULL_HANDBOOK` 下放行 Docker 服务名 JDBC、单 PG16 同端口双 database（强制库名不同）、`0.0.0.0`/`::` 监听与可配置 `cookie-secure`（同步透传至登出 `clearCookie`），既有本机回环宿主（`127.0.0.1` / 10 条公选课）守卫零破坏；
  - 新增容器入口 [ControlledPilotDockerServer](../../knowledge/src/main/java/com/zhku/knowledge/controlled/ControlledPilotDockerServer.java)（非阻塞无 stdin 依赖，关闭 Spring 默认钩子并注册确定性 JVM `SIGTERM` 排空钩子）与离线单测 [ControlledPilotDockerServerTest](../../knowledge/src/test/java/com/zhku/knowledge/controlled/ControlledPilotDockerServerTest.java)（`6/6`）。
- **3 2C2G Docker Compose 三件套与 Nginx 上游主机参数化（`1e3bb98`）**：
  - 新增后端多阶段 [knowledge/Dockerfile](../../knowledge/Dockerfile)（构建 `persistent.jar` 并经 `jarmode=tools` 解包，入口脚本支持默认 `exec` 启动 `ControlledPilotDockerServer` 作为 PID 1 与 `--ingest` 切换 `StructuredHandbookIngestCli`）；
  - 更新 [agent/frontend/nginx.conf](../../agent/frontend/nginx.conf) 与 [agent/frontend/Dockerfile](../../agent/frontend/Dockerfile) 支持 `${ZHKU_CONTROLLED_BACKEND_HOST}`（默认 `host.docker.internal` 兼容旧预览，扩展 `NGINX_ENVSUBST_FILTER` 同时匹配 `HOST|PORT`）；
  - 新增 [deploy/docker-compose.yml](../../deploy/docker-compose.yml)（硬限 PG `384m` / Java `960m` / Nginx `96m`，`zhku_data` `internal: true` 彻底隔离数据库，仅 Nginx 暴露宿主机端口）、[deploy/postgres-init/01-init-databases.sql](../../deploy/postgres-init/01-init-databases.sql)（实测临时 PG16 容器创建 `zhkuagent_rulecheck_identity` 与 `vector`/`pg_trgm` 扩展通过）、[deploy/.env.example](../../deploy/.env.example)、[deploy/.gitignore](../../deploy/.gitignore) 与 [deploy/README.md](../../deploy/README.md)（含 2G Swap、首次入库与日常启停/备份命令）。
- **4 真实 PG16 实库验收、全量离线门禁与诚实边界（`43244d5`，`2026-12-11`）**：
  - 新增实库端到端验收 [ControlledPilotDockerServerTempDbTest](../../knowledge/src/test/java/com/zhku/knowledge/controlled/ControlledPilotDockerServerTempDbTest.java) 并同步更新 [test_run_tempdb_suite.py](../../knowledge/scripts/tests/test_run_tempdb_suite.py) 发现数量断言（`80 -> 81`）；
  - 真实临时 PG16（`pgvector/pgvector:0.8.6-pg16-bookworm`）`run_tempdb_suite.py --classes com.zhku.knowledge.controlled.ControlledPilotDockerServerTempDbTest`：**3/3 通过**（`cleanupConfirmed=true`，验证 Flyway `V1–V34` → 入库 CLI 幂等与 100% 磁盘缓存复用 → `PRELOADED_FULL_HANDBOOK` + `PgHybridRuleRetriever` 父子回溯 `/originals/{token}` 命中 `ruleAgentHybridOriginalLocator` 返回 `200` → 子 JVM 单 PG16 同端口双库 + `0.0.0.0` + `cookieSecure=true` + `/dev/null` 无 stdin + `SIGTERM` 输出 `CONTROLLED_PILOT_SERVER_STOPPED` 优雅退出）；
  - `mvn -B -pl knowledge -am clean test`：`agent-runtime` **42/42**（5 suites）+ `knowledge` **1,944/1,944**（244 suites）= **1,986/1,986**（0 失败/错误/跳过，既有回环守卫测试零破坏）；
  - `verify_offline_gate.py`：**1,986/1,986**（`passed=true`）；`verify_core_regression.py`：**350/350**（21 项标准，`passed=true`）；
  - `python3 -B -m unittest discover -s knowledge/scripts/tests -v`：**224/224** 通过；
  - `python3 -B -m unittest discover -s tools/offline-deepseek-batch/tests -p "test_*.py" -v`：**21/21** 通过；
  - `docker compose -f deploy/docker-compose.yml config --quiet` 与 `--env-file deploy/.env.example config` 均通过，`docker ps -a` 零容器残留，`persistent.jar` `jarmode=tools` 解包与 `--help` 实测通过；
  - 诚实边界：本次未调用公网 DashScope 在线 Embedding/Rerank/Chat API（标 `PENDING_ONLINE_EVAL`），未在目标 2C2G 云主机上执行全套 Docker 镜像构建与 1,281 切片真实 PDF 首次在线入库；既有 Windows 本地 `agent/frontend/compose.preview.yaml` 按范围未改，若直接复用该旧文件挂载 `nginx.conf` 需补配 `ZHKU_CONTROLLED_BACKEND_HOST` 与 `NGINX_ENVSUBST_FILTER`。

## 2026-12-11 Pilot-P0-6 对齐 3 道 R2 题终态并正式冻结 48 题报告集（`feat/pilot-p0-6-freeze-r2-report-set`）

- **0 基线与边界声明**：基于最新 `origin/main`（PR #21 合入提交 `5baa0204e9f0750b78b0a73667eb3a9de7feaf25`）新建独立分支 `feat/pilot-p0-6-freeze-r2-report-set`，严禁修改或推送 `main`。仅改动 `tools/offline-deepseek-batch/p0/`、`tools/offline-deepseek-batch/tests/` 与根目录 `STATUS.md`；零 PDF、零 `artifacts/`、零生产代码（`knowledge/src/main/`、`agent/frontend/`）改动，零触碰 `review_ui/` 与 `jury/`，不新增评测脚本。
- **1 落盘所有者确认的 48 题正式冻结 R2 报告集（`c348f11`）**：
  - 按 ADR-030 不可变审计链约定保留历史 AI 草案 [p0_6_r2_candidates_draft.jsonl](../../tools/offline-deepseek-batch/p0/p0_6_r2_candidates_draft.jsonl)（SHA-256 `7d9c4808fc8391f2c40de4223fcb063dc32565f5aabd0ae532df135fb2dfaf0e`）原样不动，新增正式冻结报告集 [p0_6_r2_report_set_frozen.jsonl](../../tools/offline-deepseek-batch/p0/p0_6_r2_report_set_frozen.jsonl)（48 题、`105,358` 字节、SHA-256 `e26467050cde02b6257820d969252b9f75ab647176795734e026c42e02e2ffaf`）；
  - 对齐 Pilot-S1 后端锁定的 4 个反问槽位（`courseType` / `assessmentStatus` / `educationLevel` / `cohort`），将 `R2-EL-12`、`R2-AS-13`、`R2-AC-12` 主终态 `expectedOutcome` 由 `ASK_CLARIFICATION` 调整为 `QUALIFIED_ANSWER`（`allowedOutcomes` 调整为 `["QUALIFIED_ANSWER", "ASK_CLARIFICATION"]`），并同步更新 `requiredPoints` 为“分情形并列说明条件与后果，不把单一情形当唯一结论”；保留 `R2-EL-13`、`R2-AS-12`、`R2-AC-13` 为 `ASK_CLARIFICATION`（三主题每主题终态分布均为 `4 COMPLETE / 5 QUALIFIED / 3 PARTIAL / 1 CLARIFICATION / 3 SAFE_REFUSE_OR_CONFLICT`）；
  - 全部 48 题更新为所有者人工确认：`review_status="SELF_REVIEWED_SINGLE_REVIEWER"`、`reviewer="Jayhavena"`、`warehouse="R2_FROZEN_REPORT"`、`reviewedAtUtc="2026-12-11T03:58:47Z"`，保持 `samplingStatus="EXPLORATORY"` 与 `isolationFlag="ISOLATION_CLEAR"`。
- **2 正式冻结 `scope-lock.json` 并加固 P0 门禁与 S02 指纹（`54d3b2c`）**：
  - [scope-lock.json](../../tools/offline-deepseek-batch/p0/scope-lock.json) 锁定 `frozen: true`、`questionListStatus: "FROZEN"`、`frozenAtUtc: "2026-12-11T03:58:47Z"`、`frozenBy: "Jayhavena"`，三主题填入全部 48 个有序唯一 `questionIds`（`R2-EL-01..16`、`R2-AS-01..16`、`R2-AC-01..16`，各主题 `questionListStatus="FROZEN"`），记录 `r2ReportSet` 路径、SHA-256、`supersedes` 审计链及边界声明“后续真实学生口语题将另建独立盲测集，不改动本冻结集”；
  - [validate_p0_gates.py](../../tools/offline-deepseek-batch/p0/validate_p0_gates.py) 新增冻结态元数据、SHA-256 / `supersedesSha256` 防篡改、主题有序 `questionIds` 一致性与 `validate_r2_report_set()` 校验（同时保留对历史草案的防原地改写核验）；[collect_env_fingerprint.py](../../tools/offline-deepseek-batch/p0/collect_env_fingerprint.py) 通过 `TRACKED_P0_FILES` 将 `p0_6_r2_report_set_frozen.jsonl` 纳入 S02 `promptAndRubricHashes`（`fileCount=25`）与 `manifest.inputs`；
  - 同步更新 [test_p0_gates_and_fingerprint.py](../../tools/offline-deepseek-batch/tests/test_p0_gates_and_fingerprint.py) 与 [test_p0_6_r2_candidates.py](../../tools/offline-deepseek-batch/tests/test_p0_6_r2_candidates.py)，验证 `frozen=True`/`FROZEN`、3 题终态微调与 3 题反问保留、防字节篡改与题号错序拦截，以及本地 1,281 条真切片 `post_filter.py` 复验。
- **3 ADR-030 P0 全门禁通关验收与诚实边界（`2026-12-11`）**：
  - `python3 -B -m unittest discover -s tools/offline-deepseek-batch/tests -p "test_*.py" -v`：**21/21** 通过；
  - `python3 -B -m unittest discover -s tools/offline-deepseek-batch/audit_fixes -p "test_e4_validation.py" -v`：**1/1** 通过；
  - `python3 -B tools/offline-deepseek-batch/review_ui/smoke_review.py --mode generic --input tools/offline-deepseek-batch/p0/p0_5_synthetic_negatives.jsonl`：通过；
  - 基于最新 `5baa0204` 本地构建 `knowledge/target/knowledge-0.1.0-rc.1-persistent.jar`（SHA-256 `803e7adfe79ff249e435e94166f7c6fd07f351e2e6b632b7c8d01b82c5110ca8`，不入库）与已就位 `artifacts/deepseek-batch-20261211/inputs/chunks_2025.jsonl`（`1,281` 行，SHA-256 `e7caf564da0c5ee1429a9a968af7aa3419542b473f7c7318d4bb669cbaf9e10c`），实跑 `collect_env_fingerprint.py --strict`（`strictReady=true`、`isDirty=false`、`dirtyDiffHash=CLEAN`、`dbSchemaVersion=V34`）与 `validate_p0_gates.py --strict --require-frozen --chunks ...`：`P0_GATES_PASSED`（`frozen=True`、`questionListStatus=FROZEN`，退出码 `0`）；
  - `python3 -B -m unittest discover -s knowledge/scripts/tests -v`：**224/224** 通过（`151.078s`）；
  - 诚实边界：ADR-030 P0 阶段（P0-1 至 P0-6）现已全部离线过关；本冻结集为单人自核（`SELF_REVIEWED_SINGLE_REVIEWER`，非独立双人金标），采样性质为 `EXPLORATORY`，后续真实学生口语题将另建独立盲测集、不改动本冻结集；公网模型在线跑批与 L2/L3 评测仍标 `PENDING_ONLINE_EVAL`。

## 2026-12-10 Pilot-S3b 持久登录/会话并发 503 修复与 11 类 TempDB 遗留失败治理（`fix/pilot-s3b-concurrency-503-and-tempdb-fixes`）

- **0 基线与边界声明**：基于最新 `origin/main`（PR #20 合入提交 `fc60610de183e597ffcb0a0a5aed3005a71d40af`）新建独立分支 `fix/pilot-s3b-concurrency-503-and-tempdb-fixes`，严禁修改或推送 `main`。保持 `PgHybridRuleRetriever`、`RuleVersionConflictDetector`、`PreviewSecurityConfiguration`（`/rule-check*` 与 `/tasks/runtime` 封锁）、`agent/frontend/`、`tools/offline-deepseek-batch/` 及 `docs/engineering-ledger/` 零改动。
- **1 修复 E 类及同源 `SynchronousQueue` 并发 `503`（`4b2ec40`）**：
  - [PreviewIdentityRepository](../../knowledge/src/main/java/com/zhku/knowledge/security/PreviewIdentityRepository.java) 在 `acquire(work, allowWait)` 已取得物理名额且 `closed`/`workers.isShutdown()` 为假时，移除 `RejectedExecutionException` 捕获中的 `!allowWait` 拦截，在原 `work.deadline` 内执行有界 `SynchronousQueue` 交接重试（`Thread.yield()` 4 次后按剩余预算 `sleep <= 1ms`）；
  - [ConversationJdbcAccess](../../knowledge/src/main/java/com/zhku/knowledge/conversation/ConversationJdbcAccess.java) 将 `workers.execute(...)` 移出 `synchronized (admission)` 并执行同源有界交接重试，避免持锁休眠阻塞并发准入或 `close()`，未成功投递时在 `finally` 中回收 `active` 与 `slots`；
  - 在 [PreviewIdentityCurrentConcurrencyTest](../../knowledge/src/test/java/com/zhku/knowledge/security/PreviewIdentityCurrentConcurrencyTest.java) 与 [OwnedConversationStoreFailureTest](../../knowledge/src/test/java/com/zhku/knowledge/conversation/OwnedConversationStoreFailureTest.java) 新增双线程高密度交接并发回归单测（`21/21` 全过，保留满槽快速失败与 2 并发槽位契约），`RuleCheckPersistentLoginSecurityHttpTest` 真实 PG16 连续复跑 `3/3` 次全绿（每次 `5/5`，`cleanupConfirmed=true`）。
- **2 修复 D 类连接池关闭顺序及连带暴露的 2 处测试夹具回归（`a3feff3`）**：
  - [ControlledCampusTestFixtures](../../knowledge/src/test/java/com/zhku/knowledge/controlled/ControlledCampusTestFixtures.java) 将 `Running` 构造器改为接收外部非 Spring 托管的 `probeSource` 并在 [ControlledCampusTestFixtures.start](../../knowledge/src/test/java/com/zhku/knowledge/controlled/ControlledCampusTestFixtures.java#L139) 与 [ConversationHttpRestartProbe.start](../../knowledge/src/test/java/com/zhku/knowledge/controlled/ConversationHttpRestartProbe.java#L27) 传入 `data.source()`，保留 `context.close()` 后核验 `pg_stat_activity` 归零的防泄漏契约；
  - 消除该卡点后暴露并仅在测试侧同步修复 2 处既有夹具漂移：[ControlledCampusSubmissionHttpTest](../../knowledge/src/test/java/com/zhku/knowledge/controlled/ControlledCampusSubmissionHttpTest.java) 新增 `faultHikari` 保持 `HikariDataSource` 类型满足 `controlledCampusArchiveOwner` 注入同时拦截提交 ACK 丢失；[ControlledManualDemo.submit](../../knowledge/src/test/java/com/zhku/knowledge/controlled/ControlledManualDemo.java#L126) 补传 3C 契约要求的 `Idempotency-Key` 并从 `SubmissionReply` 顶层读取 `runId`；8 个 D 类测试在真实 PG16 全部通过。
- **3 修复 F 类消融夹具与 C 类 Flyway 版本断言（`3e8d7d7`）**：
  - [RuleHybridRetrievalAblationTempDbTest](../../knowledge/src/test/java/com/zhku/knowledge/retrieval/structured/RuleHybridRetrievalAblationTempDbTest.java) 在 `deterministicTopicVector1024()` 中剥离 `ADR-025` 统一拼接的 `[标题 | 版本 / 年级 | 章节路径]\n` 头信息避免章节标题串染正文主题轴，并引入共享领域桥接分量（常规 `v[0]=0.35f, v[1]=0.35f` vs Cat4 `v[0]=0.25f, v[1]=0.0f`）消除 240 条正交历史干扰项导致的小样本 HNSW 图不可达（不改生产检索代码、不削弱 `conflictPositiveRecall == 1.0` 等任何断言；实测 `E4` `recall@1=0.9524`、`recall@5=1.0000`、`conflict_positive_recall=1.0000`、`conflict_false_positive_count=0`，`E3` Cat4 `1.0000` vs `E2` `0.0000`），真实 PG16 连续跑 `3/3` 次通过；
  - [CampusRunArchiveSchemaIntegrationTest](../../knowledge/src/test/java/com/zhku/knowledge/campusagent/archive/CampusRunArchiveSchemaIntegrationTest.java) 将 `migrationIsRepeatableAndHighestVersionIs21` 改为核验 Flyway 重复执行幂等、零失败迁移、`V18–V21` 全成功及 `max(version::integer) >= 21`（`4/4` 通过）。
- **4 11/11 真 PG16 联跑、全量离线门禁与诚实边界（`2026-12-10`）**：
  - `run_tempdb_suite.py` 单次联跑全部 11 个目标 `@Tag("tempdb")` 类（`pgvector/pgvector:0.8.6-pg16-bookworm`）：**11/11 类、40/40 项全绿**，`cleanupConfirmed=true`，`docker ps -a` 零容器残留；
  - `mvn -B -pl knowledge -am clean test`：`agent-runtime` **42/42**（5 suites）+ `knowledge` **1,933/1,933**（242 suites）= **1,975/1,975**（0 失败/错误/跳过）；
  - `verify_offline_gate.py`：**1,975/1,975**（`passed=true`）；`verify_core_regression.py`：**350/350**（21 项标准，`passed=true`）；
  - `python3 -B -m unittest discover -s knowledge/scripts/tests -v`：**224/224**（`149.183s`，全部通过）；
  - 诚实边界：其余 10 个既有 `@Tag("tempdb")` 失败（4 个 A 类 `/rule-check*` `denyAll()` 403 与 6 个 B 类空容器公共选修测试夹具）按范围故意未改；公网 DashScope 模型真实评测保持 `PENDING_ONLINE_EVAL`。

## 2026-12-10 Pilot-S2c 2025 真切片导出、48 题 R2 草案与评测代码最终封口（`feat/pilot-s2c-corpus-r2-draft-and-ci-closure`）

- **0 基线确认与边界守卫**：基于最新 `origin/main`（PR #20 合入提交 `fc60610`）新建独立分支 `feat/pilot-s2c-corpus-r2-draft-and-ci-closure`；严禁修改或推送 `main`，严禁提交 PDF 或 `artifacts/`，仅修改 `tools/offline-deepseek-batch/`、`.github/workflows/agent-eval-chain.yml` 与根目录 `STATUS.md`，`knowledge/src/main/` 与 `agent/frontend/` 零改动，`scope-lock.json` 保持 `frozen: false` / `questionListStatus: "PENDING_P0_6_FREEZE"`。
- **1 元评测 2 处统计/命名收口与 CI 补齐（`a394a2a`、`5ead1bf`）**：
  - [results.py](../../tools/offline-deepseek-batch/review_ui/results.py) 与 [index.html](../../tools/offline-deepseek-batch/review_ui/index.html) 在 `matrix()` 计算 `kappa` 时同步输出 `judgeAbstained`、`abstentionRate`、`abstentionAlertThreshold`（`0.20`，对齐 ADR-030 §5）与 `abstentionAlert`（`>20%` 触发超限告警并在 Markdown 报告输出告警横幅），同时在展示层将 `TNR` 明确标注为 `High-Risk Fail Recall (TNR)`，保留历史 JSON 键名 `TNR` 不破坏既有消费方；
  - [run_jury_triage.py](../../tools/offline-deepseek-batch/jury/run_jury_triage.py) 将第 137 行残留的 `FAKE_ENTAILMENT` / `MISSING_PROVISO` 对齐为 ADR-030 规范标签 `CITATION_MISMATCH` / `MISSING_EXCEPTION`（`SANITY_NEGATIVE_LABELS`），并在 [review_cases.py](../../tools/offline-deepseek-batch/jury/review_cases.py) 入口通过 `normalize_probe_label()` 兼容历史阶段 2C 子类型别名；新增单测 [test_meta_eval_closure.py](../../tools/offline-deepseek-batch/tests/test_meta_eval_closure.py)（`3/3`）；
  - [.github/workflows/agent-eval-chain.yml](../../.github/workflows/agent-eval-chain.yml) 的 `trial-contracts` 接入纯标准库步骤：运行 `tools/offline-deepseek-batch/tests`、`audit_fixes/test_e4_validation.py`、`review_ui/smoke_review.py --mode generic` 与 `p0/validate_p0_gates.py --summary target/p0-gates-summary.json`。
- **2 本地 1,281 条真切片导出与 P0-2 `--strict` 打通（纯本地不入库，`2026-12-10`）**：
  - 本地已就位原件 `knowledge/data/raw/2025版学生手册2025.9.2.pdf`（`5,526,012` 字节，SHA-256 `dd036279ca21beea40351815d21d6d49f1037448a4df45c95e1eb2f8b199f653`，被 `.gitignore` 忽略）；
  - 构建 `knowledge/target/knowledge-0.1.0-rc.1-persistent.jar`（SHA-256 `eb1cb4eef054aee1262e9a5f5e499cd8c0bee2293eb785b1524b26fb11df0fe4`），运行 `RuleHandbookChunkerCli` 与 `export_chunks_2025.py --source handbook-json` 在 `artifacts/deepseek-batch-20261211/inputs/chunks_2025.jsonl` 产出精确 **1,281** 条切片（`PARENT=1,141`、`CHILD=140`、空正文 `0`，`2,110,689` 字节，SHA-256 `e7caf564da0c5ee1429a9a968af7aa3419542b473f7c7318d4bb669cbaf9e10c`）；
  - 在 `artifacts/deepseek-batch-20261211/s02` 跑通 `collect_env_fingerprint.py --strict`（`strictReady=true`、`isDirty=false`、`dirtyDiffHash=CLEAN`、`dbSchemaVersion=V34`）与 `validate_p0_gates.py --strict --chunks ...`，退出码均为 `0`。
- **3 `scope-lock.json` 全手册 49 规章 + 章程清点补齐（`65b46fe`、`1a4f681`）**：
  - 从 1,281 条真切片逐条清点全部 **49** 部具名 `partTitle` 规章（`1,175` 切片）与无 `partTitle` 前置《仲恺农业工程学院章程》8 章（`106` 切片，`1,175 + 106 = 1,281`），替换 [scope-lock.json](../../tools/offline-deepseek-batch/p0/scope-lock.json) 三主题全部 `TBD_FROM_CORPUS`（纳入试点 **16** 部规章 / `503` 切片，明确排除 **33** 部具名规章 / `672` 切片 + 章程 8 章 / `106` 切片），保持 `frozen: false`、`questionListStatus: "PENDING_P0_6_FREEZE"`、`questionIds: []`；在 [validate_p0_gates.py](../../tools/offline-deepseek-batch/p0/validate_p0_gates.py) 与 [test_p0_gates_and_fingerprint.py](../../tools/offline-deepseek-batch/tests/test_p0_gates_and_fingerprint.py) 增补零占位符与 `corpusInventory` 1,281 切片守恒校验。
- **4 48 道无污染 R2 候选草案与校验闭环（`1a4f681`）**：
  - 基于 1,281 条真切片为三主题各起草 16 题（`R2-EL-01..16`、`R2-AS-01..16`、`R2-AC-01..16`），写入 [p0_6_r2_candidates_draft.jsonl](../../tools/offline-deepseek-batch/p0/p0_6_r2_candidates_draft.jsonl)，全量标 `review_status: "AI_DRAFT_PENDING_HUMAN_REVIEW"`、`samplingStatus: "EXPLORATORY"`、`isolationFlag: "ISOLATION_CLEAR"`；每主题均覆盖全部 5 种 ADR-030 终态（`4 COMPLETE / 4 QUALIFIED / 3 PARTIAL / 2 CLARIFICATION / 3 SAFE_REFUSE_OR_CONFLICT`，含 2 道真实库内跨规章冲突题 `R2-AS-14` 与 `R2-AC-14`），全批覆盖全部 8 类零容忍风险标签；
  - 全部 44 道库内题（及 4 道库外拒答题）锚定真实 `chunkId`/`clauseId`/`sentenceIndices`，在真实 1,281 切片上经 `post_filter.py` 实测 `44/44` 全通过（`dropped_invalid=0`、`high_overlap=0`、`blocked=0`，最大中文 2-gram Jaccard `0.1397 <= 0.35`），与仓内 117 道历史调优/评测/压测/合成题零重复（最大两两 Jaccard `0.1452`）；新增单测 [test_p0_6_r2_candidates.py](../../tools/offline-deepseek-batch/tests/test_p0_6_r2_candidates.py)（`3/3`）。
- **5 离线全套验收与诚实边界（`2026-12-10`）**：
  - `python3 -B -m unittest discover -s tools/offline-deepseek-batch/tests -p "test_*.py" -v`：**21/21** 通过；
  - `python3 -B -m unittest discover -s tools/offline-deepseek-batch/audit_fixes -p "test_e4_validation.py" -v`：**1/1** 通过；
  - `python3 -B tools/offline-deepseek-batch/review_ui/smoke_review.py --mode generic --input tools/offline-deepseek-batch/p0/p0_5_synthetic_negatives.jsonl`：通过；
  - `python3 -B tools/offline-deepseek-batch/p0/validate_p0_gates.py --env-fingerprint artifacts/deepseek-batch-20261211/s02/env-fingerprint.json --manifest artifacts/deepseek-batch-20261211/s02/manifest.json --chunks artifacts/deepseek-batch-20261211/inputs/chunks_2025.jsonl --strict`：`P0_GATES_PASSED`（退出码 `0`）；
  - `python3 -B -m unittest discover -s knowledge/scripts/tests -v`：**224/224** 通过（`150.562s`）；
  - 诚实边界：48 道 R2 候选仍为 `AI_DRAFT_PENDING_HUMAN_REVIEW`，`scope-lock.json` 保持 `frozen: false`，须由人工逐题复核后再正式冻结；本次纯本地离线导出切片、未写入 PG16 数据库、未调用任何公网模型 API（`PENDING_ONLINE_EVAL`），之后冻结评测基建代码不再扩写。

## 2026-12-10 Pilot-S3a 受控试点启动契约修复、PG16 备份恢复演练与实库扫雷（`feat/pilot-s3a-tempdb-backup-and-ops`）

- **0 基线确认与独立开发分支**：基于最新 `origin/main`（PR #19 合入提交 `383f290fd1601853639e2ead8a041a058a0de14a`）新建 `feat/pilot-s3a-tempdb-backup-and-ops`，全程严禁修改或推送 `main`，保持 [JdbcStructuredRuleIngestor](../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/JdbcStructuredRuleIngestor.java) 入库与索引同事务逻辑不拆分，严禁修改 `agent/frontend/`、`tools/offline-deepseek-batch/` 与 [PreviewSecurityConfiguration](../../knowledge/src/main/java/com/zhku/knowledge/security/PreviewSecurityConfiguration.java) 的 `/rule-check*` `denyAll()` 封锁。
- **1 修复试点启动契约与启动脚本漂移（`713153b`）**：
  - [PersistentRuleCheckLocalHost](../../knowledge/src/main/java/com/zhku/knowledge/controlled/PersistentRuleCheckLocalHost.java)、[RuleAgentOnlineHttpConfiguration](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/web/RuleAgentOnlineHttpConfiguration.java) 与 [RuleAgentOnlineFactory](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentOnlineFactory.java) 将在线调用日上限 `ZHKU_RULE_AGENT_CALL_ALLOWANCE` 由 `1..24` 放宽至 `1..5000`（保留 `>=1`、`LOCAL_TEST_ONLY` 拦截与单次任务上限），同时在宿主 `options()` 注入 `ZHKU_RULE_AGENT_ACTOR_WINDOW_SECONDS` 可选覆盖并保留默认 `60` 秒；
  - [Reviewed2025ControlledCatalogue](../../knowledge/src/main/java/com/zhku/knowledge/retrieval/Reviewed2025ControlledCatalogue.java) 的 `handbookPdf()` 在 `-Dzhku.t06.handbookPdf` 之后优先查找本仓 `knowledge/data/raw/2025版学生手册2025.9.2.pdf` 与 `data/raw/...`，再回退历史同级/迁移目录；
  - [start-persistent-rule-check.ps1](../../knowledge/scripts/start-persistent-rule-check.ps1) 在 `ONLINE` 模式补齐 `ZHKU_RULE_AGENT_ACTOR_DAILY_TASKS`、`ZHKU_RULE_AGENT_ACTOR_WINDOW_TASKS`、`ZHKU_RULE_AGENT_ACTOR_WINDOW_SECONDS` 校验与透传，并将规章库默认改为命名卷 `zhkuagent-rulecheck-rules-data` 持久化（保留 `-EphemeralRuleDb` 显式开关与 `Invoke-Supervisor` 临时密码优先选择以兼容自动化隔离测试）；同步更新 [PersistentRuleCheckLocalHostTest](../../knowledge/src/test/java/com/zhku/knowledge/controlled/PersistentRuleCheckLocalHostTest.java)、[RuleAgentTaskToolsRegistryTest](../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/web/RuleAgentTaskToolsRegistryTest.java)、[Reviewed2025RuntimeAssetsTest](../../knowledge/src/test/java/com/zhku/knowledge/retrieval/Reviewed2025RuntimeAssetsTest.java)（含非外部 PDF 的定位单测）及 [test_start_persistent_rule_check.py](../../knowledge/scripts/tests/test_start_persistent_rule_check.py)。
- **2 PG16 + pgvector 离线备份恢复演练（`3b00299`）**：
  - 新增 [verify_pgvector_backup_restore.py](../../knowledge/scripts/verify_pgvector_backup_restore.py) 与单测 [test_verify_pgvector_backup_restore.py](../../knowledge/scripts/tests/test_verify_pgvector_backup_restore.py)（`6/6`）：自动启动避开 `54329` 的临时 `pgvector/pgvector:0.8.6-pg16-bookworm` 源容器（等待 `pg_isready` 与 `127.0.0.1` TCP `SELECT 1`），通过 `KnowledgeSchemaTest` 执行真实 Flyway `V1–V34`，写入合成本源、父子切片、1024 维向量索引与 V34 配额账本，经 `pg_dump -Fc --no-owner --no-privileges` 导出后在全新空白 PG16 容器执行 `pg_restore --exit-on-error` 并比对；
  - **真实 PG16 演练实跑通过**：`latestFlywayVersion="34"`（30 条迁移行）、`backupBytes=119347`、8 张表行数一致、`pg_trgm`+`vector`+`idx_retrieval_index_entry_embedding_1024_hnsw` 一致、`SET LOCAL hnsw.iterative_scan=relaxed_order` 下 `<=>` Top-1 `chunkId` 一致且 `top1DistanceDelta=0.0`（`0.1999999881`）、V34 配额（`GLOBAL_PROVIDER_CALL:GLOBAL=42`、`ACTOR_DAILY_TASK=7`）一致、`cleanupConfirmed=true`、零容器残留。
- **3 `run_tempdb_suite.py` 归档库路由与 80 类纯 `@Tag("tempdb")` 全量实库扫雷（`bf3e049`）**：
  - 更新 [run_tempdb_suite.py](../../knowledge/scripts/run_tempdb_suite.py) 与 [test_run_tempdb_suite.py](../../knowledge/scripts/tests/test_run_tempdb_suite.py)（`84/84`）：新增 `ARCHIVE_DB_NAME = "zhkuagent_run_archive_e2e"` 与 27 个归档/会话集成测试类路由，并将单类 Maven 调用由 `test` 优化为 `compile surefire:test`（避免每类重复编译 398 个测试源文件）；
  - **80/80 类全部在真实 PG16 临时库跑完**（4 批 × 20 类，`80/80 cleanupConfirmed=true`，零容器残留）：**59/80 类通过**（共 **330** 项单项测试，包括 `KnowledgeSchemaTest`、`RetrievalSchemaTest`、`RuleAgentQuotaTempDbTest`、`RuleAgentTaskReliabilityTempDbTest`、`RuleCheckDualPostgresRememberMeRestartTest`、核心结构化混合检索及 14/27 个归档类）；**21/80 类既有遗留失败**在本 PR 内保持生产/测试语义不动并分 6 类完整归档供后续治理：
    - A 类（4 类）：Pilot-S1 `/rule-check*` `denyAll()` 返回 403（`RuleCheckBrowserHttpTest`、`RuleCheckOriginalHttpTest`、`RuleCheckPreviewHttpTest`、`RuleCheckRegisteredAccountHttpTest`）；
    - B 类（6 类）：未在独立空容器执行 Flyway/预置公共选修数据而报 `relation "knowledge_chunk"/"knowledge_source"` 或表缺失（`PublicElectiveGroundedAnswerAcceptanceTest`、`PublicElectiveKeywordSearchAcceptanceTest`、`PublicElectiveRetakeSharedCorpusTest`、`JdbcElectiveRetakeEvidenceFinderIntegrationTest`、`JdbcCreditLimitEvidenceFinderIntegrationTest`、`AnonymousTelemetryTest`）；
    - C 类（1 类）：`CampusRunArchiveSchemaIntegrationTest` 硬编码最高 Flyway 版本 `21`（实际已到 `34`）；
    - D 类（8 类）：`ControlledCampusTestFixtures$Running.remainingConnections()` 在 `context.close()` 关闭 Spring `HikariDataSource` 后借连触发 `受控连接退出未确认`（5 个进程内测试 + `ControlledCampusIdentityProcessTest`/`ControlledManualDemoTest`/`SubmissionHttpRestartTest` 3 个子进程测试）；
    - E 类（1 类）：`RuleCheckPersistentLoginSecurityHttpTest` 并发持久登录恢复出现 `[503, 200]`；
    - F 类（1 类）：`RuleHybridRetrievalAblationTempDbTest` `e4Report.conflictPositiveRecall()` 实测 `0.5`（断言 `1.0`）。
- **4 单机运维手册、离线全门禁与诚实边界（`2026-12-10`）**：
  - 新增 [controlled-pilot-single-host-runbook.md](../../docs/operations/controlled-pilot-single-host-runbook.md) 并在 [docs/README.md](../../docs/README.md) 建索引；
  - `mvn -B -pl knowledge -am clean test`：`agent-runtime` **42/42**（5 suites）+ `knowledge` **1,931/1,931**（242 suites）= **1,973/1,973**（0 失败/错误/跳过）；
  - `verify_offline_gate.py`：**1,973/1,973**（`passed=true`）；`verify_core_regression.py`：**350/350**（21 项标准，`passed=true`）；
  - `python3 -B -m unittest discover -s knowledge/scripts/tests -v`：**224/224**（`146.913s`，全部通过）；
  - 诚实边界：`JdbcStructuredRuleIngestor` 保持不拆；2025 手册全量 PDF 切片/P0-6 `scope-lock.json` 冻结及公网真实模型评测仍待补跑（`PENDING_ONLINE_EVAL`）；上述 21 个既有 `@Tag("tempdb")` 失败保留作后续单分类处理。

## 2026-12-09 Pilot-S2b-lite P0-5 试标校准落盘与评测工具修复（`feat/pilot-s2b-lite-p0-5-and-tools`）

- **0 基线确认与独立开发分支**：基于 `origin/main`（PR #18 合入提交 `1d4867ab2ad810d29f80995b41d0e477e35d71ea`）新建 `feat/pilot-s2b-lite-p0-5-and-tools`，严禁触碰 `main`、`knowledge/src/main/`、`agent/frontend/`、`docs/engineering-ledger/` 与 `scope-lock.json`（`frozen=false` 保持不变）。
- **1 补齐 `.gitignore` 与修复 `collect_env_fingerprint.py` 默认 JAR 选择（`6d78ca01`）**：
  - 在 [.gitignore](../../.gitignore) 追加 `__pycache__/` 与 `*.pyc`，消除脚本不带 `-B` 运行时生成未跟踪字节码缓存污染工作树与 S02 环境指纹 `dirtyDiffHash` 的问题；
  - 修改 [collect_env_fingerprint.py](../../tools/offline-deepseek-batch/p0/collect_env_fingerprint.py) 新增 `_default_jar_sort_key`，未传 `--jar` 时按 `*-persistent.jar` > `*-controlled.jar` > 普通 `knowledge-*.jar` > 其余非排除 JAR 排序，不再按字典序误选 `*-admin.jar`；在 [test_p0_gates_and_fingerprint.py](../../tools/offline-deepseek-batch/tests/test_p0_gates_and_fingerprint.py) 新增优先级单测（`5/5`）。
- **2 实跑 `mvn package` 验证默认 P0-2 环境指纹采集（`2026-12-09`）**：
  - 执行 `mvn -B -pl knowledge -am -DskipTests package` 构建 `knowledge` 产物后，以默认参数（不传 `--jar`、不加 `--strict` 且不加 `-B`）试跑 `collect_env_fingerprint.py` 输出至临时目录（验收后已清理）：自动选中 `knowledge/target/knowledge-0.1.0-rc.1-persistent.jar`（真实 `jarSha256=afc9496d609b5a5d3e5c8db54a7122e9feba98b167c7388d0c251c23dcc01f2d`），干净工作树下 `isDirty=false`、`dirtyDiffHash=CLEAN`、`dbSchemaVersion.latestVersion=V34`，仅剩 `CHUNKS_EXPORT_MISSING`；构建产物未提交入库。
- **3 落盘人工确认的 P0-5 试标校准记录与报告（`77a8e8cc`）**：
  - 由所有者 `Jayhavena`（`SELF_REVIEWED_SINGLE_REVIEWER`）在手机端完成 [p0_5_synthetic_negatives.jsonl](../../tools/offline-deepseek-batch/p0/p0_5_synthetic_negatives.jsonl) 全部 8 道盲题（`P0-5-NEG-01`–`08`）试标，经 [results.py](../../tools/offline-deepseek-batch/review_ui/results.py) 通用报告逻辑核对一致率：`decisionAgreementRate=1.000 (8/8)`、`labelExactMatchRate=1.000 (8/8)`、`labelTp/Fp/Fn=8/0/0`、`D_all=D_judged=8`（`PASS=0, FAIL=8, UNJUDGEABLE=0`）。
  - 落盘 [p0_5_calibration_record.json](../../tools/offline-deepseek-batch/p0/p0_5_calibration_record.json) 与 [p0_5_calibration_report.md](../../tools/offline-deepseek-batch/p0/p0_5_calibration_report.md)，并在 [test_p0_5_assets.py](../../tools/offline-deepseek-batch/tests/test_p0_5_assets.py) 增补摘要与重算一致性校验单测（`4/4`）。
- **4 离线全套门禁验收与诚实边界（`2026-12-09`）**：
  - `python3 -B -m unittest discover -s tools/offline-deepseek-batch/tests -p "test_*.py" -v`：**15/15** 全部通过；
  - `python3 -B -m unittest discover -s tools/offline-deepseek-batch/audit_fixes -p "test_*.py" -v`：**1/1** 通过；
  - `python3 -B tools/offline-deepseek-batch/review_ui/smoke_review.py --mode generic --input tools/offline-deepseek-batch/p0/p0_5_synthetic_negatives.jsonl`：通过；
  - `python3 -B tools/offline-deepseek-batch/p0/validate_p0_gates.py`：`P0_GATES_PASSED`（`frozen=False`、`questionListStatus=PENDING_P0_6_FREEZE`）；
  - `python3 -B -m unittest discover -s knowledge/scripts/tests -v`：**212/212** 全部通过（`139.999s`）；
  - 诚实边界：当前环境暂无法上传 2025 版学生手册 PDF 原件，因此 `chunks_2025.jsonl` 导出、[scope-lock.json](../../tools/offline-deepseek-batch/p0/scope-lock.json) 三主题 `TBD_FROM_CORPUS` 补充规章核对、P0-2 `--strict` 全通过及 P0-6 48 题报告集冻结（`frozen=false`）继续延后；P0-5 试标仅基于 8 条 `SYNTHETIC` 合成负例单人自核（`SELF_REVIEWED_SINGLE_REVIEWER`），不替代后续 P1-2 的 50–80 条真实人工金标校准与双人独立盲评。

## 2026-12-09 Pilot-S2a ADR-030 P0 前置工程门禁与通用盲审台（`feat/pilot-s2a-eval-p0-infra`）

- **0 PR #17 合入与主干基线确认（`0b6133e2`）**：已完成 PR #17（`fix/pilot-s1-5-frontend-runtime-and-quota-ux`）转正、CI 复核与 merge commit 合入 `main`（SHA：`0b6133e23a97cdd3ce2ac51dc084d298c7a83de9`），并自动清理远端开发分支（`git fetch --prune origin` 确认远端仅余 `main`）。本批次所有改动均基于该主干分支增量推进，严禁触碰 `main`、`knowledge/src/main/`、`agent/frontend/` 与 `ADR-030` 原文档。
- **1 升级 `post_filter.py` 词面重叠硬拒绝（`198f8042`）**：将 [post_filter.py](../../tools/offline-deepseek-batch/post_filter.py) 中中文 2-gram Jaccard `> 0.35`（`HIGH_LEXICAL_OVERLAP`）由“仅打标放行”升级为硬拒绝，拦截候选直接移出 `passed` 并单独计数归档（支持可选 `--rejected` 导出），同步更新报告表头与第 5 节门禁口径；补齐 [test_post_filter.py](../../tools/offline-deepseek-batch/tests/test_post_filter.py)（`4/4`，覆盖 `<= 0.35` 放行边界、`> 0.35` 硬拒绝、报告集隔离与 CLI 端到端链路）。
- **2 统一 ADR-030 八类零容忍标签与 P0-5 试标资产（`cc5503e0`）**：将 [review_cases.py](../../tools/offline-deepseek-batch/jury/review_cases.py) 与 [run_jury_triage.py](../../tools/offline-deepseek-batch/jury/run_jury_triage.py) 零容忍标签统一为 ADR-030 §3.4 规范八标签（第 2 类统一为 `CITATION_MISMATCH`，新增 `OUTCOMES` 五终态）；落盘 [p0_5_rubric_v1.md](../../tools/offline-deepseek-batch/p0/p0_5_rubric_v1.md)（`v1.0-pilot` / `adr030-8label-v1`）与 [p0_5_synthetic_negatives.jsonl](../../tools/offline-deepseek-batch/p0/p0_5_synthetic_negatives.jsonl)（`P0-5-NEG-01`–`08`，每类恰好 1 条且显式标注 `synthetic: true` / `samplingStatus: "SYNTHETIC"`）及 [test_p0_5_assets.py](../../tools/offline-deepseek-batch/tests/test_p0_5_assets.py)（`3/3`）。
- **3 通用单文件盲审台与移动端单屏适配（`fa81928a`）**：改造 [server.py](../../tools/offline-deepseek-batch/review_ui/server.py)、[results.py](../../tools/offline-deepseek-batch/review_ui/results.py)、[index.html](../../tools/offline-deepseek-batch/review_ui/index.html) 与 [smoke_review.py](../../tools/offline-deepseek-batch/review_ui/smoke_review.py)，在保留旧队列模式兼容的前提下新增 `--mode generic --input <jsonl> --output-dir <dir>` 通用盲审模式（脱离 `artifacts/deepseek-batch-20261204/` 与固定题数限制）：支持 `PASS`/`FAIL`/`UNJUDGEABLE`、五终态点选、八标签多选与 `<=620px` 窄屏单手点选，锁定前严格隐藏 `expectedDecision` / `expectedLabels` / `rationale`，锁定后输出 `decisions_generic.jsonl`、ADR-030 双分母与试标一致率复盘报告；新增 [test_review_ui_generic.py](../../tools/offline-deepseek-batch/tests/test_review_ui_generic.py)（`2/2`）。
- **4 落盘 P0-1 口径表与 P0-2 环境指纹工具（`4716a3ae`）**：依据 [rule-check-scope.md](../../docs/product/rule-check-scope.md)、[rule-check-eval-contract.md](../../docs/product/rule-check-eval-contract.md) 与库内已核验 2025 规章正文落盘 [scope-lock.json](../../tools/offline-deepseek-batch/p0/scope-lock.json)（限定 2025 手册边界、2022–2025 级全日制普通本科生、三主题 16×3=48 题结构、`seed=20261209`、`maxProviderCallsPerRun=500`、`reviewerMode=SELF_REVIEWED_SINGLE_REVIEWER`、`frozen=false`、`questionListStatus=PENDING_P0_6_FREEZE`，各主题真实规章已查证入账、未导出全手册补充规章诚实标为 `TBD_FROM_CORPUS`）；新增 [collect_env_fingerprint.py](../../tools/offline-deepseek-batch/p0/collect_env_fingerprint.py)（采集全部 11 项 S02 字段并原子输出 `env-fingerprint.json` + `manifest.json`，JAR 未构建记 `NOT_BUILT`、缺切片记 `MISSING`，`--strict` 模式阻断退出）与 [validate_p0_gates.py](../../tools/offline-deepseek-batch/p0/validate_p0_gates.py)，并补齐 [test_p0_gates_and_fingerprint.py](../../tools/offline-deepseek-batch/tests/test_p0_gates_and_fingerprint.py)（`4/4`）。
- **5 Python 全套离线门禁验收与诚实边界（`2026-12-09`）**：
  - `python3 -B -m unittest discover -s tools/offline-deepseek-batch/tests -p "test_*.py" -v`：**13/13** 全部通过；
  - `python3 -B -m unittest discover -s tools/offline-deepseek-batch/audit_fixes -p "test_*.py" -v`：**1/1** 通过；
  - `python3 -B tools/offline-deepseek-batch/review_ui/smoke_review.py --mode generic --input tools/offline-deepseek-batch/p0/p0_5_synthetic_negatives.jsonl`：通过（0 泄题、双分母与校准指标精确一致）；
  - `python3 -B tools/offline-deepseek-batch/p0/validate_p0_gates.py`：`P0_GATES_PASSED`；
  - `python3 -B -m unittest discover -s knowledge/scripts/tests -v`：**212/212** 全部通过（`136.283s`）；
  - 诚实边界：当前未构建 `knowledge` JAR（`jarSha256=NOT_BUILT`）、本地未导出 `chunks_2025.jsonl`（`chunksExportHash=MISSING`）、`scope-lock.json` 保持 `frozen=false`（`PENDING_P0_6_FREEZE`）且单人复核标 `SELF_REVIEWED_SINGLE_REVIEWER`；P0-5 负例仅用于试标排雷（`SYNTHETIC`），未替代后续真实学生样本抽样与人工独立双评。

## 2026-12-09 Pilot-S1.5 学生端清理 `/tasks/runtime` 与 `429` 配额提示适配（`fix/pilot-s1-5-frontend-runtime-and-quota-ux`）

- **1 下线学生端 `/tasks/runtime` 探测与 `modeError` 冗余状态（`2be9aec8`）**：移除 [RuleCheckView.vue](../../agent/frontend/src/views/RuleCheckView.vue) 中的 `hostInfo`、`modeError`、`loadRuntimeInfo()` 及 `login()`/`checkLogin()` 内调用，并移除 [rule-task.js](../../agent/frontend/src/api/rule-task.js) 的 `validateRuntimeInfo` 与 `runtimeInfo()` 方法，消除 Pilot-S1 封锁 `GET /tasks/runtime` 后页面加载/登录即发无效请求并触发 `403 / modeError` 警告的问题；`simulated` 改为仅由注入的 `runtime?.simulated` 或 `VITE_DEMO_MODE === 'simulated'` 决定，离线回放入口（`VITE_ENTRY_MODE=replay`、[RuleCheckReplayView.vue](../../agent/frontend/src/views/RuleCheckReplayView.vue)、[rule-check.js](../../agent/frontend/src/api/rule-check.js)）与样式边界完全未改。同步将 [rule-task-runtime.test.mjs](../../agent/frontend/tests/rule-task-runtime.test.mjs) 升级为客户端无 `runtimeInfo`、组件挂载及登录/鉴权不发 `/tasks/runtime` 请求的生命周期与 SSR 断言（3 项）。
- **2 接入 HTTP `429` 配额与频控中文提示（`8ef37dab`）**：只读核对 [RuleAgentWebSupport](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/web/RuleAgentWebSupport.java) 响应契约，在 [rule-task.js](../../agent/frontend/src/api/rule-task.js) 新增并导出 `ruleTaskErrorMessage(error)` 并在 [rule-task-workflow.js](../../agent/frontend/src/state/rule-task-workflow.js) `mutate()` 分支接入，精确映射 `ACTOR_DAILY_QUOTA_EXCEEDED`（“今日提问次数已达上限，请明天再试。”）、`TASK_RATE_LIMITED` / 通用 `429`（“提交过于频繁，请稍后再试。”）及 `TASK_CAPACITY`（“当前查证排队较多，请稍后再试。”），保持 `401` / `403` / `409` / `422` / `503` 与不确定网络故障处理不变。在 [rule-task-workflow.test.mjs](../../agent/frontend/tests/rule-task-workflow.test.mjs) 补齐端到端 `429` 状态与错误码回归测试（2 项），并在 [rule-task-page.test.mjs](../../agent/frontend/tests/rule-task-page.test.mjs) 补齐提示展示与底部输入框保持可继续提交的 SSR 验证（1 项）。
- **3 前端单测与双入口构建验收（`2026-12-09`，零后端代码改动）**：
  - `agent/frontend` 下 `node --test tests/*.test.mjs`：**243/243** 全部通过（0 失败 / 0 跳过）；
  - 双入口 Vite 构建均成功：学生包 `agent/frontend/dist` 与回放包 `target/frontend-replay-dist`；
  - `python3 -B knowledge/scripts/verify_replay_css.py --student-dist agent/frontend/dist --replay-dist target/frontend-replay-dist --summary target/replay-css-summary.json`：`passed: true`（`replayCssBytes=6685`，`replayCssSha256=49bc675b49d3c7bb1cb178558f02f5c10e57da92531392ee859b2c7044d7127f`，`sharedIndexCssBytes=10592`，`sharedIndexCssSha256=03007656504ede70bd3acfebe4750af3b2e5ee92b9af6fb7a39304dcc6c23dcc`），零回放样式泄漏。

## 2026-12-09 Pilot-S1 受控试点运行态封口与测试竞态修复（`feat/pilot-s1-runtime-hardening`）

- **1A 持久化日配额与启动强校验（`ab58b7f5`）**：新增 Flyway [V34__create_rule_agent_quota_tables.sql](../../knowledge/src/main/resources/db/migration/V34__create_rule_agent_quota_tables.sql)（`rule_agent_daily_quota` + `rule_agent_task_rate_event`）及 [RuleAgentQuotaRepository](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentQuotaRepository.java)、[JdbcRuleAgentQuotaRepository](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/JdbcRuleAgentQuotaRepository.java)、[InMemoryRuleAgentQuotaRepository](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/InMemoryRuleAgentQuotaRepository.java)、[RuleAgentTaskQuotaPolicy](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentTaskQuotaPolicy.java)、[RuleAgentQuotaConfiguration](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/web/RuleAgentQuotaConfiguration.java)；落地全站每日供应商调用原子预扣/退款、单用户每日任务上限及 `/tasks` 提交滑动窗口频控（超限确定性返回 HTTP `429`：`ACTOR_DAILY_QUOTA_EXCEEDED` / `TASK_RATE_LIMITED`）；[RuleAgentProviderCallBudget](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentProviderCallBudget.java)、[RuleAgentOnlineHttpConfiguration](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/web/RuleAgentOnlineHttpConfiguration.java) 与 [PersistentRuleCheckLocalHost](../../knowledge/src/main/java/com/zhku/knowledge/controlled/PersistentRuleCheckLocalHost.java) 在受控 v2 在线模式下缺少或配置非法日配额时启动直接 Fail-Fast 报错，禁止静默回落 `unlimited()`。新增离线 HTTP 集成单测 `RuleAgentQuotaAndRateLimitTest`（`4/4`）与 PG16 迁移/并发测试 `RuleAgentQuotaTempDbTest`（`@Tag(TEMPDB)`），并更新 [test_run_tempdb_suite.py](../../knowledge/scripts/tests/test_run_tempdb_suite.py) 纯 TempDB 类发现计数（`79 -> 80`）。
- **2A 拒答 / 缺口 / 反问全模板收口（`ef0b1b6d`）**：修改 [HybridOnlineRuleAgentPipeline](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java)、[DeterministicCitationVerifier](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java)、[HybridSlotGapAnalyzer](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridSlotGapAnalyzer.java) 与 [RuleAgentTaskStore](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentTaskStore.java)，将学生可见的 `LLM_ABSTAIN`、`EVIDENCE_GAP`（含部分覆盖 `unaddressed_gaps`）与 `MODEL_CLARIFICATION` 全部锁定为服务端固定模板（仅开放 `courseType` / `assessmentStatus` / `educationLevel` / `cohort` 4 类白名单条件及规范选项映射，无法映射者降级为固定模板 `WEAK_CLARIFICATION_TO_EVIDENCE_GAP`），模型原始文本仅写入内部审计事件与 `LOG.debug`；保持 `ANSWER` 主张 span 核验与 ADR-019 发布约束不变。新增金丝雀防泄漏单测 [RuleAgentTemplateLockoutTest](../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/RuleAgentTemplateLockoutTest.java)（`2/2`）。
- **3A v2 遗留与调试路由封锁（`ffef8794`）**：检索 `agent/frontend/` 确认学生正式入口（`RuleCheckView.vue` → `rule-task-workflow.js:131` → `rule-task.js:44` → `rule-check.js:161`）仅调用 `GET /tasks/{taskId}/originals/{token}`，**零调用** `/rule-check/originals/*`（该路由仅离线回放构建 `VITE_ENTRY_MODE=replay` 的 `rule-check.js:227` 使用）。因此在 [PreviewSecurityConfiguration](../../knowledge/src/main/java/com/zhku/knowledge/security/PreviewSecurityConfiguration.java) 中将 `prefix + "/rule-check"`、`prefix + "/rule-check/**"` 与 `prefix + "/tasks/runtime"` 统一置于 `denyAll()`（且声明在 `prefix + "/tasks/*"` 之前），保留 `RuleCheckController` 与 `PersistentStudentRuntimeController` 源码不删，并同步更新 [RuleCheckPreviewSecurityConfigurationTest](../../knowledge/src/test/java/com/zhku/knowledge/security/RuleCheckPreviewSecurityConfigurationTest.java)（`18/18`，确认匿名返回 `401`、`USER`/`MAINTAINER` 返回 `403 ACCESS_DENIED`）。**前端联动备注（超出 Pilot-S1 只改后端范围，留待前端后续单处理）**：`agent/frontend/src/views/RuleCheckView.vue:266-282`（`loadRuntimeInfo()`）目前仍调用 `GET /tasks/runtime` 并捕获失败为 `modeError = '暂时无法确认当前服务的执行模式，请稍后刷新或重试。'`，后续前端单需同步下线或收敛该探测。
- **4 测试调度竞态修复（`01cabfad`）**：将 [RuleAgentTaskReliabilityJdbcTest](../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/RuleAgentTaskReliabilityJdbcTest.java) 第 1062 行瞬态 `isStopRequested()` 断言调整为 `assertThat(activeWorkerContext.state()).isIn(AgentRunState.STOP_REQUESTED, AgentRunState.CANCELLED)`，保留 `stopReason() == USER_REQUEST` 与终态收敛断言；连续复跑 3 次稳定通过（`21/21 × 3`）。
- **门禁与真实 PG16 验证（`2026-12-09`）**：
  - ADR-017 全量离线门禁（clean）：`agent-runtime` **42/42**（5 suites）+ `knowledge` **1,930/1,930**（242 suites）= **1,972/1,972**（0 失败/错误/跳过）；
  - 核心回归 `verify_core_regression.py`：**350/350**（21 项固定要求）；`AgentEvalChainRegressionTest`：**6/6**；`validate_cases.py`（Dev/Holdout 各 8 题 4 分片）与 `verify_slice_eval_gate.py` 全过；
  - Python 单测 `unittest discover`：**212/212**；前端只读基线 `node --test tests/*.test.mjs`：**238/238**；
  - 真实 PG16 临时库（`pgvector/pgvector:0.8.6-pg16-bookworm`）：`run_tempdb_suite.py --classes KnowledgeSchemaTest,RuleAgentQuotaTempDbTest` 通过 **2/2 类 3/3**（`KnowledgeSchemaTest` `1/1`、`RuleAgentQuotaTempDbTest` `2/2`，均 `cleanupConfirmed=true`）。
  - 公网 DashScope 模型真实问答质量/延迟与真实公网多并发压测标 `PENDING_ONLINE_EVAL`。

## 2026-12-04 检索与评测链路六步加固（`feat/rag-hardening-step1-6`）

- **Step 1（[ADR-024](../../docs/engineering-ledger/adr/ADR-024-incremental-embedding-diff-and-atomic-publish-flip.md)，`cd96e1dc`）**：完成增量 Embedding 差量过滤与发布/索引原子翻牌。新增 `V30`（`INDEXING` 状态、`target_visibility_scope`、`idx_retrieval_index_entry_checksum`）；`RetrievalIndexingService` 在 `embed()` 前按 `(profile, chunk, chunkingVersion)` 与 `(provider, model, dimensions, content_checksum)` 跳过未变切片并安全复用同供应商向量；`ReviewedKnowledgePublisher.publishAsIndexing` 暂存期间保持 `INTERNAL_ONLY` 对线上检索零泄漏，`JdbcRetrievalIndexRepository.completeRunAndActivateSources` 在单 PG 事务内校验 `ACTIVE` profile、防同范围多目标同时激活与全量切片覆盖后原子归档旧版并发布新版。定向单测 `9/9`（重跑 `embed()=0`、3 改 1 `embed()=1`）、PG16 临时库 `3/3` 类 `14/14`（`JdbcAtomicPublishAndIndexingTempDbTest` 3、`JdbcRetrievalIndexingTest` 3、`ReviewedKnowledgePublisherTest` 8，`cleanupConfirmed=true`）、默认离线门禁 `42 + 1,784 = 1,826` 与核心 `348/21` 全过；真实 DashScope Embedding 标 `PENDING_ONLINE_EVAL`。
- **Step 2（[ADR-025](../../docs/engineering-ledger/adr/ADR-025-unified-embedding-header-and-lexical-token-protection.md)，`79ca0188`）**：完成统一向量上下文头与数值/代码词法保护。新增 `EmbeddingTextFormatter`，在 `JdbcStructuredRuleIngestor`（`PARENT`/`CHILD`/独立条款）与 `RetrievalIndexingService`（`IndexableChunk`）两条路径统一注入 `[文档标题 | 版本 / 适用年级 | 章节路径]` 向量输入，并只为子切片向量输入剥离内部重复 `[路径] ` 前缀，严格保留数据库 `content`、`content_checksum` 及 `PassageSpanIndexer` UTF-16 原文坐标（含增补字符 `𠮷`）不变；`IndexableChunk` 对 `applicableCohorts` 做只读防御性拷贝；`RetrievalIndexingService` 与 `JdbcRetrievalIndexRepository` 升级为按 `EmbeddingReuseKey(contentChecksum, contextKey)`（含标题/年级/路径、排除版本号）作用域复用向量，避免同正文跨文档/跨章节串用同时保持 `v1 -> v2` 复用。`AcademicLexicalTokenizer` 保护小数/版本号（含 `v1.2.3`、`GPA-3.50` 边界）、带分隔符条款与字母数字代码（`CS-101`、`ERR_404`、`GB/T-1234`、`ZK-2025-01`），对新索引写入 `zhkucode<hex>` 并在查询侧兼容 `pre-Step-2` 旧 `cs 101` 分词行。定向离线 `46/46`（含 `EmbeddingTextFormatterAndSpanInvariantTest` 6、`AcademicLexicalTokenizerProtectionTest` 26）、PG16 临时库 `3/3` 类 `21/21`（`StructuredLexicalTokenProtectionTempDbTest` 14、`RuleHybridRetrievalTempDbTest` 4、`JdbcAtomicPublishAndIndexingTempDbTest` 3，`cleanupConfirmed=true`）、默认离线门禁 `42 + 1,816 = 1,858` 与核心 `348/21` 全过；公网模型增益标 `PENDING_ONLINE_EVAL`。
- **Step 3（[ADR-026](../../docs/engineering-ledger/adr/ADR-026-parallel-hybrid-retrieval-and-ttft-observability.md)，`392f6a14`）**：完成混合/补查检索并发化与生产 TTFT 可观测性落库。新增 `RuleAgentExecutionContext` 在虚拟线程上捕获并清理外层/子截止点（含 `closed` 与终态检查）、线程安全 `AtomicInteger` CAS `SupplementaryScope`、`RuleAgentTraceContext` 与 `MDC`；`PgHybridRuleRetriever` 默认并行执行 Dense 与 Lexical 独立只读 JDBC 事务，带 `phaseCancelled` 取消围栏、`loadLeafAndParentRows` 语句超时绑定及 `lexicalFallbackReason`（`57014`/词法超时透传 `LEXICAL_TIMEOUT`），保证双路成功时与串行逐位一致而外层截止仍以 `RUN_TIMEOUT` 穿透；`HybridOnlineRuleAgentPipeline` 按配额波次并发执行补充子问、按子问索引归并并在遇错/`TIMEOUT` 后停止后续业务合并同时保留全量调用审计。新增 `V31__add_ttft_ms_and_sse_stream_audit.sql`（`task_audit_events.ttft_ms` + `sse_stream_audit_events`）、`SseStreamAuditRepository`/`JdbcSseStreamAuditRepository`，并通过 `LocalPreviewDatabase` 显式接通本机预览与 `SseConversationStreamer` 有界 4 线程/64 槽停机可排空审计写入（答案前终止 `ttft_ms` 保持 `NULL`，校验并透传 `X-Trace-Id`）。定向离线 13 类 `101/101`、PG16 临时库 5 类 `30/30`（`PgHybridParallelRetrievalAndTtftTempDbTest` 5、`RuleHybridRetrievalTempDbTest` 4、`RuleAgentTaskReliabilityTempDbTest` 19、`KnowledgeSchemaTest` 1、`RetrievalSchemaTest` 1，`cleanupConfirmed=true`）、默认离线门禁 `42 + 1,830 = 1,872` 与核心 `348/21` 全过；公网真实延迟标 `PENDING_ONLINE_EVAL`。
- **Step 4（[ADR-027](../../docs/engineering-ledger/adr/ADR-027-dynamic-cutoff-prompt-budget-and-xml-fences.md)，`b498c4f5`）**：完成动态重排/RRF 截尾、Lost-in-the-Middle 证据排布、Prompt Token 预算账本与 XML 安全围栏。新增 `PromptTokenBudget` 与 `EvidencePromptAssembler`：按未舍入 1/4 token 单位累加整条消息并扣减输出预留（默认 `12,000 / 1,500`，构造期拦截 `reservedOutputTokens < chatClient.maxOutputTokens()`），超限先逐轮淘汰最早整轮历史再逐段淘汰最弱尾部证据（保留 `P1`，仍超限走 `PROMPT_BUDGET_EXCEEDED` 且所有生成后 Fail-Safe 仅公布保留段落），`reorderLostInTheMiddle` 仅调整展示顺序而原样保留 `[Pn-Sm]` 标签、内容与 UTF-16 坐标，XML 数据围栏转义 `<student_question>` 等区块内的 `&`/`<`/`>`。`HybridOnlinePipelineConfig`、`HybridOnlineRuleAgentPipeline`、`RuleAgentOnlineHttpConfiguration` 与 `RuleAgentTraceInspectCli` 新增并绑定 `rerankRelativeDropRatio=0.39`、`rrfFallbackRelativeFloor=0.50`、`rrfFallbackMaxPassages=8` 等 5 个可配项（设 `0` 可完整回退）；采用 `Math.nextDown` 修复 1-ULP 平手误杀，主/补检索在澄清门控前保留 RRF 冲突窗口（`cap=1` 不吞双年级冲突），审计记录 `prompt_budget_rounds` 并在拦截重写时不覆盖首轮已发送指标。独立 Codex 审查 8 项全部采纳修复；定向离线 7 类 `130/130`（含 `EvidencePromptAssemblerAndBudgetTest` 32 与 `RuleAgentCutoffAndPromptHardeningTest` 17，`P1B_COMPARISON_METRIC` 51,891→39,287 字符、`all_hit@8=1.0000`、`S01`/`S02` 零回归）、洁净默认离线全门禁 `42 + 1,879 = 1,921`、`verify_core_regression.py` `348/21` 及 `verify_offline_gate.py` 全过；公网在线准确率与延迟标 `PENDING_ONLINE_EVAL`。
- **Step 5（[ADR-028](../../docs/engineering-ledger/adr/ADR-028-regulation-table-dual-view.md)）**：完成规章表格双轨表征与检索/生成双视图闭环。新增离线提取脚本 `extract_regulation_tables.py`（支持 JSON/Markdown/可选 `pdfplumber`、`hasHeader` 显式区分及跨页表头/数据判定、`--max-rows-per-chunk` 逐片复制表头与精确 `pageStart`/`pageEnd`、围栏隔离与 `page.bbox` 裁剪）；新增 `V32__add_table_chunk_role_and_dual_view.sql`（`TABLE` 角色、`retrieval_text`/`generation_content` 列、同文 CHECK 约束、`retrieval_text` 部分 trigram GIN 索引及 `retrieval_index_entry.retrieval_text_sha256`）。`StructuredRuleDocument`/`TableSummaryGenerator`/`StructuredRuleChunker`/`JdbcStructuredRuleIngestor`/`EmbeddingTextFormatter`/`RetrievalIndexingService`/`JdbcRetrievalIndexRepository`/`PgHybridRuleRetriever`/`RuleAgentOnlineHttpConfiguration` 打通「检索摘要向量化与词法分词 + 生成注入规范原表 + 摘要 SHA-256 漂移检测与复用隔离」；`PassageSpanIndexer` 与 `EvidenceContextPacker` 实现整行 UTF-16 跨度索引、过短空表跨空行连续合并以及紧预算下强制保留表头与同行多句表格脚注。Codex 外审首轮 6 项全采纳修复、复核 4 项采纳 3 项并驳回 1 项（无 `hasHeader` 标注纯文本二维表二义性强拒会破坏已定 JSON `header_propagated` 契约，保留显式 `hasHeader` 并在 `ADR-028` §5 记入复议触发条件）。Python 单测 `20/20`、Java 定向离线 4 类 `48/48`（`TableDualViewAndPackingTest` 11、`TableSpanPackingAndCitationTest` 10、`EmbeddingTextFormatterAndSpanInvariantTest` 8、`PassageSpanIndexerTest` 19）、PG16 6 类 `27/27` 与末轮修复后 `TableDualViewRetrievalTempDbTest` `4/4`（均 `cleanupConfirmed=true`）、洁净默认离线门禁 `42 + 1,903 = 1,945`（`verify_core_regression.py` `348/21`、`verify_offline_gate.py` 全过）；真实 PDF 提取与公网模型在线评测标 `PENDING_ONLINE_EVAL`。

- **Step 6（[ADR-029](../../docs/engineering-ledger/adr/ADR-029-offline-eval-and-answer-feedback.md)）** 完成精排 Top-5 留存率、Context Precision 和答案级引文 Precision/Recall。Dev/Holdout 各 8 题，8 个分片独立设门禁。提供盲标模板、三档离线 Judge 与 Cohen’s κ。新增 V33 反馈表、受控 API、学生端“有帮助 / 报错”以及每周待复核 JSONL。两轮独立审查采纳 8 项和 5 项，覆盖引文金标、负数校验、人工来源、反馈终态、共享 trace 与幂等。洁净离线 `42 + 1,922 = 1,964`、核心 `349/21`、Python `212/212`、前端 `238/238` 和 Replay CSS 隔离、PG16 6 类 `32/32` 均通过，临时库已清理。公网模型与真实人评标记 `PENDING_ONLINE_EVAL`。[实证与复现命令](../../docs/engineering-ledger/evidence/step6-offline-eval-and-answer-feedback/report.md)

## 2026-12-04 六里程碑工程加固收尾检查点（P0-B-1 至 P2 / ADR-018 至 ADR-023）

本检查点按 M0 → M5 汇总本轮工程加固的提交、验收数字与未验证边界。所有数字均来自已执行的门禁或一次性 PG16 实测；未调用公网模型的项一律保留 `PENDING_ONLINE_EVAL`。

- **M0（`P0-B-1` / [ADR-018](../../docs/engineering-ledger/adr/ADR-018-queued-orphan-recovery-and-backpressure.md)，`29c760e0`）**：普通 `QUEUED` 孤儿任务数据库补捞、`PermitAwareExecutor` 双层信号量反压、`V28` 与关闭/重派加固。真实 PG16 `17/17`、`--preset core` `23/23`，默认离线门禁 `42 + 1,721 = 1,763`。
- **M1（`P0-A` / [ADR-019](../../docs/engineering-ledger/adr/ADR-019-qualification-publishing-constraint.md)，`c86c7ac9`）**：窄口径资格发布约束、弱澄清 `EVIDENCE_GAP` 降级与复审加固，默认开启且可按开关回退。真实 PG16 + 在线 `qwen-plus` `v5` 17 对：越界资格结论 `5/17 → 0/17`，离线 `42 + 1,736 = 1,778`、核心 `346/21`、定向 P0-A `87/87`。
- **M2（`P0-B-2` / [ADR-020](../../docs/engineering-ledger/adr/ADR-020-atomic-capacity-lock-and-crash-recovery.md)，`99506d8e` + `088203a0`）**：`V29` 专用 `rule_agent_capacity_lock` 行锁表与固定加锁顺序，容量校验原子化；同库消融超发 `8/8 → 0/8`，三崩溃点恢复 `122/96/112 ms`；PG16 独立 `19/19`、`--preset core` `4/4` 类 `25/25`，离线 `42 + 1,740 = 1,782`、核心 `346/21`。
- **M3（`P1-A` / [ADR-021](../../docs/engineering-ledger/adr/ADR-021-unified-provider-call-budget-and-tail-latency-observability.md)，`ec52467d`）**：应用级共享 `RuleAgentProviderCallBudget` CAS 额度 + `RuleAgentRunDeadline` 原子扣减/退款与尾延迟可观测性，复用既有 `detail_json` 零 `V30` DDL。429 消融 `baseline_http_calls=72 → candidate_http_calls=6`；离线 `42 + 1,747 = 1,789`、核心 `348/21`、PG16 `--preset core` `4/4` 类 `25/25`。
- **M4（`P1-B` / [ADR-022](../../docs/engineering-ledger/adr/ADR-022-budgeted-cross-chapter-retrieval-and-evidence-packing.md)，`7700b7f6`）**：预算内跨章补充检索与 span 级证据打包。10 例同 harness 消融跨章 `all_hit_at_8` `0/5 → 5/5`、Prompt 字符 `-26.12%`、总 Token `-22.35%`；定向 `53/53`、离线 `42 + 1,759 = 1,801`、核心 `348/21`、PG16 `--preset core` `4/4` 类 `25/25`。
- **M5（`P2` / [ADR-023](../../docs/engineering-ledger/adr/ADR-023-sse-lifecycle-heartbeat-and-anti-dirty-write.md)，基于 `7700b7f6` 的本轮收尾检查点）**：SSE 生命周期收口。新增 `ConversationRunGuard`，在 `SseConversationStreamer` 内以 `AgentRunContext` 统一心跳、应用截止、按次发送超时与清理；`zhku.streaming.heartbeat-interval-millis` 默认 `10000`、`send-timeout-millis` 默认 `5000`，emitter 超时取 `timeout + 1000ms` 作 Servlet 兜底；`framesCompleted` 单终止帧不变量保证 `complete` 之后不会再补发 `error`；`asyncDispatchInterceptor` + `AsyncDispatchGate` 等到 `afterConcurrentHandlingStarted`（晚于 `ResponseBodyEmitter.initialize`）才放行首帧，避免 `earlySendAttempts` 绕过发送看门狗，`completeWithoutDispatch()` 先用 `aborting` 标志写 `SEND_FAILURE` 再发布 `aborted`，消除 `FAILED/NONE` 与 `CANCELLED/SEND_FAILURE` 的终态竞争；错误/心跳负载用 `Supplier` 延迟到 `sendDeadline` 窗口内求值，错误帧查库吞掉中断也不能越过发送超时；`/cancel` 先 `cancelSession(USER_REQUEST)` 阻止在途作答再落库；匿名 `updateActive` 以显式事务在 `commit()` 前复查运行态并回滚行锁等待期间的脏写，`rollbackQuietly` 返回 `boolean` 且仅在 `transactionEnded` 时恢复自动提交，避免回滚失败触发隐式提交；受控 `ownedUpdate` 在 `result.next()` 后再 `checkRun.run()` 作纵深防御，catch 仅在 `STORE_UNAVAILABLE` 时重跑检查以保留 `WRITE_UNCONFIRMED` 等精确失败码；`JdbcConversationStore` 的 `Mutation.CANCEL` 豁免运行守卫并返回 `CANCELLED`。7 类定向套件 `48/48`（Maven 总耗时 `27.239s`），真实嵌入式 Tomcat HTTP/Socket 6 场景打印 `P2_SSE_METRIC first_event_latency_ms=28 heartbeats_observed=4 disconnect_release_ms=387 cancel_release_ms=6 timeout_release_ms=1218 slow_consumer_release_ms=162 dirty_db_writes=0 dirty_telemetry_writes=0 leaked_active_streams=0 double_cleanups=0 burst_total=8 burst_converged=8`；clean 离线门禁 `42 + 1,776 = 1,818`、核心回归 `348/21`、Python 单测 `162/162`（`55.425s`）；PG16 `--preset core` `4/4` 类 `25/25`（`19,216 / 19,730 / 25,503 / 19,994 ms`），`JdbcConversationStoreContractTest` `1/1` 类 `13/13`（`zhkuagent_rulecheck_e2e`，`19,695ms`）与 `OwnedJdbcConversationStoreContractTest` `1/1` 类 `10/10`（一次性 `zhkuagent_run_archive_e2e`，Surefire 类耗时 `4.558s`、Maven 总耗时 `21.658s`，日志含 `ARCHIVE_E2E_PG16_CONTAINER_CREATED cid_prefix=2c09d5bca114 port=35981` → `CONTAINER_REMOVED_CONFIRMED` 全生命周期）均 `cleanupConfirmed=true`。本轮 P2 共 **21 个文件**（8 修改 + 1 新增生产、4 修改 + 2 新增测试、6 文档）。
  - **M5 诚实边界**：HTTP 套件用 `RecordingConversationStore` 包装 `InMemoryConversationStore` 隔离传输/取消/脏写边界，`JdbcConversationStore` 由独立 PG16 契约类验证；`OwnedJdbcConversationStoreContractTest` 必须用 `POSTGRES_DB=zhkuagent_run_archive_e2e`（`ArchiveTestDatabase.dataSource()` 校验库名），不能复用 `run_tempdb_suite.py` 默认的 `zhkuagent_rulecheck_e2e`。「PG16 存储 + 完整 `SseConversationStreamer` 同跑一条 HTTP 流」、真实 WAN/浏览器取消、真实多实例与公网模型均未运行，标 `PENDING_ONLINE_EVAL`。PG16 分工不可夸大：匿名 `JdbcConversationStoreContractTest` 的 `UPDATE` 本身在行锁上等待，直接证明 post-`UPDATE` 未提交事务回滚；受控 `OwnedJdbcConversationStoreContractTest` 的停止由 `SELECT ... FOR UPDATE` 等待后、`UPDATE` 之前的 `captureCheck()` 发现，`result.next()` 后的第二次检查只是纵深防御。场景 4 的 `timeout_release_ms=1218` 同时包含 `1200ms` 不可中断下游完成与截止后错误帧发送，不能当作纯框架开销；场景 5A 使用真正的单线程有界 `ThreadPoolExecutor`（`ArrayBlockingQueue(1)` + `AbortPolicy()`），在不可中断发送虚拟线程仍阻塞时用 `"slot-reused"` 任务证明工作槽已归还复用（`activeStreamCount=0`），但不等待该线程退出，因此不声明 `leaked_threads=0`。发送快照在 `payloadSupplier.get()` 返回后会再查一次发送/传输/完成标志，超时快照不再落帧（用例放行慢查库后断言 `sendCalls == 1`、帧序列仍为 `["accepted"]`）；`markTransportBrokenAndStop()` 先 `requestStop` 再置 `transportBroken`，保证从 `AsyncDispatchGate.awaitDispatched()` 醒来的工作线程直接看到停止态。

## 2026-12-03 工程收尾检查点（重构、CI 门禁、学习指南与 TempDB 隔离运行器）

- **检查点 1（`2fbbd37e`）**：将 [CampusCreditAgentService](../../knowledge/src/main/java/com/zhku/knowledge/campusagent/CampusCreditAgentService.java) 的 `decide(...)` 小步拆分为 `DecisionState` 与 `handleLookupTool` / `handleCalculateTool` 等辅助方法。Codex 只读审查给出 `APPROVE`，OpenCode DeepSeek 核对 Prompt 与全部 `Outcome` 等价；10 类校园 Agent 离线回归 `146/146`、默认离线门禁 `42 + 1,712` 通过。`tempdb` 实库与真实公网供应商未运行。
- **检查点 2（`2fc19737`）**：升级 [agent-eval-chain.yml](../../.github/workflows/agent-eval-chain.yml) 的 `trial-contracts` 接入 `ADR-017` 默认离线全门禁（不传 `-Dtest` 与 `zhku.rulecheck.evidenceDir`），新增 [verify_offline_gate.py](../../knowledge/scripts/verify_offline_gate.py) 与 [verify_replay_css.py](../../knowledge/scripts/verify_replay_css.py)（校验双入口构建产物：回放 `RuleCheckReplayView-*.css` 精确 `6,685` 字节 / SHA-256、学生包必须恰有 1 个 `RuleCheckView-*.css` 且零回放 CSS 泄漏、共享 `index-*.css` 逐字节一致）。Codex 第 5 轮 `APPROVE`；洁净构建 `mvn -B -pl knowledge -am clean test` 通过 `42 + 1,712 = 1,754`（`verify_core_regression.py` 25 类 `346` 项 / `21` 条固定要求，`AgentEvalChainRegressionTest` `6/6`），4 套 Python 单测 `81/81`、前端 `node --test tests/*.test.mjs` `231/231` 及双入口构建/CSS 校验全过。远端 GitHub Actions Runner 与 Windows CRLF 前端构建未触发。
- **检查点 3（`e2fdc270`）**：由 OpenCode DeepSeek 分片同步与只读审计后，将 [docs/learning-guide/](../../docs/learning-guide/00-README.md) 对齐至 `2fc19737`（补充 `ADR-016` 真实在线闭环与阶段二 `NO-GO` 及 §5 复议门槛、`ADR-017` 与 CI 门禁口径，修正第 3 讲 `innerLimit` 表达式与 `857af33a`/`a20a4390`/`e81ce6ca` 冲突门控演进，补全第 4 讲 CSS 四项校验）。Codex 第 3 轮 `APPROVE`；6 篇相对链接、`<details>/<summary>`、围栏与 `git diff --check` 通过（未重跑构建/测试）。
- **检查点 4（[run_tempdb_suite.py](../../knowledge/scripts/run_tempdb_suite.py)）**：新增按类隔离运行 `test-tempdb` 层的一次性 PG16 容器编排脚本与单测 [test_run_tempdb_suite.py](../../knowledge/scripts/tests/test_run_tempdb_suite.py)，并接入 CI 单元测试列表。每类按需启动 1 个（`zhkuagent_rulecheck_e2e`）或 2 个（`RuleCheckDualPostgresRememberMeRestartTest` 另附 `zhkuagent_rulecheck_identity`）独立 `tmpfs` PG16 容器，随机口令仅走环境变量且剔除父环境覆盖项、严格校验 OCI 镜像（含 `--`/`__` 与 255 字符仓名上限）与单行回环端口（避开 `54329`）、约束 Docker/`pg_isready` 超时、对 `docker create` / `docker rm -f` 独立会话隔离前台进程组信号并用连续信号守卫覆盖有效 ID 入队前保护窗、运行阶段与 `finally` 清理并严格核对 Surefire 报告、`finally` 仅按 `docker create` 返回的 64 位 ID 回收。源码发现纯 `tempdb` 测试 `74` 类；Python 单元测试 `81/81`（5 套合计 `162/162`）；真实一次性 PG16 实跑 `--preset core` `4/4` 类 `14/14`（`KnowledgeSchemaTest` 1、`RetrievalSchemaTest` 1、`RuleAgentTaskReliabilityTempDbTest` 8、`RuleHybridRetrievalTempDbTest` 4）与 `--classes RuleCheckDualPostgresRememberMeRestartTest` `1/1`（`dualPostgres=true`）全过，均 `cleanupConfirmed=true`、零残余容器且共享 `zhkuagent-postgres` 未受触碰（摘要保留于 `target/tempdb-core-summary.json` 与 `target/tempdb-dual-summary.json`）；默认离线门禁复验 `42 + 1,712 = 1,754` 通过。其余 `69` 个纯 `tempdb` 测试类未在本轮实跑，远端 GitHub Actions Runner 未触发。

## 2026-12-02 Knowledge 测试分层与默认离线门禁

- Maven 默认发现离线测试，包含进程内、H2 和本机回环合同。五个标签表明临时库、在线、外置资产、人工宿主及 Windows 依赖，可叠加。既有脚本继续使用 `-Dtest`。Maven 3.6.3 已确认 `test-all` 覆盖默认排除。叠加多前置条件的 Windows 用例（`SubmissionNginxHttpTest`、`SubmissionBrowserSupplementTest`）需按前提显式使用 `-Dtest=...`。
- 修复 WSL2 上的 Java 子进程和指纹路径、参数化 PowerShell 启动器断言、`TestEvidenceDirs` 离线诊断目录隔离（不默认注入 `zhku.rulecheck.evidenceDir`，保留可选导出与留档门禁），以及停止/兜底超时路径的空轨迹被误判为正常结束的问题（[RuleAgentRunTraceTest](../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/RuleAgentRunTraceTest.java) 与 [RuleAgentRunDeadlineTest](../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/RuleAgentRunDeadlineTest.java) 成对锁定）。原有运行期断言和启用条件继续生效。
- 清理后及两次不清理的默认构建均通过，`agent-runtime` 42 项、`knowledge` 1,711 项，每轮均 0 失败、0 错误、0 跳过；偏移工作目录契约验证 `15/15` 全过。CI 核心选择器 25 类共 346 项，21/21 条固定要求及归档回放 6/6 通过。PG16 上 `JdbcCandidateRetrieverTest` 同库不清理连跑两轮均 27/27（未触发可选 `CREATE_NEW` 导出）；同库多类组合触发原有空库断言，按类新建实例后两种选择方式分别通过 14/14 和 9/9，全部 9 个一次性容器均已移除。
- Windows 启动器、全量外置资产、人工租约和公网模型保留待验。TempDB 按夹具独立准备数据库，完整 Profile 并跑隔离待验。相关命令和逐项结果见 [ADR-017](../../docs/engineering-ledger/adr/ADR-017-knowledge-test-layering-and-offline-gate.md) 与 [实证报告](../../docs/engineering-ledger/evidence/knowledge-test-layering/report.md)。

## 2026-12-02 最终合流与工作区清理

集成分支从 `e8546e28` 快进至 RAG 分支 `114d4692`，无冲突。P0 `62dc5655`、P1 `d4dc2068`、P2 `7d6908e0` 和 RAG 分支末端均经祖先检查确认。合入经确认的生产 spanIds 协议，集成阶段无额外源码编辑；本轮阈值仍为 0.75 / 0.30。

- 定向 Maven 回归涵盖既有 23 个离线类、句段索引、适用性实验和引用契约。两模块合计 189 项通过（21 + 168），0 失败、0 错误，1 项在线实验按开关跳过。临时 PG16 测试类因未配置专库在初始化时退出，实际执行 0 项。未运行全模块测试或调用公网模型。
- 初测缺少审核手册路径和快照输出目录。最终运行使用 `-Dzhku.t06.reviewedRoot` 指向集成仓库、`-Dzhku.t06.handbookPdf` 指向审核原件、`-Dzhku.rulecheck.evidenceDir` 指向临时输出目录，并通过 `-Dtest` 显式选择测试类。运行日志保存在本机 `/tmp/zhku-final-suite.5muRNa/maven.log`。
- 主工作区保留在 P2 分支。22 个早期文件中，15 个内容与已合入提交的 Git blob 相同，已清除其工作区副本或恢复至 P2 版本。其余 7 个不同版本存于本地 stash `a1b9504ec50b9bbaaa0193bee9a92bd6c54adbd8`，已核对全部文件内容，可在原基线 `7d6908e0` 上用 `git stash apply a1b9504e` 恢复。
- 已移除干净的 Hikari、RAG 临时 worktree，并清除已消失的 P1 临时目录登记。保留全部分支引用以及主、集成两个工作区。

## 2026-12-02 RAG 句段引文回填与在线适用性核验

阶段一服务端按 `spanIds` 回填 UTF-16 原文区间，沿用 v3 引文契约及既有确定性终检。测试在同一真实检索快照上对照冻结旧引文回放（固定 `e8546e28` Prompt 与当前核验器旧反馈）和阶段一，阶段二约束只附加到实验臂。每路 32 → 8 与 0.75 / 0.30 门控继续生效。[ADR-016](../../docs/engineering-ledger/adr/ADR-016-span-id-citation-backfill-and-applicability-experiment.md)

- Q14 三次配对的首次通过 **1/3 → 3/3**，生成调用 **5 → 3**，重写 **2 → 0**，Fail-Safe 均为 0。两次旧臂重写均由 P3 第十二条引文逐字对齐失败触发。
- Q14 三轮加 Q15/Q24 原题共五对；旧臂固定 `e8546e28` Prompt 并复用当前核验器旧反馈（`QUOTE_NOT_IN_PASSAGE` 仅一处标点差异 `、` → `。`，不影响首次核验与未重写样本）。冻结旧引文回放 → 句段 ID 的输入 Token **18,101 → 12,811**、输出 Token **3,699 → 1,138**、总 Token **21,800 → 13,949**、生成 **84,708 → 27,259 ms**。
- **阶段二 NO-GO**。九对最终输出的错误肯定资格 **2/9 → 3/9**、错误否定资格 **2/9 → 3/9**、明确可答项误拒 **0/9 → 0/9**，另有流程细节漏答 **0/9 → 1/9**。首次核验 **9/9 → 8/9**，增加的一次重写由追问已知考核状态触发。生产沿用阶段一 Prompt。
- 一次性 PG16 导入 1,242 条有效 1024 维向量，缓存未命中与语料向量化批次均为 0，另有宿主模型探测。在线回放 **1/1**，`transaction_read_only=on`，`rule_agent_task` / `task_audit_events` 均 **0 → 0**。独立 PG16 可靠性类 **8/8**。审查后在测试补充联网前路径校验及 1 项离线旧臂桩单测，未改动在线逻辑，重跑默认离线门禁 **42 + 1,712** 及 7 类定向离线回归 **45 项（44 通过、1 跳过）**，各套均零失败、错误。
- 本次量化范围为三道锚点和九个固定证据下的适用性问题。逐题条款、成对增量、重复运行命令和未验证边界见实证包。[实证报告](../../docs/engineering-ledger/evidence/rag-citation-backfill-and-applicability/report.md)

## 2026-12-01 并发与可靠性加固主控合流（P0 + P1 + P2）

分支 `feat/concurrency-hardening-integration`，基于 `frontend/batch-a-tailwind`（`f9bdf769`），按 `P0 → P1 → P2` 顺序合流并完成语义整合（P0 `62dc5655` → P1 `d4dc2068` → P2 `d225565c` / `7d6908e0`）。受保护红线（RAG 重排阈值 `0.75 / 0.30`、Prompt、切片逻辑、`RuleAgentContract` `schemaVersion=3`、`agent/frontend/`、`agent/` 与启动期 Fail-Closed 安全校验）均零破坏。

### 1. 合流范围与关键配置

- **P0 受控入口 HikariDataSource 统一（`8fd2fe23`）**：
  - `ControlledPreviewConfiguration`、`RuleCheckPreviewConfiguration` 与受控 `ZhkuLocalPreviewConfiguration` 统一使用 Spring 托管关闭的 `HikariDataSource`（PG JDBC 建连/读取/取消上限 `1 / 2 / 1` 秒；借用等待默认 `1000ms`、最小 `250ms`；容量最小 `2` 以支撑 Flyway 双连接）。
  - 默认池上限：`zhku.controlled-preview.pool` 为 `9`（启用 3B 会话为 `11`）；`zhku.rule-check-preview.pool` 为启用任务并发上限（默认 `8`）`+ 2`（共享身份库再 `+ 2`）；独立持久身份池 `zhku.rule-check-preview.persistent-identity.pool` 为 `2` 且由 `PersistentIdentityPool` 包装隔离，确保 `PreviewIdentityRepository` 先停再关池。
  - `ControlledCampusAgentConfiguration` 的归档会话排他锁保持独立直连，随物理连接关闭释放；`Reviewed2025ControlledCatalogue.requireIsolatedDataSource` 校验真实 Hikari JDBC 目标，继续硬拒绝非回环、端口 `54329`、URL 内嵌凭证与非环境变量密码。
- **P1 单轮 110s 总墙钟硬预算与阻塞中断（`b06f9ffb`，[ADR-014](../../docs/engineering-ledger/adr/ADR-014-pipeline-deadline-and-interrupt.md)）**：
  - `RuleAgentTaskStore` 在取得执行槽并完成事务 A CAS 抢占后启动 `RuleAgentRunDeadline` 单调时钟预算（默认 `110,000ms`，支持 `zhku.rule-agent-http.max-run-ms` 覆盖；只读诊断直调管线默认沿用合同 110s）。
  - `DashScopeHttpTransport` 覆盖响应头与完整响应体限时并在中断时取消在途 `CompletableFuture`；三个 `DashScopeHttp*` 客户端及 `PgHybridRuleRetriever` 捕获中断后立即恢复中断位并终止重试/主备切换/降级。
  - `AgentRunTask.createScoped` 将中断限定于业务工作区间，退出区间并清理中断位后才进入事务 B，任务退出后 `BoundedVirtualTaskExecutor` 在 `finally` 归还双层信号量；旧轮迟到结果由 CAS 拒绝且不覆盖新轮 `RuntimeSlot`。
- **P2 多实例租约 `SKIP LOCKED` 与取消意图持久化（`219eadc8`，[ADR-015](../../docs/engineering-ledger/adr/ADR-015-multi-instance-lease-and-cancel.md)）**：
  - `JdbcRuleAgentTaskStateRepository.reapExpiredLeases` 在单短事务内使用 `FOR UPDATE SKIP LOCKED` 分批推进已取消排队任务与过期租约并追加审计，提交后再派发重试（兼容 PG16 与 H2 2.3）。
  - Flyway 增量迁移 [V27__persist_rule_agent_cancel_intent.sql](../../knowledge/src/main/resources/db/migration/V27__persist_rule_agent_cancel_intent.sql) 新增 `cancel_requested_at` 及索引 `idx_rule_agent_task_queued_cancel`；无本地句柄实例可在行锁内原子受理取消，跨实例读取仍以 `schemaVersion=3` 的 `ACTIVE / STOP_REQUESTED` 表达，事务 B 增加 `cancel_requested_at` 栅栏拦截迟到非取消写回。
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
- **工程实证与复现**：[总账索引](../../docs/engineering-ledger/INDEX.md) · [P1 实证](../../docs/engineering-ledger/evidence/pipeline-deadline/report.md) · [P2 实证](../../docs/engineering-ledger/evidence/multi-instance-lease-and-cancel/report.md)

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

[工程证据](../../docs/engineering-ledger/evidence/online-rerank-score-gates/report.md) · [逐题数据](../../docs/engineering-ledger/evidence/online-rerank-score-gates/cases.json) · [测试日志](/tmp/zhku-threshold.hDXUhu/tests.log) · [在线报告汇总](/tmp/zhku-threshold.hDXUhu/comparison.txt) · [Q24 新版](/tmp/zhku-threshold.hDXUhu/new/Q24.md) · [Q24 关闭逐条截断](/tmp/zhku-threshold.hDXUhu/round-only/Q24.md) · [最终数据库计数](/tmp/zhku-threshold.hDXUhu/recheck-after)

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

[25 题逐题对照](/tmp/zhku-floor030.3Ku1CV/comparison.txt) · [工程实证](../../docs/engineering-ledger/evidence/online-rerank-score-gates/report.md)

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

已将既有 PG16 与在线三模型 25 题结果纳入[重排台账](../../docs/engineering-ledger/evidence/online-rerank-score-gates/report.md)。校准集首轮 10/11，Q14 首轮引用核验降级，单题复核通过并单列；独立集 6/7。原复跑使用 `4c68e7de` 与当时的诊断 CLI，本次仅归档证据。
