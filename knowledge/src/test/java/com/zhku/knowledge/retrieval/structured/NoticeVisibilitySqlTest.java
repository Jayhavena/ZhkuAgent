package com.zhku.knowledge.retrieval.structured;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 在同一事务固定 CURRENT_TIMESTAMP，验证正式查询复用的可见性谓词。 */
class NoticeVisibilitySqlTest {
    @Test
    void onlyCurrentAuthorizedCourseNoticeAndHandbookAreVisible() throws SQLException {
        try (Connection c = DriverManager.getConnection("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL");
             var s = c.createStatement()) {
            c.setAutoCommit(false);
            s.execute("""
                    CREATE TABLE knowledge_source(
                        id INT PRIMARY KEY, document_family VARCHAR DEFAULT 'OFFICIAL_NOTICE',
                        knowledge_scope VARCHAR DEFAULT 'COURSE_SELECTION_NOTICES',
                        publication_status VARCHAR DEFAULT 'PUBLISHED', visibility_scope VARCHAR DEFAULT 'STUDENT_VISIBLE',
                        sharing_rights_confirmed BOOLEAN DEFAULT TRUE, published_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP);
                    CREATE TABLE official_notice(
                        source_id INT, notice_type VARCHAR DEFAULT 'COURSE_SELECTION',
                        lifecycle_status VARCHAR DEFAULT 'PUBLISHED', student_visible BOOLEAN DEFAULT TRUE,
                        sharing_rights_confirmed BOOLEAN DEFAULT TRUE, valid_from TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                        valid_to TIMESTAMP DEFAULT CURRENT_TIMESTAMP + INTERVAL '1' DAY);
                    INSERT INTO knowledge_source(id) VALUES (1),(2),(3),(4),(5),(6),(7),(8),(9),(10),(11),(12);
                    UPDATE knowledge_source SET document_family='STUDENT_HANDBOOK', knowledge_scope='HANDBOOK' WHERE id=1;
                    INSERT INTO official_notice(source_id) SELECT id FROM knowledge_source WHERE id BETWEEN 2 AND 11;
                    UPDATE official_notice SET valid_from=CURRENT_TIMESTAMP - INTERVAL '1' DAY,
                        valid_to=CURRENT_TIMESTAMP WHERE source_id=3;
                    UPDATE official_notice SET valid_from=CURRENT_TIMESTAMP + INTERVAL '1' HOUR WHERE source_id=4;
                    UPDATE official_notice SET lifecycle_status='SUPERSEDED' WHERE source_id=5;
                    UPDATE official_notice SET student_visible=FALSE WHERE source_id=6;
                    UPDATE official_notice SET sharing_rights_confirmed=FALSE WHERE source_id=7;
                    UPDATE knowledge_source SET publication_status='INDEXING' WHERE id=8;
                    UPDATE knowledge_source SET visibility_scope='INTERNAL_ONLY' WHERE id=9;
                    UPDATE knowledge_source SET sharing_rights_confirmed=FALSE WHERE id=10;
                    UPDATE knowledge_source SET published_at=CURRENT_TIMESTAMP + INTERVAL '1' HOUR WHERE id=11
                    """);
            try (var rows = s.executeQuery("SELECT source.id FROM knowledge_source source WHERE "
                    + PgHybridRuleRetriever.STUDENT_SOURCE_VISIBLE + " ORDER BY source.id")) {
                var visible = new java.util.ArrayList<Integer>();
                while (rows.next()) visible.add(rows.getInt(1));
                assertThat(visible).containsExactly(1, 2);
            }
        }
    }
}
