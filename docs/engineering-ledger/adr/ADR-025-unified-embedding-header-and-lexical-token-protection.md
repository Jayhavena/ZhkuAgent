# ADR-025 统一向量上下文头与数值/代码词法保护

## 1. Context & Constraints

- **业务目标**：消除向量生成路径中的上下文丢失（修订号、适用年级、章节路径未全部进入向量输入）以及 PostgreSQL `'simple'` 分词破坏小数、带符号条款号与课程/标准代码的问题。
- **问题证据**：
  1. 改造前 `JdbcStructuredRuleIngestor` 和 `RetrievalIndexingService` 均只将原始 `chunk.content()` 送入 `EmbeddingClient`：只有长条款子切片带 `[hierarchyPath] `，独立条款、`PARENT` 与通用增量索引条目均缺失统一的文档标题、版本、适用年级与章节上下文。
  2. 改造前 `AcademicLexicalTokenizer` 使用 `[^\\p{IsHan}A-Za-z0-9]+` 与 `sanitizeTsLexeme` 处理文本，`3.5`、`0.75`、`1.2.3`、`第3.2条`、`第24-1条`、`CS-101`、`ERR_404`、`GB/T-1234`、`ZK-2025-01` 被切碎且 `.` / `/` 在 `to_tsquery` 阶段被剥离或引发语法风险。
- **硬约束**：
  - 严格保留数据库 `knowledge_chunk.content` 与 `content_checksum` 原值以及 `PassageSpanIndexer` 的 UTF-16 原文 `[start, end)` 区间偏移不变（`P1-S1` 确定性核验不变量）。
  - 本步不新增数据库迁移（严禁改动 `V1`–`V30`），不引入 `zhparser`/Redis/外部搜索引擎。
  - 保留 Step 1 对同文档同年级同章节版本递增（`v1 -> v2`）未变条款的增量复用能力，同时防止相同正文跨文档或跨章节错误复用向量；兼容 Step 2 上线前已写入 `cs 101` 的存量 `lexical_tokens` 行。

## 2. Options Considered

| 候选方案 | 效果与能力 | 资源、延迟与契约影响 | 运维复杂度与可逆性 |
| --- | --- | --- | --- |
| **方案 A（弃选）**：在入库时直接把 `[标题 | 版本/年级 | 章节路径]` 写死进 `knowledge_chunk.content`，并在 PG 侧改用自定义 C 分词扩展 | 所有向量自动含头，但会直接破坏已建立的 UTF-16 `Span` 偏移、污染前端原文高亮与校验和，且需定制 PG Docker 镜像 | 破坏既有 `PassageSpanIndexer` 与 Step 1 哈希复用契约，违反原生 `pgvector:0.8.6-pg16-bookworm` 约束 | 极低可逆性；存量正文不可无损还原 |
| **方案 B（弃选）**：仅对带前缀的 `CHILD` 切片加头、继续按 `(provider, model, dimensions, content_checksum)` 复用向量，且直接把代码改为仅保留单个加密词形 | 实现简单，但独立条款与 `RetrievalIndexingService` 重建路径仍无统一上下文；同正文跨文档/跨年级误复用；存量 `cs 101` 旧行在未全库回填前直接丢精确召回 | 无法通过全角色统一契约验收，且存在静默语义串用和存量数据退化风险 | 高维护风险，上线窗口易出现旧索引漏召回 |
| **方案 C（选型）**：构造只用于模型输入的 `EmbeddingTextFormatter` + 上下文敏感向量复用键 `EmbeddingReuseKey(contentChecksum, contextKey)` + `AcademicLexicalTokenizer` 受保护词元双侧精确词形与旧索引兼容性查询分支 | 1) `PARENT`、`CHILD`、独立条款与 `RetrievalIndexingService` 共用 `[标题 | 版本/年级 | 路径]\n正文` 并对子切片去重内部 `[路径] ` 前缀；2) 入库正文、校验和与 `PassageSpanIndexer` UTF-16 偏移零变化；3) 小数/版本、带小数点/连字符条款、数字字母代码及 `v1.2.3` 完整保留并经 PG16 `to_tsquery('simple')` 实测；4) `toTsQueryClause` 兼顾 `zhkucode<hex>` 与存量 `(p1 & p2)` 而不污染新索引词典 | 零 DDL 迁移；`IndexableChunk` 保留 5/6 参旧构造兼容并对 `applicableCohorts` 防御性不可变拷贝；增量复用 SQL 仅在 `COMPLETED` 条目联表比对稳定上下文（不含易变 `sourceVersion`） | 低复杂度、高可逆：所有改动局限在格式化器、索引仓储复用查询及词法分词器内 |

## 3. Decision

采用 **方案 C**：

