# ZhkuAgent 当前状态总览

> 更新时间：2026-12-27 · 完整开发流水账与历史验收明细已归档至 [`docs/archive/STATUS-history-2026.md`](docs/archive/STATUS-history-2026.md)。

## 当前做到哪里

[ADR-059 人工审阅工作台](docs/engineering-ledger/evidence/human-review-workbench/report.md) 已支持浏览器盲评、暂存续审、分歧定位与错题候选回看。4 轮材料已在隔离副本中演练，真人提速待验证。

[ADR-058 第二阶段本地复核](docs/engineering-ledger/evidence/judge-blind-adjudication/report.md) 已准备 4 轮盲评材料，仅 1 轮有对应三席原票。尚未收取人工判定，未启用候选提示或修改生产门禁。

[ADR-057 裁判可信度第一阶段](docs/engineering-ledger/evidence/judge-reliability-foundation/report.md) 已接入可选三席评审。旧票重算二元覆盖 56/64，两条真实错答均转复核。在线 RFE-001 两次均出现分歧且多数判失败，尚未人工仲裁，不能作为上线依据。

| 能力领域 | 当前状态 | 说明与入口 |
| --- | --- | --- |
| **规则查证主链** | 已完成并过离线/在线全量手册盲测 | 支持全量 2025 手册结构化入库（`StructuredHandbookIngestCli` + 磁盘向量缓存）、PG16 + pgvector 混合检索与重排、句段引文回填、确定性核验及 Flyway `V1`–`V35`（现行 **58** 篇有效架构决策见 [`docs/engineering-ledger/INDEX.md`](docs/engineering-ledger/INDEX.md)） |
| **受控试点与 Docker 部署** | 已完成编排与镜像自动构建 | 提供 2C2G Docker Compose 三件套（[`deploy/README.md`](deploy/README.md)）、`ControlledPilotDockerServer`（`PRELOADED_FULL_HANDBOOK`）、可选注册邀请码与密码下限策略、点踩错题零 PII 联表导出，以及 GHCR 自动镜像构建（[`.github/workflows/docker-images.yml`](.github/workflows/docker-images.yml)） |
| **学生端前端** | 已完成原语迁移与双入口隔离 | 提供 `/rules`、`/login`、`/register`、`/account`（Tailwind v3 + Radix Vue），与离线 `replay` 入口 CSS 严格隔离（规范见 [`DESIGN.md`](DESIGN.md)） |
| **手机端查证** | Frontend-S1 本机验证通过 | 学生态提供四个手册示例，等待 1 秒显示实耗、4 秒补充说明。窄屏扩大触控区并预留底部安全区。Chromium 合成响应下，360、375、390、1,440px 登录、首屏与对话均无横向溢出，375px 顶栏三按钮均高 40px。前端 252 项通过，回放 CSS 6,685 字节，共享 CSS 零漂移。微信真机待验。 |
| **账号记忆与技能补查** | 已完成在线四组盲测与错题闭环 | 支持入学年级/培养层次显式记忆、直接上题追问、6 套 `SKILL.md` 技能路由（`ADR-047`）与受控交叉引用翻页（`ADR-044`）；已在全量 1,281 切片 PG16 + 真实百炼完成 30 题独立盲测四组 × `Pass^3`（`360` 次，[`ADR-048`](docs/engineering-ledger/adr/ADR-048-p8-blind-four-arm-eval-and-regression-loop.md)）及 `weak-buckets 40×4`（`160` 次，[`ADR-054`](docs/engineering-ledger/adr/ADR-054-weak-buckets-live-eval-and-57-doc-expansion.md)） |
| **评测集与 CI 门禁** | 覆盖 **`57/57` 部规章** + 注册表与分层 CI | 仓内注册 **`7` 集**（`280` 道真题/扩充候选 + `64` 条校准集，另加仓外盲测 `30` 题共 `310` 题；覆盖 `287` 唯一切片，`0` 撞名/重题/跨集重叠）；PR CI 跑 [`eval_registry.py`](tools/offline-deepseek-batch/review_ui/eval_registry.py) + 护栏 [`verify_repo_guardrails.py`](knowledge/scripts/verify_repo_guardrails.py)，另有解耦的 [`nightly-eval-matrix.yml`](.github/workflows/nightly-eval-matrix.yml)（已接 `--registry` 同桶联动） |
| **本机评测工作台与盲评** | **`cal64` 已单人锁评 + `13` 道 V2 技能纠偏（`ADR-056`）** | [ADR-049 五步漏斗](docs/engineering-ledger/evidence/five-step-failure-attribution-funnel/report.md) · [ADR-053 PoLL/统计/飞轮](docs/engineering-ledger/evidence/eval-closed-loop-poll-judge-and-stats/report.md) · [ADR-054 40×4 实测与扩题](docs/engineering-ledger/evidence/weak-buckets-live-eval-and-57-doc-expansion/report.md) · [ADR-055 双回流原子翻牌演练](docs/engineering-ledger/evidence/dual-loop-knowledge-return-and-peer-regression/report.md) · [ADR-056 锁评闭环与 RG 重算](docs/engineering-ledger/evidence/owner-blind-lock-and-rogan-gladen-recalc/report.md)。固定快照三家族 `PoLL` 在 `64/64` 单人锁评上一致率 **`63/64 (98.4%)`、`κ=0.964`、`FP=1/44 (2.3%)`、`FF=0/20 (0.0%)`**（仅 `18` 条真实管线输出为 `17/18=94.4%`）；[`owner-review-lock-v1.json`](tools/offline-deepseek-batch/review_ui/owner-review-lock-v1.json) 记录 `36` 道扩题晋升与 Top `10` 飞轮簇全标 `ADD`。 |
| **求职与面试文档（P9）** | 已刷新至 `ADR-056` | [口径账本](docs/preparation/t08/claims-ledger.md) · [双版简历与演示剧本](docs/preparation/t08/resumes-and-demo-scripts.md) · [学习指南](docs/learning-guide/00-README.md) · [面试手册](docs/learning-guide/05-interview-tradeoffs-and-deep-dive.md)（融入数据飞轮 2.0 三层叙事与锁评后最新指标，保留全部不利结论与待双人盲评边界） |

