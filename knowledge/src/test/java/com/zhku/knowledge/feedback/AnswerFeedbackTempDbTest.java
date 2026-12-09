package com.zhku.knowledge.feedback;

import com.zhku.knowledge.ZhkuDatabaseTestConfig;
import com.zhku.knowledge.ZhkuFlywayTestSupport;
import com.zhku.knowledge.testing.TestLayers;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * PG16 真实 V33 回答反馈验收。
 *
 * <p>离线测试只证明服务层的字段契约；这里在专用临时库上验证迁移表/索引/CHECK 约束
 * 真实生效，以及 JDBC 仓储在唯一键上的首次写入保留和按时间半开区间过滤。</p>
 */
@Timeout(180)
@Tag(TestLayers.TEMPDB)
class AnswerFeedbackTempDbTest {

    private static final Pattern ISOLATED =
            Pattern.compile("^jdbc:postgresql://127\\.0\\.0\\.1:([0-9]{4,5})/zhkuagent_rulecheck_e2e$");

    private static HikariDataSource dataSource;
    private static JdbcTemplate jdbc;

    @BeforeAll
    static void migrateCleanPg16TempDb() {
        String url = System.getProperty("zhku.db.url", System.getenv("ZHKU_DB_URL"));
        Assumptions.assumeTrue(url != null && !url.isBlank(),
                "未提供 zhku.db.url / ZHKU_DB_URL：专用 PG16 临时库未配置，本项未验证");

        ZhkuDatabaseTestConfig.verifyTarget(url);
        var matcher = ISOLATED.matcher(url);
        assertThat(matcher.matches()).as("必须使用专用回环临时库 zhkuagent_rulecheck_e2e").isTrue();
        assertThat(Integer.parseInt(matcher.group(1))).as("拒绝原演示库端口 54329").isNotEqualTo(54329);

        String password = ZhkuDatabaseTestConfig.databasePassword();
        Assumptions.assumeTrue(password != null && !password.isBlank(),
                "缺少环境变量 ZHKU_DB_PASSWORD：本项未验证");

        HikariConfig hikari = new HikariConfig();
        hikari.setJdbcUrl(url);
        hikari.setUsername("zhkuagent");
        hikari.setPassword(password);
        hikari.setMaximumPoolSize(8);
        hikari.setPoolName("zhku-answer-feedback-pg16-tempdb");
        dataSource = new HikariDataSource(hikari);
        jdbc = new JdbcTemplate(dataSource);

        Integer preTables = jdbc.queryForObject(
                "SELECT count(*) FROM information_schema.tables "
                        + "WHERE table_schema NOT IN ('pg_catalog','information_schema')",
                Integer.class);
        assertThat(preTables).as("PG16 专用临时库迁移前必须为空库").isZero();

        ZhkuFlywayTestSupport.migrate(url, "zhkuagent", password);
    }

    @AfterAll
    static void closePool() {
        if (dataSource != null) {
            dataSource.close();
            dataSource = null;
            jdbc = null;
        }
    }

    @BeforeEach
    void cleanFeedbackTable() {
        jdbc.update("DELETE FROM answer_feedback_events");
    }

