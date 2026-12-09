# Step 1 实证报告：增量 Embedding 差量过滤与发布/索引原子翻牌

2026-12-04，基于 `6e00fd6d` 完成 Step 1 工程加固。

## 改动清单

- 新增只追加迁移 [V30__add_indexing_status_and_embedding_diff_index.sql](../../../knowledge/src/main/resources/db/migration/V30__add_indexing_status_and_embedding_diff_index.sql)
- 修改生产代码 7 个文件：
  - `RetrievalIndexRepository.java`、`JdbcRetrievalIndexRepository.java`、`RetrievalIndexingService.java`
  - `RetrievalEligibilityFilter.java`、`IndexableChunk.java`、`ReviewedKnowledgePublisher.java`、`IndexPublishedKnowledgeCli.java`
- 新增测试 2 个文件：
  - 离线单测：`RetrievalIndexingDiffAndAtomicFlipTest.java`（8 项）
  - 真实 PG16 集成测试：`JdbcAtomicPublishAndIndexingTempDbTest.java`（3 项）

## 验证结果

| 验证项 | 命令 | 结果与退出码 |
| --- | --- | --- |
| Step 1 定向单测 | `mvn -B -pl knowledge -am -Dtest=RetrievalIndexingDiffAndAtomicFlipTest,RetrievalIndexingRepeatTest -Dsurefire.failIfNoSpecifiedTests=false test` | `9/9` 通过（8 + 1），退出码 `0` |
| 真实 PG16 临时库 | `python3 knowledge/scripts/run_tempdb_suite.py --classes JdbcAtomicPublishAndIndexingTempDbTest,JdbcRetrievalIndexingTest,ReviewedKnowledgePublisherTest` | `3/3` 类 `14/14` 通过（3 + 3 + 8），`cleanupConfirmed=true`，退出码 `0` |
| 默认离线全门禁 | `mvn -B -pl knowledge -am test` | `agent-runtime 42/42` + `knowledge 1,784/1,784` = `1,826/1,826` 零失败/错误/跳过，退出码 `0` |
| 核心回归清单校验 | `python3 knowledge/scripts/verify_core_regression.py --reports knowledge/target/surefire-reports` | `25` 类 `348/348`、`21` 条固定要求全过，退出码 `0` |

## 独立 Review 裁决摘要（Codex `gpt-6.2-sol`）

- **采纳 4 项**：`BUILDING` 非激活 profile 禁止原子翻牌；替代模式禁止同资料族同范围多待激活版本同时翻牌；向量复用增加 `provider` 约束防止跨供应商误复用；禁止对已 `ARCHIVED` 来源原地再暂存且翻牌仅激活匹配 `profile/chunkingVersion/checksum` 的条目。
- **驳回 2 项**：`ReviewedKnowledgeScopeImportCli` 属既有历史入口且不在 Step 1 白名单；`failRun` 后迟到 `appendEntry` 竞态因 `runId` 严格线程封闭在 `RetrievalIndexingService.index` 内不可达。

## 未验证边界（`PENDING_ONLINE_EVAL`）

- 本轮全部使用确定性替身 `EmbeddingClient` 与隔离 PG16 容器，未调用公网 DashScope Embedding API（标 `PENDING_ONLINE_EVAL`）；
- 未修改共享演示库（`:54329`）。