## 当前诚实边界（尚未完成）

- **单审阅者与合成样本边界（[`ADR-056`](docs/engineering-ledger/adr/ADR-056-owner-blind-lock-and-rogan-gladen-recalc.md)）**：`calibration-candidates-v1.jsonl` `64/64` 为 `SELF_REVIEWED_SINGLE_REVIEWER`（非多人独立双盲），且含 `46/64` 合成样本（仅 `18/64` 真实管线输出）；`experiment-expanded-v2-candidates.jsonl` 中仍有 `115/151` 维持 `AUTO_VERIFIED_CANDIDATE`。
- **双回流演练边界（`ADR-055`）**：原子翻牌演练使用合成测试通知（`SYNTHETIC_DEMO_NOTICE`，非真实校规）；`EvalCorpus.valid(Evidence)` 当前仅认 `zhku_student_handbook_2025` 文档族，原始批测 JSONL 不含反馈字段须关联清单后入飞轮。
- **统计显著性与交叉引用策略**：`n=30` / `n=40` 下配对检验仍受 `MDE≈±24–28 pp` 限制；`Arm D` `cross-ref-follow` 在 P4/P8/`weak-buckets` 三次复现 `ADDED=0`、高 `AMBIGUOUS` 损耗，待人工确认是否收敛默认触发门槛。
- **真实学生线上使用与微信真机验证**：面向真实学生的线上持续盲测流与微信真机实测尚未在生产云主机开展。
- **云主机长期运行验证**：尚未在目标 2C2G 云主机上跑完真实流量全链路与长期稳定性压测。
- **GHCR 首次拉取确认**：`main` 合入触发推送镜像后，需在 GitHub Packages 设为 Public 或在服务器上 `docker login ghcr.io` 才可直接拉取。

## 常用入口

- 项目定位与快速上手：[`README.md`](README.md)
- 单机 Linux Docker 部署指南：[`deploy/README.md`](deploy/README.md)
- 全仓文档索引（区分有效与归档）：[`docs/README.md`](docs/README.md)
- 58 篇架构决策与实证总账：[`docs/engineering-ledger/INDEX.md`](docs/engineering-ledger/INDEX.md)
- 下一阶段开发与实习求职推进计划（`T1`–`T8`）：[`docs/plans/2026-12-16-agent-eval-and-internship-roadmap.md`](docs/plans/2026-12-16-agent-eval-and-internship-roadmap.md)
- 系统源码与面试学习指南：[`docs/learning-guide/00-README.md`](docs/learning-guide/00-README.md)
- 完整历史流水账（2026-12-01 至 2026-12-11）：[`docs/archive/STATUS-history-2026.md`](docs/archive/STATUS-history-2026.md)

## 在线 RAG 单问只读诊断 CLI

只读诊断入口为 `com.zhku.knowledge.ruleagent.RuleAgentTraceInspectCli`（通过 `knowledge-0.1.0-rc.1-controlled.jar` 的 `PropertiesLauncher` 运行，支持 `--retrieval-only`、`--cohort`、`--confirmed` 与 6 段 Markdown 报告导出，PostgreSQL 全程只读）。完整启动命令与 2026-12-01 实测记录见 [`docs/archive/STATUS-history-2026.md#在线-rag-单问只读诊断-cli`](docs/archive/STATUS-history-2026.md#在线-rag-单问只读诊断-cli)。
