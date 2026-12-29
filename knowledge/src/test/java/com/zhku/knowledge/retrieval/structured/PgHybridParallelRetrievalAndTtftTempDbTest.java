package com.zhku.knowledge.retrieval.structured;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zhku.agent.agent.runtime.AgentRunContext;
import com.zhku.agent.agent.runtime.AgentRunState;
import com.zhku.agent.agent.runtime.AgentStopReason;
import com.zhku.knowledge.ZhkuDatabaseTestConfig;
import com.zhku.knowledge.ZhkuFlywayTestSupport;
import com.zhku.knowledge.retrieval.EmbeddingClient;
import com.zhku.knowledge.retrieval.structured.JdbcStructuredRuleIngestor.VersionMode;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.TimedRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RulePassageReranker.NoOpRulePassageReranker;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.retrieval.structured.StructuredRuleChunker.Metadata;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.EffectiveStatus;
import com.zhku.knowledge.ruleagent.JdbcRuleAgentTaskStateRepository;
import com.zhku.knowledge.ruleagent.RuleAgentContract;
import com.zhku.knowledge.ruleagent.RuleAgentContract.AnswerSource;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Coverage;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Execution;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Issue;
import com.zhku.knowledge.ruleagent.RuleAgentContract.IssueKind;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Mode;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Owner;
import com.zhku.knowledge.ruleagent.RuleAgentContract.ReasonCode;
import com.zhku.knowledge.ruleagent.RuleAgentContract.ReplayCoverage;
import com.zhku.knowledge.ruleagent.RuleAgentContract.ResultEnvelope;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Subquestion;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskSnapshot;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskStatus;
import com.zhku.knowledge.ruleagent.RuleAgentRunDeadline;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.AuditEvent;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.DbTaskStatus;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStore;
import com.zhku.knowledge.testing.TestLayers;
import com.zhku.knowledge.web.streaming.JdbcSseStreamAuditRepository;
import com.zhku.knowledge.web.streaming.SseStreamAuditRepository;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Step 3 真实 PG16 并行检索与 TTFT 审计验收。
 *
 * <p>严格复用 {@link RuleHybridRetrievalTempDbTest} 的隔离临时库 + Flyway 迁移身份，
 * 只按需连接专用回环库，不读取真实供应商密钥，也不接触共享演示库。验证：
 * <ul>
 *   <li>串行与并行双路检索在真实 PG16 上逐位一致，且向量休眠时词法分支确实并发持有独立连接；</li>
 *   <li>分路超时只降级向量路，外层整轮截止点仍以 {@code TIMEOUT} 穿透，而不是被部分降级吞掉；</li>
 *   <li>{@code V31} 的 TTFT 列、SSE 审计表/索引/CHECK 约束和 JDBC 回读在 PG16 上真实成立。</li>
 * </ul>
 */
@Timeout(120)
@Tag(TestLayers.TEMPDB)
class PgHybridParallelRetrievalAndTtftTempDbTest {

    private static final Pattern ISOLATED =
            Pattern.compile("^jdbc:postgresql://127\\.0\\.0\\.1:([0-9]{4,5})/zhkuagent_rulecheck_e2e$");
    private static final String PROFILE_ID = "pg16-step3-profile-1024";
    private static final String HANDBOOK_TEXT = """
            第一编 本科生课程考核管理
            第三章 重修、补考、缓考与旷考
            第22条 公共选修课原则上不单独组织期初补考。
            第23条 学生无故不参加期末考试按旷考认定，该门课程成绩以零分记入成绩档案。
            第24条 公共选修课考核不合格的，应当参加重修并在下一学期教学系统开放窗口期内重新选课修读；
            因突发疾病或重大客观原因确实无法参加考核的，须在考前提交证明办理缓考手续。
            """;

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
        hikari.setPoolName("zhku-step3-pg16-tempdb");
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
    void cleanMutableTables() {
        jdbc.update("DELETE FROM sse_stream_audit_events");
        jdbc.update("DELETE FROM task_audit_events");
        jdbc.update("DELETE FROM rule_agent_task_idempotency");
        jdbc.update("DELETE FROM rule_agent_task");
        jdbc.update("DELETE FROM citation_audit");
        jdbc.update("DELETE FROM retrieval_index_entry");
        jdbc.update("DELETE FROM retrieval_index_run");
        jdbc.update("DELETE FROM knowledge_chunk");
        jdbc.update("DELETE FROM knowledge_source");
        jdbc.update("DELETE FROM embedding_profile");
    }

    // ------------------------------------------------------------------ 1

