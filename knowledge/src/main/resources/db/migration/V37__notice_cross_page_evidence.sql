-- 跨页同一条款保留为独立单页片段并显式关联，不合并页码、不放宽逐字引用校验。
-- 显式判空避免 SQL 三值逻辑将 (group_id 非空, index/count 含 NULL) 放行为 UNKNOWN。
ALTER TABLE official_notice_scoped_fact
    ADD COLUMN evidence_group_id UUID,
    ADD COLUMN evidence_part_index INT,
    ADD COLUMN evidence_part_count INT,
    ADD CONSTRAINT ck_notice_scoped_fact_evidence_group CHECK (
        (evidence_group_id IS NULL
            AND evidence_part_index IS NULL
            AND evidence_part_count IS NULL)
        OR (evidence_group_id IS NOT NULL
            AND evidence_part_index IS NOT NULL
            AND evidence_part_count IS NOT NULL
            AND evidence_part_count BETWEEN 2 AND 8
            AND evidence_part_index BETWEEN 1 AND evidence_part_count)
    );

CREATE UNIQUE INDEX uq_notice_scoped_fact_group_part
    ON official_notice_scoped_fact(notice_id, evidence_group_id, evidence_part_index)
    WHERE evidence_group_id IS NOT NULL;
