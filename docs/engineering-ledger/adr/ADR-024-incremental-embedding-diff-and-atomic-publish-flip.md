# ADR-024 增量 Embedding 差量过滤与发布/索引原子翻牌

## 1. Context & Constraints

- **业务目标**：消除知识库重建索引时的重复向量计算与数据库写入，并根除「来源已 `PUBLISHED` 对学生可见，但向量索引尚在构建或中途失败」导致的线上检索脏读/漏召回窗口。
- **问题证据**：改造前 `RetrievalIndexingService.indexProfile` 对每条符合资格的片段无条件调用 `embeddingClient.embed(chunk.content())` 后再写库并靠唯一约束 `ON CONFLICT DO NOTHING` 忽略重复；`ReviewedKnowledgePublisher.publishReplacingScope` 在同一事务内把新版直接标成 `PUBLISHED` 并归档旧版，此时独立执行的索引任务尚未生成向量，且 `RetrievalIndexingService` 仅写入运行条目却没有单事务原子翻牌能力。
- **硬约束**：
  - 严禁改写历史迁移 `V1`–`V29`，仅能追加 `V30`；必须同时满足 `V1`（`PUBLISHED` 必须有 `published_at`）和 `V2`（`STUDENT_VISIBLE` 仅允许与 `PUBLISHED` 并存）约束；
  - 严禁在数据库事务内调用外部 Embedding 模型，模型计算必须在开启激活事务前全部完成；
  - 必须保留 `RetrievalIndexingService.indexProfile(...)`、`ReviewedKnowledgePublisher.publishReplacingScope(...)` 及 `IndexPublishedKnowledgeCli` 三参数既有契约兼容，且不引入 Redis/Caffeine 等新中间件或异步 DLQ。

## 2. Options Considered

| 候选方案 | 效果与能力 | 资源、延迟与契约影响 | 运维复杂度与可逆性 |
| --- | --- | --- | --- |
| **方案 A（弃选）**：继续直接 `publishReplacingScope` 后重跑 `indexProfile`，仅在应用内存里缓存最近向量 | 重启进程或跨切分版本重建仍全量重算；发布与索引间仍存在对学生可见但无向量的脏读窗口 | 内存随语料增长，无持久化差量过滤，且违背「禁止引入应用内存缓存层」约束 | 低成本但无法消除发布脏读窗口 |
| **方案 B（弃选）**：引入独立异步队列/DLQ 与 `active_index_version` 全表指针切换 | 支持长流水线调度，但需要改写全部线上查询路由读版本指针，且与本项目「不新建异步状态机/DLQ」约束冲突 | 需改造多处只读 SQL 契约，影响面过大 | 高复杂度，易造成线上/离线查询路径分叉 |
| **方案 C（选型）**：`V30` 增加 `INDEXING` 状态与 `target_visibility_scope` + `embed()` 前按 `(profile, chunk, chunking_version)` 与 `(provider, model, dimensions, content_checksum)` 批量差量过滤 + 单事务原子翻牌 | 1) 未变更片段跳过 `embed()` 与写库；2) 跨版本/同批相同内容按同供应商同模型向量复用；3) `INDEXING` 阶段 `visibility_scope='INTERNAL_ONLY'` 对全部线上查询不可见；4) 全量覆盖校验通过后单事务归档旧版并激活新版及匹配索引条目 | 仅追加 `V30` 与仓储批量查询/单事务翻牌方法；模型计算全在事务外；`INDEXING` 失败可原地幂等重跑 | 低复杂度、高可逆：既有 `publishReplacingScope` / `indexProfile` 签名完全保留，新增 `--activate-indexing` 显式开关 |

## 3. Decision

采用 **方案 C**：

