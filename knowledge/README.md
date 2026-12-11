# Knowledge 模块

校园规则查证与可信知识治理核心模块。依赖公共库 [`agent-runtime/`](../agent-runtime/)，与通用 [`agent/`](../agent/README.md) 应用互不依赖；所有校园业务规则、资料可见性、检索重排与受控接口均收敛在本模块。

## 模块职责与结构

| 包 / 路径 | 职责 |
| --- | --- |
| `ruleagent/` | 规则查证 Agent 主管线（混合检索、跨章补查、动态截断、句段引文回填、确定性核验、配额/超时与只读诊断 CLI） |
| `retrieval/`、`ingestion/`、`notice/`、`publication/`、`governance/` | 2025 手册结构化切分与入库 CLI（`StructuredHandbookIngestCli` + 磁盘向量缓存）、PG16 词法/向量双路检索、审核发布与动态时效过滤 |
| `controlled/`、`security/`、`rulecheck/`、`conversation/` | 受控试点宿主（`ControlledPilotDockerServer`、`PersistentRuleCheckLocalHost`）、账号/邀请码/持久登录与并发状态机 |
| `feedback/`、`privacy/`、`telemetry/`、`eval/` | 匿名点踩反馈（与 `export_weekly_bad_cases.py` 联表错题导出）及离线评测链路 |
| `src/main/resources/db/migration/` | Flyway 迁移脚本（当前 `V1`–`V34`，只追加不修改历史版本） |

## 主要打包产物（`knowledge/pom.xml`）

在仓库根目录执行构建（`-am` 会一并构建 `agent-runtime`）：

```powershell
.\mvnw.cmd -pl knowledge -am -DskipTests package
```

| Classifier / Jar | 入口主类 | 用途 |
| --- | --- | --- |
| `persistent` | `PersistentRuleCheckLocalHost` / 容器内 `ControlledPilotDockerServer` | 持久学生受控宿主；[Docker 镜像](../knowledge/Dockerfile)默认以 `--serve` 跑全量服务端，`--ingest` 切换为 `StructuredHandbookIngestCli` |
| `controlled` | `ControlledPreviewApplication` | 本机受控预览入口，亦可通过 `PropertiesLauncher` 运行只读诊断 CLI `RuleAgentTraceInspectCli` |
| `preview` / `admin` / `index` | `ZhkuLocalPreviewApplication` / `ZhkuLocalAdminApplication` / `IndexPublishedKnowledgeCli` | 既有本机问答预览（8123）、资料治理后台（8124）与离线索引 CLI |

## 验证与门禁

- **凭证红线**：`ZHKU_DB_PASSWORD` 与 `DASHSCOPE_API_KEY` 仅从环境变量安全提供；数据库写入验收必须使用专用临时库，严禁写入共享演示库（`54329`）。

```bash
# 1. ADR-017 默认离线全门禁（无数据库、无公网模型；不传 -Dtest 以保留默认排除 Profile）
./mvnw -B -pl knowledge -am test

# 2. 核心回归清单与离线计数/护栏门禁（CI 同款）
python3 knowledge/scripts/verify_core_regression.py --reports knowledge/target/surefire-reports
python3 knowledge/scripts/verify_offline_gate.py --agent-runtime-reports agent-runtime/target/surefire-reports --knowledge-reports knowledge/target/surefire-reports --min-agent-runtime 42 --min-knowledge 1700
python3 knowledge/scripts/verify_repo_guardrails.py --repo-root .

# 3. Python 门禁负例单测
python3 -B -m unittest discover -s knowledge/scripts/tests -v

# 4. 真实 PG16 专用临时库回归（自动启停独立一次性容器，不触碰共享库）
python3 knowledge/scripts/run_tempdb_suite.py
```

## 相关入口

- 单机 2C2G Docker 部署与全量入库：[`../deploy/README.md`](../deploy/README.md)
- Windows 本机 Docker 就绪与恢复：[`../docs/local-docker-readiness.md`](../docs/local-docker-readiness.md)
- 持续回归基线与评测链路：[`../docs/agent/m4/README.md`](../docs/agent/m4/README.md)、[`../docs/agent/eval/chain/README.md`](../docs/agent/eval/chain/README.md)
- 30 篇架构决策与实证总账：[`../docs/engineering-ledger/INDEX.md`](../docs/engineering-ledger/INDEX.md)（早期 1A–4A/3C 历史验收记录归档于 [`../docs/evidence/`](../docs/evidence/)）
