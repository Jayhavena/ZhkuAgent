# ZhkuAgent 开发约定

- 在关键业务边界、设计取舍、状态约束和容易误用的位置添加简明、准确的中文注释。
- 注释应说明“为什么这样设计”或“不这样做会有什么风险”，不要机械复述代码，也不要逐行注释。
- 注释随代码同步维护；代码语义或约束变化时必须一并更新相关注释。

## 本机凭证约定

- 每次执行数据库或 DashScope 操作前，都重新检查该操作所需的 `ZHKU_DB_PASSWORD` 或 `DASHSCOPE_API_KEY`；当前进程没有值时，再检查 Windows 用户级、系统级环境变量，并把可用值注入本次子进程。不要沿用上一次对话中观察到的环境状态，也不要要求用户重复提供已配置的密钥。
- 不在命令参数、仓库文件、日志、测试报告或答复中打印密钥值。数据库写入验收只使用专用临时测试库，不能因为取得密码就写入原演示库。
- 本机启动脚本应优先使用已配置的环境变量；既有数据目录中的 `infra/.env` 只作为数据库密码的兼容回退。启用 RAG / 校园 Agent 时必须由环境变量提供 `DASHSCOPE_API_KEY`。
- 若进程、用户级和系统级环境均无法读取所需变量，应先检查启动器的环境继承与运行目录，再准确报告当前会话的访问边界；不能声称已调用数据库或真实供应商，也不能编造凭证。

## 本机 Docker 就绪（按需自动恢复）

- 执行依赖 Docker 的任务前，先运行 `knowledge\scripts\ensure-zhku-postgres.cmd -DockerOnly`；需要既有共享演示库时去掉 `-DockerOnly`。用户已于2026-10-28授权 Agent 按需启动已安装的 Docker Desktop 和本项目已有容器，无需每次询问或要求用户手动打开。
- 发现端口、初始化挂载或容器环境漂移时，按 [本机 Docker 恢复流程](docs/local-docker-readiness.md) 执行 `-RepairConfiguration`：只复用经核对的原数据卷；以只读认证、固定端口及 healthy 为完成标准。数据库写入验收仍使用专用临时库，先仅确保 Docker 引擎就绪。
- 遇到命名管道拒绝访问、系统授权、容器/卷身份不符或凭证不可读时，报告准确边界并遵守当前权限审批；此自动启动授权不等于放宽 DSH 沙箱、修改系统权限、删除卷或重置密码。无需为本功能设置全局开机自启。

## 用户终端与 Codex 运行时

- Codex注入的PATH不等于用户Windows PowerShell/CMD的PATH。2026-10-06确认用户终端无法识别`pwsh`，但本机`%USERPROFILE%\.cache\codex-runtimes\codex-primary-runtime\dependencies\native\powershell\pwsh.exe`存在。每次使用先检查实际文件，不假设缓存路径永久有效。
- 人工演示优先使用`knowledge\scripts\start-controlled-manual-demo.cmd`；它查找可用PowerShell 7并保留参数和退出码，不修改全局PATH。`-CheckEnvironment`仅检查启动环境，不运行数据库、模型或Maven。
- 交付给用户的命令须在普通用户终端环境验证；不能用Codex中的`Get-Command pwsh/rg`成功来证明用户也能调用。不必要的辅助CLI依赖应移除或提供明确替代路径。
- 中文终端验收还须覆盖Windows PowerShell5.1的GBK解码边界；Java的file.encoding不等于终端/父进程编码。发生乱码时先q退出，在调用启动器前把当前会话Console.InputEncoding、Console.OutputEncoding及OutputEncoding一并设置为UTF8Encoding(false)，再启动；不修改系统语言或全局编码。演示内层也显式使用UTF-8，不依赖Agent终端的默认值。

## 开发检查点与 Git 提交

