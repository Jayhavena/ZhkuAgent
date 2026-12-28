package com.zhku.knowledge.publication;

/** 学生召回、证据复核及原文回读共用。SQL 中来源表别名须为 source。 */
public final class StudentSourceVisibility {
    private StudentSourceVisibility() { }

    public static final String SQL = """
            source.publication_status = 'PUBLISHED'
            AND source.visibility_scope = 'STUDENT_VISIBLE'
            AND source.sharing_rights_confirmed = TRUE
            AND (
                source.document_family <> 'OFFICIAL_NOTICE'
                OR source.knowledge_scope <> 'COURSE_SELECTION_NOTICES'
                OR (
                    source.published_at <= CURRENT_TIMESTAMP
                    AND EXISTS (
                        SELECT 1 FROM official_notice n
                        WHERE n.source_id = source.id
                          AND n.notice_type = 'COURSE_SELECTION'
                          AND n.lifecycle_status = 'PUBLISHED'
                          AND n.student_visible = TRUE
                          AND n.sharing_rights_confirmed = TRUE
                          AND n.valid_from <= CURRENT_TIMESTAMP
                          AND CURRENT_TIMESTAMP < n.valid_to
                    )
                )
            )
            """;
}