    @Test
    void serialAndParallelRetrievalAreBitForBitIdenticalAndDenseSleepOverlapsLexicalConnection() {
        ingestHandbook();

        PgHybridRuleRetriever serial = retriever(academicSemantic1024(), false, Duration.ofSeconds(10));
        PgHybridRuleRetriever parallel = retriever(academicSemantic1024(), true, Duration.ofSeconds(10));
        Map<String, String> expectedTopClause = Map.of(
                "公共选修课考核不合格重修有什么规定", "第二十四条",
                "第24条规定了什么", "第二十四条",
                "公共选修课能不能安排补考", "第二十二条");
        for (String query : List.of(
                "公共选修课考核不合格重修有什么规定",
                "第24条规定了什么",
                "公共选修课能不能安排补考")) {
            TimedRetrievalResult serialTimed = serial.retrieveWithTelemetry(RuleRetrievalRequest.of(query));
            TimedRetrievalResult parallelTimed = parallel.retrieveWithTelemetry(RuleRetrievalRequest.of(query));

            var expected = serialTimed.result();
            var actual = parallelTimed.result();
            assertThat(expected.passages())
                    .as("查询 %s 不得空命中，避免空集合造成等价假绿", query)
                    .isNotEmpty();
            assertThat(expected.passages().getFirst().clauseNo()).isEqualTo(expectedTopClause.get(query));
            assertThat(actual.passages()).as("查询 %s 的父条款数量必须一致", query)
                    .hasSameSizeAs(expected.passages());
            assertThat(actual.passages()).extracting(RulePassage::chunkId)
                    .containsExactlyElementsOf(expected.passages().stream().map(RulePassage::chunkId).toList());
            assertThat(actual.passages()).extracting(RulePassage::clauseNo)
                    .containsExactlyElementsOf(expected.passages().stream().map(RulePassage::clauseNo).toList());
            assertThat(actual.passages()).extracting(RulePassage::rrfScore)
                    .containsExactlyElementsOf(expected.passages().stream().map(RulePassage::rrfScore).toList());
            assertThat(actual.passages()).extracting(RulePassage::rerankScore)
                    .containsExactlyElementsOf(expected.passages().stream().map(RulePassage::rerankScore).toList());
            assertThat(actual.passages()).extracting(RulePassage::vectorRank)
                    .containsExactlyElementsOf(expected.passages().stream().map(RulePassage::vectorRank).toList());
            assertThat(actual.passages()).extracting(RulePassage::lexicalRank)
                    .containsExactlyElementsOf(expected.passages().stream().map(RulePassage::lexicalRank).toList());
            assertThat(actual.versionConflicts()).isEqualTo(expected.versionConflicts());
            assertThat(actual.hasVersionConflict()).isEqualTo(expected.hasVersionConflict());
            assertThat(actual.vectorAvailable()).isEqualTo(expected.vectorAvailable());
            assertThat(actual.lexicalAvailable()).isEqualTo(expected.lexicalAvailable());
            assertThat(actual.lexicalFallbackReason()).isEqualTo(expected.lexicalFallbackReason());
        }

        // 用带时间戳的连接追踪证明：并行时词法连接在密集嵌入休眠结束前就已打开，且父条款回溯设置了语句超时。
        // 串行时只可能出现向量维度探测连接，词法必须等休眠结束之后才开始。
        TrackingDataSource tracking = new TrackingDataSource(dataSource);
        TimedEmbeddingClient slow = new TimedEmbeddingClient(academicSemantic1024(), 120L);
        PgHybridRuleRetriever slowSerial = new PgHybridRuleRetriever(
                tracking, PROFILE_ID, slow, new NoOpRulePassageReranker(), false, Duration.ofSeconds(10));
        PgHybridRuleRetriever slowParallel = new PgHybridRuleRetriever(
                tracking, PROFILE_ID, slow, new NoOpRulePassageReranker(), true, Duration.ofSeconds(10));

        slow.clear();
        tracking.clear();
        TimedRetrievalResult serialTimed = slowSerial.retrieveWithTelemetry(RuleRetrievalRequest.of("重修"));
        long[] serialSleep = slow.lastSleep();
        long serialOpensBeforeSleepEnd = tracking.opensAtOrBefore(serialSleep[1]);

        slow.clear();
        tracking.clear();
        TimedRetrievalResult parallelTimed = slowParallel.retrieveWithTelemetry(RuleRetrievalRequest.of("重修"));
        long[] parallelSleep = slow.lastSleep();
        long parallelOpensBeforeSleepEnd = tracking.opensAtOrBefore(parallelSleep[1]);

        assertThat(serialOpensBeforeSleepEnd)
                .as("串行只允许向量维度探测连接在休眠前打开，词法必须等密集路完成")
                .isEqualTo(1L);
        assertThat(parallelOpensBeforeSleepEnd)
                .as("并行必须让词法分支在密集嵌入休眠结束前就打开自己的只读连接")
                .isGreaterThanOrEqualTo(2L);
        assertThat(parallelTimed.retrievalMs())
                .as("并行总耗时应被密集休眠覆盖，而不是叠加词法耗时")
                .isLessThanOrEqualTo(parallelTimed.telemetry().embeddingMs() + 80L);
        assertThat(serialTimed.retrievalMs())
                .as("串行总耗时至少是密集休眠与词法 SQL 之和")
                .isGreaterThanOrEqualTo(serialTimed.telemetry().embeddingMs()
                        + serialTimed.telemetry().lexicalSqlMs());
        assertThat(parallelTimed.telemetry().embeddingMs()).isGreaterThanOrEqualTo(100L);
        assertThat(parallelTimed.telemetry().vectorSqlMs()).isGreaterThanOrEqualTo(0L);
        assertThat(parallelTimed.telemetry().lexicalSqlMs()).isGreaterThanOrEqualTo(0L);
        assertThat(parallelTimed.result().passages()).extracting(RulePassage::chunkId)
                .containsExactlyElementsOf(serialTimed.result().passages().stream()
                        .map(RulePassage::chunkId).toList());
        assertThat(tracking.lastBacktrackQueryTimeout())
                .as("父条款回溯 PreparedStatement 必须绑定查询超时")
                .isPositive();

        // 追加同族另一适用年级版本，核验非空版本冲突检测在串行与并行下完全一致。
        var chunker = new StructuredRuleChunker(180);
        var ingestor = new JdbcStructuredRuleIngestor(dataSource);
        StructuredRuleDocument cohort2022 = chunker.chunkText(HANDBOOK_TEXT,
                new Metadata("student_handbook_academic", "2022.9.1", "学生手册 2022版", "学生手册",
                        "ACADEMIC_RULES", List.of("2022"), EffectiveStatus.ACTIVE,
                        "handbook-2022.txt", "d".repeat(64), "structured-parent-child-v1"));
        ingestor.ingest(cohort2022, PROFILE_ID, "synthetic", "synthetic-1024",
                academicSemantic1024(), VersionMode.COEXIST_BY_COHORT);

        var serialConflict = serial.retrieve(RuleRetrievalRequest.of("重修"));
        var parallelConflict = parallel.retrieve(RuleRetrievalRequest.of("重修"));
        assertThat(serialConflict.versionConflicts()).isNotEmpty();
        assertThat(parallelConflict.versionConflicts()).isEqualTo(serialConflict.versionConflicts());
        assertThat(parallelConflict.hasVersionConflict()).isTrue();
    }

