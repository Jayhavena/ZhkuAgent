-- 账号与任务可以分库。两套身份迁移都只关联本库账号。
CREATE TABLE student_memory (
    user_id UUID PRIMARY KEY REFERENCES preview_identity(user_id) ON DELETE CASCADE,
    cohort VARCHAR(4) CHECK (cohort ~ '^20[1-3][0-9]$'),
    education_level VARCHAR(16) CHECK (education_level IN ('UNDERGRADUATE','UPGRADE','GRADUATE')),
    detail VARCHAR(8) NOT NULL CHECK (detail IN ('BRIEF','DETAILED')),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
