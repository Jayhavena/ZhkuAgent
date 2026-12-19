# ZhkuAgent 当前状态总览

> 更新时间：2026-12-18 · 完整开发流水账与历史验收明细已归档至 [`docs/archive/STATUS-history-2026.md`](docs/archive/STATUS-history-2026.md)。

## 当前做到哪里

| 能力领域 | 当前状态 | 说明与入口 |
| --- | --- | --- |
| **规则查证主链** | 已完成并过离线/在线全量手册盲测 | 支持全量 2025 手册结构化入库（`StructuredHandbookIngestCli` + 磁盘向量缓存）、PG16 + pgvector 混合检索与重排、句段引文回填、确定性核验及 Flyway `V1`–`V35`（现行 51 篇架构决策见 [`docs/engineering-ledger/INDEX.md`](docs/engineering-ledger/INDEX.md)） |
| **受控试点与 Docker 部署** | 已完成编排与镜像自动构建 | 提供 2C2G Docker Compose 三件套（[`deploy/README.md`](deploy/README.md)）、`ControlledPilotDockerServer`（`PRELOADED_FULL_HANDBOOK`）、可选注册邀请码与密码下限策略、点踩错题零 PII 联表导出，以及 GHCR 自动镜像构建（[`.github/workflows/docker-images.yml`](.github/workflows/docker-images.yml)） |
| **学生端前端** | 已完成原语迁移与双入口隔离 | 提供 `/rules`、`/login`、`/register`、`/account`（Tailwind v3 + Radix Vue），与离线 `replay` 入口 CSS 严格隔离（规范见 [`DESIGN.md`](DESIGN.md)） |
| **手机端查证** | Frontend-S1 本机验证通过 | 学生态提供四个手册示例，等待 1 秒显示实耗、4 秒补充说明。窄屏扩大触控区并预留底部安全区。Chromium 合成响应下，360、375、390、1,440px 登录、首屏与对话均无横向溢出，375px 顶栏三按钮均高 40px。前端 252 项通过，回放 CSS 6,685 字节，共享 CSS 零漂移。微信真机待验。 |
| **账号记忆与技能补查** | 已完成在线四组盲测与错题闭环 | 支持入学年级/培养层次显式记忆、直接上题追问、6 套 `SKILL.md` 技能路由（`ADR-047`）与受控交叉引用翻页（`ADR-044`）；已在全量 1,281 切片 PG16 + 真实百炼完成 30 题独立盲测四组 × `Pass^3`（`360` 次运行，[`ADR-048`](docs/engineering-ledger/adr/ADR-048-p8-blind-four-arm-eval-and-regression-loop.md)）及 5 题错题回归闭环 |
| **评测集与 CI 门禁** | 核心题集扩至 `138` 题 + 双层 CI 门禁 | 含 `v2-dev (20)` + `p0_6_r2 (48)` + `P7 blind (30)` + 薄弱桶扩充 `40` 题（另有 `xref 12` + `ablation-hard 9` 共 `159` 题）与 `64` 条唯一 ID 均衡裁判校准候选集；GitHub Actions 常驻跑通 Java/Python/前端测试、回放 CSS 一致性与仓库护栏 [`verify_repo_guardrails.py`](knowledge/scripts/verify_repo_guardrails.py) |
| **本机评测工作台与盲评** | T6 五步漏斗与 `PROMPT_V3`/硬否决收紧完成；T5 待人工锁评 | [启动与导入](tools/offline-deepseek-batch/review_ui/README.md) · [ADR-049 五步漏斗](docs/engineering-ledger/evidence/five-step-failure-attribution-funnel/report.md) · [ADR-050 裁判校准](docs/engineering-ledger/evidence/judge-calibration-and-hard-veto/report.md) · [ADR-051 实测与扩题](docs/engineering-ledger/evidence/r2-dev-live-eval-and-dataset-expansion/report.md) · [ADR-052 PROMPT_V3 与硬否决](docs/engineering-ledger/evidence/judge-prompt-v3-and-hard-veto-tuning/report.md)。同批 `62` 例真实 `DONE` 校验拒收 **`22/62 (35.5%) → 1/62 (1.6%)`**（`note > 300` `18→0`）；`hard_veto` 在 `64` 条校准集 `FABRICATED_PERSONAL_STATUS` / `UNAUTHORIZED_ACTION_CLAIM` 均 **`6/6`** 命中且 **`0/16`** 误杀。 |

## 当前诚实边界（尚未完成）

- **T5 人工盲评锁评与 `PROMPT_V3` 偏严误杀**：[`ADR-052`](docs/engineering-ledger/adr/ADR-052-judge-prompt-v3-and-hard-veto-tuning.md) 已将真实校验拒收压至 `1.6%` 并实现双类硬否决 `0` 漏报，但 `calibration-candidates-v1.jsonl` 的 `56/64` 条仍为 `PENDING_OWNER_BLIND_LOCK`（含 `CAL-REAL-RFE-001` 疑似候选误标），且 `PROMPT_V3` 在合规对照上仍有 `falseFail 5/14 (35.71%)`、`CROSS_GRADE_OR_VERSION_CONFLICT` 精确标签漏报 `5/6`。
- **薄弱桶 40 题尚待在线跑分**：`experiment-weak-buckets-v1.jsonl` 已通过锚点与格式校验（`0` 重叠），尚未执行 PG16 在线四组对照。
- **真实学生线上使用与微信真机验证**：面向真实学生的线上持续盲测流与微信真机实测尚未在生产云主机开展。
- **云主机长期运行验证**：尚未在目标 2C2G 云主机上跑完真实流量全链路与长期稳定性压测。
- **GHCR 首次拉取确认**：`main` 合入触发推送镜像后，需在 GitHub Packages 设为 Public 或在服务器上 `docker login ghcr.io` 才可直接拉取。

## 常用入口

- 项目定位与快速上手：[`README.md`](README.md)
- 单机 Linux Docker 部署指南：[`deploy/README.md`](deploy/README.md)
- 全仓文档索引（区分有效与归档）：[`docs/README.md`](docs/README.md)
- 51 篇架构决策与实证总账：[`docs/engineering-ledger/INDEX.md`](docs/engineering-ledger/INDEX.md)
- 下一阶段开发与实习求职推进计划（`T1`–`T8`）：[`docs/plans/2026-12-16-agent-eval-and-internship-roadmap.md`](docs/plans/2026-12-16-agent-eval-and-internship-roadmap.md)
- 系统源码与面试学习指南：[`docs/learning-guide/00-README.md`](docs/learning-guide/00-README.md)
- 完整历史流水账（2026-12-01 至 2026-12-11）：[`docs/archive/STATUS-history-2026.md`](docs/archive/STATUS-history-2026.md)

## 在线 RAG 单问只读诊断 CLI

只读诊断入口为 `com.zhku.knowledge.ruleagent.RuleAgentTraceInspectCli`（通过 `knowledge-0.1.0-rc.1-controlled.jar` 的 `PropertiesLauncher` 运行，支持 `--retrieval-only`、`--cohort`、`--confirmed` 与 6 段 Markdown 报告导出，PostgreSQL 全程只读）。完整启动命令与 2026-12-01 实测记录见 [`docs/archive/STATUS-history-2026.md#在线-rag-单问只读诊断-cli`](docs/archive/STATUS-history-2026.md#在线-rag-单问只读诊断-cli)。
