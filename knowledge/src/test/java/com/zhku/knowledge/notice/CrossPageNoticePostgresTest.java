package com.zhku.knowledge.notice;

import com.zhku.knowledge.governance.CandidateEditCommand;
import com.zhku.knowledge.governance.CandidateReviewService;
import com.zhku.knowledge.governance.CandidateReviewStatus;
import com.zhku.knowledge.governance.JdbcKnowledgeGovernanceRepository;
import com.zhku.knowledge.governance.KnowledgeCandidate;
import com.zhku.knowledge.governance.KnowledgeGovernancePublisher;
import com.zhku.knowledge.governance.KnowledgeSubmission;
import com.zhku.knowledge.governance.KnowledgeSubmissionStatus;
import com.zhku.knowledge.publication.ReviewedKnowledgePublisher;
import com.zhku.knowledge.retrieval.CourseNoticeIndex;
import com.zhku.knowledge.retrieval.EmbeddingClient;
import com.zhku.knowledge.retrieval.EmbeddingProfile;
import com.zhku.knowledge.retrieval.ProfileStatus;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.ruleagent.RuleAgentOnlineSupport;
import com.zhku.knowledge.testing.TestLayers;
import com.zhku.knowledge.ZhkuDatabaseTestConfig;
import com.zhku.knowledge.ZhkuFlywayTestSupport;
import com.zhku.knowledge.rulecheck.RuleCheckEvidenceSnapshot;
import com.zhku.knowledge.rulecheck.RuleCheckLocatedEvidence;
import com.zhku.knowledge.rulecheck.RuleCheckOriginalEvidenceService;
import com.zhku.knowledge.rulecheck.RuleCheckVerifiedExcerpt;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static com.zhku.knowledge.notice.NoticeScope.Category.COMMON;
import static com.zhku.knowledge.notice.NoticeScope.Category.MAJOR_ELECTIVE;
import static com.zhku.knowledge.notice.NoticeScope.Category.PUBLIC_ELECTIVE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 隔离 PostgreSQL + pgvector 下的跨页选课通知回归测试（归属 {@link TestLayers#TEMPDB} 分层）。
 *
 * <p>默认离线 CI 门禁排除 {@code tempdb}，不以 {@code Assumptions.skip} 触发 {@code REPORT_NOT_GREEN}；
 * 仅在 {@code -Ptest-tempdb} 且显式配置 {@code zhku.db.url} / {@code ZHKU_DB_PASSWORD} 时执行。</p>
 */
@Tag(TestLayers.TEMPDB)
class CrossPageNoticePostgresTest {

    private static final int DIM = 1024;
    private static final String PROFILE_ID = "b2-cross-page-stub";
    private static final String CHUNKING = "b2-v1";
    private static final List<String> ALL_COHORTS = List.of("2023", "2024", "2025", "2026");

    @Test
    void publishesVerifiesAndGuardsCrossPageEvidenceGroupOnRealPostgres() throws Exception {
        String url = ZhkuDatabaseTestConfig.databaseUrl();
        String user = System.getProperty("zhku.db.user", "zhkuagent");
        String password = ZhkuDatabaseTestConfig.databasePassword();

        ZhkuFlywayTestSupport.migrate(url, user, password);
        var ds = new DriverManagerDataSource(url, user, password);
        try (var c = ds.getConnection(); var s = c.createStatement();
             var rs = s.executeQuery("SELECT max(version::int) FROM flyway_schema_history WHERE success")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isGreaterThanOrEqualTo(37);
        }

        // 确保向量配置档存在且为 ACTIVE（纯确定性本地替身向量，不调外部 API）。
        try (var c = ds.getConnection(); var s = c.createStatement()) {
            s.execute("""
                    UPDATE embedding_profile SET status = 'RETIRED' WHERE status = 'ACTIVE' AND profile_id <> '%s'
                    """.formatted(PROFILE_ID));
            s.execute("""
                    INSERT INTO embedding_profile (profile_id, provider, model, dimensions, status, activated_at)
                    VALUES ('%s', 'local-stub', 'stub-1024', %d, 'ACTIVE', CURRENT_TIMESTAMP)
                    ON CONFLICT (profile_id) DO UPDATE SET status = 'ACTIVE', activated_at = CURRENT_TIMESTAMP
                    """.formatted(PROFILE_ID, DIM));
        }
        var profile = new EmbeddingProfile(PROFILE_ID, "local-stub", "stub-1024", DIM, ProfileStatus.ACTIVE);
        EmbeddingClient stubClient = new EmbeddingClient() {
            @Override
            public int dimensions() { return DIM; }
            @Override
            public float[] embed(String text) {
                float[] v = new float[DIM];
                v[0] = 1.0f;
                return v;
            }
        };

        var govRepo = new JdbcKnowledgeGovernanceRepository(ds);
        var review = new CandidateReviewService(govRepo, Clock.systemUTC());
        var noticeIndex = new CourseNoticeIndex(ds, profile, CHUNKING, stubClient);
        var govPublisher = new KnowledgeGovernancePublisher(govRepo, new ReviewedKnowledgePublisher(ds),
                Clock.systemUTC(), () -> noticeIndex);
        var noticeRepo = new JdbcNoticeRepository(ds);
        var noticePublisher = new NoticeGovernancePublisher(govRepo, govPublisher, noticeRepo, true);

        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Instant validFrom = now.minusSeconds(3600);
        Instant validTo = now.plusSeconds(86400 * 30L);
        String checksum = "a".repeat(64);
        String term = "2026-2027-2";

        // 1) 反例：跨页组绑定非相邻物理页（第 2 页与第 4 页）必须被拒绝。
        var nonAdjSub = createSubmission(govRepo, checksum, now, "【用户提供，未经独立官网核验】合成非相邻页测试");
        var nonAdjP2 = createAndApprove(govRepo, review, nonAdjSub.id(), 2, "合成前半句所有课程安", "第2页", now);
        var nonAdjP4 = createAndApprove(govRepo, review, nonAdjSub.id(), 4, "排以最终课表为准。", "第4页", now);
        var badGroup = UUID.randomUUID();
        var badCmd = new NoticePublicationCommand(
                new AcademicTerm(term), validFrom, validTo, null,
                List.of(
                        ruleFact(nonAdjP2.id(), COMMON, ALL_COHORTS, new NoticeScope.Continuation(badGroup, 1, 2)),
                        ruleFact(nonAdjP4.id(), COMMON, ALL_COHORTS, new NoticeScope.Continuation(badGroup, 2, 2))),
                new NoticeEvidenceOrigin(NoticeEvidenceChannel.USER_PROVIDED, null, "教务部", "用户提供，未经独立官网核验", checksum));
        assertThatThrownBy(() -> noticePublisher.publish(nonAdjSub.id(), badCmd))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("相邻物理页");

        // 2) 正例：同源相邻页（第 2 页与第 3 页，完全合成示例文本与日期）+ 同学期分年级/课型时段共存发布并回读。
        String validChecksum = "b".repeat(64);
        var sub = createSubmission(govRepo, validChecksum, now, "【用户提供，未经独立官网核验】合成跨页示例通知");
        var cSlot25 = createAndApprove(govRepo, review, sub.id(), 1, "2025级公选课正选时段合成示例", "PDF 第 1 页", now);
        var cMajor = createAndApprove(govRepo, review, sub.id(), 1, "专业选修课正选时段合成示例", "PDF 第 1 页", now);
        var cCredit25 = createAndApprove(govRepo, review, sub.id(), 2, "2025级公选学分规则合成示例", "PDF 第 2 页", now);
        var cP2 = createAndApprove(govRepo, review, sub.id(), 2,
                "9.合成测试第9条：模拟学生须在测试时段结束后核对示例清单，建议于2099年5月18日起登录合成测试系统打印示例终稿，全部安",
                "PDF 第 2 页，第9条（合成）", now);
        var cP3 = createAndApprove(govRepo, review, sub.id(), 3,
                "排以合成测试系统最终发布的示例清单为准。",
                "PDF 第 3 页，第9条（续，合成）", now);

        var groupId = UUID.randomUUID();
        var cmd = new NoticePublicationCommand(
                new AcademicTerm(term), validFrom, validTo, null,
                List.of(
                        new NoticeFact(NoticeFactType.COURSE_SELECTION, now.minusSeconds(1800), now.plusSeconds(1800),
                                null, true, true, new NoticeScope(cSlot25.id(), PUBLIC_ELECTIVE, List.of("2025"))),
                        new NoticeFact(NoticeFactType.COURSE_SELECTION, now.minusSeconds(1800), now.plusSeconds(1800),
                                null, true, true, new NoticeScope(cMajor.id(), MAJOR_ELECTIVE, ALL_COHORTS)),
                        ruleFact(cCredit25.id(), PUBLIC_ELECTIVE, List.of("2025"), null),
                        ruleFact(cP2.id(), COMMON, ALL_COHORTS, new NoticeScope.Continuation(groupId, 1, 2)),
                        ruleFact(cP3.id(), COMMON, ALL_COHORTS, new NoticeScope.Continuation(groupId, 2, 2))),
                new NoticeEvidenceOrigin(NoticeEvidenceChannel.USER_PROVIDED, null, "合成测试单位", "用户提供，未经独立官网核验", validChecksum));

        var published = noticePublisher.publish(sub.id(), cmd);
        assertThat(published.notice().facts()).hasSize(5);

        // 回读事实保留独立页码与跨页关联。
        var loaded = noticeRepo.listNotices().stream()
                .filter(n -> n.noticeId().equals(published.notice().noticeId()))
                .findFirst().orElseThrow();
        var loadedGroup = loaded.facts().stream()
                .filter(f -> f.scope().continuation() != null)
                .toList();
        assertThat(loadedGroup).hasSize(2);
        assertThat(loadedGroup.get(0).scope().continuation()).isEqualTo(new NoticeScope.Continuation(groupId, 1, 2));
        assertThat(loadedGroup.get(1).scope().continuation()).isEqualTo(new NoticeScope.Continuation(groupId, 2, 2));

        // 核对底层 chunk 仍保持独立物理页码（2 和 3）。
        UUID p2ChunkId;
        UUID p3ChunkId;
        String p2Checksum;
        UUID creditChunkId;
        try (var c = ds.getConnection(); var ps = c.prepareStatement("""
                SELECT id, page_number, content_checksum, notice_candidate_id FROM knowledge_chunk
                WHERE source_id = ? AND notice_candidate_id IN (?, ?, ?)
                ORDER BY page_number ASC, chunk_index ASC
                """)) {
            ps.setObject(1, published.sourceId());
            ps.setObject(2, cP2.id());
            ps.setObject(3, cP3.id());
            ps.setObject(4, cCredit25.id());
            UUID foundP2 = null;
            UUID foundP3 = null;
            String foundP2Hash = null;
            UUID foundCredit = null;
            try (var rs = ps.executeQuery()) {
                while (rs.next()) {
                    UUID cid = rs.getObject(4, UUID.class);
                    if (cid.equals(cP2.id())) {
                        foundP2 = rs.getObject(1, UUID.class);
                        assertThat(rs.getInt(2)).isEqualTo(2);
                        foundP2Hash = rs.getString(3).toLowerCase();
                    } else if (cid.equals(cP3.id())) {
                        foundP3 = rs.getObject(1, UUID.class);
                        assertThat(rs.getInt(2)).isEqualTo(3);
                    } else if (cid.equals(cCredit25.id())) {
                        foundCredit = rs.getObject(1, UUID.class);
                    }
                }
            }
            p2ChunkId = foundP2;
            p3ChunkId = foundP3;
            p2Checksum = foundP2Hash;
            creditChunkId = foundCredit;
        }

        // 2b) 直接数据库反例：V37 CHECK 必须拒绝含 SQL NULL 的半元与越界 count（2–8）。
        try (var c = ds.getConnection(); var s = c.createStatement()) {
            UUID badGroupId = UUID.randomUUID();
            for (String badSql : List.of(
                    "UPDATE official_notice_scoped_fact SET evidence_group_id = '%s', evidence_part_index = NULL, evidence_part_count = 2 WHERE chunk_id = '%s'".formatted(badGroupId, creditChunkId),
                    "UPDATE official_notice_scoped_fact SET evidence_group_id = '%s', evidence_part_index = 1, evidence_part_count = NULL WHERE chunk_id = '%s'".formatted(badGroupId, creditChunkId),
                    "UPDATE official_notice_scoped_fact SET evidence_group_id = '%s', evidence_part_index = NULL, evidence_part_count = NULL WHERE chunk_id = '%s'".formatted(badGroupId, creditChunkId),
                    "UPDATE official_notice_scoped_fact SET evidence_group_id = '%s', evidence_part_index = 1, evidence_part_count = 9 WHERE chunk_id = '%s'".formatted(badGroupId, creditChunkId),
                    "UPDATE official_notice_scoped_fact SET evidence_group_id = NULL, evidence_part_index = 1, evidence_part_count = 2 WHERE chunk_id = '%s'".formatted(creditChunkId))) {
                assertThatThrownBy(() -> s.executeUpdate(badSql))
                        .isInstanceOf(SQLException.class)
                        .hasMessageContaining("ck_notice_scoped_fact_evidence_group");
            }
        }

        // 3) 查询期完整性守卫：仅命中第 2 页时自动补齐相邻第 3 页；顺序固定为 [第2页, 第3页]，且返回分组映射。
        var guard = RuleAgentOnlineSupport.jdbcNoticeEvidenceGroupPort(ds);
        var revalidator = RuleAgentOnlineSupport.jdbcEvidenceRevalidator(ds);
        RulePassage onlyP2 = new RulePassage(
                p2ChunkId, p2ChunkId, published.sourceId(), sub.title(),
                "course_notice:" + term + ":COMMON:GENERAL_RULE", "test-v1", ALL_COHORTS,
                null, null, "PDF 第 2 页，第9条（合成）", 2, cP2.editedText(), cP2.editedText(), p2Checksum,
                0.95, null, null, null);
        var expanded = guard.requireCompleteGroups(List.of(onlyP2));
        assertThat(expanded).hasSize(2);
        assertThat(expanded.get(0).chunkId()).isEqualTo(p2ChunkId);
        assertThat(expanded.get(0).pageNumber()).isEqualTo(2);
        assertThat(expanded.get(1).chunkId()).isEqualTo(p3ChunkId);
        assertThat(expanded.get(1).pageNumber()).isEqualTo(3);
        assertThat(guard.groupIds(expanded))
                .containsEntry(p2ChunkId, groupId)
                .containsEntry(p3ChunkId, groupId);
        var p2Evidence = new com.zhku.knowledge.ruleagent.RuleAgentContract.Evidence(
                "e1", published.sourceId(), p2ChunkId, "test-v1", p2Checksum, 0, cP2.editedText().length(),
                cP2.editedText(), UUID.randomUUID());
        assertThat(revalidator.test(p2Evidence)).isTrue();

        // 3b) 原文定位独立返回物理第 2 页与第 3 页；任一兄弟失效后拒绝回读孤立半句。
        String p3Checksum;
        try (var c = ds.getConnection(); var ps = c.prepareStatement(
                "SELECT content_checksum FROM knowledge_chunk WHERE id = ?")) {
            ps.setObject(1, p3ChunkId);
            try (var rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                p3Checksum = rs.getString(1).toLowerCase();
            }
        }
        RuleCheckOriginalEvidenceService.Reader pgNoticeReader = (srcId, chkId) -> {
            try (var c = ds.getConnection(); var ps = c.prepareStatement("""
                    SELECT chunk.content, chunk.content_checksum, chunk.page_number, chunk.source_locator,
                           chunk.section_title, source.title
                    FROM knowledge_chunk chunk
                    JOIN knowledge_source source ON source.id = chunk.source_id
                    WHERE chunk.source_id = ? AND chunk.id = ?
                      AND chunk.effective_status = 'ACTIVE'
                      AND source.effective_status = 'ACTIVE'
                      AND %s
                    """.formatted(RuleAgentOnlineSupport.COMPLETE_NOTICE_GROUP_SQL))) {
                ps.setObject(1, srcId);
                ps.setObject(2, chkId);
                try (var rs = ps.executeQuery()) {
                    if (!rs.next()) return Optional.empty();
                    String content = rs.getString(1);
                    var snap = new RuleCheckEvidenceSnapshot("cit", srcId, chkId, "test-v1",
                            rs.getString(2).toLowerCase(), content, true);
                    return Optional.of(new RuleCheckLocatedEvidence(snap, rs.getString(6), null,
                            rs.getString(4), rs.getInt(3), rs.getString(5)));
                }
            } catch (SQLException ex) {
                throw new IllegalStateException(ex);
            }
        };
        var locatorService = new RuleCheckOriginalEvidenceService(pgNoticeReader, "default-v1", Set.of(), pgNoticeReader);
        var locP2 = locatorService.locate(new RuleCheckVerifiedExcerpt("c1", published.sourceId(), p2ChunkId,
                "test-v1", p2Checksum, 0, cP2.editedText().length(), cP2.editedText()));
        var locP3 = locatorService.locate(new RuleCheckVerifiedExcerpt("c2", published.sourceId(), p3ChunkId,
                "test-v1", p3Checksum, 0, cP3.editedText().length(), cP3.editedText()));
        assertThat(locP2.code()).isEqualTo(RuleCheckOriginalEvidenceService.Code.FOUND);
        assertThat(locP2.original().recordedPageNumber()).isEqualTo(2);
        assertThat(locP3.code()).isEqualTo(RuleCheckOriginalEvidenceService.Code.FOUND);
        assertThat(locP3.original().recordedPageNumber()).isEqualTo(3);

        // 4) 查询期反例 A：第 3 页失效后，仅存的第 2 页必须整组丢弃且已存结果复核、原文定位均拒绝。
        try (var c = ds.getConnection(); var ps = c.prepareStatement(
                "UPDATE knowledge_chunk SET effective_status = 'SUPERSEDED' WHERE id = ?")) {
            ps.setObject(1, p3ChunkId);
            ps.executeUpdate();
        }
        assertThat(guard.requireCompleteGroups(List.of(onlyP2))).isEmpty();
        assertThat(revalidator.test(p2Evidence)).isFalse();
        assertThat(locatorService.locate(new RuleCheckVerifiedExcerpt("c1", published.sourceId(), p2ChunkId,
                "test-v1", p2Checksum, 0, cP2.editedText().length(), cP2.editedText())).code())
                .isEqualTo(RuleCheckOriginalEvidenceService.Code.UNAVAILABLE);

        // 恢复第 3 页，测试反例 B：通知过期后必须整组丢弃且复核返回 false。
        try (var c = ds.getConnection(); var s = c.createStatement()) {
            s.executeUpdate("UPDATE knowledge_chunk SET effective_status = 'ACTIVE' WHERE id = '" + p3ChunkId + "'");
            s.executeUpdate("UPDATE official_notice SET valid_to = CURRENT_TIMESTAMP - INTERVAL '1 hour' WHERE id = '"
                    + published.notice().noticeId() + "'");
        }
        assertThat(guard.requireCompleteGroups(List.of(onlyP2))).isEmpty();
        assertThat(revalidator.test(p2Evidence)).isFalse();

        // 恢复有效期，测试反例 C：关闭学生可见性（模拟撤回）后必须整组丢弃且复核返回 false。
        try (var c = ds.getConnection(); var s = c.createStatement()) {
            s.executeUpdate("UPDATE official_notice SET valid_to = CURRENT_TIMESTAMP + INTERVAL '30 days' WHERE id = '"
                    + published.notice().noticeId() + "'");
            s.executeUpdate("UPDATE knowledge_source SET visibility_scope = 'INTERNAL_ONLY' WHERE id = '"
                    + published.sourceId() + "'");
        }
        assertThat(guard.requireCompleteGroups(List.of(onlyP2))).isEmpty();
        assertThat(revalidator.test(p2Evidence)).isFalse();
    }

    private static NoticeFact ruleFact(UUID candidateId, NoticeScope.Category category, List<String> cohorts,
                                       NoticeScope.Continuation cont) {
        return new NoticeFact(category == PUBLIC_ELECTIVE ? NoticeFactType.CREDIT_RULE : NoticeFactType.GENERAL_RULE,
                null, null, null, false, false, new NoticeScope(candidateId, category, cohorts, cont));
    }

    private static KnowledgeSubmission createSubmission(JdbcKnowledgeGovernanceRepository repo, String checksum,
                                                        Instant now, String title) {
        var sub = new KnowledgeSubmission(
                UUID.randomUUID(), "OFFICIAL_NOTICE", "COURSE_SELECTION_NOTICES",
                title, "test-v1", "合成隔离测试来源", null,
                String.join("、", ALL_COHORTS) + "级本科生",
                null, false, null, false,
                "synthetic-" + UUID.randomUUID() + ".pdf", "synthetic.pdf", checksum.toUpperCase(),
                KnowledgeSubmissionStatus.EXTRACTED, "仅供本机隔离验收。", now, now);
        repo.createSubmission(sub);
        return sub;
    }

    private static KnowledgeCandidate createAndApprove(JdbcKnowledgeGovernanceRepository repo,
                                                       CandidateReviewService review, UUID submissionId,
                                                       int page, String text, String locator, Instant now) {
        var candidate = new KnowledgeCandidate(
                UUID.randomUUID(), submissionId, page, page, text, text,
                "合成片段-p" + page, locator, CandidateReviewStatus.PENDING_REVIEW, null, null, now, now);
        repo.saveCandidates(submissionId, List.of(candidate));
        review.update(candidate.id(), new CandidateEditCommand(page, page, text, "合成片段-p" + page, locator));
        return review.approve(candidate.id(), "合成审核通过");
    }
}
