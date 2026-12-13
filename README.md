# ZhkuAgent · 校园资料查证 Agent

面向仲恺校园公开资料（培养方案、学分规则、教务通知）的检索与查证系统。用户用自然语言提问，Agent 检索本地资料库、给出**带出处的回答**；证据不足或资料已撤回时转人工核实，不凭记忆作答。

```
用户提问 → 规则查证 Agent → 检索知识库（向量 + 关键词） → 引用原文出处 → 回答 / 转人工
```

## 能做什么

- **规则查证**：回答学分构成、课程替代、重修与毕业要求等问题，每个结论都附资料版本与页码。
- **资料治理**：文档入库、分块、向量化、审核发布、下架撤回，回答时按当前发布状态判定能否展示。
- **可追溯执行**：每次运行留下 Run 快照（步骤、工具调用、检索结果），可回放、可核查、可归档。
- **多轮澄清**：信息不足时主动追问；本人历史会话跨进程可恢复（受控模式）。
- **[账号记忆与 Skills](docs/student-memory-skills.md)**：在账号页保存入学年级、培养层次和依据展开偏好。查证时可逐项取消，明确自述需确认才保存。支持主动追问、重新检索，以及自动匹配、手选或关闭公选课学分和补考重修技能。遇到「公选课挂科会影响毕业吗」这类复合问题，模型可以按需补查，页面展示实际查过什么、是否找到新条文。
- **[四组对照评测](tools/offline-deepseek-batch/review_ui/README.md#四组对照与学生问题)** 支持导入脱敏题目，用同一批问题比较基础检索、记忆、技能和工具补查。工作台可核对回答依据、调用量和耗时，进行双侧盲评并导出报告。

## 不做什么

- 不推断个人选课资格，不访问真实教务系统，不代办校园事务。
- 不保证模型端到端自主完成；结论以资料原文为准，模型只做组织与引用。
- 定位是本机 / 单机受控部署的演示与教学项目，不是面向全校公网的多租户服务。

## 架构

```
                    ┌──────────────────┐
        ┌───────────┤  agent-runtime   │  共享 Run / Snapshot / ToolCall / Event / RuntimeError
        │           └──────────────────┘
        │                    │
   ┌────▼─────┐        ┌─────▼──────┐
   │  agent   │        │  knowledge │
   │ 通用 Agent│        │ 查证 / 知识库│
   └──────────┘        └────────────┘
```

| 模块 | 职责 |
| --- | --- |
| [`agent-runtime/`](agent-runtime/) | 运行生命周期、快照、工具调用协议、事件与统一错误类型。公共库，无独立入口。 |
| [`agent/`](agent/README.md) | 通用 Agent（主循环、内置工具、RAG 顾问链）与规则查证前端（[`agent/frontend/`](agent/frontend/README.md)）。 |
| [`knowledge/`](knowledge/README.md) | 校园业务：全量手册入库、资料治理与审核、混合检索与重排、规则查证 Agent 与受控服务入口。 |

两个应用都依赖 `agent-runtime`，彼此不依赖；校园规则只存在于 `knowledge`，共享层不含业务。

## 技术栈

Java 21 · Spring Boot 3.4 · Spring AI / Spring AI Alibaba（DashScope）· PostgreSQL 16 + pgvector · Flyway（`V1`–`V35`）· Maven Wrapper · Vue 3 + Vite 4 + Tailwind CSS v3（前端）· Docker Compose

## 快速开始

### 方式一：单机 2C2G Docker Compose 一键部署（推荐）

支持直接拉取 GHCR 预构建镜像（免编译）或本机源码构建，完成全量手册入库并一键启动前后端与 PG16：详见 **[`deploy/README.md`](deploy/README.md)**。

### 方式二：本机开发与构建

前置：JDK 21、PowerShell / Bash、Docker Desktop（起 PostgreSQL + pgvector）、DashScope API Key。

```powershell
# 1. 启动本机数据库（已授权按需自动恢复容器）
.\knowledge\scripts\ensure-zhku-postgres.cmd

# 2. 配置凭证（只放环境变量，不写进仓库）
$env:ZHKU_DB_PASSWORD = "<本机数据库口令>"
$env:DASHSCOPE_API_KEY = "<你的 DashScope Key>"

# 3. 构建（-am 会一并构建 agent-runtime）
.\mvnw.cmd -pl knowledge -am -DskipTests package

# 4. 运行默认离线测试门禁（不依赖数据库或模型 Key）
.\mvnw.cmd -B -pl knowledge -am test
```

> 打包成功只代表编译通过，不代表模型、数据库和网络可用；模型实际调用需要有效 Key 与网络。本机服务默认端口、模块入口与脚本说明见 [`knowledge/README.md`](knowledge/README.md)。

## 目录

```
agent-runtime/   共享运行时
agent/           通用 Agent 与前端（agent/frontend/）
knowledge/       校园查证、知识库与验证脚本
deploy/          单机 2C2G Docker Compose 编排与部署指南
docs/            设计、决策、学习指南与历史归档（先看 docs/README.md）
tools/           独立工具与离线评测集（image-search-mcp、offline-deepseek-batch…）
scripts/         本机启动、凭证与 Docker 辅助脚本
```

## 文档

| 入口 | 内容 |
| --- | --- |
| [`STATUS.md`](STATUS.md) | 项目当前做到哪、未完成边界与历史流水账入口 |
| [`deploy/README.md`](deploy/README.md) | 单机 2C2G Linux Docker 部署、手册入库、错题导出与备份指南 |
| [`docs/engineering-ledger/INDEX.md`](docs/engineering-ledger/INDEX.md) | 现行 36 篇架构决策（ADR-001–036）与实证指标总账 |
| [`docs/learning-guide/00-README.md`](docs/learning-guide/00-README.md) | 零基础/面试向系统源码导读与设计取舍解析 |
| [`docs/README.md`](docs/README.md) | `docs/` 全目录索引（区分当前有效文档与历史归档） |
| [`AGENTS.md`](AGENTS.md) / [`DESIGN.md`](DESIGN.md) | AI 协作开发约定与学生端前端设计护栏 |

## 来源与许可

项目起步于开源教学项目 [liyupi/yu-ai-agent](https://github.com/liyupi/yu-ai-agent) 的工程骨架（Spring Boot + Spring AI 的基础结构、MCP 与工具调用示例），在此基础上重构为校园查证 Agent：包结构、运行边界、知识库治理与检索链路均已重写。上游原项目未声明开源许可，本仓库目前为企业内部/私有仓库（private），未做对外分发；如需开源，请先补齐 LICENSE 并核对上游代码的使用范围。

---

版本 `0.1.0-rc.1` · 维护者：[@Jayhavena](https://github.com/Jayhavena)
