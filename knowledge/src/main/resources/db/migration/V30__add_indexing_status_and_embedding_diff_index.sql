-- 待索引资料保留内部可见状态，线上查询继续只读取 PUBLISHED。
ALTER TABLE knowledge_source
    DROP CONSTRAINT ck_knowledge_source_status,
    ADD CONSTRAINT ck_knowledge_source_status CHECK (
        publication_status IN ('DRAFT', 'REVIEWING', 'INDEXING', 'PUBLISHED', 'ARCHIVED')
    ),
    ADD COLUMN target_visibility_scope VARCHAR(24) NOT NULL DEFAULT 'INTERNAL_ONLY',
    ADD CONSTRAINT ck_knowledge_source_target_visibility CHECK (
        target_visibility_scope IN ('INTERNAL_ONLY', 'STUDENT_VISIBLE')
    ),
    ADD CONSTRAINT ck_knowledge_source_indexing_visibility CHECK (
        publication_status <> 'INDEXING'
        OR (visibility_scope = 'INTERNAL_ONLY' AND published_at IS NULL)
    );

UPDATE knowledge_source
SET target_visibility_scope = visibility_scope
WHERE publication_status = 'PUBLISHED' AND visibility_scope = 'STUDENT_VISIBLE';

CREATE INDEX idx_retrieval_index_entry_checksum
    ON retrieval_index_entry (content_checksum, profile_id);
