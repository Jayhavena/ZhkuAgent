-- V6 的办理时间为必填。旧事实与旧通知不回填、不猜测年级；新范围通过已审核的片段关联到物理页。
ALTER TABLE knowledge_chunk ADD COLUMN notice_candidate_id UUID REFERENCES knowledge_candidate(id);
CREATE UNIQUE INDEX uq_notice_chunk_candidate ON knowledge_chunk(source_id, notice_candidate_id)
    WHERE notice_candidate_id IS NOT NULL;

CREATE TABLE official_notice_scoped_fact (
    notice_id UUID NOT NULL REFERENCES official_notice(id),
    chunk_id UUID NOT NULL REFERENCES knowledge_chunk(id),
    category VARCHAR(32) NOT NULL CHECK (category IN ('MAJOR_ELECTIVE','PUBLIC_ELECTIVE','COMMON')),
    fact_type VARCHAR(32) NOT NULL,
    starts_at TIMESTAMPTZ,
    ends_at TIMESTAMPTZ,
    official_entry_url TEXT,
    PRIMARY KEY (notice_id, chunk_id),
    CHECK (
        (fact_type IN ('COURSE_SELECTION','COURSE_WITHDRAWAL','COURSE_SUPPLEMENT','COURSE_CHANGE')
            AND starts_at IS NOT NULL AND ends_at IS NOT NULL AND starts_at < ends_at)
        OR (fact_type IN ('CREDIT_RULE','SUPPLEMENT_RULE','GENERAL_RULE')
            AND starts_at IS NULL AND ends_at IS NULL)
    )
);
