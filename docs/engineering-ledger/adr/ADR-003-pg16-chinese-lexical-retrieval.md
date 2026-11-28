# ADR-003: PG16 原生词法索引 + Java 侧条款号双向归一化与 CJK Bigram 分词

- **状态**：Accepted（PR 2 已落地）
- **日期**：2026-11-28
- **关联代码与迁移**：`knowledge/src/main/resources/db/migration/V25__add_structured_rule_chunk_and_hybrid_retrieval.sql`、`AcademicLexicalTokenizer.java`、`PgHybridRuleRetriever.java`

## 1. Context & Constraints

- **业务目标**：高校教务规则检索不仅要响应自然语言语义，还必须精准命中“第24条”与“第二十四条”混用表达，并把高区分度但仅差一两字的教务核心概念（如“公共选修课重修 / 补考 / 缓考 / 旷考”）稳定拉开分差，同时支持口语简称（如“公选课” ↔ “公共选修课”、“GPA” ↔ “平均学分绩点”）。
- **硬约束**：
  1. 既有运行与测试环境锁定官方镜像 `pgvector/pgvector:0.8.6-pg16-bookworm`，该镜像仅内置 PostgreSQL 标准字典与 `pg_trgm`，**不包含中文分词 C 扩展**（`zhparser`/`pg_jieba`）；
  2. 项目为单兵维护且运行在 WSL2 环境下，须保证任意开发者或 CI 拉取标准 PG16 镜像后即可直接执行 `V1`–`V25` 迁移并通过测试，不能要求维护自定义 Postgres Docker 镜像；
  3. PG16 要求生成列 `GENERATED ALWAYS AS (...) STORED` 必须是 `IMMUTABLE` 表达式。

## 2. Options Considered

| 候选方案 | 召回与术语区分能力 | 镜像与资源/延迟 | 运维复杂度 | 可逆性 |
| --- | --- | --- | --- | --- |
| **方案 A（选型）：PG16 原生 `pg_trgm` + Java 侧条款号归一化/教务词表/CJK Bigram `tsvector` + GIN** | 精确条款号双向归一化、`focusAnd/focusOr/broad` 三层加权 + `word_similarity`，消融 21 题 `E1` Recall@5 达 `1.0000` | 零新增容器内存；`E1` 实测 P50=`5.45ms`、P95=`14.60ms` | **低**：纯标准 `pgvector:0.8.6-pg16-bookworm` + Flyway V25 | **高**：`lexical_tokens` 为派生列，修改词法器后重建索引即可 |
| **方案 B（弃选）：自编译 `zhparser` / `pg_jieba` 定制 PG16 Docker 镜像** | 中文通用分词较自然，但仍无法原生处理“第24条 ↔ 第二十四条”与本校专有缩写词表 | 需在 `pgvector` 基础上自建 C 扩展编译镜像，每次 PG/pgvector 小版本升级都要重编 | **高**：破坏与标准镜像和现有自动化脚本的兼容性，且团队无专职 DBA | **中**：一旦绑定自定义 `regconfig`，所有环境/CI/恢复脚本均被强绑定 |
| **方案 C（弃选）：独立部署 Elasticsearch + IK 分词器** | 具备 BM25 与丰富插件生态 | ES 8.x 单实例常驻堆内存 1–2GB+，增加网络跨库查询与双写一致性开销 | **高**：WSL2 单机常驻内存暴涨，且需解决 PG 事务与 ES 异步同步的一致性漂移 | **低**：引入独立数据存储与双写同步链路 |

## 3. Decision

采用 **方案 A**：在 PostgreSQL 16 原生镜像内启用 `pg_trgm`，将中文切分与领域词典前移至 Java 应用侧确定性执行，禁止引入自定义 C 扩展或独立搜索引擎：

- **Java 侧确定性分词器**（[`knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/AcademicLexicalTokenizer.java`](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/AcademicLexicalTokenizer.java)）：
  - `extractClauseNo()` / `normalizeClauseNo()`：将半角/全角阿拉伯数字与中文条款号（`第24条` ⇄ `第二十四条`，支持 1–999）双向归一化；
  - `toIndexableTokens()`：按“条款号双变体 + 教务术语词表（`ACADEMIC_TERMS` + `QUERY_SYNONYMS`）+ 降噪 CJK 二元切片”生成空格分隔词串写入 `knowledge_chunk.lexical_tokens`；
  - `toFocusTsQueryAndExpression()` / `toFocusTsQueryOrExpression()` / `toTsQueryOrExpression()`：将核心术语（过滤被更长术语覆盖的子串，避免“公共选修课”与“选修课”重复计分）与泛化 Bigram 分层评分，防长句常见词淹没精确条款。
