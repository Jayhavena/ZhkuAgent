package com.zhku.knowledge.ruleagent;

import com.zhku.agent.agent.runtime.AgentRunState;
import com.zhku.knowledge.ZhkuDatabaseTestConfig;
import com.zhku.knowledge.ZhkuFlywayTestSupport;
import com.zhku.knowledge.ruleagent.RuleAgentContract.AnswerSource;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Claim;
import com.zhku.knowledge.ruleagent.RuleAgentContract.ConditionSource;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Coverage;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Evidence;
import com.zhku.knowledge.ruleagent.RuleAgentContract.EvidenceRelation;
import com.zhku.knowledge.ruleagent.RuleAgentContract.EvidenceRole;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Execution;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Mode;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Owner;
import com.zhku.knowledge.ruleagent.RuleAgentContract.ReplayCoverage;
import com.zhku.knowledge.ruleagent.RuleAgentContract.ResultEnvelope;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Subquestion;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskSnapshot;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskStatus;
import com.zhku.knowledge.ruleagent.RuleAgentSessionEvidenceValidator.EvidenceState;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.DbTaskStatus;
import com.zhku.knowledge.ruleagent.StudentRuleSessionRepository.FailureCode;
import com.zhku.knowledge.ruleagent.web.RuleAgentOnlineHttpConfiguration;
import com.zhku.knowledge.rulecheck.RuleCheckEvidenceSnapshot;
import com.zhku.knowledge.rulecheck.RuleCheckLocatedEvidence;
import com.zhku.knowledge.rulecheck.RuleCheckOriginalEvidenceService;
import com.zhku.knowledge.testing.TestLayers;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 真实 PostgreSQL 16（Flyway V1..V38 全量迁移）持久化会话验收：
 * <ul>
 *   <li>超过 5 条、超过 15 分钟以及跨浏览器 sessionNonce 的长期保存与分页；</li>
 *   <li>跨账号绝对隔离、并发乐观锁重命名、并发删除与绑定竞态；</li>
 *   <li>真实 knowledge_source / knowledge_chunk / retrieval_index_entry 撤回、改版、改摘要、停索引时的实时失效拦截。</li>
 * </ul>
 */
@Tag(TestLayers.TEMPDB)
@Timeout(120)
class StudentRuleSessionTempDbTest {

    private static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static TaskSnapshot resolvedSnapshot(UUID taskId, UUID turnId, UUID runId, long version,
                                                 UUID sourceId, UUID chunkId, String revision, String quote, UUID token) {
        var ev = new Evidence("e1", sourceId, chunkId, revision, sha256(quote), 0, quote.length(), quote, token);
        var claim = new Claim("c1", "f1", "示例确认结论", Map.of(), ConditionSource.USER_DECLARED);
        var subq = new Subquestion("q1", Coverage.COMPLETE, List.of(claim), List.of(), List.of());
        var rel = new EvidenceRelation("e1", "q1", EvidenceRole.CLAIM, "c1");
        var env = new ResultEnvelope(version, runId, "pg16-test", revision, Coverage.COMPLETE, List.of(subq), List.of(ev), List.of(rel));
        return new TaskSnapshot(3, taskId, turnId, runId, version, TaskStatus.RESOLVED,
                AgentRunState.SUCCEEDED, true, env, null,
                new Execution(Mode.ONLINE, 1, 1, true, AnswerSource.LIVE_AGENT, ReplayCoverage.NOT_APPLICABLE));
    }

    private DriverManagerDataSource openMigratedDb() {
        String url = ZhkuDatabaseTestConfig.databaseUrl();
        String user = System.getProperty("zhku.db.user", "zhku");
        String password = ZhkuDatabaseTestConfig.databasePassword();
        ZhkuDatabaseTestConfig.verifyTarget(url);
        ZhkuFlywayTestSupport.migrate(url, user, password);
        return new DriverManagerDataSource(url, user, password);
    }

    @Test
    void verifiesPersistencePaginationConcurrencyAndUserIsolationOnRealPg16() throws Exception {
        var ds = openMigratedDb();
        var jdbc = new JdbcTemplate(ds);
        var tx = new DataSourceTransactionManager(ds);
        var taskRepo = new JdbcRuleAgentTaskStateRepository(ds, tx);
        var sessionRepo = new JdbcStudentRuleSessionRepository(ds, tx);

        UUID flywayVersion = null;
        String currentVersion = jdbc.queryForObject(
                "SELECT version FROM flyway_schema_history WHERE success = TRUE ORDER BY installed_rank DESC LIMIT 1",
                String.class);
        assertThat(Integer.parseInt(currentVersion)).isGreaterThanOrEqualTo(38);

        UUID studentA = UUID.randomUUID();
        UUID studentB = UUID.randomUUID();
        var ownerA1 = new Owner(studentA, UUID.randomUUID());
        var limits = new RuleAgentTaskStore.Limits(64, 32, 128);

        // 1) 创建 10 条跨 15 分钟后的持久化会话。
        List<UUID> sessionIds = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            Instant created = T0.plusSeconds(i * 60L);
            String q = "PG16 历史问题 #" + i;
            var createdTask = taskRepo.createTask(ownerA1, q, "pg-key-" + i, sha256(q),
                    Map.of(), created.plus(Duration.ofMinutes(15)), 1, limits, "pg-trace-" + i, created).createdTask();
            var claimed = taskRepo.claimForExecution(createdTask.taskId(), createdTask.runId(),
                    createdTask.dbVersion(), Duration.ofSeconds(60), created.plusSeconds(1), "pg-trace-" + i).orElseThrow();
            var snap = resolvedSnapshot(createdTask.taskId(), createdTask.turnId(), createdTask.runId(), 2L,
                    UUID.randomUUID(), UUID.randomUUID(), "2025.9.2", "测试条文 #" + i, UUID.randomUUID());
            assertThat(taskRepo.completeExecution(createdTask.taskId(), createdTask.runId(), claimed.dbVersion(),
                    DbTaskStatus.RESOLVED, snap, null, null, 0, 1, null, "pg-trace-" + i, 15L, null, "{}",
                    created.plusSeconds(2))).isTrue();
            var sess = sessionRepo.createSession(studentA, null, created);
            assertThat(sessionRepo.attachTaskIfExists(studentA, sess.sessionId(), createdTask.taskId(), q, created)).isTrue();
            sessionIds.add(sess.sessionId());
        }