- 执行 [Git提交流程](docs/git-commit-workflow.md)：明确结果 → 验收通过 → 核对暂存差异 → 本地提交 → 记录SHA → 下一任务。
- 用户于2026-10-13授权本项目后续按该规则自动保存本地提交，不再逐次询问；push、PR、标签、部署和历史改写不在此授权内。
- 只暂存本任务及必要依赖的明确文件清单，不混入既有无关改动、凭证、数据库、整本PDF、构建产物或临时恢复包。验收未通过不得标成完成提交。
- 提交记录说明问题、实现、实际验证、未验证范围和恢复方式；源码与验收身份须一致。工程检查点不等于产品上线或收益达标。

## Agent skills

### Issue tracker

GitHub Issues in this repo, driven by the `gh` CLI. See `docs/agents/issue-tracker.md`.

### Triage labels

Default five-role vocabulary: `needs-triage`, `needs-info`, `ready-for-agent`, `ready-for-human`, `wontfix`. See `docs/agents/triage-labels.md`.

### Domain docs

single-context. See `docs/agents/domain.md`.

## 工程决策与实证沉淀规范（Engineering Ledger）

从 PR 3 起，凡满足触发条件的任务均由 Agent 自动同步沉淀工程决策与实证材料，无需人工反复提醒：

- **版本化目录**：统一落盘至 `docs/engineering-ledger/` 并纳入 Git 版本控制，严禁仅留在 `target/` 或临时目录；目录结构固定为 `docs/engineering-ledger/INDEX.md`、`docs/engineering-ledger/adr/ADR-NNN-<slug>.md` 与 `docs/engineering-ledger/evidence/<topic>/`。
- **触发边界**：
  - **必须触发**：凡涉及架构选型、存储/Schema/索引变更、并发/事务模型、文档切分、检索/融合/重排策略、模型/供应商替换，或可量化的性能/准确率/可靠性优化，必须同步新增或更新 ADR、实证数据包与 `INDEX.md`。
  - **明确跳过**：纯格式调整、文案/注释修改，或无架构权衡与指标变化的局部 Bug 修复。
- **选型档案 `docs/engineering-ledger/adr/ADR-NNN-<slug>.md` 固定 6 节**：
  1. `Context & Constraints`（业务目标 + 硬件/WSL2/镜像/合规/单兵维护硬约束）
  2. `Options Considered`（Markdown 对比表，至少列出 2–3 个真实候选方案，含最终选型与弃选方案，覆盖效果/能力、资源/延迟、运维复杂度与可逆性）
  3. `Decision`（最终选型与对应代码/迁移相对路径）
  4. `Rejected Rationale`（直白说明每个弃选方案在当前阶段被否决的具体原因）
  5. `Revisit Trigger`（明确未来达到什么规模、SLA 或条件变化时值得重新评估/翻案）
  6. `Evidence Links`（关联 `docs/engineering-ledger/evidence/<topic>/` 文件与一键复现命令）
- **实证数据包 `docs/engineering-ledger/evidence/<topic>/` 固定 3 文件**：
  - `metrics.json`（必须包含 `verification_level`（取值如 `REAL_PG16` / `REAL_ONLINE_API` / `MOCK_OR_H2` / `SYNTHETIC_VECTOR` 及其组合；未跑公网项标 `PENDING_ONLINE_EVAL`）、`sample_size`、`baseline` 与 `candidates`，检索/模型类还须标注 `embedding_mode`）
  - `cases.json`（典型对照/翻盘或故障拦截快照及结构化归因标签）
  - `report.md`（一页纸中文复盘、组件净收益拆解、未验证边界声明与一键复现命令）
- **Baseline-First 与诚实纪律**：
  - 优化类任务必须先冻结旧方案基线或同库开关消融，禁止凭记忆估算收益。
  - 所有数字必须来自真实执行的测试或实测脚本输出；未调用公网在线 API 的项必须显式标注 `verification_level` 与 `PENDING_ONLINE_EVAL`；严禁在任何文档、JSON 或日志中写入密钥、口令或隐私信息。

## 前端设计规范护栏

- 学生端前端（`agent/frontend/`）的视觉、布局、设计令牌与交互统一遵循根目录 [DESIGN.md](DESIGN.md)。
- 保持离线回放页兼容及后端契约完整。接入或迁移 Tailwind 时遵循 DESIGN.md 第 4 节的测试钩子与完整类名约束。
