# Agent 模块

通用 Agent 模块：独立主循环（run/snapshot）、工具集、会话记忆、RAG 与前端。运行上下文与错误契约在共享模块 `agent-runtime` 中，本模块只提供业务实现。

## 目录结构

| 路径 | 内容 |
| --- | --- |
| `src/main/java/com/zhku/agent/agent/` | 主循环、Agent 实现（9） |
| `src/main/java/com/zhku/agent/tools/` | 内置工具：文件、终端、下载、PDF、搜索、抓取、终止（8） |
| `src/main/java/com/zhku/agent/task/` | 任务状态机与数据库（6） |
| `src/main/java/com/zhku/agent/advisor/`、`chatmemory/`、`rag/` | 顾问链、会话记忆、检索增强 |
| `src/main/java/com/zhku/agent/controller/` | HTTP 入口：`AiController`、`HealthController` |
| `src/main/java/com/zhku/agent/config/`、`constant/` | 配置与常量 |
| `src/test/java/com/zhku/agent/demo/` | Spring AI 调用示例（HTTP/SDK/LangChain/Ollama/SpringAI、RAG 扩展器），**示例代码，不进产物 jar** |
| [`frontend/`](frontend/README.md) | 规则查证前端，Vite 工程，独立 npm 构建 |
| `src/main/resources/mcp-servers.json` | 可选 MCP 服务器声明（高德地图、图片搜索） |
| `Dockerfile` | 构建上下文是仓库根目录，用 `-f agent/Dockerfile` 指定 |

## 构建与启动

在仓库根目录运行（`-am` 一并构建 `agent-runtime`）：

```powershell
.\mvnw.cmd -pl agent -am -DskipTests package
& .\scripts\Import-ZhkuCredentials.ps1 -RequireDashScope
java -jar .\agent\target\agent-0.1.0-rc.1.jar --server.address=127.0.0.1 --server.port=18123
```

默认端口 8123 与知识库问答端口相同，并行验收改用 18123。启动成功不代表模型实际调用可用。代码中的相对 `tmp` 路径取决于 Java 工作目录，不要为了统一而搬迁本机数据。

## 可选 MCP 工具

`src/main/resources/mcp-servers.json` 默认不生效。启用后 `image-search` 从 `tools/image-search-mcp/target/image-search-0.1.0-rc.1.jar` 加载（相对仓库根目录）；先在该目录用自带 `mvnw.cmd` 构建，或改用绝对路径。图片搜索的外部服务能力未验证。

## 运行结果与边界约定

- **显式终止契约**：一次运行须经有效的 `doTerminate(outcome="COMPLETED")` 才进入 `SUCCEEDED`（步数耗尽或 `outcome="BLOCKED"` 为 `INCOMPLETE`；旧无参终止已废弃）。
- **固定错误与协作取消**：模型/工具/清理异常分别以 `MODEL_FAILURE`、`TOOL_FAILURE`、`CLEANUP_FAILURE` 跨运行边界传递；停止为协作式取消，背景与约束见 [Milestone 1A 实施规范](../docs/superpowers/plans/2026-10-01-milestone-1a-reliability.md)。
- **数据库与起源隔离**：本模块 `db/migration` 仅含任务迁移，勿混连知识库；包名已从原 SuperAgent 工作区统一为 `com.zhku.agent`。