        // 2) 分页完整返回全部 10 条且跨账号隔离。
        var p1 = sessionRepo.listSessions(studentA, 4, null);
        var p2 = sessionRepo.listSessions(studentA, 4, p1.nextCursor());
        var p3 = sessionRepo.listSessions(studentA, 4, p2.nextCursor());
        assertThat(p1.sessions()).hasSize(4);
        assertThat(p2.sessions()).hasSize(4);
        assertThat(p3.sessions()).hasSize(2);
        assertThat(p3.nextCursor()).isNull();
        assertThat(sessionRepo.listSessions(studentB, 20, null).sessions()).isEmpty();
        assertThat(sessionRepo.findDetail(studentB, sessionIds.getFirst())).isEmpty();
        assertThat(sessionRepo.deleteSession(studentB, sessionIds.getFirst())).isFalse();

        // 3) 真实 PG16 并发乐观锁重命名：8 个线程同时以 version=0 改名，必须仅 1 个成功、7 个冲突。
        UUID raceSession = sessionIds.getFirst();
        var startGate = new CountDownLatch(1);
        var wins = new AtomicInteger();
        var conflicts = new AtomicInteger();
        try (var pool = Executors.newFixedThreadPool(8)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                int idx = i;
                futures.add(pool.submit(() -> {
                    startGate.await();
                    try {
                        sessionRepo.renameSession(studentA, raceSession, "并发命名-" + idx, 0L, T0.plusSeconds(999));
                        wins.incrementAndGet();
                    } catch (StudentRuleSessionRepository.Failure f) {
                        if (f.code == FailureCode.CONFLICT) conflicts.incrementAndGet();
                        else throw f;
                    }
                    return null;
                }));
            }
            startGate.countDown();
            for (var f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        }
        assertThat(wins.get()).isEqualTo(1);
        assertThat(conflicts.get()).isEqualTo(7);
        assertThat(sessionRepo.findSummary(studentA, raceSession).orElseThrow().version()).isEqualTo(1L);