1. **只追加迁移 [V30](../../../knowledge/src/main/resources/db/migration/V30__add_indexing_status_and_embedding_diff_index.sql)**：扩展 `knowledge_source.publication_status` 允许 `INDEXING`，新增 `target_visibility_scope` 与 `ck_knowledge_source_indexing_visibility`（强制 `INDEXING` 必须保持 `INTERNAL_ONLY` 且 `published_at IS NULL`），并建立 `idx_retrieval_index_entry_checksum` 加速复用查询。
2. **差量过滤与跨版本安全复用（[RetrievalIndexingService.java](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/RetrievalIndexingService.java)、[JdbcRetrievalIndexRepository.java](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/JdbcRetrievalIndexRepository.java)）**：
   - 在调用 `embed()` 前批量查询 `findExistingEntriesForProfile`（仅看 `COMPLETED` 运行），指纹一致则跳过模型调用与写库；同 `(profile, chunkId, chunkingVersion)` 发生内容漂移则在首次模型调用前立即报错失败。
   - 缺失片段按 `(provider, model, dimensions, content_checksum)` 批量查询可复用向量，并在单批次内对重复哈希去重，避免跨供应商同名模型混用向量空间。
3. **两阶段暂存与单事务原子翻牌（[ReviewedKnowledgePublisher.java](../../../knowledge/src/main/java/com/zhku/knowledge/publication/ReviewedKnowledgePublisher.java)、[RetrievalEligibilityFilter.java](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/RetrievalEligibilityFilter.java)、[IndexPublishedKnowledgeCli.java](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/IndexPublishedKnowledgeCli.java)）**：
   - `publishAsIndexing` 将新版来源落为 `publication_status='INDEXING'`、`visibility_scope='INTERNAL_ONLY'`（拒绝原地覆盖 `PUBLISHED` 或 `ARCHIVED` 来源），不触碰当前线上 `PUBLISHED` 旧版。
   - `RetrievalEligibilityFilter.evaluate` 继续严拒非 `PUBLISHED` 来源，另提供 `evaluateForStagingIndex` 仅供索引构建准入。
   - `completeRunAndActivateSources` 在单事务内依次执行：`requireActiveProfileForActivation`（`FOR SHARE` 校验 `ACTIVE`）→ `lockActivationSources`（固定顺序加锁）→ `rejectDuplicateScopeTargets`（替代模式下拒绝同族同范围多待激活冲突）→ `verifyActivationCoverage`（核验每条切片均有本轮/已完成且校验和匹配的向量）→ 归档旧版并原子激活新版及对应索引条目，同步将 `retrieval_index_run` 标为 `COMPLETED`。任何异常均触发 `failRun` 回滚清理，`INDEXING` 状态保留以便幂等重跑。

## 4. Rejected Rationale

- 方案 A 无法解决「已发布未索引」窗口与跨版本增量复用，违背 P0 正确性与零缓存中间件红线。
- 方案 B 需要引入禁止的新增异步状态机并大范围改写线上检索路由，超出 Step 1 白名单与可逆性约束。

## 5. Revisit Trigger

- 当单次全量索引切片规模超过 10 万条导致单批 SQL `IN (...)` 参数分片成为瓶颈，或需要支持同一文档族同范围并行灰度发布时，再评估分片游标表或版本路由指针方案。

## 6. Evidence Links

- 实证指标与用例：[metrics.json](../evidence/step1-incremental-indexing-atomic-flip/metrics.json) · [cases.json](../evidence/step1-incremental-indexing-atomic-flip/cases.json) · [report.md](../evidence/step1-incremental-indexing-atomic-flip/report.md)
- 复现命令：
  - `mvn -B -pl knowledge -am -Dtest=RetrievalIndexingDiffAndAtomicFlipTest,RetrievalIndexingRepeatTest -Dsurefire.failIfNoSpecifiedTests=false test`
  - `python3 knowledge/scripts/run_tempdb_suite.py --classes JdbcAtomicPublishAndIndexingTempDbTest,JdbcRetrievalIndexingTest,ReviewedKnowledgePublisherTest`
  - `mvn -B -pl knowledge -am test`