    // ------------------------------------------------------------------ 2

    @Test
    void slowDenseBranchBeyondBranchTimeoutDegradesToLexicalWithoutThrowing() {
        ingestHandbook();
        TimedEmbeddingClient slow = new TimedEmbeddingClient(academicSemantic1024(), 900L);
        PgHybridRuleRetriever retriever = new PgHybridRuleRetriever(
                dataSource, PROFILE_ID, slow, new NoOpRulePassageReranker(), true, Duration.ofMillis(250));

        TimedRetrievalResult timed = retriever.retrieveWithTelemetry(RuleRetrievalRequest.of("重修"));
        var result = timed.result();

        assertThat(result.vectorAvailable()).as("慢向量路超时必须只降级该路").isFalse();
        assertThat(result.lexicalAvailable()).as("词法路应独立完成").isTrue();
        assertThat(result.fullyDegraded()).isFalse();
        assertThat(result.vectorFallbackReason()).isEqualTo("TIMEOUT");
        assertThat(result.passages()).as("降级后仍应返回词法证据，而不是抛错或空结果").isNotEmpty();
        assertThat(timed.telemetry().lexicalSqlMs()).isGreaterThanOrEqualTo(0L);
    }

    @Test
    void lexicalSql57014AndSlowLexicalBranchPreserveTimeoutFallbackAndDenseResults() {
        ingestHandbook();

        TrackingDataSource sqlTimeoutSource = new TrackingDataSource(dataSource, 0L, true);
        PgHybridRuleRetriever sqlTimeoutRetriever = new PgHybridRuleRetriever(
                sqlTimeoutSource, PROFILE_ID, academicSemantic1024(), new NoOpRulePassageReranker(),
                true, Duration.ofSeconds(5));
        RuleRetrievalResult sql57014Result = sqlTimeoutRetriever.retrieve(RuleRetrievalRequest.of("重修"));
        assertThat(sql57014Result.vectorAvailable()).isTrue();
        assertThat(sql57014Result.lexicalAvailable()).isFalse();
        assertThat(sql57014Result.lexicalFallbackReason()).isEqualTo("TIMEOUT");
        assertThat(sql57014Result.passages()).isNotEmpty();

        TrackingDataSource slowLexicalSource = new TrackingDataSource(dataSource, 350L, false);
        PgHybridRuleRetriever slowLexicalRetriever = new PgHybridRuleRetriever(
                slowLexicalSource, PROFILE_ID, academicSemantic1024(), new NoOpRulePassageReranker(),
                true, Duration.ofMillis(200));
        RuleRetrievalResult branchTimeoutResult = slowLexicalRetriever.retrieve(RuleRetrievalRequest.of("重修"));
        assertThat(branchTimeoutResult.vectorAvailable()).isTrue();
        assertThat(branchTimeoutResult.lexicalAvailable()).isFalse();
        assertThat(branchTimeoutResult.lexicalFallbackReason()).isEqualTo("TIMEOUT");
        assertThat(branchTimeoutResult.passages()).isNotEmpty();
    }