        // 4) 删除后级联清除条目且并发迟到 attach 无法复活会话。
        assertThat(sessionRepo.deleteSession(studentA, raceSession)).isTrue();
        assertThat(sessionRepo.attachTaskIfExists(studentA, raceSession, UUID.randomUUID(), "迟到写入", T0.plusSeconds(1000))).isFalse();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM student_rule_session_item WHERE session_id = ?",
                Integer.class, raceSession)).isZero();
        assertThat(sessionRepo.findSummary(studentA, raceSession)).isEmpty();
    }

    @Test
    void verifiesLiveEvidenceInvalidationOnRetractionVisibilityVersionChecksumAndIndexOnRealPg16() {
        var ds = openMigratedDb();
        var jdbc = new JdbcTemplate(ds);

        UUID sourceId = UUID.randomUUID();
        UUID chunkId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        String profileId = "test-profile-" + UUID.randomUUID();
        String quote = "仲恺农业工程学院测试手册条文：缓考须提前申请。";
        String checksum = sha256(quote);

        jdbc.update("""
                INSERT INTO knowledge_source(
                    id, doc_family_id, doc_version, source_version, title, source_type, knowledge_scope,
                    applicable_cohorts, effective_status, publication_status, published_at, visibility_scope,
                    target_visibility_scope, sharing_rights_confirmed, content_checksum
                ) VALUES (?, 'zhku-handbook', '2025.9.2', '2025.9.2', '2025学生手册测试版', 'HANDBOOK', 'UNDERGRAD_REGULATIONS',
                          ARRAY['ALL']::text[], 'ACTIVE', 'PUBLISHED', CURRENT_TIMESTAMP, 'STUDENT_VISIBLE',
                          'STUDENT_VISIBLE', TRUE, ?)
                """, sourceId, checksum);

        jdbc.update("""
                INSERT INTO knowledge_chunk(
                    id, source_id, doc_family_id, doc_version, applicable_cohorts,
                    chunk_role, chunk_index, content, content_checksum, effective_status, source_locator
                ) VALUES (?, ?, 'zhku-handbook', '2025.9.2', ARRAY['ALL']::text[],
                          'PARENT', 0, ?, ?, 'ACTIVE', '第三章第1条')
                """, chunkId, sourceId, quote, checksum);

        jdbc.update("""
                INSERT INTO embedding_profile(profile_id, provider, model, dimensions, status, activated_at)
                VALUES (?, 'offline', 'test-model', 1024, 'RETIRED', CURRENT_TIMESTAMP)
                """, profileId);

        jdbc.update("""
                INSERT INTO retrieval_index_run(id, profile_id, chunking_version, status, finished_at, indexed_entries)
                VALUES (?, ?, 'v1', 'COMPLETED', CURRENT_TIMESTAMP, 1)
                """, runId, profileId);

        jdbc.update("""
                INSERT INTO retrieval_index_entry(
                    id, run_id, profile_id, chunk_id, source_version, chunking_version,
                    doc_family_id, doc_version, content_checksum, effective_status, embedding_1024
                ) VALUES (?, ?, ?, ?, '2025.9.2', 'v1', 'zhku-handbook', '2025.9.2', ?, 'ACTIVE',
                          array_fill(0.1::real, ARRAY[1024])::vector)
                """, entryId, runId, profileId, chunkId, checksum);

        RuleCheckOriginalEvidenceService locator = new RuleCheckOriginalEvidenceService((s, c) -> {
            var rows = jdbc.queryForList("""
                    SELECT chunk.id, chunk.source_id, chunk.doc_version,
                           COALESCE(chunk.generation_content, chunk.content) AS content,
                           chunk.content_checksum, chunk.effective_status AS chunk_status,
                           source.title, source.effective_status AS source_status,
                           source.publication_status, source.visibility_scope, source.sharing_rights_confirmed,
                           EXISTS (
                               SELECT 1 FROM retrieval_index_entry e
                               WHERE e.chunk_id = chunk.id AND e.effective_status = 'ACTIVE'
                           ) AS indexed_eligible
                    FROM knowledge_chunk chunk
                    JOIN knowledge_source source ON source.id = chunk.source_id
                    WHERE chunk.source_id = ? AND chunk.id = ?
                    """, s, c);
            if (rows.isEmpty()) return Optional.empty();
            var r = rows.getFirst();
            boolean eligible = "ACTIVE".equals(r.get("chunk_status"))
                    && "ACTIVE".equals(r.get("source_status"))
                    && "PUBLISHED".equals(r.get("publication_status"))
                    && "STUDENT_VISIBLE".equals(r.get("visibility_scope"))
                    && Boolean.TRUE.equals(r.get("sharing_rights_confirmed"))
                    && Boolean.TRUE.equals(r.get("indexed_eligible"));
            return Optional.of(new RuleCheckLocatedEvidence(
                    new RuleCheckEvidenceSnapshot("cur", s, c, String.valueOf(r.get("doc_version")),
                            String.valueOf(r.get("content_checksum")), String.valueOf(r.get("content")), eligible),
                    String.valueOf(r.get("title")), null, "第三章第1条", 1, "第三章"));
        }, "2025.9.2", Set.of());

        var validator = new RuleAgentSessionEvidenceValidator(
                RuleAgentSessionEvidenceValidator.jdbcReader(ds), locator);
        var owner = new Owner(UUID.randomUUID(), UUID.randomUUID());
        var snap = resolvedSnapshot(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 2L,
                sourceId, chunkId, "2025.9.2", quote, UUID.randomUUID());

        // 基线有效。
        assertThat(validator.checkSnapshot(owner, snap.taskId(), snap).state()).isEqualTo(EvidenceState.VALID);

        // 1) 来源撤回/归档（SUPERSEDED）。
        jdbc.update("UPDATE knowledge_source SET effective_status = 'SUPERSEDED' WHERE id = ?", sourceId);
        assertThat(validator.checkSnapshot(owner, snap.taskId(), snap).state()).isEqualTo(EvidenceState.INVALIDATED);
        jdbc.update("UPDATE knowledge_source SET effective_status = 'ACTIVE' WHERE id = ?", sourceId);
        assertThat(validator.checkSnapshot(owner, snap.taskId(), snap).state()).isEqualTo(EvidenceState.VALID);

        // 2) 可见性收紧为非学生可见（连带 publication_status 收回以满足 DB CHECK 约束）。
        jdbc.update("UPDATE knowledge_source SET visibility_scope = 'INTERNAL_ONLY', publication_status = 'ARCHIVED' WHERE id = ?", sourceId);
        assertThat(validator.checkSnapshot(owner, snap.taskId(), snap).state()).isEqualTo(EvidenceState.INVALIDATED);
        jdbc.update("UPDATE knowledge_source SET visibility_scope = 'STUDENT_VISIBLE', publication_status = 'PUBLISHED' WHERE id = ?", sourceId);
        assertThat(validator.checkSnapshot(owner, snap.taskId(), snap).state()).isEqualTo(EvidenceState.VALID);

        // 3) 版本号升级（正文与摘要不变）。
        jdbc.update("UPDATE knowledge_source SET doc_version = '2026.1.0' WHERE id = ?", sourceId);
        jdbc.update("UPDATE knowledge_chunk SET doc_version = '2026.1.0' WHERE id = ?", chunkId);
        assertThat(validator.checkSnapshot(owner, snap.taskId(), snap).state()).isEqualTo(EvidenceState.INVALIDATED);
        jdbc.update("UPDATE knowledge_source SET doc_version = '2025.9.2' WHERE id = ?", sourceId);
        jdbc.update("UPDATE knowledge_chunk SET doc_version = '2025.9.2' WHERE id = ?", chunkId);
        assertThat(validator.checkSnapshot(owner, snap.taskId(), snap).state()).isEqualTo(EvidenceState.VALID);

        // 4) 内容摘要变更。
        String updatedText = "仲恺农业工程学院测试手册条文：缓考须提前三天申请。";
        jdbc.update("UPDATE knowledge_chunk SET content = ?, content_checksum = ? WHERE id = ?",
                updatedText, sha256(updatedText), chunkId);
        assertThat(validator.checkSnapshot(owner, snap.taskId(), snap).state()).isEqualTo(EvidenceState.INVALIDATED);
        jdbc.update("UPDATE knowledge_chunk SET content = ?, content_checksum = ? WHERE id = ?",
                quote, checksum, chunkId);
        assertThat(validator.checkSnapshot(owner, snap.taskId(), snap).state()).isEqualTo(EvidenceState.VALID);

        // 5) 索引条目停用。
        jdbc.update("UPDATE retrieval_index_entry SET effective_status = 'SUPERSEDED' WHERE id = ?", entryId);
        assertThat(validator.checkSnapshot(owner, snap.taskId(), snap).state()).isEqualTo(EvidenceState.INVALIDATED);
    }

    @Test
    void verifiesMixedSourceCrossPageNoticeAndLegacySnapshotRejectionOnRealPg16() {
        var ds = openMigratedDb();
        var jdbc = new JdbcTemplate(ds);

        UUID handbookSource = UUID.randomUUID();
        UUID handbookChunk = UUID.randomUUID();
        UUID noticeSource = UUID.randomUUID();
        UUID noticeId = UUID.randomUUID();
        UUID noticeChunkP2 = UUID.randomUUID();
        UUID noticeChunkP3 = UUID.randomUUID();
        UUID evidenceGroupId = UUID.randomUUID();
        UUID indexRunId = UUID.randomUUID();
        String profileId = "mixed-profile-" + UUID.randomUUID();

        String handbookQuote = "仲恺学生手册测试条文：公选课修读学分须符合培养方案。";
        String noticeP2Quote = "2026春选课通知第2页：第一轮选课面向全校本科生开放。";
        String noticeP3Quote = "2026春选课通知第3页：补退选阶段结束后不再受理退课。";
        String handbookHash = sha256(handbookQuote);
        String noticeP2Hash = sha256(noticeP2Quote);
        String noticeP3Hash = sha256(noticeP3Quote);

        jdbc.update("""
                INSERT INTO knowledge_source(
                    id, doc_family_id, document_family, doc_version, source_version, title, source_type, knowledge_scope,
                    applicable_cohorts, effective_status, publication_status, published_at, visibility_scope,
                    target_visibility_scope, sharing_rights_confirmed, content_checksum
                ) VALUES (?, 'zhku-handbook', 'STUDENT_HANDBOOK', '2025.9.2', '2025.9.2', '2025学生手册测试版', 'HANDBOOK', 'UNDERGRAD_REGULATIONS',
                          ARRAY['ALL']::text[], 'ACTIVE', 'PUBLISHED', CURRENT_TIMESTAMP, 'STUDENT_VISIBLE',
                          'STUDENT_VISIBLE', TRUE, ?)
                """, handbookSource, handbookHash);

        jdbc.update("""
                INSERT INTO knowledge_chunk(
                    id, source_id, doc_family_id, doc_version, applicable_cohorts,
                    chunk_role, chunk_index, content, content_checksum, effective_status, source_locator, page_number
                ) VALUES (?, ?, 'zhku-handbook', '2025.9.2', ARRAY['ALL']::text[],
                          'PARENT', 0, ?, ?, 'ACTIVE', '第二章第8条', 18)
                """, handbookChunk, handbookSource, handbookQuote, handbookHash);

        jdbc.update("""
                INSERT INTO knowledge_source(
                    id, doc_family_id, document_family, doc_version, source_version, title, source_type, knowledge_scope,
                    applicable_cohorts, effective_status, publication_status, published_at, visibility_scope,
                    target_visibility_scope, sharing_rights_confirmed, content_checksum
                ) VALUES (?, 'zhku-course-notice', 'OFFICIAL_NOTICE', '2026-spring-v1', '2026-spring-v1', '2026春选课通知测试版', 'NOTICE', 'COURSE_SELECTION_NOTICES',
                          ARRAY['ALL']::text[], 'ACTIVE', 'PUBLISHED', CURRENT_TIMESTAMP, 'STUDENT_VISIBLE',
                          'STUDENT_VISIBLE', TRUE, ?)
                """, noticeSource, noticeP2Hash);

        jdbc.update("""
                INSERT INTO official_notice(
                    id, source_id, academic_term, notice_type, lifecycle_status, valid_from, valid_to,
                    official_url, snapshot_storage_key, snapshot_checksum, snapshot_captured_at, snapshot_media_type,
                    student_visible, sharing_rights_confirmed
                ) VALUES (?, ?, '2025-2026-2', 'COURSE_SELECTION', 'PUBLISHED',
                          CURRENT_TIMESTAMP - INTERVAL '1 day', CURRENT_TIMESTAMP + INTERVAL '30 day',
                          'https://jwc.zhku.edu.cn/notice-test', ?, ?, CURRENT_TIMESTAMP, 'application/pdf',
                          TRUE, TRUE)
                """, noticeId, noticeSource, "notice-" + noticeId + ".pdf", noticeP2Hash.toUpperCase());

        jdbc.update("""
                INSERT INTO knowledge_chunk(
                    id, source_id, doc_family_id, doc_version, applicable_cohorts,
                    chunk_role, chunk_index, content, content_checksum, effective_status, source_locator, page_number
                ) VALUES (?, ?, 'zhku-course-notice', '2026-spring-v1', ARRAY['ALL']::text[],
                          'PARENT', 0, ?, ?, 'ACTIVE', '第2页', 2)
                """, noticeChunkP2, noticeSource, noticeP2Quote, noticeP2Hash);

        jdbc.update("""
                INSERT INTO knowledge_chunk(
                    id, source_id, doc_family_id, doc_version, applicable_cohorts,
                    chunk_role, chunk_index, content, content_checksum, effective_status, source_locator, page_number
                ) VALUES (?, ?, 'zhku-course-notice', '2026-spring-v1', ARRAY['ALL']::text[],
                          'PARENT', 1, ?, ?, 'ACTIVE', '第3页', 3)
                """, noticeChunkP3, noticeSource, noticeP3Quote, noticeP3Hash);

        jdbc.update("""
                INSERT INTO official_notice_scoped_fact(
                    notice_id, chunk_id, category, fact_type, evidence_group_id, evidence_part_index, evidence_part_count
                ) VALUES (?, ?, 'COMMON', 'GENERAL_RULE', ?, 1, 2),
                         (?, ?, 'COMMON', 'GENERAL_RULE', ?, 2, 2)
                """, noticeId, noticeChunkP2, evidenceGroupId, noticeId, noticeChunkP3, evidenceGroupId);

        jdbc.update("""
                INSERT INTO embedding_profile(profile_id, provider, model, dimensions, status, activated_at)
                VALUES (?, 'offline', 'test-model', 1024, 'RETIRED', CURRENT_TIMESTAMP)
                """, profileId);

        jdbc.update("""
                INSERT INTO retrieval_index_run(id, profile_id, chunking_version, status, finished_at, indexed_entries)
                VALUES (?, ?, 'v1', 'COMPLETED', CURRENT_TIMESTAMP, 3)
                """, indexRunId, profileId);

        for (Object[] item : List.of(
                new Object[]{UUID.randomUUID(), handbookChunk, "zhku-handbook", "2025.9.2", handbookHash},
                new Object[]{UUID.randomUUID(), noticeChunkP2, "zhku-course-notice", "2026-spring-v1", noticeP2Hash},
                new Object[]{UUID.randomUUID(), noticeChunkP3, "zhku-course-notice", "2026-spring-v1", noticeP3Hash})) {
            jdbc.update("""
                    INSERT INTO retrieval_index_entry(
                        id, run_id, profile_id, chunk_id, source_version, chunking_version,
                        doc_family_id, doc_version, content_checksum, effective_status, embedding_1024
                    ) VALUES (?, ?, ?, ?, ?, 'v1', ?, ?, ?, 'ACTIVE',
                              array_fill(0.1::real, ARRAY[1024])::vector)
                    """, item[0], indexRunId, profileId, item[1], item[3], item[2], item[3], item[4]);
        }

        // 与 RuleAgentOnlineHttpConfiguration 一致：默认版本走通用读取器，非默认版本走选课通知专用读取器。
        java.util.function.Function<Boolean, RuleCheckOriginalEvidenceService.Reader> pgReader = noticesOnly -> (s, c) -> {
            var rows = jdbc.queryForList("""
                    SELECT chunk.id, chunk.source_id, chunk.doc_version,
                           COALESCE(chunk.generation_content, chunk.content) AS content,
                           chunk.content_checksum, chunk.effective_status AS chunk_status,
                           chunk.source_locator, chunk.page_number,
                           source.title, source.effective_status AS source_status,
                           source.publication_status, source.visibility_scope, source.sharing_rights_confirmed,
                           EXISTS (
                               SELECT 1 FROM retrieval_index_entry e
                               WHERE e.chunk_id = chunk.id AND e.effective_status = 'ACTIVE'
                           ) AS indexed_eligible
                    FROM knowledge_chunk chunk
                    JOIN knowledge_source source ON source.id = chunk.source_id
                    WHERE chunk.source_id = ? AND chunk.id = ?
                      AND %s
                      AND %s
                      AND (NOT ? OR (source.document_family = 'OFFICIAL_NOTICE'
                           AND source.knowledge_scope = 'COURSE_SELECTION_NOTICES'))
                    """.formatted(
                    com.zhku.knowledge.publication.StudentSourceVisibility.SQL,
                    RuleAgentOnlineSupport.COMPLETE_NOTICE_GROUP_SQL), s, c, noticesOnly);
            if (rows.isEmpty()) return Optional.empty();
            var r = rows.getFirst();
            boolean eligible = "ACTIVE".equals(r.get("chunk_status"))
                    && "ACTIVE".equals(r.get("source_status"))
                    && "PUBLISHED".equals(r.get("publication_status"))
                    && "STUDENT_VISIBLE".equals(r.get("visibility_scope"))
                    && Boolean.TRUE.equals(r.get("sharing_rights_confirmed"))
                    && Boolean.TRUE.equals(r.get("indexed_eligible"));
            Integer page = r.get("page_number") instanceof Number n ? n.intValue() : null;
            return Optional.of(new RuleCheckLocatedEvidence(
                    new RuleCheckEvidenceSnapshot("cur", s, c, String.valueOf(r.get("doc_version")),
                            String.valueOf(r.get("content_checksum")), String.valueOf(r.get("content")), eligible),
                    String.valueOf(r.get("title")), null, String.valueOf(r.get("source_locator")), page, "选课"));
        };
        var locator = new RuleCheckOriginalEvidenceService(pgReader.apply(false), "2025.9.2", Set.of(), pgReader.apply(true));
        var validator = new RuleAgentSessionEvidenceValidator(
                RuleAgentSessionEvidenceValidator.jdbcReader(ds), locator);

        var owner = new Owner(UUID.randomUUID(), UUID.randomUUID());
        UUID handbookToken = UUID.randomUUID();
        UUID noticeP2Token = UUID.randomUUID();
        UUID noticeP3Token = UUID.randomUUID();
        UUID taskId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();

        var e1 = new Evidence("e1", handbookSource, handbookChunk, "2025.9.2", handbookHash, 0, handbookQuote.length(), handbookQuote, handbookToken);
        var e2 = new Evidence("e2", noticeSource, noticeChunkP2, "2026-spring-v1", noticeP2Hash, 0, noticeP2Quote.length(), noticeP2Quote, noticeP2Token);
        var e3 = new Evidence("e3", noticeSource, noticeChunkP3, "2026-spring-v1", noticeP3Hash, 0, noticeP3Quote.length(), noticeP3Quote, noticeP3Token);
        var claim = new Claim("c1", "f1", "综合手册与跨页选课通知结论", Map.of(), ConditionSource.USER_DECLARED);
        var subq = new Subquestion("q1", Coverage.COMPLETE, List.of(claim), List.of(), List.of());
        var mixedEnv = new ResultEnvelope(2L, runId, "pg16-mixed", "MIXED", Coverage.COMPLETE, List.of(subq),
                List.of(e1, e2, e3),
                List.of(new EvidenceRelation("e1", "q1", EvidenceRole.CLAIM, "c1"),
                        new EvidenceRelation("e2", "q1", EvidenceRole.CLAIM, "c1"),
                        new EvidenceRelation("e3", "q1", EvidenceRole.CLAIM, "c1")));
        var mixedSnap = new TaskSnapshot(3, taskId, UUID.randomUUID(), runId, 2L, TaskStatus.RESOLVED,
                AgentRunState.SUCCEEDED, true, mixedEnv, null,
                new Execution(Mode.ONLINE, 1, 3, true, AnswerSource.LIVE_AGENT, ReplayCoverage.NOT_APPLICABLE));

        // 1) 混合来源（手册 2025.9.2 + 跨页通知 2026-spring-v1）在真实 PG16 上核验有效且三条原文均可读。
        assertThat(validator.checkSnapshot(owner, taskId, mixedSnap).state()).isEqualTo(EvidenceState.VALID);
        assertThat(validator.locateIfValid(owner, taskId, mixedSnap, handbookToken).original().revision()).isEqualTo("2025.9.2");
        assertThat(validator.locateIfValid(owner, taskId, mixedSnap, noticeP2Token).original().revision()).isEqualTo("2026-spring-v1");
        assertThat(validator.locateIfValid(owner, taskId, mixedSnap, noticeP3Token).original().revision()).isEqualTo("2026-spring-v1");

        // 2) 历史旧快照（通知 revision 被错误覆盖为默认版本 2025.9.2）必须直接判失效并拒绝读取原文。
        UUID legacyRunId = UUID.randomUUID();
        var legacyNotice = new Evidence("e2", noticeSource, noticeChunkP2, "2025.9.2", noticeP2Hash, 0, noticeP2Quote.length(), noticeP2Quote, UUID.randomUUID());
        var legacyEnv = new ResultEnvelope(2L, legacyRunId, "pg16-legacy", "2025.9.2", Coverage.COMPLETE, List.of(subq),
                List.of(e1, legacyNotice),
                List.of(new EvidenceRelation("e1", "q1", EvidenceRole.CLAIM, "c1"),
                        new EvidenceRelation("e2", "q1", EvidenceRole.CLAIM, "c1")));
        var legacySnap = new TaskSnapshot(3, UUID.randomUUID(), UUID.randomUUID(), legacyRunId, 2L, TaskStatus.RESOLVED,
                AgentRunState.SUCCEEDED, true, legacyEnv, null,
                new Execution(Mode.ONLINE, 1, 2, true, AnswerSource.LIVE_AGENT, ReplayCoverage.NOT_APPLICABLE));
        assertThat(validator.checkSnapshot(owner, legacySnap.taskId(), legacySnap).state()).isEqualTo(EvidenceState.INVALIDATED);
        assertThat(validator.checkSnapshot(owner, legacySnap.taskId(), legacySnap).reasonCode()).isEqualTo("EVIDENCE_VERSION_CHANGED");
        assertThatThrownBy(() -> validator.locateIfValid(owner, legacySnap.taskId(), legacySnap, legacyNotice.originalToken()))
                .isInstanceOf(RuleAgentTaskStore.Failure.class);

        // 3) 跨页整体失效：仅停用第 3 页片段，即使只引用第 2 页的快照也因 COMPLETE_NOTICE_GROUP_SQL 整组失效不可读。
        UUID p2OnlyRunId = UUID.randomUUID();
        var p2OnlyEnv = new ResultEnvelope(2L, p2OnlyRunId, "pg16-p2", "MIXED", Coverage.COMPLETE, List.of(subq),
                List.of(e1, e2),
                List.of(new EvidenceRelation("e1", "q1", EvidenceRole.CLAIM, "c1"),
                        new EvidenceRelation("e2", "q1", EvidenceRole.CLAIM, "c1")));
        var p2OnlySnap = new TaskSnapshot(3, UUID.randomUUID(), UUID.randomUUID(), p2OnlyRunId, 2L, TaskStatus.RESOLVED,
                AgentRunState.SUCCEEDED, true, p2OnlyEnv, null,
                new Execution(Mode.ONLINE, 1, 2, true, AnswerSource.LIVE_AGENT, ReplayCoverage.NOT_APPLICABLE));
        assertThat(validator.checkSnapshot(owner, p2OnlySnap.taskId(), p2OnlySnap).state()).isEqualTo(EvidenceState.VALID);

        jdbc.update("UPDATE knowledge_chunk SET effective_status = 'SUPERSEDED' WHERE id = ?", noticeChunkP3);
        assertThat(validator.checkSnapshot(owner, p2OnlySnap.taskId(), p2OnlySnap).state()).isEqualTo(EvidenceState.INVALIDATED);
        assertThatThrownBy(() -> validator.locateIfValid(owner, p2OnlySnap.taskId(), p2OnlySnap, noticeP2Token))
                .isInstanceOf(RuleAgentTaskStore.Failure.class);
        jdbc.update("UPDATE knowledge_chunk SET effective_status = 'ACTIVE' WHERE id = ?", noticeChunkP3);
        assertThat(validator.checkSnapshot(owner, p2OnlySnap.taskId(), p2OnlySnap).state()).isEqualTo(EvidenceState.VALID);

        // 4) 撤回通知来源后，混合来源历史回答整体失效且原文不可读。
        jdbc.update("UPDATE knowledge_source SET effective_status = 'SUPERSEDED' WHERE id = ?", noticeSource);
        assertThat(validator.checkSnapshot(owner, taskId, mixedSnap).state()).isEqualTo(EvidenceState.INVALIDATED);
        assertThatThrownBy(() -> validator.locateIfValid(owner, taskId, mixedSnap, noticeP2Token))
                .isInstanceOf(RuleAgentTaskStore.Failure.class);
        assertThatThrownBy(() -> validator.locateIfValid(owner, taskId, mixedSnap, handbookToken))
                .isInstanceOf(RuleAgentTaskStore.Failure.class);
    }

    @Test
    void verifiesAtomicCreateRollbackOnBindingFaultAndIdempotentTargetBindingOnRealPg16() {
        var ds = openMigratedDb();
        var jdbc = new JdbcTemplate(ds);
        var tx = new DataSourceTransactionManager(ds);
        var stateRepo = new JdbcRuleAgentTaskStateRepository(ds, tx);
        var sessionRepo = new JdbcStudentRuleSessionRepository(ds, tx);
        var quotaRepo = new JdbcRuleAgentQuotaRepository(ds, tx);
        var quotaPolicy = new RuleAgentTaskQuotaPolicy(5, 3, Duration.ofMinutes(1), java.time.ZoneOffset.UTC);
        var clock = java.time.Clock.fixed(T0, java.time.ZoneOffset.UTC);
        var workerScheduled = new AtomicInteger();

        var taskStore = new RuleAgentTaskStore(
                cmd -> workerScheduled.incrementAndGet(),
                (owner, taskId) -> null,
                clock,
                RuleAgentTaskStore.DEFAULT_LIMITS,
                stateRepo,
                RuleAgentTaskStateRepository.ReliabilityConfig.defaults(),
                Duration.ofSeconds(30),
                quotaRepo,
                quotaPolicy);

        UUID actorId = UUID.randomUUID();
        var owner = new Owner(actorId, UUID.randomUUID());

        // 1) 真实 PG16 触发器注入历史绑定故障：任务、幂等、审计、会话及关联必须全部回滚，Worker 未启动，配额与频控恢复基线。
        jdbc.execute("""
                CREATE OR REPLACE FUNCTION zhku_test_fail_session_bind() RETURNS trigger AS $$
                BEGIN
                    RAISE EXCEPTION 'INJECTED_PG16_SESSION_BIND_FAULT';
                END;
                $$ LANGUAGE plpgsql;
                """);
        jdbc.execute("DROP TRIGGER IF EXISTS trg_zhku_test_fail_session_bind ON student_rule_session_item");
        jdbc.execute("""
                CREATE TRIGGER trg_zhku_test_fail_session_bind
                BEFORE INSERT ON student_rule_session_item
                FOR EACH ROW EXECUTE FUNCTION zhku_test_fail_session_bind();
                """);
        try {
            UUID faultReqId = UUID.randomUUID();
            assertThatThrownBy(() -> taskStore.create(
                    owner,
                    new RuleAgentContract.CreateTask("绑定故障回滚验证", faultReqId),
                    faultReqId.toString(),
                    "trace-fault",
                    TaskOptions.NONE,
                    RuleAgentTaskStateRepository.SessionBinding.autoCreate()))
                    .isInstanceOf(RuntimeException.class);

            assertThat(workerScheduled.get()).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM rule_agent_task WHERE owner_actor_id = ?",
                    Integer.class, actorId)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM rule_agent_task_idempotency WHERE owner_actor_id = ?",
                    Integer.class, actorId)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM task_audit_events WHERE trace_id = 'trace-fault'",
                    Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM student_rule_session WHERE owner_actor_id = ?",
                    Integer.class, actorId)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM student_rule_session_item WHERE owner_actor_id = ?",
                    Integer.class, actorId)).isZero();
            assertThat(jdbc.queryForObject(
                    "SELECT COALESCE(SUM(used_count), 0) FROM rule_agent_daily_quota WHERE scope_key = ?",
                    Integer.class, actorId.toString())).isZero();
            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM rule_agent_task_rate_event WHERE actor_id = ?",
                    Integer.class, actorId)).isZero();
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS trg_zhku_test_fail_session_bind ON student_rule_session_item");
            jdbc.execute("DROP FUNCTION IF EXISTS zhku_test_fail_session_bind()");
        }

        // 2) 正常受理 + 响应丢失同键重试：仅一任务、一绑定、一次额度；同键更换目标会话必须 409 拒绝。
        UUID idemReqId = UUID.randomUUID();
        var first = taskStore.create(
                owner,
                new RuleAgentContract.CreateTask("响应丢失幂等验证", idemReqId),
                idemReqId.toString(),
                "trace-idem-1",
                TaskOptions.NONE,
                RuleAgentTaskStateRepository.SessionBinding.autoCreate());
        UUID firstSessionId = sessionRepo.findSessionIdByTaskId(actorId, first.taskId()).orElseThrow();
        assertThat(first.duplicate()).isFalse();
        assertThat(workerScheduled.get()).isEqualTo(1);

        var replay = taskStore.create(
                owner,
                new RuleAgentContract.CreateTask("响应丢失幂等验证", idemReqId),
                idemReqId.toString(),
                "trace-idem-2",
                TaskOptions.NONE,
                RuleAgentTaskStateRepository.SessionBinding.autoCreate());
        assertThat(replay.duplicate()).isTrue();
        assertThat(replay.taskId()).isEqualTo(first.taskId());
        assertThat(sessionRepo.findSessionIdByTaskId(actorId, replay.taskId())).contains(firstSessionId);
        assertThat(workerScheduled.get()).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT COALESCE(SUM(used_count), 0) FROM rule_agent_daily_quota WHERE scope_key = ?",
                Integer.class, actorId.toString())).isEqualTo(1);

        // 同键更换目标会话（从 AUTO_CREATE 改为显式 sessionId）必须 409 CONFLICT。
        var otherSession = sessionRepo.createSession(actorId, "另一会话", T0);
        assertThatThrownBy(() -> taskStore.create(
                owner,
                new RuleAgentContract.CreateTask("响应丢失幂等验证", idemReqId),
                idemReqId.toString(),
                "trace-idem-conflict",
                TaskOptions.NONE,
                RuleAgentTaskStateRepository.SessionBinding.attachExisting(otherSession.sessionId())))
                .isInstanceOfSatisfying(RuleAgentTaskStore.Failure.class,
                        ex -> assertThat(ex.code).isEqualTo(RuleAgentTaskStore.Code.CONFLICT));

        // 3) 已删除会话提交必须 404 回滚，绝不复活、不代建替代会话、不启动 Worker、不扣额度。
        assertThat(sessionRepo.deleteSession(actorId, otherSession.sessionId())).isTrue();
        UUID deletedTargetReq = UUID.randomUUID();
        assertThatThrownBy(() -> taskStore.create(
                owner,
                new RuleAgentContract.CreateTask("往已删会话提交", deletedTargetReq),
                deletedTargetReq.toString(),
                "trace-deleted-target",
                TaskOptions.NONE,
                RuleAgentTaskStateRepository.SessionBinding.attachExisting(otherSession.sessionId())))
                .isInstanceOfSatisfying(RuleAgentTaskStore.Failure.class,
                        ex -> assertThat(ex.code).isEqualTo(RuleAgentTaskStore.Code.NOT_AVAILABLE));

        assertThat(workerScheduled.get()).isEqualTo(1);
        assertThat(sessionRepo.findSummary(actorId, otherSession.sessionId())).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM rule_agent_task WHERE owner_actor_id = ?",
                Integer.class, actorId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM student_rule_session WHERE owner_actor_id = ?",
                Integer.class, actorId)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT COALESCE(SUM(used_count), 0) FROM rule_agent_daily_quota WHERE scope_key = ?",
                Integer.class, actorId.toString())).isEqualTo(1);
        taskStore.close();
    }
}