- **Schema 与多信号词法打分**（[`knowledge/src/main/resources/db/migration/V25__add_structured_rule_chunk_and_hybrid_retrieval.sql`](../../../knowledge/src/main/resources/db/migration/V25__add_structured_rule_chunk_and_hybrid_retrieval.sql)、[`knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/PgHybridRuleRetriever.java`](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/PgHybridRuleRetriever.java)）：
  - `lexical_tsv TSVECTOR GENERATED ALWAYS AS (to_tsvector('simple'::regconfig, ...)) STORED` 显式指定 `'simple'::regconfig` 满足 PG16 `IMMUTABLE` 硬约束；
  - 建立 `idx_knowledge_chunk_lexical_tsv_gin`、`idx_knowledge_chunk_content_trgm_gin`（`gin_trgm_ops`）与 `idx_knowledge_chunk_clause_no` 部分索引；
  - 查询事务内 `SET LOCAL pg_trgm.word_similarity_threshold = 0.25`，融合 `clause_no` 精确命中（`+10.0`）、焦点 AND（`+6.0`）、焦点 OR `ts_rank_cd`（`×4.0`）、全量 OR `ts_rank_cd`（`×2.0`）与 `word_similarity`（`×5.0`）。

## 4. Rejected Rationale

- **为什么否决自编译 `zhparser`/`pg_jieba` 镜像**：本机和 CI 依赖官方 `pgvector/pgvector:0.8.6-pg16-bookworm` 镜像秒级拉起隔离临时库，自编译 C 扩展会直接破坏“标准镜像即跑”的可复现基础；而且通用中文词典依然无法解决“第24条 ↔ 第二十四条”与“二课/公选课”教务同义问题，最终仍需应用层规则兜底。
- **为什么否决独立 Elasticsearch**：本地开发与演示环境（WSL2）同时运行容器化 PG、Spring Boot、模型/浏览器工具；再常驻一个 1–2GB 的 ES 实例不仅无必要，还会把本可在单库 `knowledge_source`/`knowledge_chunk` 同一事务中保证的 `ACTIVE/SUPERSEDED` 与年级隔离拆成分布式双写难题。

## 5. Revisit Trigger

当满足任一条件时重新评估引入独立 BM25 引擎或专用分词扩展：

1. 已发布规则库有效切片规模超过 **100,000 条**，且 PG16 `pg_trgm` + `tsvector` GIN 词法路 P95 延迟持续高于 **80ms**；
2. 业务从规章条文扩展至全校大规模公告、新闻、附件全文检索（长文档跨度 > 10MB），`ts_rank_cd` 无全局 IDF 文档长度归一导致的排序退化在真实评测集上 MRR 下降超过 10%。

## 6. Evidence Links

- PR 2 实证报告：[`docs/engineering-ledger/evidence/pr02-hybrid-retrieval/report.md`](../evidence/pr02-hybrid-retrieval/report.md)
- PR 2 指标与快照：[`docs/engineering-ledger/evidence/pr02-hybrid-retrieval/metrics.json`](../evidence/pr02-hybrid-retrieval/metrics.json)、[`docs/engineering-ledger/evidence/pr02-hybrid-retrieval/cases.json`](../evidence/pr02-hybrid-retrieval/cases.json)
- 真实 PG16 消融与集成测试复现命令（刷新账本证据时附加 `-Dzhku.ablation.writeLedger=true`，不传则写至 `knowledge/target/ablation-evidence/`）：
  ```bash
  ZHKU_DB_PASSWORD="$TEMP_PW" ./mvnw -pl knowledge -Dmaven.repo.local=/mnt/c/Users/nangua/.m2/repository -o test \
    -Dzhku.db.url=jdbc:postgresql://127.0.0.1:55438/zhkuagent_rulecheck_e2e \
    -Dzhku.ablation.writeLedger=true \
    -Dtest=RuleHybridRetrievalTempDbTest,RuleHybridRetrievalAblationTempDbTest
  ```
