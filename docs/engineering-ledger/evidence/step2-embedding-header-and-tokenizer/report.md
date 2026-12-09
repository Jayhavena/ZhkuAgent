# Step 2 实证报告：统一向量上下文头与数值/代码词法保护

2026-12-04，基于 Step 1 提交 `cd96e1dc` 完成 Step 2 工程加固。

## 改动清单

- 新增生产代码 1 个文件：
  - [EmbeddingTextFormatter.java](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/EmbeddingTextFormatter.java)
- 修改生产代码 6 个文件：
  - [IndexableChunk.java](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/IndexableChunk.java)（补齐标题/年级/路径/节名字段、不可变防御拷贝及旧构造兼容）
  - [RetrievalIndexRepository.java](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/RetrievalIndexRepository.java)、[JdbcRetrievalIndexRepository.java](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/JdbcRetrievalIndexRepository.java)、[RetrievalIndexingService.java](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/RetrievalIndexingService.java)（上下文头嵌入及按 `(content_checksum, contextKey)` 作用域复用向量）
  - [JdbcStructuredRuleIngestor.java](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/JdbcStructuredRuleIngestor.java)（通过 `EmbeddingTextFormatter.formatAll` 传入统一向量头）
  - [AcademicLexicalTokenizer.java](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/AcademicLexicalTokenizer.java)（小数/版本、带分隔符条款、数字字母代码保护、`zhkucode<hex>` 双侧对齐及 `pre-Step-2` 兼容查询分支）
- 新增与更新测试 5 个文件：
  - 离线单测：[EmbeddingTextFormatterAndSpanInvariantTest.java](../../../knowledge/src/test/java/com/zhku/knowledge/retrieval/structured/EmbeddingTextFormatterAndSpanInvariantTest.java)（6 项）、[AcademicLexicalTokenizerProtectionTest.java](../../../knowledge/src/test/java/com/zhku/knowledge/retrieval/structured/AcademicLexicalTokenizerProtectionTest.java)（26 项）
  - 真实 PG16 集成：[StructuredLexicalTokenProtectionTempDbTest.java](../../../knowledge/src/test/java/com/zhku/knowledge/retrieval/structured/StructuredLexicalTokenProtectionTempDbTest.java)（14 项）
  - 既有测试校准：[JdbcAtomicPublishAndIndexingTempDbTest.java](../../../knowledge/src/test/java/com/zhku/knowledge/retrieval/JdbcAtomicPublishAndIndexingTempDbTest.java)（同步预期嵌入头文本）、[RuleHybridRetrievalTempDbTest.java](../../../knowledge/src/test/java/com/zhku/knowledge/retrieval/structured/RuleHybridRetrievalTempDbTest.java)（校准 `academicSemantic1024()` 区分正文与章节头权重并去重 `第二十四条/第24条` 特征）

## 验证结果

| 验证项 | 命令 | 结果与退出码 |
| --- | --- | --- |
| Step 2 定向单测 | `mvn -B -pl knowledge -am -Dtest=EmbeddingTextFormatterAndSpanInvariantTest,AcademicLexicalTokenizerProtectionTest,StructuredRuleChunkerTest,RetrievalIndexingDiffAndAtomicFlipTest,RetrievalIndexingRepeatTest -Dsurefire.failIfNoSpecifiedTests=false test` | `46/46` 通过（6 + 26 + 5 + 8 + 1），退出码 `0` |
| 真实 PG16 临时库 | `python3 knowledge/scripts/run_tempdb_suite.py --classes StructuredLexicalTokenProtectionTempDbTest,RuleHybridRetrievalTempDbTest,JdbcAtomicPublishAndIndexingTempDbTest` | `3/3` 类 `21/21` 通过（14 + 4 + 3），`cleanupConfirmed=true`，退出码 `0` |
| 默认离线全门禁 | `mvn -B -pl knowledge -am test` | `agent-runtime 42/42` + `knowledge 1,816/1,816` = `1,858/1,858` 零失败/错误/跳过，退出码 `0` |
| 核心回归清单校验 | `python3 knowledge/scripts/verify_core_regression.py --reports knowledge/target/surefire-reports` | `25` 类 `348/348`、`21` 条固定要求全过，退出码 `0` |

## 独立 Review 裁决摘要（Codex `gpt-6.2-sol`）

- **全量采纳 6 项并补齐回归验证**：
  1. **High**：向量复用键改按 `(content_checksum, title, applicable_cohorts, location)` 隔离，防止同正文跨文档/跨年级/跨章节误复用，同时保留同上下文 `v1 -> v2` 增量复用；
  2. **High**：为带分隔符代码查询补充 `(zhkucode<hex> | (p1 & p2))` 兼容分支，避免上线过渡期 `pre-Step-2` 旧 `cs 101` 索引行丢精确召回，且新索引不写拆段保持 `CS-102` 零误命中；
  3. **Medium**：收紧 `PROTECTED_TOKEN` 边界，修复 `GPA-3.50` 误截成 `gpa-3` + `50` 与 `v1.2.3` 拆裂；
  4. **Medium**：`IndexableChunk` 对 `applicableCohorts` 做过滤与不可变拷贝，仓储层 `readApplicableCohorts` 返回只读列表；
  5. **Low**：PG16 测试改按 `(content, content_checksum)` 与入库前原文直接对照，单测补充增补字符 `"𠮷"` 验证真实 UTF-16 偏移；
  6. **Low**：修复测试桩 `academicSemantic1024()` 对 `第二十四条`/`第24条` 叠加计权。

## 未验证边界（`PENDING_ONLINE_EVAL`）

- 全部检索与入库向量均由确定性替身生成，真实公网 DashScope Embedding/Rerank 语义相关性收益尚未运行（标 `PENDING_ONLINE_EVAL`）；
- 未修改共享演示库（`:54329`）。