1. **统一向量输入与原文隔离（[EmbeddingTextFormatter.java](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/EmbeddingTextFormatter.java)、[JdbcStructuredRuleIngestor.java](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/JdbcStructuredRuleIngestor.java)、[IndexableChunk.java](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/IndexableChunk.java)）**：
   - 新增 `EmbeddingTextFormatter`，统一按 `[<文档标题> | <版本 / 适用年级> | <章节路径>]\n<正文>` 构造传给 `EmbeddingClient` 的字符串，覆盖 `PARENT`、`CHILD`、独立条款及 `IndexableChunk`。
   - 对切分器生成的子切片正文，仅在传给模型前剥离重复的 `[hierarchyPath] ` 前缀，数据库持久化 `content`、`content_checksum` 与 `PassageSpanIndexer` UTF-16 区间（含增补字符 `𠮷`）保持逐字逐字节一致。
   - `IndexableChunk` 在紧凑构造器中对 `applicableCohorts` 做过滤与不可变拷贝，并保留 5/6 参兼容构造（无头元数据桩继续走原文透传）。
2. **上下文敏感的向量复用（[RetrievalIndexRepository.java](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/RetrievalIndexRepository.java)、[JdbcRetrievalIndexRepository.java](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/JdbcRetrievalIndexRepository.java)、[RetrievalIndexingService.java](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/RetrievalIndexingService.java)）**：
   - 将向量复用键由单一 `contentChecksum` 升级为 `EmbeddingReuseKey(contentChecksum, contextKey)`，其中 `contextKey` 由 `(title, applicableCohorts, hierarchyPath/sectionTitle)` 组成（刻意排除 `sourceVersion`），在阻断跨文档/跨年级/跨章节误复用的同时，保留同上下文 `v1 -> v2` 版本递增的增量复用。
3. **数值、条款与代码词法保护及旧数据兼容（[AcademicLexicalTokenizer.java](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/AcademicLexicalTokenizer.java)）**：
   - 在 `SPLIT_PATTERN` 切分前优先提取并从散段切分中剔除小数/版本号（如 `3.5`、`1.2.3`、`v1.2.3`）、带分隔符条款号（如 `第3.2条`、`第24-1条`）及字母数字代码（如 `CS-101`、`ERR_404`、`GB/T-1234`、`ZK-2025-01`），并约束前后边界避免 `GPA-3.50` 被误拆成 `gpa-3` + `50` 或 `v1.2.3` 裂成 `v1` + `2.3`。
   - `sanitizeTsLexeme` 保留纯数字小数点，将带分隔符代码与前缀版本归一化为固定 `zhkucode<hex>` 词形以绕开 PG `'simple'` 拆词与 `/` 语法错误；查询侧 `toTsQueryClause` 对带分隔符代码补充 `(zhkucode<hex> | (p1 & p2))` 仅用于兼容 Step 2 前已入库旧行（新入库行不写拆分段，因此 `CS-102` 严格不误命中）。
4. **合成向量测试夹具校准说明（[RuleHybridRetrievalTempDbTest.java](../../../knowledge/src/test/java/com/zhku/knowledge/retrieval/structured/RuleHybridRetrievalTempDbTest.java)）**：
   - 统一注入章节头后暴露出测试替身 `academicSemantic1024()` 对“正文 vs 共享章节头”使用等权重二值打分的饱和失真（章名含 `"重修、补考、缓考与旷考"` 导致第二十二条与第二十四条同轴打平），并在复审后将 `第二十四条`/`第24条` 合并为互斥单特征权（正文 `1.0f`/`0.8f`、仅头部命中 `0.2f`）。该校准仅作用于测试替身，未放宽任何业务断言。

## 4. Rejected Rationale

- 方案 A 直接破坏引文核验与历史增量索引哈希，不可接受。
- 方案 B 会让不同文档或年级复用错误上下文向量，并在新旧词法切换期丢失既有结构化数据的代码精确召回，已在 Codex 独立审查第 1、2 项中明确否决并按方案 C 修复。

## 5. Revisit Trigger

- 当所有历史语料完成全量重新切片入库并下线 `pre-Step-2` 旧 `lexical_tokens` 格式，或需要为向量输入全文额外增加 `embedding_input_checksum` 列（以支持跨标题/版本语义级严格重算审计）时，可在未来独立迁移中评估移除 `toTsQueryClause` 旧词形兼容分支或增加列指纹。

## 6. Evidence Links

- 实证指标与用例：[metrics.json](../evidence/step2-embedding-header-and-tokenizer/metrics.json) · [cases.json](../evidence/step2-embedding-header-and-tokenizer/cases.json) · [report.md](../evidence/step2-embedding-header-and-tokenizer/report.md)
- 复现命令：
  - `mvn -B -pl knowledge -am -Dtest=EmbeddingTextFormatterAndSpanInvariantTest,AcademicLexicalTokenizerProtectionTest,StructuredRuleChunkerTest,RetrievalIndexingDiffAndAtomicFlipTest,RetrievalIndexingRepeatTest -Dsurefire.failIfNoSpecifiedTests=false test`
  - `python3 knowledge/scripts/run_tempdb_suite.py --classes StructuredLexicalTokenProtectionTempDbTest,RuleHybridRetrievalTempDbTest,JdbcAtomicPublishAndIndexingTempDbTest`
  - `mvn -B -pl knowledge -am test`
  - `python3 knowledge/scripts/verify_core_regression.py --reports knowledge/target/surefire-reports`
