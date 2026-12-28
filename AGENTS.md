# ZhkuAgent 开发约定

## 代码注释

- 仅在关键业务边界、设计取舍、状态约束和易误用处用中文注释“为何这样设计/不如此的风险”，不逐行复述代码，语义变化时同步更新。

## 本机凭证与数据库红线

- 每次执行数据库或 DashScope 操作前，按 `Process → User → Machine` 实时重查 `ZHKU_DB_PASSWORD` / `DASHSCOPE_API_KEY`；读不到时先查启动器环境继承与运行目录，再如实汇报访问边界，绝不沿用上一次对话假设、向用户重复索要已配密钥或编造凭证/调用结果。
- 严禁在命令行参数、对话答复或排障粘贴（含完整 `docker inspect` / Compose 渲染配置 / 环境变量列表）中输出密钥值；仓库文件与日志防泄漏另由 `knowledge/scripts/verify_repo_guardrails.py` 与 `.gitignore` 强检。
- 数据库写入验收必须使用专用临时测试库（先以 `-DockerOnly` 启动引擎），绝不因取得密码而写入既有共享演示库。

## 本机 Docker 就绪（2026-10-28 授权）

- 用户已授权 Agent 按需自动启动已安装的 Docker Desktop 与项目既有容器，无需每次询问；入口见 `knowledge\scripts\ensure-zhku-postgres.cmd`。
- 遇命名管道拒绝、系统权限、容器/卷身份不符或凭证不可读时遵守宿主审批，严禁提权、放宽沙箱、设开机自启或执行 `down -v` / 删卷 / `prune` / 重置密码；worktree 锚定与 PG 认证暗坑见 [本机 Docker 恢复要点](docs/local-docker-readiness.md)。

## Windows 终端与 Codex 运行时

- Codex 注入的 PATH 不等于普通 Windows 用户终端 PATH（缓存 `pwsh.exe` 亦非永久有效）；交付给用户的命令必须在普通用户 PATH 下验证，不能以 Codex 中的 `Get-Command pwsh/rg` 成功推定可用。
- Java 的 `file.encoding` 不等于父进程终端编码；在 PowerShell 5.1 遇中文乱码时将当前会话 `Console.InputEncoding`、`Console.OutputEncoding` 与 `OutputEncoding` 统一设为 `UTF8Encoding(false)` 后重跑，不修改系统全局编码。

## Git 本地提交（2026-10-13 授权）

- 任务验收通过后自动按“验收 → 核对暂存差异 → 本地提交 → 记录 SHA”保存本地提交，不再逐次询问；`push`、PR、标签、部署与历史改写严禁未经授权执行。
- 仅按本任务明确清单暂存，绝不覆盖用户既有改动/暂存区或在失败时自动 `reset`/`clean`；验收未过不标完成、不把替身或工程检查点夸大为线上效果，细则见 [本地提交流程](docs/git-commit-workflow.md)。

## 工程决策与实证沉淀（Engineering Ledger）

- 凡涉及架构选型、存储/Schema/索引变更、并发/事务模型、文档切分、检索/融合/重排策略、模型/供应商替换或可量化优化（纯格式/文案/注释/无权衡局部修 Bug 除外），必须先冻结基线或同库开关消融，并同步落盘 `docs/engineering-ledger/`（ADR + 实证包 + `INDEX.md`）。
- 所有指标必须来自真实执行输出，严禁凭记忆估算；ADR 命名/6 节结构、`INDEX.md` 同步与实证包三文件字段由 `knowledge/scripts/verify_repo_guardrails.py` 在 CI 中自动强检。

## 前端设计规范护栏

- 学生端（`agent/frontend/`）的视觉气质、业务诚实底线与测试断言纪律遵循根目录 [DESIGN.md](DESIGN.md)。
- 依赖锁（Tailwind v3 + `preflight: false`）、纯令牌配色、Lucide 图标、外链安全、存储隔离、测试钩子与离线回放 CSS 零破坏由 `agent/frontend/tests/design-guardrails.test.mjs`、`rule-task-*.test.mjs` 及 `knowledge/scripts/verify_replay_css.py` 自动拦截。

## Agent 协作子文档

- 领域上下文与 ADR 冲突原则：[docs/agents/domain.md](docs/agents/domain.md)
- Issue / Wayfinder 协作与 API 暗坑：[docs/agents/issue-tracker.md](docs/agents/issue-tracker.md)
- 按[改动验收矩阵](docs/agents/verification.md)核对真实入口和后续轮，记录未验边界。机械检查复用[仓库护栏](knowledge/scripts/verify_repo_guardrails.py)与[现有 CI](.github/workflows/agent-eval-chain.yml)。