    @Test
    void v33MigrationAddsTableIndexesAndReasonConsistencyChecks() {
        List<String> columns = jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_name = 'answer_feedback_events'", String.class);
        assertThat(columns).contains(
                "id", "trace_id", "task_id", "run_id", "actor_hash",
                "rating", "reason_code", "created_at");

        List<String> indexes = jdbc.queryForList(
                "SELECT indexname FROM pg_indexes "
                        + "WHERE schemaname = 'public' AND tablename = 'answer_feedback_events'",
                String.class);
        assertThat(indexes).contains(
                "uq_answer_feedback_task_run_actor", "idx_answer_feedback_trace_id",
                "idx_answer_feedback_created_at", "idx_answer_feedback_rating_created_at",
                "idx_answer_feedback_task_id");
        String composite = jdbc.queryForObject(
                "SELECT indexdef FROM pg_indexes "
                        + "WHERE schemaname = 'public' AND indexname = 'idx_answer_feedback_rating_created_at'",
                String.class);
        assertThat(composite).contains("rating", "created_at");

        // HELPFUL 不允许原因码，INACCURATE 必须带原因码。
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO answer_feedback_events
                    (id, trace_id, task_id, run_id, actor_hash, rating, reason_code)
                VALUES (?, ?, ?, ?, ?, 'HELPFUL', 'OTHER')
                """, UUID.randomUUID(), "trace-check-helpful", UUID.randomUUID(),
                UUID.randomUUID(), "a".repeat(64)))
                .isInstanceOf(DataIntegrityViolationException.class);

        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO answer_feedback_events
                    (id, trace_id, task_id, run_id, actor_hash, rating, reason_code)
                VALUES (?, ?, ?, ?, ?, 'INACCURATE', NULL)
                """, UUID.randomUUID(), "trace-check-inaccurate", UUID.randomUUID(),
                UUID.randomUUID(), "b".repeat(64)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void repositoryKeepsFirstWriteAndFiltersStrictlyByRatingAndHalfOpenWindow() {
        var repository = new JdbcAnswerFeedbackRepository(dataSource);
        Instant since = Instant.parse("2026-10-01T00:00:00Z");
        Instant until = Instant.parse("2026-10-08T00:00:00Z");

        AnswerFeedbackEvent firstRun = event(
                AnswerFeedbackRating.HELPFUL, null,
                since.plusSeconds(1), "trace-first-run", "d".repeat(64));
        AnswerFeedbackRepository.SaveOutcome firstOutcome = repository.saveIfAbsent(firstRun);
        assertThat(firstOutcome.duplicate()).isFalse();
        assertThat(firstOutcome.stored().rating()).isEqualTo(AnswerFeedbackRating.HELPFUL);

        // 相同 (task_id, run_id, actor_hash) 的第二次写入即使携带不同 traceId 和评分，也必须返回已存首次事件。
        AnswerFeedbackRepository.SaveOutcome duplicateOutcome = repository.saveIfAbsent(
                new AnswerFeedbackEvent(
                        UUID.randomUUID(), "trace-reload-get", firstRun.taskId(), firstRun.runId(),
                        firstRun.actorHash(), AnswerFeedbackRating.INACCURATE,
                        AnswerFeedbackReason.OTHER, since.plusSeconds(60)));
        assertThat(duplicateOutcome.duplicate()).isTrue();
        assertThat(duplicateOutcome.stored().id()).isEqualTo(firstRun.id());
        assertThat(duplicateOutcome.stored().traceId()).isEqualTo("trace-first-run");
        assertThat(duplicateOutcome.stored().rating()).isEqualTo(AnswerFeedbackRating.HELPFUL);
        assertThat(duplicateOutcome.stored().reason()).isNull();

        AnswerFeedbackEvent inside = event(
                AnswerFeedbackRating.INACCURATE, AnswerFeedbackReason.OTHER,
                since, "trace-inside", "a".repeat(64));
        assertThat(repository.saveIfAbsent(inside).duplicate()).isFalse();
        assertThat(repository.saveIfAbsent(event(
                AnswerFeedbackRating.INACCURATE, AnswerFeedbackReason.OTHER,
                until, "trace-until", "b".repeat(64))).duplicate()).isFalse();
        assertThat(repository.saveIfAbsent(event(
                AnswerFeedbackRating.INACCURATE, AnswerFeedbackReason.OTHER,
                since.minusMillis(1), "trace-before", "c".repeat(64))).duplicate()).isFalse();

        List<AnswerFeedbackEvent> results = repository.findByRatingBetween(
                AnswerFeedbackRating.INACCURATE, since, until);
        assertThat(results).extracting(AnswerFeedbackEvent::traceId)
                .containsExactly("trace-inside");
    }

    @Test
    void concurrentWritersReturnTheSameFirstFeedback() throws Exception {
        var first = event(AnswerFeedbackRating.HELPFUL, null, Instant.parse("2026-10-02T00:00:00Z"),
                "trace-first", "e".repeat(64));
        var second = new AnswerFeedbackEvent(UUID.randomUUID(), "trace-second", first.taskId(), first.runId(),
                first.actorHash(), AnswerFeedbackRating.INACCURATE, AnswerFeedbackReason.OTHER, first.createdAt());
        var start = new CyclicBarrier(2);
        // 独立仓储连接同时写入，用真实唯一键验证跨实例幂等。
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var firstResult = workers.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return new JdbcAnswerFeedbackRepository(dataSource).saveIfAbsent(first);
            });
            var secondResult = workers.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return new JdbcAnswerFeedbackRepository(dataSource).saveIfAbsent(second);
            });
            var outcomes = List.of(firstResult.get(10, TimeUnit.SECONDS), secondResult.get(10, TimeUnit.SECONDS));
            assertThat(outcomes).extracting(AnswerFeedbackRepository.SaveOutcome::duplicate)
                    .containsExactlyInAnyOrder(false, true);
            assertThat(outcomes.getFirst().stored()).isEqualTo(outcomes.getLast().stored());
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM answer_feedback_events", Integer.class)).isEqualTo(1);
    }

    private static AnswerFeedbackEvent event(
            AnswerFeedbackRating rating, AnswerFeedbackReason reason, Instant createdAt,
            String traceId, String actorHash) {
        return new AnswerFeedbackEvent(UUID.randomUUID(), traceId, UUID.randomUUID(),
                UUID.randomUUID(), actorHash, rating, reason, createdAt);
    }
}
