# docs/ 索引

仓库的设计、决策、学习指南与历史证据都在本目录下。**日常开发与查阅请先看第一张表**；第二张表是历史流水账与原始证据归档，按需查证即可。

> 看“现在项目做到哪”先读 [`../STATUS.md`](../STATUS.md)；看 Linux 单机 Docker 部署先读 [`../deploy/README.md`](../deploy/README.md)。

## 一、当前有效文档（日常查阅）

| 目录 / 文件 | 内容 |
| --- | --- |
| [Agent 评测与企业试点调研](reviews/2026-12-26-agent-eval/README.md) | 历史四臂结果复核、企业案例、评测盲区与试点验收方案 |
| [`engineering-ledger/`](engineering-ledger/INDEX.md) | **最核心技术档案**：38 篇架构决策（ADR-001–038）与可复现消融/可靠性实证总账 |
| [`learning-guide/`](learning-guide/00-README.md) | 系统学习指南（5 讲）：从全局地图、任务状态机到混合检索与前端核验 |
| [`operations/`](operations/controlled-pilot-single-host-runbook.md) | 单机受控试点运维手册（`controlled-pilot-single-host-runbook.md`） |
| [`design/`](design/rule-agent-contract-v3.md) | 核心接口契约与主流程设计（如 `rule-agent-contract-v3.md`、`rule-agent-task-store.md`） |
| `agent/m4/` & `agent/eval/chain/` | [M4 持续回归基线](agent/m4/README.md) 与 [评测链路说明](agent/eval/chain/README.md) |
| [`student-memory-skills.md`](student-memory-skills.md) | 学生查证记忆设置、连续追问上下文与 `SKILL.md` 技能扩展指南 |
| [`plans/2026-12-16-agent-eval-and-internship-roadmap.md`](plans/2026-12-16-agent-eval-and-internship-roadmap.md) | 下一阶段智能体能力扩充、真实评测闭环与实习求职任务拆解（`T1`–`T8`） |
| `agents/`、`git-commit-workflow.md`、`local-docker-readiness.md` | AI 协作与本机操作红线（总纲见根目录 [`../AGENTS.md`](../AGENTS.md)） |

## 二、历史记录与归档（按需查证）

| 目录 | 内容 |
| --- | --- |
| [`archive/`](archive/STATUS-history-2026.md) | 历史开发流水账归档（含完整 `STATUS-history-2026.md`） |
| `evidence/` | **5,500+ 文件 / ~79 MB**。按里程碑与日期归档的原始测试报告、XML 与日志 |
| `decisions/` | 早期 12 篇阶段性工程决策记录（早于 `engineering-ledger/adr/` 的历史约定） |
| `zhkuagent/`、`manual/` | 早期阶段快照、操作手册与源码导学（`2026-10` 时点） |
| `plans/`、`superpowers/` | 早期实施路线图、分阶段计划与设计规格 |
| `product/`、`preparation/`、`releases/` | 规则语义评审材料、T08 验收准备与 `v0.1.0-rc.1` 冻结清单 |
| `reviews/`、`collaboration/`、`design-references/`、`retrospectives/`、`project/`、`agent/` | 评审记录、跨会话协作记录、首页改版参考、复盘、交接单与迁移前 README |

## 文档约定

- 新建核心架构决策与实证沉淀统一落盘 `docs/engineering-ledger/`（由 [`verify_repo_guardrails.py`](../knowledge/scripts/verify_repo_guardrails.py) 强检）。
- 新增日常或历史说明文档文件名优先使用 `YYYY-MM-DD-英文短横线.md`。
- 根目录 [`../README.md`](../README.md) 与 [`../STATUS.md`](../STATUS.md) 保持精简，详细开发过程追加至 [`archive/`](archive/STATUS-history-2026.md) 或对应实证目录。
