# Domain Docs

- **单领域上下文**：全仓共享一套领域语义与 ADR，不按 Maven 模块（`agent/`、`agent-runtime/`、`knowledge/`）拆分独立术语表或 ADR 目录；遗留名（`CONTEXT.md`/`CONTEXT-MAP.md`/`GLOSSARY-MAP.md`）与分模块/旧路径 `docs/adr/` 由 `knowledge/scripts/verify_repo_guardrails.py` 拦截。
- **真相源位置**：现行架构决策以 `docs/engineering-ledger/adr/` 为准；触及早期模块时同步查阅历史记录 `docs/decisions/`；根 `GLOSSARY.md` 按需懒建，若不存在直接静默继续，不预建空文件。
- **术语与冲突原则**：对外输出沿用既有领域术语不随意造同义词；若新方案与现有 ADR 冲突，必须显式指出冲突点与重评理由，不得静默覆盖。