    @Test
    void outerDeadlineShorterThanRetrievalPropagatesRunTimeoutInsteadOfPartialDegradation() throws Exception {
        ingestHandbook();
        var context = AgentRunContext.create("外层截止点");
        RuleAgentRunDeadline deadline = startDeadline(context, Duration.ofMillis(200));
        TimedEmbeddingClient slow = new TimedEmbeddingClient(academicSemantic1024(), 1_500L);
        PgHybridRuleRetriever retriever = new PgHybridRuleRetriever(
                dataSource, PROFILE_ID, slow, new NoOpRulePassageReranker(), true, Duration.ofSeconds(5));
        long started = System.nanoTime();
        try {
            assertThatThrownBy(() -> retriever.retrieveWithTelemetry(RuleRetrievalRequest.of("重修")))
                    .as("整轮截止点必须先于分路超时生效，且不能被当作部分降级吞掉")
                    .isInstanceOf(java.util.concurrent.CancellationException.class);
            long elapsedMillis = (System.nanoTime() - started) / 1_000_000L;
            assertThat(elapsedMillis).as("必须在整轮截止点附近收口，绝不等满 1500ms 慢下游")
                    .isLessThan(1_000L);
            assertThat(context.isStopRequested()).isTrue();
            assertThat(context.stopReason()).isEqualTo(AgentStopReason.RUN_TIMEOUT);
        } finally {
            Thread.interrupted();
            deadline.close();
            Thread.interrupted();
        }
    }

    // ------------------------------------------------------------------ 3

    @Test
    void v31SchemaSseAuditRoundTripAndTaskTtftPersistenceHoldOnPg16() {
        assertV31SchemaApplied();

        JdbcSseStreamAuditRepository sseAudit = new JdbcSseStreamAuditRepository(dataSource);
        Instant now = Instant.now();
        String withTtft = "trace-pg16-sse-with-ttft";
        String withoutTtft = "trace-pg16-sse-without-ttft";
        sseAudit.append(new SseStreamAuditRepository.AuditEvent(
                UUID.randomUUID(), withTtft, "conv-with-ttft", 42L, 3L, 120L, "COMPLETED", now));
        sseAudit.append(new SseStreamAuditRepository.AuditEvent(
                UUID.randomUUID(), withoutTtft, "conv-without-ttft", null, null, 8L, "FAILED", now));

        List<SseStreamAuditRepository.AuditEvent> withTtftRows = sseAudit.listByTraceId(withTtft);
        assertThat(withTtftRows).hasSize(1);
        SseStreamAuditRepository.AuditEvent ttftRow = withTtftRows.getFirst();
        assertThat(ttftRow.ttftMs()).isEqualTo(42L);
        assertThat(ttftRow.firstEventMs()).isEqualTo(3L);
        assertThat(ttftRow.totalDurationMs()).isEqualTo(120L);
        assertThat(ttftRow.terminalStatus()).isEqualTo("COMPLETED");
        assertThat(ttftRow.conversationId()).isEqualTo("conv-with-ttft");

        SseStreamAuditRepository.AuditEvent nullRow = sseAudit.listByTraceId(withoutTtft).getFirst();
        assertThat(nullRow.ttftMs()).isNull();
        assertThat(nullRow.firstEventMs()).isNull();
        assertThat(nullRow.terminalStatus()).isEqualTo("FAILED");

        // 负 TTFT 必须由数据库 CHECK 约束拦截，而不是在应用层静默改写。
        assertThatThrownBy(() -> sseAudit.append(new SseStreamAuditRepository.AuditEvent(
                UUID.randomUUID(), "trace-pg16-negative-ttft", "conv-negative",
                -1L, 0L, 10L, "COMPLETED", Instant.now())))
                .isInstanceOf(DataIntegrityViolationException.class);

        persistTaskAuditWithTtft();
    }

    private void assertV31SchemaApplied() {
        Integer v31 = jdbc.queryForObject(
                "SELECT count(*) FROM flyway_schema_history WHERE version = '31' AND success = TRUE",
                Integer.class);
        assertThat(v31).isEqualTo(1);

        Integer ttftColumn = jdbc.queryForObject(
                "SELECT count(*) FROM information_schema.columns "
                        + "WHERE table_schema = 'public' AND table_name = 'task_audit_events' "
                        + "AND column_name = 'ttft_ms'",
                Integer.class);
        assertThat(ttftColumn).as("V31 必须给 task_audit_events 增加 ttft_ms").isEqualTo(1);

        List<String> sseColumns = jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_schema = 'public' AND table_name = 'sse_stream_audit_events'",
                String.class);
        assertThat(sseColumns).containsExactlyInAnyOrder(
                "id", "trace_id", "conversation_id", "ttft_ms", "first_event_ms",
                "total_duration_ms", "terminal_status", "created_at");

