# Windows 本机 Docker / PostgreSQL 就绪与恢复要点

统一入口为 `knowledge\scripts\ensure-zhku-postgres.cmd`（参数与恢复逻辑见同目录 `.ps1` 及 `scripts/ZhkuDocker.ps1`，默认配置见 `knowledge/infra/docker-compose.yml`，分支保护由 `scripts/ZhkuDocker.Tests.ps1` 与 `knowledge/scripts/ensure-zhku-postgres.Tests.ps1` 覆盖）。以下为工具无法替代的授权边界与外部暗坑：

- **授权边界（2026-10-28）**：允许按需自动启动已安装的 Docker Desktop 与项目既有容器（无需设开机自启），但不得绕过 DSH 沙箱/ACL/UAC、安装软件、提权、关闭其他进程；脚本及人工排错均严禁执行 `down -v`、删卷、`prune` 或重置密码。
- **共享库隔离**：数据库写入验收始终使用 `-DockerOnly` + 专用临时库，不因拿到凭证而写入既有共享演示库。
- **Worktree 锚定暗坑**：共享容器的 SQL init bind 锚定在主工作区（`main`）；在其他 worktree 运行完整模式会报 bind 漂移，严禁在临时 worktree 直接执行 `-RepairConfiguration` 改绑共享容器。
- **PG 认证与卷初始化暗坑**：容器 `healthy` 或容器内回环（可能命中 `trust`）均不代表应用口令正确，且修改 `POSTGRES_USER`/`POSTGRES_DB`/`POSTGRES_PASSWORD` **不会**改动已初始化数据卷里的真实口令；须经宿主机发布端口先验错口令被拒，再验原口令。
- **CLI 超时异步暗坑**：Docker 服务端可能在 CLI 子进程超时后继续完成启动或重建，超时后必须做只读复查，不能默认未发生任何变更。
- **排错脱敏**：严禁在日志或答复中粘贴完整 `docker inspect`、Compose 渲染配置或环境变量列表。
