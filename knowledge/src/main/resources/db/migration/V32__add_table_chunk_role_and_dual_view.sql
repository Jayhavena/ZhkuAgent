-- 表格独立召回，避免父条款回溯替换表格原文，导致引用坐标失配。
ALTER TABLE knowledge_chunk
    DROP CONSTRAINT ck_knowledge_chunk_role,
    DROP CONSTRAINT ck_knowledge_chunk_parent_role,
    ADD CONSTRAINT ck_knowledge_chunk_role CHECK (chunk_role IN ('PARENT', 'CHILD', 'TABLE')),
    ADD CONSTRAINT ck_knowledge_chunk_parent_role CHECK (chunk_role = 'CHILD' OR parent_chunk_id IS NULL),
    ADD COLUMN retrieval_text TEXT,
    ADD COLUMN generation_content TEXT,
    ADD CONSTRAINT ck_knowledge_chunk_generation_matches_content CHECK (
        generation_content IS NULL OR generation_content = content
    );

ALTER TABLE retrieval_index_entry
    ADD COLUMN retrieval_text_sha256 CHAR(64);

CREATE INDEX idx_knowledge_chunk_retrieval_text_trgm_gin
    ON knowledge_chunk USING gin (retrieval_text gin_trgm_ops)
    WHERE retrieval_text IS NOT NULL;