        List<String> indexes = jdbc.queryForList(
                "SELECT indexname FROM pg_indexes WHERE schemaname = 'public' "
                        + "AND tablename = 'sse_stream_audit_events'",
                String.class);
        assertThat(indexes).contains(
                "idx_sse_stream_audit_trace_id", "idx_sse_stream_audit_conv_created");

        List<String> checks = jdbc.queryForList(
                "SELECT pg_get_constraintdef(oid) FROM pg_constraint "
                        + "WHERE conrelid = 'public.sse_stream_audit_events'::regclass AND contype = 'c'",
                String.class);
        assertThat(checks).anyMatch(definition -> definition.contains("ttft_ms") && definition.contains(">= 0"));
        assertThat(checks).anyMatch(definition -> definition.contains("first_event_ms") && definition.contains(">= 0"));
        assertThat(checks).anyMatch(definition -> definition.contains("total_duration_ms") && definition.contains(">= 0"));
    }

    private void persistTaskAuditWithTtft() {
        var repository = new JdbcRuleAgentTaskStateRepository(
                dataSource, new DataSourceTransactionManager(dataSource));
        Instant now = Instant.now();
        Owner owner = new Owner(UUID.randomUUID(), UUID.randomUUID());
        String traceId = "trace-pg16-task-ttft";
        var created = repository.createTask(
                owner, "第24条规定了什么？", UUID.randomUUID().toString(), "a".repeat(64),
                Map.of(), now.plus(Duration.ofHours(1)), 0, RuleAgentTaskStore.DEFAULT_LIMITS, traceId, now);
        UUID taskId = created.accepted().taskId();
        UUID turnId = created.accepted().turnId();
        UUID runId = created.accepted().runId();
        var claimed = repository.claimForExecution(
                taskId, runId, created.createdTask().dbVersion(), Duration.ofSeconds(60), now, traceId)
                .orElseThrow();

        Issue issue = new Issue("issue1", IssueKind.DATA_GAP, ReasonCode.RETRIEVAL_NO_MATCH,
                "测试环境缺少可引用的生效规则原文。", "请补充已审核的规则原文后重试。");
        Subquestion item = new Subquestion("q1", Coverage.NONE, List.of(), List.of(issue), List.of());
        ResultEnvelope envelope = new ResultEnvelope(
                claimed.snapshotVersion(), runId, "pg16-step3", "2025.9.2",
                Coverage.NONE, List.of(item), List.of(), List.of());
        Execution execution = new Execution(Mode.ONLINE, 0, 0, false,
                AnswerSource.NONE, ReplayCoverage.NOT_APPLICABLE);
        TaskSnapshot snapshot = new TaskSnapshot(
                RuleAgentContract.SCHEMA_VERSION, taskId, turnId, runId, claimed.snapshotVersion(),
                TaskStatus.RESOLVED, AgentRunState.SUCCEEDED, true, envelope, null, execution);

        boolean completed = repository.completeExecution(
                taskId, runId, claimed.dbVersion(), DbTaskStatus.RESOLVED, snapshot,
                null, null, 0, 0, null, traceId, 42L, null,
                "{\"ttft_ms\":37,\"retrieval_ms\":11}", now);
        assertThat(completed).isTrue();

        List<AuditEvent> events = repository.listAuditEventsByTraceId(traceId);
        assertThat(events).isNotEmpty();
        AuditEvent completion = events.getLast();
        assertThat(completion.eventType()).isEqualTo("TASK_COMPLETED");
        assertThat(completion.ttftMs()).isEqualTo(37L);
        assertThat(completion.detailJson()).contains("\"ttft_ms\":37");

        Long stored = jdbc.queryForObject(
                "SELECT ttft_ms FROM task_audit_events WHERE trace_id = ? AND event_type = 'TASK_COMPLETED'",
                Long.class, traceId);
        assertThat(stored).isEqualTo(37L);
    }

    // ------------------------------------------------------------------ harness

    private void ingestHandbook() {
        var chunker = new StructuredRuleChunker(180);
        var ingestor = new JdbcStructuredRuleIngestor(dataSource);
        StructuredRuleDocument handbook = chunker.chunkText(HANDBOOK_TEXT,
                new Metadata("student_handbook_academic", "2025.9.2", "学生手册 2025版", "学生手册",
                        "ACADEMIC_RULES", List.of("ALL"), EffectiveStatus.ACTIVE,
                        "handbook-2025.txt", "c".repeat(64), "structured-parent-child-v1"));
        ingestor.ingest(handbook, PROFILE_ID, "synthetic", "synthetic-1024",
                academicSemantic1024(), VersionMode.COEXIST_BY_COHORT);
    }

    private PgHybridRuleRetriever retriever(EmbeddingClient embedding, boolean parallel, Duration branchTimeout) {
        return new PgHybridRuleRetriever(dataSource, PROFILE_ID, embedding,
                new NoOpRulePassageReranker(), parallel, branchTimeout);
    }

    /**
     * 通过包内受保护生命周期启动外层截止点：{@code start()} 与构造器在生产包内不可见，
     * 这里刻意用反射建立与 {@code RuleAgentTaskStore} 相同的运行区间，避免为测试放宽生产可见性。
     */
    private static RuleAgentRunDeadline startDeadline(AgentRunContext context, Duration budget) throws Exception {
        Constructor<RuleAgentRunDeadline> constructor =
                RuleAgentRunDeadline.class.getDeclaredConstructor(AgentRunContext.class, Duration.class);
        constructor.setAccessible(true);
        RuleAgentRunDeadline deadline = constructor.newInstance(context, budget);
        Method start = RuleAgentRunDeadline.class.getDeclaredMethod("start");
        start.setAccessible(true);
        start.invoke(deadline);
        return deadline;
    }

    private static void sleepIgnoringInterrupts(long millis) {
        long deadline = System.nanoTime() + Duration.ofMillis(millis).toNanos();
        long remaining = millis;
        while (remaining > 0) {
            try {
                Thread.sleep(remaining);
                return;
            } catch (InterruptedException ignored) {
                long left = deadline - System.nanoTime();
                if (left <= 0) {
                    return;
                }
                remaining = Duration.ofNanos(left).toMillis() + 1;
            }
        }
    }

    /** 记录连接打开/关闭及回溯超时的代理数据源，并支持对词法 SQL 注入超时演练。 */
    @Test
    void stopAfterFirstHnswSet() throws Exception {
        stopAtJdbcBoundary("hnsw");
    }

    // Hold the real driver boundary until the owner has dispatched cancellation.
    // A branch waits for owner exit, so Future cancellation cannot race the assertion.
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"lexical", "vector", "commit", "rollback"})
    void stopAtJdbcBoundary(String site) throws Exception {
        ingestHandbook();
        var probe = new TrackingDataSource(dataSource);
        var context = AgentRunContext.create("jdbc-stop");
        var active = new java.util.concurrent.atomic.AtomicReference<RuleAgentRunDeadline>();
        var outcome = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        var owner = Thread.ofVirtual().name("stop-owner").unstarted(() -> {
            try (var deadline = startDeadline(context, Duration.ofSeconds(20))) {
                active.set(deadline);
                var embedding = new TimedEmbeddingClient(academicSemantic1024(), 0);
                var reranker = new NoOpRulePassageReranker();
                var retriever = site.equals("hnsw")
                        ? new PgHybridRuleRetriever(probe, PROFILE_ID, embedding, reranker, 60,
                                new PgHybridRuleRetriever.RetrievalOptions(true, true, true, true))
                        : new PgHybridRuleRetriever(probe, PROFILE_ID, embedding, reranker, true, Duration.ofSeconds(10));
                retriever.retrieveWithTelemetry(RuleRetrievalRequest.of("重修"));
            } catch (Throwable ex) {
                outcome.set(ex);
            }
        });
        Method interrupt = RuleAgentRunDeadline.class.getDeclaredMethod("interruptWorker");
        interrupt.setAccessible(true);
        var gate = new Gate(site);
        probe.gate = gate;
        owner.start();
        try {
            assertThat(gate.ready.await(12, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(context.requestStop(AgentStopReason.USER_REQUEST)).isTrue();
            interrupt.invoke(active.get());
            if (gate.worker != owner) assertThat(owner.join(Duration.ofSeconds(3))).isTrue();
        } finally {
            gate.release.countDown();
        }
        assertThat(owner.join(Duration.ofSeconds(4))).isTrue();
        assertThat(gate.worker.join(Duration.ofSeconds(4))).isTrue();
        System.out.printf("boundary=%s worker=%s exited=%s interruptedInside=%s returned=%s owner=%s%n",
                site, gate.worker.getName(), !gate.worker.isAlive(), gate.interrupted, gate.returned, outcome.get());
        for (var worker : gate.borrowers) assertThat(worker.join(Duration.ofSeconds(4))).isTrue();
        assertThat(dataSource.getHikariPoolMXBean().getActiveConnections()).isZero();
        assertThat(gate.interrupted).isFalse();
        if (site.equals("hnsw")) assertThat(gate.setCount).hasValue(1);
        assertThat(gate.cleanReturn).isTrue();
        assertThat(gate.returned).isTrue();
        assertThat(outcome.get()).isInstanceOf(java.util.concurrent.CancellationException.class);
        assertThat(context.stopReason()).isEqualTo(AgentStopReason.USER_REQUEST);
        assertThat(jdbc.queryForObject("SELECT 1", Integer.class)).isOne();
    }

    private static final class Gate {
        final String site;
        final java.util.concurrent.CountDownLatch ready = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        volatile Thread worker;
        volatile boolean interrupted;
        volatile boolean returned;
        volatile boolean cleanReturn;
        final AtomicInteger setCount = new AtomicInteger();
        final List<Thread> borrowers = new CopyOnWriteArrayList<>();

        Gate(String site) { this.site = site; }

        void pause() {
            worker = Thread.currentThread();
            ready.countDown();
            while (true) {
                try {
                    if (!release.await(6, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("gate");
                    break;
                } catch (InterruptedException ex) {
                    interrupted = true;
                }
            }
            if (interrupted) worker.interrupt();
        }
    }

    private static final class TrackingDataSource implements DataSource {
        private Gate gate;
        private final DataSource delegate;
        private final List<long[]> intervals = new CopyOnWriteArrayList<>();
        private final long lexicalSqlDelayMs;
        private final boolean throwLexical57014;
        private final AtomicInteger lastBacktrackQueryTimeout = new AtomicInteger();

        private TrackingDataSource(DataSource delegate) {
            this(delegate, 0L, false);
        }

        private TrackingDataSource(DataSource delegate, long lexicalSqlDelayMs, boolean throwLexical57014) {
            this.delegate = delegate;
            this.lexicalSqlDelayMs = lexicalSqlDelayMs;
            this.throwLexical57014 = throwLexical57014;
        }

        void clear() {
            intervals.clear();
            lastBacktrackQueryTimeout.set(0);
        }

        long opensAtOrBefore(long nanos) {
            return intervals.stream().filter(interval -> interval[0] <= nanos).count();
        }

        int lastBacktrackQueryTimeout() {
            return lastBacktrackQueryTimeout.get();
        }

        @Override
        public Connection getConnection() throws SQLException {
            return track(delegate.getConnection());
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return track(delegate.getConnection(username, password));
        }

        private Connection track(Connection raw) throws SQLException {
            long[] interval = {System.nanoTime(), 0L};
            intervals.add(interval);
            AtomicBoolean closed = new AtomicBoolean();
            if (gate != null) gate.borrowers.add(Thread.currentThread());
            var backtrack = new AtomicBoolean();
            return (Connection) Proxy.newProxyInstance(
                    Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                    (proxy, method, args) -> {
                        if (gate != null && gate.site.equals("hnsw") && method.getName().equals("createStatement")) {
                            var statement = (java.sql.Statement) invokeTarget(raw, method, args);
                            return Proxy.newProxyInstance(java.sql.Statement.class.getClassLoader(),
                                    new Class<?>[]{java.sql.Statement.class}, (target, action, parameters) -> {
                                        Object result = invokeTarget(statement, action, parameters);
                                        if (action.getName().equals("execute")) {
                                            String sql = (String) parameters[0];
                                            if (sql.startsWith("SET LOCAL hnsw.")) {
                                                gate.setCount.incrementAndGet();
                                                gate.returned = true;
                                                gate.pause();
                                            } else if (sql.startsWith("SET LOCAL enable_")) {
                                                gate.setCount.incrementAndGet();
                                            }
                                        }
                                        return result;
                                    });
                        }
                        if (gate != null && backtrack.get() && gate.site.equals(method.getName())) {
                            gate.pause();
                            Object result = invokeTarget(raw, method, args);
                            gate.returned = true;
                            return result;
                        }
                        if ("close".equals(method.getName())) {
                            if (closed.compareAndSet(false, true)) {
                                interval[1] = System.nanoTime();
                                boolean target = gate != null && gate.worker == Thread.currentThread();
                                boolean clean = target && !Thread.currentThread().isInterrupted()
                                        && raw.getAutoCommit() && !raw.isReadOnly();
                                raw.close();
                                if (target) gate.cleanReturn = clean && !Thread.currentThread().isInterrupted();
                            }
                            return null;
                        }
                        if ("isClosed".equals(method.getName()) && closed.get()) {
                            return true;
                        }
                        if ("prepareStatement".equals(method.getName())
                                && args != null && args.length > 0 && args[0] instanceof String sql) {
                            PreparedStatement statement = (PreparedStatement) invokeTarget(raw, method, args);
                            backtrack.set(sql.contains("LEFT JOIN knowledge_chunk parent"));
                            return wrapPreparedStatement(statement, sql);
                        }
                        return invokeTarget(raw, method, args);
                    });
        }

        private PreparedStatement wrapPreparedStatement(PreparedStatement raw, String sql) {
            boolean isLexical = sql.contains("lexical_tsv");
            boolean isBacktrack = sql.contains("LEFT JOIN knowledge_chunk parent");
            return (PreparedStatement) Proxy.newProxyInstance(
                    PreparedStatement.class.getClassLoader(), new Class<?>[]{PreparedStatement.class},
                    (proxy, method, args) -> {
                        if (gate != null && "executeQuery".equals(method.getName())) {
                            if ((isLexical && gate.site.equals("lexical"))
                                    || (sql.contains("<=>") && gate.site.equals("vector"))) {
                                gate.pause();
                                Object result = invokeTarget(raw, method, args);
                                gate.returned = true;
                                return result;
                            }
                            if (isBacktrack && gate.site.equals("rollback")) {
                                try (var rows = raw.executeQuery()) { rows.next(); }
                                throw new SQLException("force rollback", "XX000");
                            }
                        }
                        if (isBacktrack && "setQueryTimeout".equals(method.getName())
                                && args != null && args.length == 1 && args[0] instanceof Integer timeout) {
                            lastBacktrackQueryTimeout.set(timeout);
                        }
                        if (isLexical && "executeQuery".equals(method.getName())) {
                            if (throwLexical57014) {
                                throw new SQLException("canceling statement due to statement timeout", "57014");
                            }
                            if (lexicalSqlDelayMs > 0L) {
                                sleepIgnoringInterrupts(lexicalSqlDelayMs);
                            }
                        }
                        return invokeTarget(raw, method, args);
                    });
        }

        private static Object invokeTarget(Object target, Method method, Object[] args) throws Throwable {
            try {
                return method.invoke(target, args);
            } catch (InvocationTargetException failure) {
                throw failure.getCause();
            }
        }

        @Override
        public java.io.PrintWriter getLogWriter() throws SQLException {
            return delegate.getLogWriter();
        }

        @Override
        public void setLogWriter(java.io.PrintWriter out) throws SQLException {
            delegate.setLogWriter(out);
        }

        @Override
        public void setLoginTimeout(int seconds) throws SQLException {
            delegate.setLoginTimeout(seconds);
        }

        @Override
        public int getLoginTimeout() throws SQLException {
            return delegate.getLoginTimeout();
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            return delegate.getParentLogger();
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            return delegate.unwrap(iface);
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) throws SQLException {
            return delegate.isWrapperFor(iface);
        }
    }

    /** 记录每次嵌入休眠区间的 1024 维离线向量器，用于核验并行重叠而非依赖墙钟猜测。 */
    private static final class TimedEmbeddingClient implements EmbeddingClient {
        private final EmbeddingClient delegate;
        private final long delayMillis;
        private final List<long[]> sleeps = new CopyOnWriteArrayList<>();

        private TimedEmbeddingClient(EmbeddingClient delegate, long delayMillis) {
            this.delegate = delegate;
            this.delayMillis = delayMillis;
        }

        @Override
        public float[] embed(String text) {
            long start = System.nanoTime();
            sleepIgnoringInterrupts(delayMillis);
            sleeps.add(new long[]{start, System.nanoTime()});
            return delegate.embed(text);
        }

        @Override
        public int dimensions() {
            return delegate.dimensions();
        }

        void clear() {
            sleeps.clear();
        }

        long[] lastSleep() {
            return sleeps.getLast();
        }
    }

    /** 确定性离线 1024 维特征向量器：把重修/补考/旷考/缓考映射到正交轴并做 L2 归一化。 */
    private static EmbeddingClient academicSemantic1024() {
        return new EmbeddingClient() {
            @Override
            public float[] embed(String text) {
                String header = "";
                String body = text;
                if (text.startsWith("[")) {
                    int newline = text.indexOf('\n');
                    if (newline > 0) {
                        header = text.substring(0, newline);
                        body = text.substring(newline + 1);
                    }
                }
                float[] v = new float[1024];
                v[0] = 0.05f;
                v[10] += topicWeight(header, body, "重修", 1.0f);
                v[20] += topicWeight(header, body, "补考", 1.0f);
                v[30] += topicWeight(header, body, "旷考", 1.0f);
                v[40] += topicWeight(header, body, "缓考", 1.0f);
                if (body.contains("第二十四条") || body.contains("第24条")) {
                    v[60] += 0.8f;
                } else if (header.contains("第二十四条") || header.contains("第24条")) {
                    v[60] += 0.2f;
                }
                double norm = 0.0;
                for (float value : v) {
                    norm += value * value;
                }
                float inv = (float) (1.0 / Math.sqrt(norm));
                for (int i = 0; i < v.length; i++) {
                    v[i] *= inv;
                }
                return v;
            }

            private float topicWeight(String header, String body, String keyword, float bodyWeight) {
                if (body.contains(keyword)) {
                    return bodyWeight;
                }
                return header.contains(keyword) ? 0.2f : 0.0f;
            }

            @Override
            public int dimensions() {
                return 1024;
            }
        };
    }
}
