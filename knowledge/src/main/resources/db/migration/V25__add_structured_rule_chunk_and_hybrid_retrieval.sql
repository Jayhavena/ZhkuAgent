-- PR 2 增量扩展：结构化父子切片元数据 + 中文词法/三元组索引 + pgvector 0.8.6 HNSW 向量列。
-- 说明：沿用既有 knowledge_source / knowledge_chunk / retrieval_index_entry，不新建冗余副本表；
-- 所有新增非空列均有安全默认值，保证 V1–V24 既有写入路径、审核资产与单测继续零改动兼容。

CREATE EXTENSION IF NOT EXISTS pg_trgm;

-- 1. 来源表增量字段：文档族、版本号、适用年级集合与生效状态。
ALTER TABLE knowledge_source
    ADD COLUMN doc_family_id VARCHAR(128) NOT NULL DEFAULT 'legacy_default',
    ADD COLUMN doc_version VARCHAR(64) NOT NULL DEFAULT 'legacy',
    ADD COLUMN applicable_cohorts TEXT[] NOT NULL DEFAULT ARRAY['ALL']::TEXT[],
    ADD COLUMN effective_status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    ADD CONSTRAINT ck_knowledge_source_effective_status CHECK (
        effective_status IN ('ACTIVE', 'SUPERSEDED', 'DRAFT')
    );

UPDATE knowledge_source
SET doc_family_id = COALESCE(NULLIF(LOWER(document_family), ''), 'legacy_default'),
    doc_version = COALESCE(NULLIF(source_version, ''), 'legacy'),
    effective_status = CASE
        WHEN publication_status = 'ARCHIVED' THEN 'SUPERSEDED'
        WHEN publication_status = 'PUBLISHED' THEN 'ACTIVE'
        ELSE 'DRAFT'
    END;

CREATE INDEX idx_knowledge_source_doc_family_status
    ON knowledge_source (doc_family_id, effective_status, doc_version);

CREATE INDEX idx_knowledge_source_cohorts_gin
    ON knowledge_source USING gin (applicable_cohorts);

-- 2. 切片表增量字段：支持前置硬过滤（年级/生效状态/文档族）、父子回溯与中文原生词法+三元组检索。
ALTER TABLE knowledge_chunk
    ADD COLUMN doc_family_id VARCHAR(128) NOT NULL DEFAULT 'legacy_default',
    ADD COLUMN doc_version VARCHAR(64) NOT NULL DEFAULT 'legacy',
    ADD COLUMN applicable_cohorts TEXT[] NOT NULL DEFAULT ARRAY['ALL']::TEXT[],
    ADD COLUMN effective_status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    ADD COLUMN clause_no VARCHAR(64),
    ADD COLUMN hierarchy_path TEXT,
    ADD COLUMN chunk_role VARCHAR(16) NOT NULL DEFAULT 'PARENT',
    ADD COLUMN parent_chunk_id UUID REFERENCES knowledge_chunk (id) ON DELETE RESTRICT,
    -- 由 Java 侧写入标准化条款号 + 教务术语 + CJK 二元词；避免依赖外部中文分词 C 扩展。
    ADD COLUMN lexical_tokens TEXT NOT NULL DEFAULT '',
    -- 显式指定 'simple'::regconfig 确保 PG16 判定表达式 IMMUTABLE，可用于 GENERATED ALWAYS STORED。
    ADD COLUMN lexical_tsv TSVECTOR GENERATED ALWAYS AS (
        to_tsvector(
            'simple'::regconfig,
            coalesce(clause_no, '') || ' ' || coalesce(section_title, '') || ' ' || coalesce(lexical_tokens, '')
        )
    ) STORED,
    ADD CONSTRAINT ck_knowledge_chunk_effective_status CHECK (
        effective_status IN ('ACTIVE', 'SUPERSEDED', 'DRAFT')
    ),
    ADD CONSTRAINT ck_knowledge_chunk_role CHECK (
        chunk_role IN ('PARENT', 'CHILD')
    ),
    -- 只有子切片允许挂载 parent_chunk_id，父条款自身禁止形成自环或二次嵌套。
    ADD CONSTRAINT ck_knowledge_chunk_parent_role CHECK (
        chunk_role <> 'PARENT' OR parent_chunk_id IS NULL
    );

UPDATE knowledge_chunk chunk
SET doc_family_id = source.doc_family_id,
    doc_version = source.doc_version,
    applicable_cohorts = source.applicable_cohorts,
    effective_status = source.effective_status
FROM knowledge_source source
WHERE chunk.source_id = source.id;

CREATE INDEX idx_knowledge_chunk_hard_filter
    ON knowledge_chunk (effective_status, doc_family_id, doc_version);

CREATE INDEX idx_knowledge_chunk_cohorts_gin
    ON knowledge_chunk USING gin (applicable_cohorts);

CREATE INDEX idx_knowledge_chunk_parent_id
    ON knowledge_chunk (parent_chunk_id)
    WHERE parent_chunk_id IS NOT NULL;

CREATE INDEX idx_knowledge_chunk_clause_no
    ON knowledge_chunk (clause_no)
    WHERE clause_no IS NOT NULL;

CREATE INDEX idx_knowledge_chunk_lexical_tsv_gin
    ON knowledge_chunk USING gin (lexical_tsv);

CREATE INDEX idx_knowledge_chunk_content_trgm_gin
    ON knowledge_chunk USING gin (content gin_trgm_ops);

-- 3. 索引条目表增量字段：冗余元数据支持单表前置硬过滤 + 定维 vector(1024) HNSW 索引。
-- 为什么新增可空 embedding_1024 而非改写既有 embedding vector 列：
-- 既有 V9 测试与离线基线使用 3 维 / 多维度无约束 vector；保留原列可避免破坏旧测试与回滚兼容窗口。
ALTER TABLE retrieval_index_entry
    ADD COLUMN doc_family_id VARCHAR(128) NOT NULL DEFAULT 'legacy_default',
    ADD COLUMN doc_version VARCHAR(64) NOT NULL DEFAULT 'legacy',
    ADD COLUMN applicable_cohorts TEXT[] NOT NULL DEFAULT ARRAY['ALL']::TEXT[],
    ADD COLUMN effective_status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    ADD COLUMN embedding_1024 vector(1024),
    ADD CONSTRAINT ck_retrieval_index_entry_effective_status CHECK (
        effective_status IN ('ACTIVE', 'SUPERSEDED', 'DRAFT')
    );

UPDATE retrieval_index_entry entry
SET doc_family_id = chunk.doc_family_id,
    doc_version = chunk.doc_version,
    applicable_cohorts = chunk.applicable_cohorts,
    effective_status = chunk.effective_status
FROM knowledge_chunk chunk
WHERE entry.chunk_id = chunk.id;

CREATE INDEX idx_retrieval_index_entry_filter
    ON retrieval_index_entry (profile_id, effective_status, doc_family_id, doc_version);

CREATE INDEX idx_retrieval_index_entry_cohorts_gin
    ON retrieval_index_entry USING gin (applicable_cohorts);

CREATE INDEX idx_retrieval_index_entry_embedding_1024_hnsw
    ON retrieval_index_entry USING hnsw (embedding_1024 vector_cosine_ops)
    WITH (m = 16, ef_construction = 64)
    WHERE embedding_1024 IS NOT NULL;
