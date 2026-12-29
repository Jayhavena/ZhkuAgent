package com.zhku.knowledge.ruleagent;

import com.zhku.agent.agent.runtime.AgentRunState;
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
import com.zhku.knowledge.ruleagent.RuleAgentSessionEvidenceValidator.LiveEvidence;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.DbTaskStatus;
import com.zhku.knowledge.ruleagent.StudentRuleSessionRepository.FailureCode;
import com.zhku.knowledge.rulecheck.RuleCheckEvidenceSnapshot;
import com.zhku.knowledge.rulecheck.RuleCheckLocatedEvidence;
import com.zhku.knowledge.rulecheck.RuleCheckOriginalEvidenceService;
import com.zhku.knowledge.rulecheck.RuleCheckVerifiedExcerpt;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StudentRuleSessionJdbcTest {

    private static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");

    private record Harness(
            JdbcDataSource dataSource,
            JdbcTemplate jdbc,
            JdbcRuleAgentTaskStateRepository tasks,
            JdbcStudentRuleSessionRepository sessions) {
    }

    private Harness newHarness() {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:student_session_" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        var jdbc = new JdbcTemplate(ds);
        jdbc.execute("""
                CREATE TABLE rule_agent_task (
                    task_id UUID PRIMARY KEY,
                    owner_actor_id UUID NOT NULL,
                    owner_session_nonce UUID NOT NULL,
                    question TEXT NOT NULL,
                    status VARCHAR(24) NOT NULL,
                    version BIGINT NOT NULL DEFAULT 0,
                    snapshot_version BIGINT NOT NULL DEFAULT 1,
                    turn_id UUID NOT NULL,
                    run_id UUID NOT NULL,
                    continuation_token UUID,
                    lease_expires_at TIMESTAMP WITH TIME ZONE,
                    cancel_requested_at TIMESTAMP WITH TIME ZONE,
                    retry_count INTEGER NOT NULL DEFAULT 0,
                    max_retries INTEGER NOT NULL DEFAULT 2,
                    run_count INTEGER NOT NULL DEFAULT 1,
                    clarification_count INTEGER NOT NULL DEFAULT 0,
                    model_attempts INTEGER NOT NULL DEFAULT 0,
                    trace_id VARCHAR(64) NOT NULL,
                    failure_code VARCHAR(64),
                    conditions_json TEXT NOT NULL DEFAULT '{}',
                    snapshot_json TEXT,
                    previous_result_json TEXT,
                    waiting_expires_at TIMESTAMP WITH TIME ZONE,
                    started_at TIMESTAMP WITH TIME ZONE,
                    finished_at TIMESTAMP WITH TIME ZONE,
                    final_coverage VARCHAR(32),
                    expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbc.execute("""
                CREATE TABLE rule_agent_task_idempotency (
                    id UUID PRIMARY KEY,
                    owner_actor_id UUID NOT NULL,
                    owner_session_nonce UUID NOT NULL,
                    action VARCHAR(16) NOT NULL,
                    idempotency_key VARCHAR(128) NOT NULL,
                    request_sha256 CHAR(64) NOT NULL,
                    task_id UUID NOT NULL REFERENCES rule_agent_task (task_id) ON DELETE CASCADE,
                    turn_id UUID NOT NULL,
                    run_id UUID NOT NULL,
                    snapshot_version BIGINT NOT NULL,
                    trace_id VARCHAR(64) NOT NULL,
                    expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    CONSTRAINT uq_idem UNIQUE (owner_actor_id, owner_session_nonce, action, idempotency_key)
                )
                """);
        jdbc.execute("""
                CREATE TABLE task_audit_events (
                    seq BIGINT GENERATED BY DEFAULT AS IDENTITY,
                    id UUID PRIMARY KEY,
                    task_id UUID NOT NULL REFERENCES rule_agent_task (task_id) ON DELETE CASCADE,
                    turn_id UUID,
                    run_id UUID,
                    trace_id VARCHAR(64) NOT NULL,
                    event_type VARCHAR(48) NOT NULL,
                    from_status VARCHAR(24),
                    to_status VARCHAR(24) NOT NULL,
                    latency_ms BIGINT,
                    token_usage_json TEXT,
                    detail_json TEXT NOT NULL DEFAULT '{}',
                    ttft_ms BIGINT,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbc.execute("""
                CREATE TABLE rule_agent_capacity_lock (
                    scope_key VARCHAR(64) PRIMARY KEY
                )
                """);
        jdbc.update("INSERT INTO rule_agent_capacity_lock(scope_key) VALUES ('GLOBAL')");
        jdbc.execute("""
                CREATE TABLE student_rule_session (
                    session_id UUID PRIMARY KEY,
                    owner_actor_id UUID NOT NULL,
                    title VARCHAR(120) NOT NULL CHECK (char_length(title) >= 1 AND char_length(title) <= 120),
                    user_renamed BOOLEAN NOT NULL DEFAULT FALSE,
                    version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0),
                    last_activity_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbc.execute("CREATE INDEX idx_srs_owner_act ON student_rule_session (owner_actor_id, last_activity_at DESC, session_id DESC)");
        jdbc.execute("""
                CREATE TABLE student_rule_session_item (
                    task_id UUID PRIMARY KEY,
                    session_id UUID NOT NULL REFERENCES student_rule_session (session_id) ON DELETE CASCADE,
                    owner_actor_id UUID NOT NULL,
                    seq BIGINT GENERATED BY DEFAULT AS IDENTITY,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbc.execute("CREATE INDEX idx_srsi_sess ON student_rule_session_item (session_id, created_at ASC, seq ASC)");

        var tx = new DataSourceTransactionManager(ds);
        return new Harness(ds, jdbc, new JdbcRuleAgentTaskStateRepository(ds, tx),
                new JdbcStudentRuleSessionRepository(ds, tx));
    }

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
        var claim = new Claim("c1", "f1", "示例结论", Map.of(), ConditionSource.USER_DECLARED);
        var subq = new Subquestion("q1", Coverage.COMPLETE, List.of(claim), List.of(), List.of());
        var rel = new EvidenceRelation("e1", "q1", EvidenceRole.CLAIM, "c1");
        var env = new ResultEnvelope(version, runId, "cat-v1", revision, Coverage.COMPLETE, List.of(subq), List.of(ev), List.of(rel));
        return new TaskSnapshot(3, taskId, turnId, runId, version, TaskStatus.RESOLVED,
                AgentRunState.SUCCEEDED, true, env, null,
                new Execution(Mode.ONLINE, 1, 1, true, AnswerSource.LIVE_AGENT, ReplayCoverage.NOT_APPLICABLE));
    }

    @Test
    void persistsBeyondFiveSessionsAndSurvivesFifteenMinuteTaskExpiryAndNewBrowserSession() {
        var h = newHarness();
        UUID studentA = UUID.randomUUID();
        UUID browser1Nonce = UUID.randomUUID();
        var ownerBrowser1 = new Owner(studentA, browser1Nonce);

        // 创建 12 条持久化会话并绑定任务（超过旧 5 条上限与 8 条单账号活跃任务上限），验证分页完整返回。
        var limits = new RuleAgentTaskStore.Limits(64, 32, 128);
        List<UUID> sessionIds = new ArrayList<>();
        for (int i = 1; i <= 12; i++) {
            Instant createdAt = T0.plusSeconds(i * 10L);
            String question = "规则问题 #" + i;
            var outcome = h.tasks().createTask(ownerBrowser1, question, "key-" + i, sha256(question),
                    Map.of(), createdAt.plus(Duration.ofMinutes(15)), 1, limits, "trace-" + i, createdAt);
            var task = outcome.createdTask();
            var claimed = h.tasks().claimForExecution(task.taskId(), task.runId(), task.dbVersion(),
                    Duration.ofSeconds(60), createdAt.plusSeconds(1), "trace-" + i).orElseThrow();
            var snap = resolvedSnapshot(task.taskId(), task.turnId(), task.runId(), 2L,
                    UUID.randomUUID(), UUID.randomUUID(), "2025.9.2", "合成条文内容-" + i, UUID.randomUUID());
            assertThat(h.tasks().completeExecution(task.taskId(), task.runId(), claimed.dbVersion(),
                    DbTaskStatus.RESOLVED, snap, null, null, 0, 1, null, "trace-" + i, 20L, null, "{}",
                    createdAt.plusSeconds(2))).isTrue();
            var s = h.sessions().createSession(studentA, null, createdAt);
            assertThat(h.sessions().attachTaskIfExists(studentA, s.sessionId(), task.taskId(), question, createdAt)).isTrue();
            sessionIds.add(s.sessionId());
        }

        // 第一页取 5 条，后续分页取完剩余 7 条，验证顺序为 last_activity_at DESC 且无遗漏、无重复。
        var page1 = h.sessions().listSessions(studentA, 5, null);
        assertThat(page1.sessions()).hasSize(5);
        assertThat(page1.nextCursor()).isNotNull();
        assertThat(page1.sessions().getFirst().title()).isEqualTo("规则问题 #12");

        var page2 = h.sessions().listSessions(studentA, 5, page1.nextCursor());
        assertThat(page2.sessions()).hasSize(5);
        assertThat(page2.nextCursor()).isNotNull();

        var page3 = h.sessions().listSessions(studentA, 5, page2.nextCursor());
        assertThat(page3.sessions()).hasSize(2);
        assertThat(page3.nextCursor()).isNull();

        var allIds = new ArrayList<UUID>();
        page1.sessions().forEach(s -> allIds.add(s.sessionId()));
        page2.sessions().forEach(s -> allIds.add(s.sessionId()));
        page3.sessions().forEach(s -> allIds.add(s.sessionId()));
        assertThat(allIds).hasSize(12).containsExactlyInAnyOrderElementsOf(sessionIds);

        // 模拟 30 天后且新浏览器 sessionNonce：短期 /tasks 仍严格过期不可读，但持久化会话仍可完整恢复。
        UUID oldestSessionId = sessionIds.getFirst();
        var detail = h.sessions().findDetail(studentA, oldestSessionId).orElseThrow();
        assertThat(detail.items()).hasSize(1);
        UUID oldestTaskId = detail.items().getFirst().taskId();
        assertThat(detail.items().getFirst().snapshot()).isNotNull();
        assertThat(detail.items().getFirst().expiresAt()).isBefore(T0.plus(Duration.ofDays(30)));
        assertThatThrownBy(() -> h.tasks().findTask(ownerBrowser1, oldestTaskId, T0.plus(Duration.ofDays(30))))
                .isInstanceOf(RuleAgentTaskStore.Failure.class);
        assertThatThrownBy(() -> h.tasks().findTask(new Owner(studentA, UUID.randomUUID()), oldestTaskId, T0.plusSeconds(15)))
                .isInstanceOf(RuleAgentTaskStore.Failure.class);
    }

    @Test
    void enforcesOwnerIsolationOptimisticRenameAndNoResurrectionAfterDelete() {
        var h = newHarness();
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();

        var created = h.sessions().createSession(a, null, T0);
        assertThat(created.title()).isEqualTo(StudentRuleSessionRepository.DEFAULT_TITLE);
        assertThat(created.version()).isZero();

        // 跨账号读取、重命名、删除、绑定任务全部被隔离。
        assertThat(h.sessions().listSessions(b, 30, null).sessions()).isEmpty();
        assertThat(h.sessions().findDetail(b, created.sessionId())).isEmpty();
        assertThat(h.sessions().deleteSession(b, created.sessionId())).isFalse();
        assertThat(h.sessions().attachTaskIfExists(b, created.sessionId(), UUID.randomUUID(), "越权问题", T0.plusSeconds(1))).isFalse();
        assertThatThrownBy(() -> h.sessions().renameSession(b, created.sessionId(), "恶意改名", 0L, T0.plusSeconds(2)))
                .isInstanceOfSatisfying(StudentRuleSessionRepository.Failure.class,
                        ex -> assertThat(ex.code).isEqualTo(FailureCode.NOT_AVAILABLE));

        // 本账号乐观锁重命名：首个成功，过期版本冲突。
        var renamed = h.sessions().renameSession(a, created.sessionId(), "缓考申请规则", 0L, T0.plusSeconds(3));
        assertThat(renamed.title()).isEqualTo("缓考申请规则");
        assertThat(renamed.userRenamed()).isTrue();
        assertThat(renamed.version()).isEqualTo(1L);
        assertThatThrownBy(() -> h.sessions().renameSession(a, created.sessionId(), "旧标签覆盖", 0L, T0.plusSeconds(4)))
                .isInstanceOfSatisfying(StudentRuleSessionRepository.Failure.class,
                        ex -> assertThat(ex.code).isEqualTo(FailureCode.CONFLICT));

        // 自动标题不得覆盖用户手动重命名。
        var taskOutcome = h.tasks().createTask(new Owner(a, UUID.randomUUID()), "后续新问题", "k1", sha256("后续新问题"),
                Map.of(), T0.plus(Duration.ofMinutes(15)), 1, RuleAgentTaskStore.DEFAULT_LIMITS, "tr1", T0.plusSeconds(5));
        assertThat(h.sessions().attachTaskIfExists(a, created.sessionId(), taskOutcome.createdTask().taskId(), "后续新问题", T0.plusSeconds(5)))
                .isTrue();
        assertThat(h.sessions().findSummary(a, created.sessionId()).orElseThrow().title()).isEqualTo("缓考申请规则");

        // 删除后级联清除，后续绑定不会复活已删会话。
        assertThat(h.sessions().deleteSession(a, created.sessionId())).isTrue();
        assertThat(h.sessions().deleteSession(a, created.sessionId())).isFalse();
        assertThat(h.sessions().findDetail(a, created.sessionId())).isEmpty();
        assertThat(h.sessions().attachTaskIfExists(a, created.sessionId(), UUID.randomUUID(), "迟到任务", T0.plusSeconds(6)))
                .isFalse();
        assertThat(h.jdbc().queryForObject("SELECT count(*) FROM student_rule_session_item WHERE session_id = ?",
                Integer.class, created.sessionId())).isZero();
    }

    @Test
    void evidenceValidatorDetectsRetractionVersionChangeChecksumChangeAndUnavailableFailClosed() {
        UUID sourceId = UUID.randomUUID();
        UUID chunkId = UUID.randomUUID();
        UUID token = UUID.randomUUID();
        String quote = "缓考申请须在考前提交证明材料。";
        String checksum = sha256(quote);

        var active = new AtomicBoolean(true);
        var currentVersion = new AtomicReference<>("2025.9.2");
        var currentChecksum = new AtomicReference<>(checksum);
        var throwError = new AtomicBoolean(false);

        RuleAgentSessionEvidenceValidator.LiveEvidenceReader reader = (owner, taskId, proof) -> {
            if (throwError.get()) {
                throw new RuntimeException("db down");
            }
            if (!active.get()) {
                return Optional.empty();
            }
            var excerpt = new RuleCheckVerifiedExcerpt(
                    proof.id(), proof.sourceId(), proof.chunkId(), proof.revision(),
                    currentChecksum.get(), 0, quote.length(), quote);
            return Optional.of(new LiveEvidence(excerpt, currentVersion.get(), currentVersion.get()));
        };
        var locator = new RuleCheckOriginalEvidenceService(
                (s, c) -> Optional.of(new RuleCheckLocatedEvidence(
                        new RuleCheckEvidenceSnapshot("cur", sourceId, chunkId, currentVersion.get(),
                                currentChecksum.get(), quote, active.get()),
                        "2025学生手册", null, "第三章", 12, "考核与成绩")),
                "2025.9.2", Set.of());
        var validator = new RuleAgentSessionEvidenceValidator(reader, locator, "2025.9.2");

        var owner = new Owner(UUID.randomUUID(), UUID.randomUUID());
        var snap = resolvedSnapshot(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 2L,
                sourceId, chunkId, "2025.9.2", quote, token);

        assertThat(validator.checkSnapshot(owner, snap.taskId(), snap).state()).isEqualTo(EvidenceState.VALID);

        // 版本号升级（即使正文与摘要完全一致）必须判为失效。
        currentVersion.set("2026.1.0");
        assertThat(validator.checkSnapshot(owner, snap.taskId(), snap).state()).isEqualTo(EvidenceState.INVALIDATED);
        currentVersion.set("2025.9.2");

        // 正文摘要变化必须判为失效。
        currentChecksum.set(sha256("已修改的条款正文"));
        assertThat(validator.checkSnapshot(owner, snap.taskId(), snap).state()).isEqualTo(EvidenceState.INVALIDATED);
        currentChecksum.set(checksum);

        // 资料撤回必须判为失效。
        active.set(false);
        assertThat(validator.checkSnapshot(owner, snap.taskId(), snap).state()).isEqualTo(EvidenceState.INVALIDATED);
        active.set(true);

        // 校验器异常必须失败封闭为 UNAVAILABLE。
        throwError.set(true);
        assertThat(validator.checkSnapshot(owner, snap.taskId(), snap).state()).isEqualTo(EvidenceState.UNAVAILABLE);
    }
}
