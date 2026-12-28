package com.zhku.knowledge.ruleagent;

import com.zhku.knowledge.testing.TestLayers;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import com.zhku.agent.agent.runtime.AgentRunContext;
import com.zhku.agent.agent.runtime.AgentRunObservationDispatcher;
import com.zhku.agent.agent.runtime.AgentRunState;
import com.zhku.agent.agent.runtime.AgentStopReason;
import com.zhku.agent.agent.runtime.contract.AgentRunEvent;
import com.zhku.knowledge.ZhkuDatabaseTestConfig;
import com.zhku.knowledge.ZhkuFlywayTestSupport;
import com.zhku.knowledge.retrieval.RetrievedChunk;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.CandidateScore;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.RetrievalTelemetry;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.TimedRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalPort;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.ruleagent.RuleAgentContract.AnswerSource;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Ask;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Cancel;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Claim;
import com.zhku.knowledge.ruleagent.RuleAgentContract.ConditionSource;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Coverage;
import com.zhku.knowledge.ruleagent.RuleAgentContract.CreateTask;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Evidence;
import com.zhku.knowledge.ruleagent.RuleAgentContract.EvidenceRelation;
import com.zhku.knowledge.ruleagent.RuleAgentContract.EvidenceRole;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Execution;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Finish;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Message;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Mode;
import com.zhku.knowledge.ruleagent.RuleAgentContract.NextAction;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Owner;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Proposal;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Read;
import com.zhku.knowledge.ruleagent.RuleAgentContract.ReasonCode;
import com.zhku.knowledge.ruleagent.RuleAgentContract.ReplayCoverage;
import com.zhku.knowledge.ruleagent.RuleAgentContract.ResultEnvelope;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Search;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Subquestion;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskSnapshot;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskStatus;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.AuditEvent;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.DbTaskStatus;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.ReliabilityConfig;
import com.zhku.knowledge.rulecheck.RuleCheckApplicationService;
import com.zhku.knowledge.rulecheck.RuleCheckApplicabilityGuard;
import com.zhku.knowledge.rulecheck.RuleCheckEvidenceSnapshot;
import com.zhku.knowledge.rulecheck.RuleCheckRuleTemplate;
import com.zhku.knowledge.rulecheck.RuleCheckRuntimeSettings;
import com.zhku.knowledge.rulecheck.RuleCheckTopicGuard;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static org.assertj.core.api.Assertions.*;

/**
 * PR 1 P0 可靠性底座真实 PostgreSQL 16 临时库集成测试。
 *
 * <p>为什么不合并进 {@link RuleAgentTaskReliabilityJdbcTest}：
 * <ul>
 *   <li>H2 版本保留为无外部依赖的离线快速单测，确保任意开发机均可在零 Docker 条件下秒级回归；</li>
 *   <li>本类专用于真实 PG16 专用临时库（{@code 127.0.0.1:<非54329>/zhkuagent_rulecheck_e2e}），
 *       在迁移前先证明为空库，再通过 {@link ZhkuFlywayTestSupport#migrate} 执行完整 {@code V1}–{@code V27}，
 *       用于实证 SQL 方言、唯一约束 {@code 23505}、连接释放与僵尸租约回收 CAS 在真实 PG16 上的行为。</li>
 * </ul>
 */
@Timeout(60)
@Tag(TestLayers.TEMPDB)
class RuleAgentTaskReliabilityTempDbTest {

    private static final Pattern ISOLATED =
            Pattern.compile("^jdbc:postgresql://127\\.0\\.0\\.1:([0-9]{4,5})/zhkuagent_rulecheck_e2e$");

    private static HikariDataSource dataSource;
    private static JdbcTemplate jdbc;

    private final AtomicReference<Instant> clockNow = new AtomicReference<>(Instant.parse("2026-11-27T08:00:00Z"));
    private final Clock clock = new Clock() {
        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return clockNow.get();
        }
    };

    private Owner owner;
    private DataSourceTransactionManager txManager;
    private JdbcRuleAgentTaskStateRepository repository;
    private BoundedVirtualTaskExecutor executor;

    /** 在任何连接/迁移动作前严格核对只允许回环专用临时库，硬拒绝 54329 演示库与其他扩展 URL。 */
    static void verifyIsolatedTarget(String url) {
        ZhkuDatabaseTestConfig.verifyTarget(url);
        var matcher = ISOLATED.matcher(url);
        assertThat(matcher.matches()).as("必须使用专用回环临时库 zhkuagent_rulecheck_e2e").isTrue();
        assertThat(Integer.parseInt(matcher.group(1))).as("拒绝原演示库端口 54329").isNotEqualTo(54329);
    }

    @BeforeAll
    static void migrateCleanTempDb() {
        String url = System.getProperty("zhku.db.url", System.getenv("ZHKU_DB_URL"));
        Assumptions.assumeTrue(url != null && !url.isBlank(),
                "未提供 zhku.db.url / ZHKU_DB_URL：专用 PG16 临时库未配置，本项未验证");
        verifyIsolatedTarget(url);

        // 通过统一凭证入口读取，防止通过命令行参数 -Dzhku.db.password 注入或泄露密钥。
        String password = ZhkuDatabaseTestConfig.databasePassword();
        Assumptions.assumeTrue(password != null && !password.isBlank(),
                "缺少环境变量 ZHKU_DB_PASSWORD：本项未验证");

        HikariConfig hikari = new HikariConfig();
        hikari.setJdbcUrl(url);
        hikari.setUsername("zhkuagent");
        hikari.setPassword(password);
        hikari.setMaximumPoolSize(12);
        hikari.setPoolName("zhku-p0-pg16-tempdb");
        dataSource = new HikariDataSource(hikari);
        jdbc = new JdbcTemplate(dataSource);

        // 先证明专用临时库为空，再执行完整 V1-V27 迁移，避免复用脏库掩盖增量 DDL/索引缺陷。
        Integer preMigrationTables = jdbc.queryForObject(
                "SELECT count(*) FROM information_schema.tables "
                        + "WHERE table_schema NOT IN ('pg_catalog','information_schema')",
                Integer.class);
        assertThat(preMigrationTables).as("PG16 专用临时库在迁移前必须为空库").isZero();

        ZhkuFlywayTestSupport.migrate(url, "zhkuagent", password);
    }

    @AfterAll
    static void closeDataSource() {
        if (dataSource != null) {
            dataSource.close();
            dataSource = null;
            jdbc = null;
        }
    }

    @BeforeEach
    void setUp() {
        clockNow.set(Instant.parse("2026-11-27T08:00:00Z"));
        owner = new Owner(UUID.randomUUID(), UUID.randomUUID());
        // 仅清理 P0 业务表与主体容量锁行，保留 V1-V29 迁移结构、flyway_schema_history
        // 以及 GLOBAL 锁种子行；删除 GLOBAL 会让后续创建显式失败而不是验证真实并发语义。
        jdbc.update("DELETE FROM task_audit_events");
        jdbc.update("DELETE FROM rule_agent_task_idempotency");
        jdbc.update("DELETE FROM rule_agent_task");
        jdbc.update("DELETE FROM rule_agent_capacity_lock WHERE scope_key <> 'GLOBAL'");

        txManager = new DataSourceTransactionManager(dataSource);
        repository = new JdbcRuleAgentTaskStateRepository(dataSource, txManager);
        executor = new BoundedVirtualTaskExecutor(4, 16);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (executor != null) {
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void fullV1ToV27FlywayMigrationCreatesReliabilitySchemaOnPostgres16() {
        Integer v24Applied = jdbc.queryForObject(
                "SELECT count(*) FROM flyway_schema_history WHERE version = '24' AND success = TRUE",
                Integer.class);
        assertThat(v24Applied).as("Flyway V24 必须在 PG16 上成功落盘").isEqualTo(1);

        Integer v26Applied = jdbc.queryForObject(
                "SELECT count(*) FROM flyway_schema_history WHERE version = '26' AND success = TRUE",
                Integer.class);
        assertThat(v26Applied).as("Flyway V26 必须在 PG16 上成功落盘").isEqualTo(1);

        Integer v27Applied = jdbc.queryForObject(
                "SELECT count(*) FROM flyway_schema_history WHERE version = '27' AND success = TRUE",
                Integer.class);
        assertThat(v27Applied).isEqualTo(1);

        Integer v28Applied = jdbc.queryForObject(
                "SELECT count(*) FROM flyway_schema_history WHERE version = '28' AND success = TRUE",
                Integer.class);
        assertThat(v28Applied).as("Flyway V28 孤儿排队索引迁移必须在 PG16 上成功落盘").isEqualTo(1);

        Integer v29Applied = jdbc.queryForObject(
                "SELECT count(*) FROM flyway_schema_history WHERE version = '29' AND success = TRUE",
                Integer.class);
        assertThat(v29Applied).as("Flyway V29 容量锁迁移必须在 PG16 上成功落盘").isEqualTo(1);

        Integer versionedCount = jdbc.queryForObject(
                "SELECT count(*) FROM flyway_schema_history WHERE version IS NOT NULL AND success = TRUE",
                Integer.class);
        assertThat(versionedCount).as("完整 V1-V29 版本化迁移记录应全部成功").isGreaterThanOrEqualTo(22);

        List<String> tables = jdbc.queryForList(
                "SELECT table_name FROM information_schema.tables "
                        + "WHERE table_schema = 'public' "
                        + "AND table_name IN ('rule_agent_task', 'rule_agent_task_idempotency', "
                        + "'task_audit_events', 'rule_agent_capacity_lock')",
                String.class);
        assertThat(tables).containsExactlyInAnyOrder(
                "rule_agent_task", "rule_agent_task_idempotency", "task_audit_events",
                "rule_agent_capacity_lock");

        Integer globalLockSeed = jdbc.queryForObject(
                "SELECT count(*) FROM rule_agent_capacity_lock WHERE scope_key = 'GLOBAL'",
                Integer.class);
        assertThat(globalLockSeed).as("V29 必须植入 GLOBAL 容量锁种子行").isEqualTo(1);

        List<String> taskV26Cols = jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_schema = 'public' AND table_name = 'rule_agent_task' "
                        + "AND column_name IN ('started_at', 'finished_at', 'final_coverage')",
                String.class);
        assertThat(taskV26Cols).containsExactlyInAnyOrder("started_at", "finished_at", "final_coverage");

        List<String> auditV26Cols = jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_schema = 'public' AND table_name = 'task_audit_events' "
                        + "AND column_name IN ('turn_id', 'run_id')",
                String.class);
        assertThat(auditV26Cols).containsExactlyInAnyOrder("turn_id", "run_id");

        String uniqueConstraintType = jdbc.queryForObject(
                "SELECT contype::text FROM pg_constraint WHERE conname = 'uq_rule_agent_task_idempotency'",
                String.class);
        assertThat(uniqueConstraintType).as("幂等联合唯一约束 uq_rule_agent_task_idempotency 必须存在").isEqualTo("u");

        List<String> indexes = jdbc.queryForList(
                "SELECT indexname FROM pg_indexes WHERE schemaname = 'public' "
                        + "AND tablename IN ('rule_agent_task', 'rule_agent_task_idempotency', 'task_audit_events')",
                String.class);
        assertThat(indexes).containsAll(List.of(
                "idx_rule_agent_task_reaper",
                "idx_rule_agent_task_queued_cancel",
                "idx_rule_agent_task_queued_orphan",
                "idx_rule_agent_task_owner",
                "idx_rule_agent_task_idem_expires",
                "idx_task_audit_events_task_created",
                "idx_task_audit_events_trace_id",
                "idx_task_audit_events_task_turn_seq"));

        String seqIsIdentity = jdbc.queryForObject(
                "SELECT is_identity FROM information_schema.columns "
                        + "WHERE table_schema = 'public' AND table_name = 'task_audit_events' AND column_name = 'seq'",
                String.class);
        assertThat(seqIsIdentity).isEqualTo("YES");

        String leaseColumnType = jdbc.queryForObject(
                "SELECT data_type FROM information_schema.columns "
                        + "WHERE table_schema = 'public' AND table_name = 'rule_agent_task' AND column_name = 'lease_expires_at'",
                String.class);
        assertThat(leaseColumnType).isEqualTo("timestamp with time zone");
    }

    @Test
    void v26SingleSqlAggregatesCoverageStagePercentilesThreeModelTokensAndInterceptStagesOnPostgres16() throws Exception {
        UUID src = UUID.randomUUID();
        UUID chunk1 = UUID.randomUUID();
        UUID chunkWeak = UUID.randomUUID();
        String body1 = "第二十三条 学生无故不参加期末考试按旷考认定，成绩以零分记入成绩档案，不得参加正常补考。";
        String hash1 = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(body1.getBytes(StandardCharsets.UTF_8)));
        RulePassage p1 = new RulePassage(
                chunk1, chunk1, src, "学生手册", "student_handbook_academic", "2025.9.2",
                List.of("ALL"), "第二十三条", "第三章 > 第二十三条", "第1页", 1,
                body1, body1, hash1, 0.033, 0.94, 1, 1);
        RulePassage pWeak = new RulePassage(
                chunkWeak, chunkWeak, src, "学生手册", "student_handbook_academic", "2025.9.2",
                List.of("ALL"), "第二条", "总则 > 第二条", "第1页", 1,
                "第二条 本规定适用于全日制本科生。", "第二条 本规定适用于全日制本科生。", hash1, 0.015, 0.06, 5, null);

        RuleRetrievalPort retriever = req -> {
            if (req.query().contains("租房")) {
                return new TimedRetrievalResult(
                        new RuleRetrievalResult(List.of(pWeak), List.of(), true, true, true, false, null),
                        14L, 26L,
                        new RetrievalTelemetry(10L, 2L, 2L, 0L, 0L, 1, 0, 1,
                                "text-embedding-v4", 15, 15, "qwen3-rerank", 80, 0, 80,
                                Map.of(chunkWeak, new CandidateScore(0.65, null))));
            }
            return new TimedRetrievalResult(
                    new RuleRetrievalResult(List.of(p1), List.of(), true, true, true, false, "FALLBACK_MODEL:qwen3-rerank"),
                    30L, 60L,
                    new RetrievalTelemetry(18L, 6L, 4L, 2L, 1L, 8, 6, 4,
                            "text-embedding-v4", 20, 20, "qwen3-rerank", 120, 0, 120,
                            Map.of(chunk1, new CandidateScore(0.12, 8.5))));
        };

        AtomicInteger partialRetrySeq = new AtomicInteger();
        RuleChatClient chatClient = new RuleChatClient() {
            @Override
            public ChatResponse complete(ChatRequest req) {
                if (req.userPrompt().contains("部分覆盖")) {
                    int attempt = partialRetrySeq.incrementAndGet();
                    if (attempt == 1) {
                        return new ChatResponse("""
                                {"decision":"ANSWER","claims":[{"statement":"第九十九条编造","spanIds":["P1-S99"]}],"unaddressed_gaps":[]}
                                """, "qwen-plus", new TokenUsage(100, 20, 120), 90L, "stop");
                    }
                    return new ChatResponse("""
                            {
                              "decision":"ANSWER",
                              "claims":[{
                                "statement":"旷考成绩以零分记入成绩档案，不得参加正常补考。",
                                "spanIds":["P1-S1"]
                              }],
                              "unaddressed_gaps":["未覆盖奖学金扣分细则"]
                            }
                            """, "qwen-plus", new TokenUsage(150, 30, 180), 110L, "stop");
                }
                return new ChatResponse("""
                        {
                          "decision":"ANSWER",
                          "claims":[{
                            "statement":"旷考成绩以零分记入成绩档案，不得参加正常补考。",
                            "spanIds":["P1-S1"]
                          }],
                          "unaddressed_gaps":[]
                        }
                        """, "qwen-plus", new TokenUsage(200, 40, 240), 150L, "stop");
            }

            @Override
            public String model() {
                return "qwen-plus";
            }
        };

        var manualQueue = new java.util.concurrent.ConcurrentLinkedQueue<Runnable>();
        var factory = new HybridOnlineRuleAgentFactory(
                retriever, chatClient, HybridOnlinePipelineConfig.defaults(),
                "qwen3.7-text-embedding-flash", "qwen3.7-text-rerank");

        Instant t0 = Instant.parse("2026-11-30T10:00:00Z");
        try (var store = new RuleAgentTaskStore(
                manualQueue::add, factory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                repository, ReliabilityConfig.defaults())) {
            // Task 1: COMPLETE (queueWait = 400ms, chat = 240, embed = 20, rerank = 120)
            clockNow.set(t0);
            store.create(owner, new CreateTask("无故旷考怎么处理？", UUID.randomUUID()), "idem-agg-1", "trace-agg-1");
            clockNow.set(t0.plusMillis(400L));
            manualQueue.poll().run();

            // Task 2: PARTIAL with 1 VERIFICATION_RETRY (queueWait = 800ms, chat = 120 + 180 = 300, embed = 20, rerank = 120)
            clockNow.set(t0.plusSeconds(1));
            store.create(owner, new CreateTask("部分覆盖旷考和奖学金扣分怎么处理？", UUID.randomUUID()), "idem-agg-2", "trace-agg-2");
            clockNow.set(t0.plusSeconds(1).plusMillis(800L));
            manualQueue.poll().run();

            // Task 3: FAST_ABSTAIN_LOW_RERANK (queueWait = 200ms, chat = 0, embed = 15, rerank = 80)
            clockNow.set(t0.plusSeconds(2));
            store.create(owner, new CreateTask("校外租房押金备案平台在哪？", UUID.randomUUID()), "idem-agg-3", "trace-agg-3");
            clockNow.set(t0.plusSeconds(2).plusMillis(200L));
            manualQueue.poll().run();
        }

        // 单条 SQL 聚合：覆盖度占比 + 分阶段 P50/P95 + 三模型真实无重复 Token 成本 + intercept_stage 分布
        String singleAggregationSql = """
                WITH task_stats AS (
                    SELECT
                        COUNT(*) AS total_tasks,
                        COUNT(*) FILTER (WHERE final_coverage = 'COMPLETE') AS complete_tasks,
                        COUNT(*) FILTER (WHERE final_coverage = 'PARTIAL') AS partial_tasks,
                        COUNT(*) FILTER (WHERE final_coverage = 'NONE') AS abstain_or_none_tasks,
                        COUNT(*) FILTER (WHERE started_at IS NOT NULL AND finished_at IS NOT NULL) AS timed_tasks
                    FROM rule_agent_task
                ),
                queue_stats AS (
                    SELECT
                        percentile_cont(0.50) WITHIN GROUP (ORDER BY latency_ms) AS queue_p50_ms,
                        percentile_cont(0.95) WITHIN GROUP (ORDER BY latency_ms) AS queue_p95_ms
                    FROM task_audit_events
                    WHERE event_type = 'TASK_CLAIMED'
                ),
                turn_events AS (
                    SELECT
                        event_type,
                        detail_json::jsonb AS d,
                        CASE WHEN token_usage_json IS NOT NULL THEN token_usage_json::jsonb ELSE NULL END AS tu
                    FROM task_audit_events
                    WHERE turn_id IS NOT NULL AND run_id IS NOT NULL
                ),
                stage_and_tokens AS (
                    SELECT
                        percentile_cont(0.50) WITHIN GROUP (ORDER BY (d->>'retrieval_ms')::double precision)
                            FILTER (WHERE d ? 'retrieval_ms') AS retrieval_p50_ms,
                        percentile_cont(0.95) WITHIN GROUP (ORDER BY (d->>'retrieval_ms')::double precision)
                            FILTER (WHERE d ? 'retrieval_ms') AS retrieval_p95_ms,
                        percentile_cont(0.50) WITHIN GROUP (ORDER BY (d->>'rerank_ms')::double precision)
                            FILTER (WHERE d ? 'rerank_ms') AS rerank_p50_ms,
                        percentile_cont(0.95) WITHIN GROUP (ORDER BY (d->>'rerank_ms')::double precision)
                            FILTER (WHERE d ? 'rerank_ms') AS rerank_p95_ms,
                        percentile_cont(0.50) WITHIN GROUP (ORDER BY (d->>'llm_ms')::double precision)
                            FILTER (WHERE d ? 'llm_ms') AS llm_p50_ms,
                        percentile_cont(0.95) WITHIN GROUP (ORDER BY (d->>'llm_ms')::double precision)
                            FILTER (WHERE d ? 'llm_ms') AS llm_p95_ms,
                        percentile_cont(0.50) WITHIN GROUP (ORDER BY (d->>'verify_ms')::double precision)
                            FILTER (WHERE d ? 'verify_ms') AS verify_p50_ms,
                        percentile_cont(0.95) WITHIN GROUP (ORDER BY (d->>'verify_ms')::double precision)
                            FILTER (WHERE d ? 'verify_ms') AS verify_p95_ms,
                        COALESCE(SUM((tu->>'chat_total_tokens')::bigint), 0) AS chat_total_tokens,
                        COALESCE(SUM((tu->>'embedding_tokens')::bigint), 0) AS embedding_tokens,
                        COALESCE(SUM((tu->>'rerank_tokens')::bigint), 0) AS rerank_tokens,
                        COALESCE(SUM((tu->>'grand_total_tokens')::bigint), 0) AS grand_total_tokens
                    FROM turn_events
                ),
                stage_dist AS (
                    SELECT jsonb_object_agg(stage, cnt) AS intercept_stage_distribution
                    FROM (
                        SELECT d->>'intercept_stage' AS stage, COUNT(*) AS cnt
                        FROM turn_events
                        WHERE d ? 'intercept_stage'
                        GROUP BY d->>'intercept_stage'
                    ) s
                )
                SELECT
                    t.total_tasks, t.complete_tasks, t.partial_tasks, t.abstain_or_none_tasks, t.timed_tasks,
                    q.queue_p50_ms, q.queue_p95_ms,
                    st.retrieval_p50_ms, st.retrieval_p95_ms,
                    st.rerank_p50_ms, st.rerank_p95_ms,
                    st.llm_p50_ms, st.llm_p95_ms,
                    st.verify_p50_ms, st.verify_p95_ms,
                    st.chat_total_tokens, st.embedding_tokens, st.rerank_tokens, st.grand_total_tokens,
                    sd.intercept_stage_distribution::text AS intercept_stage_distribution
                FROM task_stats t
                CROSS JOIN queue_stats q
                CROSS JOIN stage_and_tokens st
                CROSS JOIN stage_dist sd
                """;

        Map<String, Object> agg = jdbc.queryForMap(singleAggregationSql);
        assertThat(((Number) agg.get("total_tasks")).longValue()).isEqualTo(3L);
        assertThat(((Number) agg.get("complete_tasks")).longValue()).isEqualTo(1L);
        assertThat(((Number) agg.get("partial_tasks")).longValue()).isEqualTo(1L);
        assertThat(((Number) agg.get("abstain_or_none_tasks")).longValue()).isEqualTo(1L);
        assertThat(((Number) agg.get("timed_tasks")).longValue()).isEqualTo(3L);
        assertThat(((Number) agg.get("queue_p50_ms")).doubleValue()).isCloseTo(400.0, within(0.1));
        assertThat(((Number) agg.get("queue_p95_ms")).doubleValue()).isCloseTo(760.0, within(0.1));
        assertThat(((Number) agg.get("retrieval_p50_ms")).doubleValue()).isCloseTo(30.0, within(0.1));
        assertThat(((Number) agg.get("rerank_p50_ms")).doubleValue()).isCloseTo(60.0, within(0.1));
        assertThat(((Number) agg.get("llm_p50_ms")).doubleValue()).isCloseTo(150.0, within(0.1));
        // 严格无重复计费：240 + (120 + 180) + 0 = 540 chat；20 + 20 + 15 = 55 embedding；120 + 120 + 80 = 320 rerank；合计 915
        assertThat(((Number) agg.get("chat_total_tokens")).longValue()).isEqualTo(540L);
        assertThat(((Number) agg.get("embedding_tokens")).longValue()).isEqualTo(55L);
        assertThat(((Number) agg.get("rerank_tokens")).longValue()).isEqualTo(320L);
        assertThat(((Number) agg.get("grand_total_tokens")).longValue()).isEqualTo(915L);

        var distNode = new ObjectMapper().readTree(String.valueOf(agg.get("intercept_stage_distribution")));
        assertThat(distNode.path("COMPLETED_WITH_EVIDENCE").asInt()).isEqualTo(2);
        assertThat(distNode.path("FAST_ABSTAIN_LOW_RERANK").asInt()).isEqualTo(1);
    }

    @Test
    void executesOutsideTransactionOnVirtualThreadWithZeroActiveDbConnectionsAndMdcTrace() throws Exception {
        var txActiveInsideWork = new AtomicBoolean(true);
        var activeConnsInsideWork = new AtomicInteger(-1);
        var virtualThreadInsideWork = new AtomicBoolean(false);
        var mdcTraceInsideWork = new AtomicReference<String>();
        var dbStatusDuringWork = new AtomicReference<String>();
        var dbVersionDuringWork = new AtomicReference<Long>();
        var dbLeaseDuringWork = new AtomicReference<Object>();
        var workEntered = new CountDownLatch(1);
        var allowFinish = new CountDownLatch(1);

        RuleAgentTaskStore.Factory factory = (actor, task) -> {
            var delegate = deterministicWork(actor, task, new AtomicInteger());
            return new RuleAgentTaskStore.Work() {
                @Override
                public RuleAgentRunner.Outcome run(AgentRunContext context, RuleAgentRunner.Input input) {
                    // 优先采样连接池活跃连接数：必须在自检查询前确认事务 A 已完全归还 PG16 连接。
                    HikariPoolMXBean pool = dataSource.getHikariPoolMXBean();
                    activeConnsInsideWork.set(pool == null ? -1 : pool.getActiveConnections());
                    txActiveInsideWork.set(TransactionSynchronizationManager.isActualTransactionActive());
                    virtualThreadInsideWork.set(Thread.currentThread().isVirtual());
                    mdcTraceInsideWork.set(MDC.get(RuleAgentTraceContext.MDC_KEY));

                    var row = jdbc.queryForMap(
                            "SELECT status, version, lease_expires_at FROM rule_agent_task WHERE task_id = ?",
                            input.taskId());
                    dbStatusDuringWork.set((String) row.get("status"));
                    dbVersionDuringWork.set(((Number) row.get("version")).longValue());
                    dbLeaseDuringWork.set(row.get("lease_expires_at"));
                    workEntered.countDown();
                    try {
                        assertThat(allowFinish.await(10, TimeUnit.SECONDS)).isTrue();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    return delegate.run(context, input);
                }

                @Override
                public boolean revalidate(ResultEnvelope previous) {
                    return delegate.revalidate(previous);
                }
            };
        };

        String customTraceId = "trace-pg16-no-tx-001";
        try (var store = new RuleAgentTaskStore(
                executor, factory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                repository, new ReliabilityConfig(Duration.ofSeconds(60), 2, 32))) {
            var accepted = store.create(
                    owner,
                    new CreateTask("课程类别是什么？", UUID.randomUUID()),
                    "pg16-idem-create-no-tx",
                    customTraceId);

            assertThat(workEntered.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(activeConnsInsideWork.get())
                    .as("事务 A 抢占后必须立即释放连接，执行阶段 PG16 活跃连接数应为 0")
                    .isZero();
            assertThat(txActiveInsideWork.get())
                    .as("异步执行阶段严禁处于数据库事务中")
                    .isFalse();
            assertThat(virtualThreadInsideWork.get())
                    .as("异步执行器应运行在 Java 21 虚拟线程")
                    .isTrue();
            assertThat(mdcTraceInsideWork.get()).isEqualTo(customTraceId);
            assertThat(dbStatusDuringWork.get()).isEqualTo("RUNNING");
            assertThat(dbVersionDuringWork.get()).isEqualTo(1L);
            assertThat(dbLeaseDuringWork.get()).isNotNull();

            allowFinish.countDown();
            TaskSnapshot snapshot = awaitStatus(store, owner, accepted.taskId(), TaskStatus.WAITING_USER);
            assertThat(snapshot.schemaVersion()).isEqualTo(3);
            assertThat(snapshot.continuationToken()).isNotNull();

            var finalRow = jdbc.queryForMap(
                    "SELECT status, version, lease_expires_at, waiting_expires_at, trace_id FROM rule_agent_task WHERE task_id = ?",
                    accepted.taskId());
            assertThat(finalRow.get("status")).isEqualTo("WAITING_USER");
            assertThat(((Number) finalRow.get("version")).longValue()).isEqualTo(2L);
            assertThat(finalRow.get("lease_expires_at")).isNull();
            assertThat(finalRow.get("waiting_expires_at")).isNotNull();
            assertThat(finalRow.get("trace_id")).isEqualTo(customTraceId);

            List<AuditEvent> events = store.auditEvents(accepted.taskId());
            assertThat(events).extracting(AuditEvent::eventType)
                    .containsExactly("TASK_CREATED", "TASK_CLAIMED", "TASK_WAITING_USER");
            assertThat(events).allSatisfy(e -> assertThat(e.traceId()).isEqualTo(customTraceId));
            assertThat(events.getLast().fromStatus()).isEqualTo("RUNNING");
            assertThat(events.getLast().toStatus()).isEqualTo("WAITING_USER");
            assertThat(events.getLast().latencyMs()).isNotNull().isGreaterThanOrEqualTo(0L);
        }
    }

    @Test
    void cancelDuringPreWorkReadPreservesJdbcTransactionAndNextTask() throws Exception {
        var inRead = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var interrupted = new AtomicBoolean();
        var worker = new AtomicReference<Thread>();
        var decisions = new AtomicInteger();
        // 在 factory.open 后的真实读事务内精确交错取消，避免靠固定延迟碰运气。
        var manager = new DataSourceTransactionManager(dataSource) {
            @Override
            protected void doBegin(Object tx, org.springframework.transaction.TransactionDefinition definition) {
                super.doBegin(tx, definition);
                if (worker.compareAndSet(Thread.currentThread(), null)) {
                    inRead.countDown();
                    try {
                        if (!resume.await(10, TimeUnit.SECONDS)) throw new AssertionError("取消未到达");
                    } catch (InterruptedException e) {
                        interrupted.set(true);
                        Thread.currentThread().interrupt();
                    }
                }
            }
        };
        var repo = new JdbcRuleAgentTaskStateRepository(dataSource, manager);
        var first = new AtomicBoolean(true);
        try (var store = new RuleAgentTaskStore(executor, (actor, task) -> {
            if (first.getAndSet(false)) worker.set(Thread.currentThread());
            return deterministicWork(actor, task, decisions);
        }, clock, RuleAgentTaskStore.DEFAULT_LIMITS, repo, ReliabilityConfig.defaults())) {
            var task = store.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()));
            var cancel = new Cancel(task.runId(), task.version(), UUID.randomUUID());
            try {
                assertThat(inRead.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(store.cancel(owner, task.taskId(), cancel).duplicate()).isFalse();
            } finally {
                resume.countDown();
            }
            awaitExecutorIdle(executor, 20);
            assertThat(interrupted).as("停止请求不得打断 PG 读事务").isFalse();
            var stopped = store.snapshot(owner, task.taskId());
            assertThat(stopped.taskStatus()).isEqualTo(TaskStatus.STOPPED);
            assertThat(stopped.runState()).isEqualTo(AgentRunState.CANCELLED);
            assertThat(stopped.terminated()).isTrue();
            assertThat(decisions).hasValue(0);
            assertThat(store.cancel(owner, task.taskId(), cancel).duplicate()).isTrue();
            assertThat(auditEventCount(task.taskId(), "TASK_STOPPED")).isEqualTo(1);
            assertThat(repo.findTask(owner, task.taskId(), clock.instant()).leaseExpiresAt()).isNull();
            var next = store.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()));
            awaitStatus(store, owner, next.taskId(), TaskStatus.WAITING_USER);
            awaitExecutorIdle(executor, 20);
            assertThat(store.activeJobs()).isZero();
            assertThat(dataSource.getHikariPoolMXBean().getActiveConnections()).isZero();
        }
    }

    @Test
    void concurrentCreateWithSameIdempotencyKeyHandlesPostgres23505Without500() throws Exception {
        var decisions = new AtomicInteger();
        try (var store = new RuleAgentTaskStore(
                executor, (o, t) -> deterministicWork(o, t, decisions), clock,
                RuleAgentTaskStore.DEFAULT_LIMITS, repository, ReliabilityConfig.defaults())) {
            int threads = 6;
            var startLatch = new CountDownLatch(1);
            var outcomes = new CopyOnWriteArrayList<RuleAgentTaskStore.Accepted>();
            var errors = new CopyOnWriteArrayList<Throwable>();
            try (ExecutorService callers = Executors.newFixedThreadPool(threads)) {
                List<Future<?>> futures = new ArrayList<>();
                for (int i = 0; i < threads; i++) {
                    futures.add(callers.submit(() -> {
                        try {
                            startLatch.await();
                            outcomes.add(store.create(
                                    owner,
                                    new CreateTask("课程类别是什么？", UUID.randomUUID()),
                                    "pg16-same-create-key",
                                    "trace-pg16-create"));
                        } catch (Throwable failure) {
                            errors.add(failure);
                        }
                    }));
                }
                startLatch.countDown();
                for (Future<?> f : futures) {
                    f.get(15, TimeUnit.SECONDS);
                }
            }

            assertThat(errors).isEmpty();
            assertThat(outcomes).hasSize(threads);
            UUID winningTaskId = outcomes.getFirst().taskId();
            assertThat(outcomes).extracting(RuleAgentTaskStore.Accepted::taskId).containsOnly(winningTaskId);
            assertThat(outcomes).extracting(RuleAgentTaskStore.Accepted::turnId).containsOnly(outcomes.getFirst().turnId());
            assertThat(outcomes).extracting(RuleAgentTaskStore.Accepted::runId).containsOnly(outcomes.getFirst().runId());
            assertThat(outcomes.stream().filter(a -> !a.duplicate()).count()).isEqualTo(1L);
            assertThat(outcomes.stream().filter(RuleAgentTaskStore.Accepted::duplicate).count()).isEqualTo(threads - 1L);

            // 等待异步首轮执行完成到 WAITING_USER，避免后台线程在断言与用例结束清理间并发读写。
            TaskSnapshot waiting = awaitStatus(store, owner, winningTaskId, TaskStatus.WAITING_USER);
            assertThat(waiting.taskStatus()).isEqualTo(TaskStatus.WAITING_USER);

            Integer taskCount = jdbc.queryForObject("SELECT count(*) FROM rule_agent_task", Integer.class);
            Integer idemCount = jdbc.queryForObject(
                    "SELECT count(*) FROM rule_agent_task_idempotency WHERE action = 'CREATE'", Integer.class);
            Integer runCount = jdbc.queryForObject(
                    "SELECT run_count FROM rule_agent_task WHERE task_id = ?", Integer.class, winningTaskId);
            assertThat(taskCount).isEqualTo(1);
            assertThat(idemCount).isEqualTo(1);
            assertThat(runCount).isEqualTo(1);

            assertThatThrownBy(() -> store.create(
                    owner,
                    new CreateTask("不同的问题？", UUID.randomUUID()),
                    "pg16-same-create-key",
                    "trace-pg16-create-conflict"))
                    .isInstanceOfSatisfying(RuleAgentTaskStore.Failure.class,
                            failure -> assertThat(failure.code).isEqualTo(RuleAgentTaskStore.Code.CONFLICT));
        }
    }

    @Test
    void concurrentClarificationWithSameAndDifferentKeysEnforcesPostgresCasAndDedup() throws Exception {
        // 场景 A：并发同键续答，触发 PG16 唯一约束冲突回滚并重读获胜幂等记录，绝不 500。
        var sameKeyDecisions = new AtomicInteger();
        try (var store = new RuleAgentTaskStore(
                executor, (o, t) -> deterministicWork(o, t, sameKeyDecisions), clock,
                RuleAgentTaskStore.DEFAULT_LIMITS, repository, ReliabilityConfig.defaults())) {
            var created = store.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                    "pg16-idem-clarify-create", "trace-pg16-idem-same");
            TaskSnapshot waiting = awaitStatus(store, owner, created.taskId(), TaskStatus.WAITING_USER);

            int threads = 6;
            var startLatch = new CountDownLatch(1);
            var outcomes = new CopyOnWriteArrayList<RuleAgentTaskStore.Accepted>();
            var errors = new CopyOnWriteArrayList<Throwable>();
            try (ExecutorService callers = Executors.newFixedThreadPool(threads)) {
                List<Future<?>> futures = new ArrayList<>();
                for (int i = 0; i < threads; i++) {
                    futures.add(callers.submit(() -> {
                        try {
                            startLatch.await();
                            outcomes.add(store.message(
                                    owner,
                                    created.taskId(),
                                    new Message("A", waiting.continuationToken(), waiting.version(), UUID.randomUUID()),
                                    "pg16-same-clarify-key",
                                    "trace-pg16-same-msg"));
                        } catch (Throwable failure) {
                            errors.add(failure);
                        }
                    }));
                }
                startLatch.countDown();
                for (Future<?> f : futures) {
                    f.get(15, TimeUnit.SECONDS);
                }
            }

            assertThat(errors).isEmpty();
            assertThat(outcomes).hasSize(threads);
            assertThat(outcomes).extracting(RuleAgentTaskStore.Accepted::runId).containsOnly(outcomes.getFirst().runId());
            assertThat(outcomes).extracting(RuleAgentTaskStore.Accepted::turnId).containsOnly(outcomes.getFirst().turnId());
            assertThat(outcomes.stream().filter(a -> !a.duplicate()).count()).isEqualTo(1L);
            assertThat(outcomes.stream().filter(RuleAgentTaskStore.Accepted::duplicate).count()).isEqualTo(threads - 1L);

            TaskSnapshot resolved = awaitStatus(store, owner, created.taskId(), TaskStatus.RESOLVED);
            assertThat(resolved.result().items().getFirst().clarification()).isEmpty();
            assertThat(sameKeyDecisions.get()).isEqualTo(6);

            Integer runCount = jdbc.queryForObject(
                    "SELECT run_count FROM rule_agent_task WHERE task_id = ?",
                    Integer.class, created.taskId());
            assertThat(runCount).isEqualTo(2);
        }

        // 场景 B：并发异键续答同一等待澄清任务，只允许 1 个数据库乐观锁 CAS 获胜，其余精确 409 CONFLICT。
        var diffKeyDecisions = new AtomicInteger();
        try (var store = new RuleAgentTaskStore(
                executor, (o, t) -> deterministicWork(o, t, diffKeyDecisions), clock,
                RuleAgentTaskStore.DEFAULT_LIMITS, repository, ReliabilityConfig.defaults())) {
            var created = store.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                    "pg16-cas-clarify-create", "trace-pg16-cas-diff");
            TaskSnapshot waiting = awaitStatus(store, owner, created.taskId(), TaskStatus.WAITING_USER);

            int threads = 6;
            var startLatch = new CountDownLatch(1);
            var accepted = new CopyOnWriteArrayList<RuleAgentTaskStore.Accepted>();
            var conflicts = new AtomicInteger();
            var unexpectedErrors = new CopyOnWriteArrayList<Throwable>();
            try (ExecutorService callers = Executors.newFixedThreadPool(threads)) {
                List<Future<?>> futures = new ArrayList<>();
                for (int i = 0; i < threads; i++) {
                    String uniqueKey = "pg16-diff-clarify-key-" + i;
                    futures.add(callers.submit(() -> {
                        try {
                            startLatch.await();
                            accepted.add(store.message(
                                    owner,
                                    created.taskId(),
                                    new Message("A", waiting.continuationToken(), waiting.version(), UUID.randomUUID()),
                                    uniqueKey,
                                    "trace-pg16-cas-" + uniqueKey));
                        } catch (RuleAgentTaskStore.Failure failure) {
                            if (failure.code == RuleAgentTaskStore.Code.CONFLICT) {
                                conflicts.incrementAndGet();
                            } else {
                                unexpectedErrors.add(failure);
                            }
                        } catch (Throwable failure) {
                            unexpectedErrors.add(failure);
                        }
                    }));
                }
                startLatch.countDown();
                for (Future<?> f : futures) {
                    f.get(15, TimeUnit.SECONDS);
                }
            }

            assertThat(unexpectedErrors).isEmpty();
            assertThat(accepted).hasSize(1);
            assertThat(conflicts.get()).isEqualTo(threads - 1);

            TaskSnapshot resolved = awaitStatus(store, owner, created.taskId(), TaskStatus.RESOLVED);
            assertThat(resolved.taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            assertThat(diffKeyDecisions.get()).isEqualTo(6);

            Integer runCount = jdbc.queryForObject(
                    "SELECT run_count FROM rule_agent_task WHERE task_id = ?",
                    Integer.class, created.taskId());
            assertThat(runCount).isEqualTo(2);
        }
    }

    @Test
    void zombieLeaseReaperRetriesDiscardsStaleWriteAndFailsWhenExhaustedOnPostgres16() throws Exception {
        var attemptCounter = new AtomicInteger();
        var attempt1Entered = new CountDownLatch(1);
        var attempt1Release = new CountDownLatch(1);
        var staleRunId = new AtomicReference<UUID>();

        RuleAgentTaskStore.Factory factory = (actor, task) -> {
            var delegate = deterministicWork(actor, task, new AtomicInteger());
            return new RuleAgentTaskStore.Work() {
                @Override
                public RuleAgentRunner.Outcome run(AgentRunContext context, RuleAgentRunner.Input input) {
                    int attempt = attemptCounter.incrementAndGet();
                    if (attempt == 1) {
                        staleRunId.set(context.runId());
                        attempt1Entered.countDown();
                        // 模拟僵死工作线程忽略首次中断，验证 PG16 事务 B 的 version + runId CAS 栅栏。
                        boolean released = false;
                        while (!released) {
                            try {
                                released = attempt1Release.await(10, TimeUnit.SECONDS);
                            } catch (InterruptedException ignored) {
                                // 故意吞掉中断直到测试显式放行
                            }
                        }
                    }
                    return delegate.run(context, input);
                }

                @Override
                public boolean revalidate(ResultEnvelope previous) {
                    return delegate.revalidate(previous);
                }
            };
        };

        try (var store = new RuleAgentTaskStore(
                executor, factory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                repository, new ReliabilityConfig(Duration.ofSeconds(30), 2, 32));
             var reaper = new RuleAgentLeaseReaper(store, false, 0)) {

            var created = store.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                    "pg16-idem-zombie-1", "trace-pg16-zombie-retry");
            assertThat(attempt1Entered.await(10, TimeUnit.SECONDS)).isTrue();

            clockNow.set(clockNow.get().plusSeconds(35));
            RuleAgentLeaseReaper.ReapSummary retrySummary = reaper.reapOnce();
            assertThat(retrySummary.retried()).isEqualTo(1);
            assertThat(retrySummary.failed()).isZero();

            TaskSnapshot waiting = awaitStatus(store, owner, created.taskId(), TaskStatus.WAITING_USER);
            assertThat(waiting.taskStatus()).isEqualTo(TaskStatus.WAITING_USER);

            attempt1Release.countDown();
            boolean staleCommitted = repository.completeExecution(
                    created.taskId(),
                    staleRunId.get(),
                    1L,
                    DbTaskStatus.FAILED,
                    waiting,
                    null,
                    null,
                    0,
                    0,
                    "STALE_ZOMBIE",
                    "trace-pg16-zombie-stale",
                    1234L,
                    null,
                    "{}",
                    clock.instant());
            assertThat(staleCommitted).isFalse();

            var rowAfterRetry = jdbc.queryForMap(
                    "SELECT status, retry_count, lease_expires_at FROM rule_agent_task WHERE task_id = ?",
                    created.taskId());
            assertThat(rowAfterRetry.get("status")).isEqualTo("WAITING_USER");
            assertThat(((Number) rowAfterRetry.get("retry_count")).intValue()).isEqualTo(1);
            assertThat(rowAfterRetry.get("lease_expires_at")).isNull();

            List<AuditEvent> events = store.auditEvents(created.taskId());
            assertThat(events).extracting(AuditEvent::eventType)
                    .contains("LEASE_REAPED_RETRY", "TASK_STALE_WRITE_DISCARDED");

            UUID exhaustedTaskId = UUID.randomUUID();
            UUID exhaustedTurnId = UUID.randomUUID();
            UUID exhaustedRunId = UUID.randomUUID();
            Instant now = clock.instant();
            jdbc.update("""
                    INSERT INTO rule_agent_task(
                        task_id, owner_actor_id, owner_session_nonce, question, status, version, snapshot_version,
                        turn_id, run_id, lease_expires_at, retry_count, max_retries, run_count,
                        clarification_count, model_attempts, trace_id, conditions_json, expires_at, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, 'RUNNING', 3, 1, ?, ?, ?, 2, 2, 3, 0, 0, 'trace-pg16-zombie-exhausted', '{}', ?, ?, ?)
                    """,
                    exhaustedTaskId, owner.actorId(), owner.sessionNonce(), "课程类别是什么？",
                    exhaustedTurnId, exhaustedRunId,
                    Timestamp.from(now.minusSeconds(15)),
                    Timestamp.from(now.plusSeconds(600)),
                    Timestamp.from(now), Timestamp.from(now));

            RuleAgentLeaseReaper.ReapSummary failedSummary = reaper.reapOnce();
            assertThat(failedSummary.retried()).isZero();
            assertThat(failedSummary.failed()).isEqualTo(1);

            TaskSnapshot failedSnapshot = store.snapshot(owner, exhaustedTaskId);
            assertThat(failedSnapshot.taskStatus()).isEqualTo(TaskStatus.FAILED);
            assertThat(failedSnapshot.runState()).isEqualTo(AgentRunState.FAILED);
            assertThat(failedSnapshot.terminated()).isTrue();
            assertThat(failedSnapshot.result().items().getFirst().issues().getFirst().reasonCode())
                    .isEqualTo(ReasonCode.TASK_EXECUTION_UNAVAILABLE);
            assertThat(RuleAgentJson.readSnapshot(new ObjectMapper().writeValueAsString(failedSnapshot)))
                    .isEqualTo(failedSnapshot);

            var exhaustedRow = jdbc.queryForMap(
                    "SELECT status, failure_code, lease_expires_at, version FROM rule_agent_task WHERE task_id = ?",
                    exhaustedTaskId);
            assertThat(exhaustedRow.get("status")).isEqualTo("FAILED");
            assertThat(exhaustedRow.get("failure_code")).isEqualTo("LEASE_EXPIRED_MAX_RETRIES");
            assertThat(exhaustedRow.get("lease_expires_at")).isNull();
            assertThat(((Number) exhaustedRow.get("version")).longValue()).isEqualTo(4L);

            List<AuditEvent> exhaustedEvents = store.auditEvents(exhaustedTaskId);
            assertThat(exhaustedEvents).extracting(AuditEvent::eventType).containsExactly("LEASE_REAPED_FAILED");
            assertThat(exhaustedEvents.getFirst().fromStatus()).isEqualTo("RUNNING");
            assertThat(exhaustedEvents.getFirst().toStatus()).isEqualTo("FAILED");
        }
    }

    @Test
    void expiredRunCanBeCancelledAfterRestartOnPostgres16() throws Exception {
        Instant now = clock.instant();
        UUID taskId = createExpiredLease(now.minusSeconds(60));
        var original = repository.findTask(owner, taskId, now);
        var request = new Cancel(original.runId(), original.snapshotVersion(), UUID.randomUUID());
        var restartedRepository = new JdbcRuleAgentTaskStateRepository(dataSource, txManager);

        try (var restarted = new RuleAgentTaskStore(executor,
                (actor, task) -> { throw new AssertionError("取消后不能重试"); },
                clock, RuleAgentTaskStore.DEFAULT_LIMITS, restartedRepository, ReliabilityConfig.defaults());
             var reaper = new RuleAgentLeaseReaper(restarted, false, 0)) {
            assertThat(restarted.cancel(owner, taskId, request).duplicate()).isFalse();
            assertThat(restarted.snapshot(owner, taskId).runState()).isEqualTo(AgentRunState.STOP_REQUESTED);
            assertThat(reaper.reapOnce().total()).isEqualTo(1);
            assertThat(reaper.reapOnce().total()).isZero();
            assertThat(restarted.cancel(owner, taskId, request).duplicate()).isTrue();
            assertThat(repository.findTask(owner, taskId, now).retryCount()).isZero();

            var stopped = restarted.snapshot(owner, taskId);
            assertThat(stopped.taskStatus()).isEqualTo(TaskStatus.STOPPED);
            assertThat(stopped.runState()).isEqualTo(AgentRunState.CANCELLED);
            assertThat(RuleAgentJson.readSnapshot(new ObjectMapper().writeValueAsString(stopped))).isEqualTo(stopped);
            assertThat(restarted.auditEvents(taskId)).extracting(AuditEvent::eventType)
                    .containsExactly("TASK_CREATED", "TASK_CLAIMED", "TASK_CANCEL_REQUESTED", "TASK_STOPPED");
        }
    }

    @Test
    void concurrentReapersSkipLockedOldestLeaseAndRetryEachTaskOnlyOnce() throws Exception {
        Instant now = clock.instant();
        var oldest = createExpiredLease(now.minusSeconds(60));
        var next = createExpiredLease(now.minusSeconds(45));
        var secondRepository = new JdbcRuleAgentTaskStateRepository(dataSource, txManager);
        try (var lockConnection = dataSource.getConnection();
             var sweepers = Executors.newFixedThreadPool(2)) {
            lockConnection.setAutoCommit(false);
            try {
                // 固定最早候选的锁状态，避免依赖线程调度概率。两个回收器必须在解锁前处理下一条。
                try (var statement = lockConnection.prepareStatement(
                        "SELECT task_id FROM rule_agent_task WHERE task_id = ? FOR UPDATE")) {
                    statement.setObject(1, oldest);
                    try (var rows = statement.executeQuery()) {
                        assertThat(rows.next()).isTrue();
                    }
                }
                var start = new CountDownLatch(1);
                var first = sweepers.submit(() -> {
                    start.await();
                    return repository.reapExpiredLeases(now, 1);
                });
                var second = sweepers.submit(() -> {
                    start.await();
                    return secondRepository.reapExpiredLeases(now, 1);
                });
                start.countDown();
                var claimed = new ArrayList<>(first.get(5, TimeUnit.SECONDS));
                claimed.addAll(second.get(5, TimeUnit.SECONDS));
                assertThat(claimed).extracting(RuleAgentTaskStateRepository.ReapedTask::taskId).containsExactly(next);
            } finally {
                lockConnection.rollback();
            }
        }

        assertThat(secondRepository.reapExpiredLeases(now, 1))
                .extracting(RuleAgentTaskStateRepository.ReapedTask::taskId).containsExactly(oldest);
        assertThat(repository.reapExpiredLeases(now, 1)).isEmpty();
        for (var id : List.of(oldest, next)) {
            var task = repository.findTask(owner, id, now);
            assertThat(task.status()).isEqualTo(DbTaskStatus.QUEUED);
            assertThat(task.retryCount()).isEqualTo(1);
            assertThat(repository.listAuditEvents(id)).extracting(AuditEvent::eventType)
                    .containsExactly("TASK_CREATED", "TASK_CLAIMED", "LEASE_REAPED_RETRY");
        }
    }

    @Test
    void orphanQueuedTaskAfterSkippedScheduleRecoversAfterGracePeriodOnPostgres16() throws Exception {
        Instant t0 = clock.instant();
        var orphan = repository.createTask(
                owner, "课程类别是什么？", "pg16-orphan-a-normal", "0".repeat(64),
                Map.of(), t0.plusSeconds(600), 2, RuleAgentTaskStore.DEFAULT_LIMITS,
                "trace-pg16-orphan-a", t0).createdTask();
        var cancelled = repository.createTask(
                owner, "课程类别是什么？", "pg16-orphan-a-cancel", "0".repeat(64),
                Map.of(), t0.plusSeconds(600), 2, RuleAgentTaskStore.DEFAULT_LIMITS,
                "trace-pg16-orphan-a-cancel", t0).createdTask();
        repository.recordCancelRequest(
                owner, cancelled.taskId(), cancelled.runId(), cancelled.snapshotVersion(),
                "pg16-orphan-a-cancel-req", "1".repeat(64), RuleAgentTaskStore.DEFAULT_LIMITS,
                "trace-pg16-orphan-a-cancel-req", t0.plusMillis(100));

        var workInvocations = new AtomicInteger();
        var config = new ReliabilityConfig(Duration.ofSeconds(30), 2, 32, Duration.ofSeconds(5));
        try (var store = new RuleAgentTaskStore(
                executor,
                (actor, task) -> {
                    if (task.equals(cancelled.taskId())) {
                        throw new AssertionError("已请求取消的孤儿任务绝不能进入执行");
                    }
                    return deterministicWork(actor, task, workInvocations);
                },
                clock, RuleAgentTaskStore.DEFAULT_LIMITS, repository, config);
             var reaper = new RuleAgentLeaseReaper(store, false, 0)) {

            // 宽限期内（+2s < 5s）：只收尾已取消排队任务，不得提前抢占普通 QUEUED。
            clockNow.set(t0.plusSeconds(2));
            RuleAgentLeaseReaper.ReapSummary withinGrace = reaper.reapOnce();
            assertThat(withinGrace.recovered()).isZero();
            assertThat(withinGrace.stopped()).isEqualTo(1);
            var stillQueued = repository.findTask(owner, orphan.taskId(), clock.instant());
            assertThat(stillQueued.status()).isEqualTo(DbTaskStatus.QUEUED);
            assertThat(stillQueued.dbVersion()).isZero();

            // 超过宽限期（+6s >= 5s）：补捞入 RUNNING 并异步完成到 WAITING_USER。
            clockNow.set(t0.plusSeconds(6));
            long startedNs = System.nanoTime();
            RuleAgentLeaseReaper.ReapSummary recovered = reaper.reapOnce();
            assertThat(recovered.recovered()).isEqualTo(1);
            assertThat(recovered.retried()).isZero();
            assertThat(recovered.stopped()).isZero();
            assertThat(recovered.failed()).isZero();

            TaskSnapshot waiting = awaitStatus(store, owner, orphan.taskId(), TaskStatus.WAITING_USER);
            long recoveryMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs);
            awaitExecutorIdle(executor, 20);
            System.out.printf("PG16 Scenario A recoveryMs=%d%n", recoveryMs);

            assertThat(waiting.runId()).isEqualTo(orphan.runId());
            var finalRow = jdbc.queryForMap(
                    "SELECT status, version, retry_count, lease_expires_at FROM rule_agent_task WHERE task_id = ?",
                    orphan.taskId());
            assertThat(finalRow.get("status")).isEqualTo("WAITING_USER");
            assertThat(((Number) finalRow.get("version")).longValue()).isEqualTo(2L);
            assertThat(((Number) finalRow.get("retry_count")).intValue()).isZero();
            assertThat(finalRow.get("lease_expires_at")).isNull();

            assertThat(repository.claimForExecution(
                    orphan.taskId(), orphan.runId(), 0L, config.leaseDuration(), clock.instant(), "stale-a"))
                    .isEmpty();

            List<AuditEvent> events = store.auditEvents(orphan.taskId());
            assertThat(events).extracting(AuditEvent::eventType)
                    .containsExactly("TASK_CREATED", "TASK_CLAIMED", "TASK_WAITING_USER");
            assertThat(events.get(1).detailJson()).contains("\"recoveredOrphan\":true");
            assertThat(store.snapshot(owner, cancelled.taskId()).taskStatus()).isEqualTo(TaskStatus.STOPPED);
            assertThat(workInvocations.get()).isEqualTo(3);
        }
    }

    @Test
    void orphanQueuedTaskAfterExpiredLeaseResetWithoutDispatchRecoversOnNextHostOnPostgres16() throws Exception {
        Instant t0 = clock.instant();
        var created = repository.createTask(
                owner, "课程类别是什么？", "pg16-orphan-b-create", "0".repeat(64),
                Map.of(), t0.plusSeconds(600), 2, RuleAgentTaskStore.DEFAULT_LIMITS,
                "trace-pg16-orphan-b", t0).createdTask();
        var claimedRun1 = repository.claimForExecution(
                created.taskId(), created.runId(), created.dbVersion(),
                Duration.ofSeconds(30), t0, "trace-pg16-orphan-b-run1").orElseThrow();
        UUID staleRunId = claimedRun1.runId();

        // 模拟租约过期被重置回 QUEUED 后进程崩溃，未执行本地 scheduleRetry。
        clockNow.set(t0.plusSeconds(35));
        var reset = repository.reapExpiredLeases(clock.instant(), 32);
        assertThat(reset).hasSize(1);
        UUID retryRunId = reset.getFirst().newRunId();
        assertThat(retryRunId).isNotEqualTo(staleRunId);

        var host2Repo = new JdbcRuleAgentTaskStateRepository(dataSource, txManager);
        var host2Executor = new BoundedVirtualTaskExecutor(4, 16);
        var host2Config = new ReliabilityConfig(Duration.ofSeconds(30), 2, 32, Duration.ofSeconds(2));
        try (var host2Store = new RuleAgentTaskStore(
                host2Executor, (actor, task) -> deterministicWork(actor, task, new AtomicInteger()),
                clock, RuleAgentTaskStore.DEFAULT_LIMITS, host2Repo, host2Config);
             var host2Reaper = new RuleAgentLeaseReaper(host2Store, false, 0)) {

            clockNow.set(t0.plusSeconds(36));
            assertThat(host2Reaper.reapOnce().recovered()).isZero();

            clockNow.set(t0.plusSeconds(38));
            long startedNs = System.nanoTime();
            RuleAgentLeaseReaper.ReapSummary recovered = host2Reaper.reapOnce();
            assertThat(recovered.recovered()).isEqualTo(1);

            TaskSnapshot waiting = awaitStatus(host2Store, owner, created.taskId(), TaskStatus.WAITING_USER);
            long recoveryMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs);
            awaitExecutorIdle(host2Executor, 20);
            System.out.printf("PG16 Scenario B recoveryMs=%d%n", recoveryMs);

            // 旧运行线程迟到写入必须被 runId + version 双栅栏安全丢弃。
            boolean staleCommitted = repository.completeExecution(
                    created.taskId(), staleRunId, claimedRun1.dbVersion(),
                    DbTaskStatus.FAILED, waiting, null, null, 0, 0,
                    "STALE_ZOMBIE", "trace-pg16-orphan-b-stale", 500L, null, "{}", clock.instant());
            assertThat(staleCommitted).isFalse();

            var finalRow = jdbc.queryForMap(
                    "SELECT status, run_id, retry_count, version, lease_expires_at FROM rule_agent_task WHERE task_id = ?",
                    created.taskId());
            assertThat(finalRow.get("status")).isEqualTo("WAITING_USER");
            assertThat(finalRow.get("run_id")).isEqualTo(retryRunId);
            assertThat(((Number) finalRow.get("retry_count")).intValue()).isEqualTo(1);
            assertThat(((Number) finalRow.get("version")).longValue()).isEqualTo(4L);
            assertThat(finalRow.get("lease_expires_at")).isNull();

            assertThat(host2Store.auditEvents(created.taskId())).extracting(AuditEvent::eventType)
                    .containsExactly(
                            "TASK_CREATED", "TASK_CLAIMED", "LEASE_REAPED_RETRY",
                            "TASK_CLAIMED", "TASK_WAITING_USER", "TASK_STALE_WRITE_DISCARDED");
        } finally {
            host2Executor.shutdownNow();
            host2Executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void dualHostConcurrentOrphanRecoveryPublishesOnceAndFencesStaleWritesOnPostgres16() throws Exception {
        Instant t0 = clock.instant();
        List<TaskRecordOrphanRef> orphans = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            var created = repository.createTask(
                    owner, "课程类别是什么？", "pg16-orphan-c-" + i, "0".repeat(64),
                    Map.of(), t0.plusSeconds(600), 2, RuleAgentTaskStore.DEFAULT_LIMITS,
                    "trace-pg16-orphan-c-" + i, t0).createdTask();
            orphans.add(new TaskRecordOrphanRef(created.taskId(), created.runId(), created.dbVersion()));
        }

        clockNow.set(t0.plusSeconds(10));
        var repoA = new JdbcRuleAgentTaskStateRepository(dataSource, txManager);
        var repoB = new JdbcRuleAgentTaskStateRepository(dataSource, txManager);
        var execA = new BoundedVirtualTaskExecutor(4, 4);
        var execB = new BoundedVirtualTaskExecutor(4, 4);
        var executionsPerTask = new ConcurrentHashMap<UUID, AtomicInteger>();
        var config = new ReliabilityConfig(Duration.ofSeconds(30), 2, 32, Duration.ofSeconds(5));

        RuleAgentTaskStore.Factory sharedFactory = (actor, task) -> {
            executionsPerTask.computeIfAbsent(task, ignored -> new AtomicInteger()).incrementAndGet();
            return deterministicWork(actor, task, new AtomicInteger());
        };

        try (var storeA = new RuleAgentTaskStore(
                execA, sharedFactory, clock, RuleAgentTaskStore.DEFAULT_LIMITS, repoA, config);
             var storeB = new RuleAgentTaskStore(
                     execB, sharedFactory, clock, RuleAgentTaskStore.DEFAULT_LIMITS, repoB, config);
             var reaperA = new RuleAgentLeaseReaper(storeA, false, 0);
             var reaperB = new RuleAgentLeaseReaper(storeB, false, 0);
             var callers = Executors.newFixedThreadPool(2)) {

            var start = new CountDownLatch(1);
            long startedNs = System.nanoTime();
            var fA = callers.submit(() -> {
                start.await();
                return reaperA.reapOnce();
            });
            var fB = callers.submit(() -> {
                start.await();
                return reaperB.reapOnce();
            });
            start.countDown();
            var sumA = fA.get(10, TimeUnit.SECONDS);
            var sumB = fB.get(10, TimeUnit.SECONDS);

            assertThat(sumA.recovered() + sumB.recovered()).isEqualTo(6);
            assertThat(reaperA.reapOnce().recovered()).isZero();
            assertThat(reaperB.reapOnce().recovered()).isZero();

            TaskSnapshot lastSnapshot = null;
            for (var ref : orphans) {
                lastSnapshot = awaitStatus(storeA, owner, ref.taskId(), TaskStatus.WAITING_USER);
            }
            long recoveryMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs);
            awaitExecutorIdle(execA, 8);
            awaitExecutorIdle(execB, 8);
            System.out.printf("PG16 Scenario C dualHost recoveryMs=%d hostA=%d hostB=%d%n",
                    recoveryMs, sumA.recovered(), sumB.recovered());

            for (var ref : orphans) {
                assertThat(executionsPerTask.get(ref.taskId())).hasValue(1);
                List<AuditEvent> events = storeA.auditEvents(ref.taskId());
                assertThat(events).extracting(AuditEvent::eventType)
                        .containsExactly("TASK_CREATED", "TASK_CLAIMED", "TASK_WAITING_USER");
            }

            // 迟到伪造写回被 runId + version CAS 拦截。
            var first = orphans.getFirst();
            boolean staleWrite = repoB.completeExecution(
                    first.taskId(), UUID.randomUUID(), first.initialDbVersion() + 1,
                    DbTaskStatus.FAILED, lastSnapshot, null, null, 0, 0,
                    "LATE_HOST_WRITE", "trace-pg16-orphan-c-stale", 10L, null, "{}", clock.instant());
            assertThat(staleWrite).isFalse();
            assertThat(storeA.auditEvents(first.taskId())).extracting(AuditEvent::eventType)
                    .contains("TASK_STALE_WRITE_DISCARDED");
        } finally {
            execA.shutdownNow();
            execB.shutdownNow();
            execA.awaitTermination(5, TimeUnit.SECONDS);
            execB.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void backpressurePreventsOrphanOverclaimingAndDispatchFailureReleasesBackToQueuedOnPostgres16() throws Exception {
        Instant t0 = clock.instant();
        var boundedExec = new BoundedVirtualTaskExecutor(2, 2);
        var entered = new CountDownLatch(2);
        var releaseBlocker = new CountDownLatch(1);
        var config = new ReliabilityConfig(Duration.ofSeconds(30), 2, 32, Duration.ofSeconds(5));

        RuleAgentTaskStore.Factory blockingFactory = (actor, task) -> {
            var delegate = deterministicWork(actor, task, new AtomicInteger());
            return new RuleAgentTaskStore.Work() {
                @Override
                public RuleAgentRunner.Outcome run(AgentRunContext context, RuleAgentRunner.Input input) {
                    if (input.question().contains("占满")) {
                        entered.countDown();
                        try {
                            assertThat(releaseBlocker.await(10, TimeUnit.SECONDS)).isTrue();
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    return delegate.run(context, input);
                }

                @Override
                public boolean revalidate(ResultEnvelope previous) {
                    return delegate.revalidate(previous);
                }
            };
        };

        try (var store = new RuleAgentTaskStore(
                boundedExec, blockingFactory, clock, RuleAgentTaskStore.DEFAULT_LIMITS, repository, config);
             var reaper = new RuleAgentLeaseReaper(store, false, 0)) {

            var b1 = store.create(owner, new CreateTask("占满槽位一，课程类别是什么？", UUID.randomUUID()));
            var b2 = store.create(owner, new CreateTask("占满槽位二，课程类别是什么？", UUID.randomUUID()));
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(boundedExec.activePermits()).isEqualTo(2);
            assertThat(boundedExec.availableAdmissionSlots()).isEqualTo(2);
            assertThat(boundedExec.availableExecutionHeadroom()).isZero();

            List<UUID> orphanIds = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                orphanIds.add(repository.createTask(
                        owner, "课程类别是什么？", "pg16-orphan-d-" + i, "0".repeat(64),
                        Map.of(), t0.plusSeconds(600), 2, RuleAgentTaskStore.DEFAULT_LIMITS,
                        "trace-pg16-orphan-d-" + i, t0).createdTask().taskId());
            }

            // 本地并发已打满：Reaper 不得提前从 DB 捞空剩余 QUEUED 任务。
            clockNow.set(t0.plusSeconds(10));
            RuleAgentLeaseReaper.ReapSummary fullSweep = reaper.reapOnce();
            assertThat(fullSweep.recovered()).isZero();
            assertThat(boundedExec.availableAdmissionSlots()).isEqualTo(2);
            for (UUID id : orphanIds) {
                var row = repository.findTask(owner, id, clock.instant());
                assertThat(row.status()).isEqualTo(DbTaskStatus.QUEUED);
                assertThat(row.dbVersion()).isZero();
                assertThat(row.leaseExpiresAt()).isNull();
            }

            releaseBlocker.countDown();
            awaitStatus(store, owner, b1.taskId(), TaskStatus.WAITING_USER);
            awaitStatus(store, owner, b2.taskId(), TaskStatus.WAITING_USER);
            awaitExecutorIdle(boundedExec, 4);

            // 空闲后 batch=32 仍受 maxConcurrent=2 限制：首轮只拾取 2 条，第 3 条留在 DB。
            long startedNs = System.nanoTime();
            RuleAgentLeaseReaper.ReapSummary wave1 = reaper.reapOnce();
            assertThat(wave1.recovered()).isEqualTo(2);
            Integer remainingQueued = jdbc.queryForObject(
                    "SELECT count(*) FROM rule_agent_task WHERE task_id IN (?, ?, ?) AND status = 'QUEUED'",
                    Integer.class, orphanIds.get(0), orphanIds.get(1), orphanIds.get(2));
            assertThat(remainingQueued).isEqualTo(1);

            for (UUID id : orphanIds) {
                if (repository.findTask(owner, id, clock.instant()).status() != DbTaskStatus.QUEUED) {
                    awaitStatus(store, owner, id, TaskStatus.WAITING_USER);
                }
            }
            awaitExecutorIdle(boundedExec, 4);

            RuleAgentLeaseReaper.ReapSummary wave2 = reaper.reapOnce();
            assertThat(wave2.recovered()).isEqualTo(1);
            for (UUID id : orphanIds) {
                awaitStatus(store, owner, id, TaskStatus.WAITING_USER);
            }
            awaitExecutorIdle(boundedExec, 4);
            long drainedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs);
            System.out.printf("PG16 Scenario D stagedRecoveryMs=%d%n", drainedMs);

            // 派发失败回退与自定义执行器旁路防护（Finding 3）验证：
            // 1) 未实现 PermitAwareExecutor 的普通 Executor 跳过孤儿拾取，绝不在无背压保护时查库抢占。
            Instant tDispatch = clock.instant();
            var dispatchFailTask = repository.createTask(
                    owner, "课程类别是什么？", "pg16-orphan-d-reject", "0".repeat(64),
                    Map.of(), tDispatch.plusSeconds(600), 2, RuleAgentTaskStore.DEFAULT_LIMITS,
                    "trace-pg16-orphan-d-reject", tDispatch).createdTask();
            clockNow.set(tDispatch.plusSeconds(10));
            Executor plainExecutor = Runnable::run;
            try (var plainStore = new RuleAgentTaskStore(
                    plainExecutor, blockingFactory, clock, RuleAgentTaskStore.DEFAULT_LIMITS, repository, config);
                 var plainReaper = new RuleAgentLeaseReaper(plainStore, false, 0)) {
                assertThat(plainReaper.reapOnce().recovered()).isZero();
            }
            var unguardedRow = jdbc.queryForMap(
                    "SELECT status, version FROM rule_agent_task WHERE task_id = ?",
                    dispatchFailTask.taskId());
            assertThat(unguardedRow.get("status")).isEqualTo("QUEUED");
            assertThat(((Number) unguardedRow.get("version")).longValue()).isZero();

            // 2) 实现 PermitAwareExecutor 的执行器在派发拒绝时必须先归还预留许可并回退 DB 为 QUEUED，随后健康宿主可拾取完成。
            var outstandingPermits = new AtomicInteger();
            RuleAgentTaskStore.PermitAwareExecutor rejectingExec =
                    new RuleAgentTaskStore.PermitAwareExecutor() {
                        @Override
                        public List<? extends RuleAgentTaskStore.ExecutionPermit> tryReserveExecutionPermits(
                                int maxCount) {
                            outstandingPermits.incrementAndGet();
                            var active = new AtomicBoolean(true);
                            return List.of(() -> {
                                if (active.compareAndSet(true, false)) {
                                    outstandingPermits.decrementAndGet();
                                }
                            });
                        }

                        @Override
                        public void executeReserved(
                                RuleAgentTaskStore.ExecutionPermit permit, Runnable command) {
                            permit.close();
                            throw new RejectedExecutionException("synthetic-reject");
                        }

                        @Override
                        public void execute(Runnable command) {
                            throw new RejectedExecutionException("synthetic-reject");
                        }
                    };
            try (var failingStore = new RuleAgentTaskStore(
                    rejectingExec, blockingFactory, clock, RuleAgentTaskStore.DEFAULT_LIMITS, repository, config);
                 var failingReaper = new RuleAgentLeaseReaper(failingStore, false, 0)) {
                assertThat(failingReaper.reapOnce().recovered()).isZero();
                assertThat(outstandingPermits).hasValue(0);
            }
            var rolledBack = jdbc.queryForMap(
                    "SELECT status, version, retry_count, lease_expires_at FROM rule_agent_task WHERE task_id = ?",
                    dispatchFailTask.taskId());
            assertThat(rolledBack.get("status")).isEqualTo("QUEUED");
            assertThat(((Number) rolledBack.get("version")).longValue()).isEqualTo(2L);
            assertThat(((Number) rolledBack.get("retry_count")).intValue()).isZero();
            assertThat(rolledBack.get("lease_expires_at")).isNull();
            assertThat(store.auditEvents(dispatchFailTask.taskId())).extracting(AuditEvent::eventType)
                    .containsExactly("TASK_CREATED", "TASK_CLAIMED", "TASK_DISPATCH_RELEASED");

            clockNow.set(tDispatch.plusSeconds(20));
            assertThat(reaper.reapOnce().recovered()).isEqualTo(1);
            awaitStatus(store, owner, dispatchFailTask.taskId(), TaskStatus.WAITING_USER);
            awaitExecutorIdle(boundedExec, 4);
        } finally {
            releaseBlocker.countDown();
            boundedExec.shutdownNow();
            boundedExec.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void reservedExecutionSlotBlocksForegroundJumpAndExpiredQueuedReleasesQuotaOnPostgres16() throws Exception {
        // 1. PG16 下预留执行槽同时锁定并发信号量，前台插队不能先执行；且开跑前失去租约时 Work.run 零调用。
        try (var tightExec = new BoundedVirtualTaskExecutor(1, 1)) {
            var permits = tightExec.tryReserveExecutionPermits(1);
            assertThat(permits).hasSize(1);
            assertThat(tightExec.availableConcurrencyPermits()).isZero();
            assertThat(tightExec.availableAdmissionSlots()).isEqualTo(1);

            var executionOrder = new CopyOnWriteArrayList<String>();
            var foregroundEntered = new CountDownLatch(1);
            var foregroundDone = new CountDownLatch(1);
            tightExec.execute(() -> {
                executionOrder.add("foreground");
                foregroundEntered.countDown();
                foregroundDone.countDown();
            });
            assertThat(foregroundEntered.await(60, TimeUnit.MILLISECONDS)).isFalse();
            assertThat(executionOrder).isEmpty();

            var orphanDone = new CountDownLatch(1);
            tightExec.executeReserved(permits.getFirst(), () -> {
                executionOrder.add("orphan-reserved");
                orphanDone.countDown();
            });
            assertThat(orphanDone.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(foregroundDone.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(executionOrder).containsExactly("orphan-reserved", "foreground");
            awaitExecutorIdle(tightExec, 2);
            assertThat(tightExec.availableConcurrencyPermits()).isEqualTo(1);
        }

        // 开跑前租约被其他巡检回收：Work.run 必须跳过（零调用），避免重复执行旧轮。
        var secondRepo = new JdbcRuleAgentTaskStateRepository(dataSource, txManager);
        var queue = new ArrayList<Runnable>();
        var skippedWorkCalls = new AtomicInteger();
        var config = new ReliabilityConfig(Duration.ofSeconds(30), 2, 16, Duration.ofSeconds(5));
        RuleAgentTaskStore.Factory stealInFactory = (actor, task) -> {
            clockNow.set(clockNow.get().plusSeconds(35));
            assertThat(secondRepo.reapExpiredLeases(clockNow.get(), 16)).hasSize(1);
            return new RuleAgentTaskStore.Work() {
                @Override
                public RuleAgentRunner.Outcome run(AgentRunContext ctx, RuleAgentRunner.Input in) {
                    skippedWorkCalls.incrementAndGet();
                    return deterministicWork(actor, task, new AtomicInteger()).run(ctx, in);
                }

                @Override
                public boolean revalidate(ResultEnvelope previous) {
                    return false;
                }
            };
        };
        try (var preWorkStore = new RuleAgentTaskStore(
                queue::add, stealInFactory, clock, RuleAgentTaskStore.DEFAULT_LIMITS, repository, config)) {
            var created = preWorkStore.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                    "pg16-prework-lease", "trace-pg16-prework");
            assertThat(queue).hasSize(1);
            queue.removeFirst().run();
            assertThat(skippedWorkCalls).hasValue(0);
            var row = jdbc.queryForMap("SELECT status, retry_count FROM rule_agent_task WHERE task_id = ?",
                    created.taskId());
            assertThat(row.get("status")).isEqualTo("QUEUED");
            assertThat(((Number) row.get("retry_count")).intValue()).isEqualTo(1);
            jdbc.update("DELETE FROM rule_agent_task WHERE task_id = ?", created.taskId());
        }

        // 2. PG16 真实库下背压延期留在 QUEUED 的重试任务过期后，巡检收敛 FAILED/TASK_EXPIRED 并恢复创建配额。
        Instant t0 = clockNow.get().plusSeconds(10);
        clockNow.set(t0);
        var busyEntered = new CountDownLatch(1);
        var busyRelease = new CountDownLatch(1);
        try (var singleExec = new BoundedVirtualTaskExecutor(1, 0);
             var quotaStore = new RuleAgentTaskStore(
                     singleExec,
                     (actor, task) -> {
                         var delegate = deterministicWork(actor, task, new AtomicInteger());
                         return new RuleAgentTaskStore.Work() {
                             @Override
                             public RuleAgentRunner.Outcome run(AgentRunContext ctx, RuleAgentRunner.Input in) {
                                 busyEntered.countDown();
                                 try {
                                     busyRelease.await(5, TimeUnit.SECONDS);
                                 } catch (InterruptedException interrupted) {
                                     Thread.currentThread().interrupt();
                                 }
                                 return delegate.run(ctx, in);
                             }

                             @Override
                             public boolean revalidate(ResultEnvelope previous) {
                                 return delegate.revalidate(previous);
                             }
                         };
                     },
                     clock, new RuleAgentTaskStore.Limits(1, 1, 8), repository, config);
             var quotaReaper = new RuleAgentLeaseReaper(quotaStore, false, 0)) {
            var stalled = quotaStore.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                    "pg16-quota-expire-1", "trace-pg16-quota-1");
            assertThat(busyEntered.await(5, TimeUnit.SECONDS)).isTrue();

            clockNow.set(t0.plusSeconds(35));
            assertThat(quotaReaper.reapOnce().retried()).isEqualTo(1);
            busyRelease.countDown();
            awaitExecutorIdle(singleExec, 1);

            // 过期前：QUEUED 占用唯一的 maxTasks=1 配额。
            assertThatThrownBy(() -> quotaStore.create(owner, new CreateTask("超限？", UUID.randomUUID()),
                    "pg16-quota-blocked", "trace-pg16-quota-block"))
                    .isInstanceOfSatisfying(RuleAgentTaskStore.Failure.class,
                            f -> assertThat(f.code).isEqualTo(RuleAgentTaskStore.Code.CAPACITY));

            // 超过 expires_at 后在 Reaper 巡检前依然占死配额；巡检收尾为 FAILED/TASK_EXPIRED 后立刻放行新任务。
            clockNow.set(t0.plusMillis(RuleAgentContract.DEFAULT_BUDGET.taskTtlMillis() + 1_000L));
            assertThatThrownBy(() -> quotaStore.create(owner, new CreateTask("未收尾仍占？", UUID.randomUUID()),
                    "pg16-quota-still-blocked", "trace-pg16-quota-still"))
                    .isInstanceOfSatisfying(RuleAgentTaskStore.Failure.class,
                            f -> assertThat(f.code).isEqualTo(RuleAgentTaskStore.Code.CAPACITY));

            var expiredSummary = quotaReaper.reapOnce();
            assertThat(expiredSummary.failed()).isEqualTo(1);
            assertThat(expiredSummary.recovered()).isZero();
            var expiredRow = jdbc.queryForMap(
                    "SELECT status, failure_code, finished_at FROM rule_agent_task WHERE task_id = ?",
                    stalled.taskId());
            assertThat(expiredRow.get("status")).isEqualTo("FAILED");
            assertThat(expiredRow.get("failure_code")).isEqualTo("TASK_EXPIRED");
            assertThat(expiredRow.get("finished_at")).isNotNull();
            assertThat(quotaStore.auditEvents(stalled.taskId())).extracting(AuditEvent::eventType)
                    .contains("QUEUED_TASK_EXPIRED");

            var replacement = quotaStore.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                    "pg16-quota-expire-2", "trace-pg16-quota-2");
            assertThat(awaitStatus(quotaStore, owner, replacement.taskId(), TaskStatus.WAITING_USER).taskStatus())
                    .isEqualTo(TaskStatus.WAITING_USER);
            awaitExecutorIdle(singleExec, 1);
        } finally {
            busyRelease.countDown();
        }
    }

    @Test
    void round2HardeningEnforcesPreWorkLeaseExpiryCancelHandleAndTtlOnPostgres16() throws Exception {
        // 1. PG16 下租约巡检尚未改写行时，Clock 超过 lease_expires_at 也必须阻止 Work.run 启动。
        Instant tLease = clockNow.get().plusSeconds(10);
        clockNow.set(tLease);
        var config = new ReliabilityConfig(Duration.ofSeconds(30), 2, 16, Duration.ofSeconds(5));
        var immediateQueue = new ArrayList<Runnable>();
        var skippedWorkRuns = new AtomicInteger();
        RuleAgentTaskStore.Factory leaseExpiryFactory = (actor, task) -> {
            clockNow.set(tLease.plusSeconds(31));
            return new RuleAgentTaskStore.Work() {
                @Override
                public RuleAgentRunner.Outcome run(AgentRunContext context, RuleAgentRunner.Input input) {
                    skippedWorkRuns.incrementAndGet();
                    return deterministicWork(actor, task, new AtomicInteger()).run(context, input);
                }

                @Override
                public boolean revalidate(ResultEnvelope previous) {
                    return false;
                }
            };
        };
        try (var preWorkStore = new RuleAgentTaskStore(
                immediateQueue::add, leaseExpiryFactory, clock, RuleAgentTaskStore.DEFAULT_LIMITS, repository, config)) {
            var created = preWorkStore.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                    "pg16-r2-prework-noreap", "trace-pg16-r2-prework");
            assertThat(immediateQueue).hasSize(1);
            immediateQueue.removeFirst().run();
            assertThat(skippedWorkRuns).hasValue(0);
            var row = jdbc.queryForMap("SELECT status, version FROM rule_agent_task WHERE task_id = ?", created.taskId());
            assertThat(row.get("status")).isEqualTo("RUNNING");
            assertThat(((Number) row.get("version")).longValue()).isEqualTo(1L);
            jdbc.update("DELETE FROM rule_agent_task WHERE task_id = ?", created.taskId());
        }

        // 2. PG16 下晚到的前台 create() 注册不得覆盖已接管运行的补捞工人取消句柄。
        Instant tCancel = clockNow.get().plusSeconds(10);
        clockNow.set(tCancel);
        var reaperEntered = new CountDownLatch(1);
        var workerInterrupted = new CountDownLatch(1);
        var workerRelease = new CountDownLatch(1);
        var capturedContexts = new CopyOnWriteArrayList<AgentRunContext>();
        var workRuns = new AtomicInteger();
        var afterCommitHook = new AtomicReference<Runnable>();

        RuleAgentTaskStateRepository hookedPgRepo = new RuleAgentTaskStateRepository() {
            @Override
            public CreateOutcome createTask(
                    Owner taskOwner, String question, String idempotencyKey, String requestSha256,
                    Map<String, String> initialConditions, Instant expiresAt, int maxRetries,
                    RuleAgentTaskStore.Limits limits, String traceId, Instant now) {
                CreateOutcome created = repository.createTask(
                        taskOwner, question, idempotencyKey, requestSha256, initialConditions,
                        expiresAt, maxRetries, limits, traceId, now);
                Runnable hook = afterCommitHook.getAndSet(null);
                if (hook != null) {
                    hook.run();
                }
                return created;
            }

            @Override
            public Optional<ClaimedExecution> claimForExecution(
                    UUID taskId, UUID expectedRunId, long expectedDbVersion,
                    Duration leaseDuration, Instant now, String traceId) {
                return repository.claimForExecution(taskId, expectedRunId, expectedDbVersion, leaseDuration, now, traceId);
            }

            @Override
            public boolean completeExecution(
                    UUID taskId, UUID expectedRunId, long claimedDbVersion, DbTaskStatus targetStatus,
                    TaskSnapshot snapshot, UUID continuationToken, Instant waitingExpiresAt,
                    int clarificationCount, int totalModelAttempts, String failureCode,
                    String traceId, long latencyMs, String tokenUsageJson, String detailJson, Instant now) {
                return repository.completeExecution(taskId, expectedRunId, claimedDbVersion, targetStatus,
                        snapshot, continuationToken, waitingExpiresAt, clarificationCount,
                        totalModelAttempts, failureCode, traceId, latencyMs, tokenUsageJson, detailJson, now);
            }

            @Override
            public boolean completeExecution(
                    UUID taskId, UUID expectedRunId, long claimedDbVersion, DbTaskStatus targetStatus,
                    TaskSnapshot snapshot, UUID continuationToken, Instant waitingExpiresAt,
                    int clarificationCount, int totalModelAttempts, String failureCode,
                    String traceId, long latencyMs, String tokenUsageJson, String detailJson, Instant now,
                    List<RuleAgentRunner.SupplementaryAudit> preCompletionAudits) {
                return repository.completeExecution(taskId, expectedRunId, claimedDbVersion, targetStatus,
                        snapshot, continuationToken, waitingExpiresAt, clarificationCount,
                        totalModelAttempts, failureCode, traceId, latencyMs, tokenUsageJson,
                        detailJson, now, preCompletionAudits);
            }

            @Override
            public ClarificationPreparation prepareClarification(
                    Owner taskOwner, UUID taskId, UUID continuationToken, long expectedSnapshotVersion,
                    String idempotencyKey, String requestSha256, Instant now) {
                return repository.prepareClarification(taskOwner, taskId, continuationToken,
                        expectedSnapshotVersion, idempotencyKey, requestSha256, now);
            }

            @Override
            public ClarificationOutcome submitClarification(
                    Owner taskOwner, UUID taskId, UUID continuationToken, long expectedDbVersion,
                    long expectedSnapshotVersion, String idempotencyKey, String requestSha256,
                    Map<String, String> updatedConditions, ResultEnvelope previousResult,
                    RuleAgentTaskStore.Limits limits, String traceId, Instant now) {
                return repository.submitClarification(taskOwner, taskId, continuationToken, expectedDbVersion,
                        expectedSnapshotVersion, idempotencyKey, requestSha256, updatedConditions,
                        previousResult, limits, traceId, now);
            }

            @Override
            public RuleAgentTaskStore.Accepted recordCancelRequest(
                    Owner taskOwner, UUID taskId, UUID runId, long snapshotVersion,
                    String idempotencyKey, String requestSha256, RuleAgentTaskStore.Limits limits,
                    String traceId, Instant now) {
                return repository.recordCancelRequest(taskOwner, taskId, runId, snapshotVersion,
                        idempotencyKey, requestSha256, limits, traceId, now);
            }

            @Override
            public TaskRecord findTask(Owner taskOwner, UUID taskId, Instant now) {
                return repository.findTask(taskOwner, taskId, now);
            }

            @Override
            public Optional<TaskRecord> findTaskForExecution(UUID taskId) {
                return repository.findTaskForExecution(taskId);
            }

            @Override
            public RuleAgentTaskStore.Accepted lookupIdempotency(
                    Owner taskOwner, RuleAgentContract.RequestAction action, String idempotencyKey, Instant now) {
                return repository.lookupIdempotency(taskOwner, action, idempotencyKey, now);
            }

            @Override
            public List<RuleAgentTaskStateRepository.ReapedTask> reapExpiredLeases(Instant now, int batchLimit) {
                return repository.reapExpiredLeases(now, batchLimit);
            }

            @Override
            public List<RuleAgentTaskStateRepository.ClaimedExecution> claimOrphanQueuedTasks(
                    Instant now, Duration minQueueAge, Duration leaseDuration, int batchLimit) {
                return repository.claimOrphanQueuedTasks(now, minQueueAge, leaseDuration, batchLimit);
            }

            @Override
            public boolean releaseClaimedExecutionToQueued(
                    UUID taskId, UUID expectedRunId, long claimedDbVersion, Instant now, String traceId) {
                return repository.releaseClaimedExecutionToQueued(taskId, expectedRunId, claimedDbVersion, now, traceId);
            }

            @Override
            public List<AuditEvent> listAuditEvents(UUID taskId) {
                return repository.listAuditEvents(taskId);
            }
        };

        try (var exec = new BoundedVirtualTaskExecutor(4, 16);
             var raceStore = new RuleAgentTaskStore(
                     exec,
                     (actor, task) -> new RuleAgentTaskStore.Work() {
                         @Override
                         public RuleAgentRunner.Outcome run(AgentRunContext context, RuleAgentRunner.Input input) {
                             workRuns.incrementAndGet();
                             capturedContexts.add(context);
                             reaperEntered.countDown();
                             try {
                                 workerRelease.await(5, TimeUnit.SECONDS);
                             } catch (InterruptedException interrupted) {
                                 workerInterrupted.countDown();
                                 Thread.currentThread().interrupt();
                                 throw new IllegalStateException("worker stopped", interrupted);
                             }
                             return deterministicWork(actor, task, new AtomicInteger()).run(context, input);
                         }

                         @Override
                         public boolean revalidate(ResultEnvelope previous) {
                             return false;
                         }
                     },
                     clock, RuleAgentTaskStore.DEFAULT_LIMITS, hookedPgRepo, config);
             var raceReaper = new RuleAgentLeaseReaper(raceStore, false, 0)) {
            afterCommitHook.set(() -> {
                clockNow.set(tCancel.plusSeconds(10));
                assertThat(raceReaper.reapOnce().recovered()).isEqualTo(1);
                try {
                    assertThat(reaperEntered.await(5, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            });
            var created = raceStore.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                    "pg16-r2-cancel-race", "trace-pg16-r2-cancel-race");
            raceStore.cancel(owner, created.taskId(),
                    new Cancel(created.runId(), created.version(), UUID.randomUUID()),
                    "pg16-r2-cancel-cmd", "trace-pg16-r2-cancel-cmd");

            assertThat(capturedContexts).hasSize(1);
            assertThat(capturedContexts.getFirst().isStopRequested()).isTrue();
            assertThat(capturedContexts.getFirst().stopReason()).isEqualTo(AgentStopReason.USER_REQUEST);
            assertThat(workerInterrupted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(awaitStatus(raceStore, owner, created.taskId(), TaskStatus.STOPPED).taskStatus())
                    .isEqualTo(TaskStatus.STOPPED);
            assertThat(workRuns).hasValue(1);
            assertThat(raceStore.history(owner, created.taskId())).hasSize(1);
            jdbc.update("DELETE FROM rule_agent_task WHERE task_id = ?", created.taskId());
        } finally {
            workerRelease.countDown();
        }

        // 3. PG16 下已过总有效期的 RUNNING 租约与正常 claimForExecution 均不得绕过 expires_at。
        Instant tTtl = clockNow.get().plusSeconds(10);
        clockNow.set(tTtl);
        var expiredRunning = repository.createTask(
                owner, "课程类别是什么？", "pg16-r2-running-ttl", "0".repeat(64),
                Map.of(), tTtl.plusSeconds(60), 2, RuleAgentTaskStore.DEFAULT_LIMITS,
                "trace-pg16-r2-running-ttl", tTtl).createdTask();
        assertThat(repository.claimForExecution(
                expiredRunning.taskId(), expiredRunning.runId(), expiredRunning.dbVersion(),
                Duration.ofSeconds(30), tTtl, "trace-pg16-r2-running-ttl")).isPresent();
        var expiredQueued = repository.createTask(
                owner, "课程类别是什么？", "pg16-r2-queued-ttl", "0".repeat(64),
                Map.of(), tTtl.plusSeconds(60), 2, RuleAgentTaskStore.DEFAULT_LIMITS,
                "trace-pg16-r2-queued-ttl", tTtl).createdTask();

        clockNow.set(tTtl.plusSeconds(65));
        assertThat(repository.claimForExecution(
                expiredQueued.taskId(), expiredQueued.runId(), expiredQueued.dbVersion(),
                Duration.ofSeconds(30), clockNow.get(), "trace-pg16-r2-queued-ttl")).isEmpty();

        var reaped = repository.reapExpiredLeases(clockNow.get(), 16);
        assertThat(reaped).hasSize(2);
        assertThat(reaped).allSatisfy(item -> assertThat(item.action())
                .isEqualTo(RuleAgentTaskStateRepository.ReapAction.FAILED));

        var runningRow = jdbc.queryForMap(
                "SELECT status, failure_code, retry_count FROM rule_agent_task WHERE task_id = ?",
                expiredRunning.taskId());
        assertThat(runningRow.get("status")).isEqualTo("FAILED");
        assertThat(runningRow.get("failure_code")).isEqualTo("TASK_EXPIRED");
        assertThat(((Number) runningRow.get("retry_count")).intValue()).isZero();
        assertThat(repository.listAuditEvents(expiredRunning.taskId())).extracting(AuditEvent::eventType)
                .contains("TASK_EXPIRED_FAILED")
                .doesNotContain("LEASE_REAPED_RETRY");

        var queuedRow = jdbc.queryForMap(
                "SELECT status, failure_code FROM rule_agent_task WHERE task_id = ?",
                expiredQueued.taskId());
        assertThat(queuedRow.get("status")).isEqualTo("FAILED");
        assertThat(queuedRow.get("failure_code")).isEqualTo("TASK_EXPIRED");
    }

    @Test
    void round3HardeningFixesObserverLeakLateMessageHistoryAndExactExpiryBoundariesOnPostgres16()
            throws Exception {
        // 1. PG16 下 exact now == leaseExpiresAt 开跑前 LEASE_LOST + 巡检立即回收且观察器登记全部释放。
        Instant tObs = clockNow.get().plusSeconds(10);
        clockNow.set(tObs);
        var leaseConfig = new ReliabilityConfig(Duration.ofSeconds(30), 2, 16, Duration.ofSeconds(5));
        AgentRunObservationDispatcher dispatcher = AgentRunObservationDispatcher.createOwned();
        try {
            var events = new CopyOnWriteArrayList<AgentRunEvent>();
            var queue = new ArrayList<Runnable>();
            var runs = new AtomicInteger();
            RuleAgentTaskStore.Factory exactLeaseFactory = (actor, task) -> {
                clockNow.set(tObs.plusSeconds(30));
                return new RuleAgentTaskStore.Work() {
                    @Override
                    public RuleAgentRunner.Outcome run(AgentRunContext context, RuleAgentRunner.Input input) {
                        runs.incrementAndGet();
                        return deterministicWork(actor, task, new AtomicInteger()).run(context, input);
                    }

                    @Override
                    public boolean revalidate(ResultEnvelope previous) {
                        return false;
                    }
                };
            };
            try (var store = new RuleAgentTaskStore(
                    queue::add, exactLeaseFactory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                    events::add, dispatcher, repository, leaseConfig)) {
                var created = store.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                        "pg16-r3-obs", "trace-pg16-r3-obs");
                queue.removeFirst().run();
                assertThat(runs).hasValue(0);
                awaitCondition(() -> dispatcher.status().registeredCount() == 0
                        && dispatcher.status().inFlightCount() == 0
                        && dispatcher.status().ticketCount() == 0);
            }
            assertThat(dispatcher.status().registeredCount()).isZero();
            var reapedAtExact = repository.reapExpiredLeases(clockNow.get(), 16);
            assertThat(reapedAtExact).hasSize(1);
            assertThat(reapedAtExact.getFirst().action()).isEqualTo(RuleAgentTaskStateRepository.ReapAction.RETRY);
            jdbc.update("DELETE FROM rule_agent_task WHERE task_id = ?", reapedAtExact.getFirst().taskId());
        } finally {
            dispatcher.close(Duration.ofSeconds(1));
            awaitCondition(() -> dispatcher.status().liveThreadCount() == 0);
        }

        // 2. PG16 下补捞先于 message() 注册并完成澄清后，history 第 2 轮保留用户回复 "A" 与 RESOLVED 状态。
        Instant tMsg = clockNow.get().plusSeconds(10);
        clockNow.set(tMsg);
        var afterClarificationCommit = new AtomicReference<Runnable>();
        RuleAgentTaskStateRepository hookedPgRepo = new RuleAgentTaskStateRepository() {
            @Override
            public CreateOutcome createTask(
                    Owner taskOwner, String question, String idempotencyKey, String requestSha256,
                    Map<String, String> initialConditions, Instant expiresAt, int maxRetries,
                    RuleAgentTaskStore.Limits limits, String traceId, Instant now) {
                return repository.createTask(taskOwner, question, idempotencyKey, requestSha256,
                        initialConditions, expiresAt, maxRetries, limits, traceId, now);
            }

            @Override
            public Optional<ClaimedExecution> claimForExecution(
                    UUID taskId, UUID expectedRunId, long expectedDbVersion,
                    Duration leaseDuration, Instant now, String traceId) {
                return repository.claimForExecution(taskId, expectedRunId, expectedDbVersion, leaseDuration, now, traceId);
            }

            @Override
            public boolean completeExecution(
                    UUID taskId, UUID expectedRunId, long claimedDbVersion, DbTaskStatus targetStatus,
                    TaskSnapshot snapshot, UUID continuationToken, Instant waitingExpiresAt,
                    int clarificationCount, int totalModelAttempts, String failureCode,
                    String traceId, long latencyMs, String tokenUsageJson, String detailJson, Instant now) {
                return repository.completeExecution(taskId, expectedRunId, claimedDbVersion, targetStatus,
                        snapshot, continuationToken, waitingExpiresAt, clarificationCount,
                        totalModelAttempts, failureCode, traceId, latencyMs, tokenUsageJson, detailJson, now);
            }

            @Override
            public boolean completeExecution(
                    UUID taskId, UUID expectedRunId, long claimedDbVersion, DbTaskStatus targetStatus,
                    TaskSnapshot snapshot, UUID continuationToken, Instant waitingExpiresAt,
                    int clarificationCount, int totalModelAttempts, String failureCode,
                    String traceId, long latencyMs, String tokenUsageJson, String detailJson, Instant now,
                    List<RuleAgentRunner.SupplementaryAudit> preCompletionAudits) {
                return repository.completeExecution(taskId, expectedRunId, claimedDbVersion, targetStatus,
                        snapshot, continuationToken, waitingExpiresAt, clarificationCount,
                        totalModelAttempts, failureCode, traceId, latencyMs, tokenUsageJson,
                        detailJson, now, preCompletionAudits);
            }

            @Override
            public ClarificationPreparation prepareClarification(
                    Owner taskOwner, UUID taskId, UUID continuationToken, long expectedSnapshotVersion,
                    String idempotencyKey, String requestSha256, Instant now) {
                return repository.prepareClarification(taskOwner, taskId, continuationToken,
                        expectedSnapshotVersion, idempotencyKey, requestSha256, now);
            }

            @Override
            public ClarificationOutcome submitClarification(
                    Owner taskOwner, UUID taskId, UUID continuationToken, long expectedDbVersion,
                    long expectedSnapshotVersion, String idempotencyKey, String requestSha256,
                    Map<String, String> updatedConditions, ResultEnvelope previousResult,
                    RuleAgentTaskStore.Limits limits, String traceId, Instant now) {
                ClarificationOutcome resumed = repository.submitClarification(taskOwner, taskId, continuationToken,
                        expectedDbVersion, expectedSnapshotVersion, idempotencyKey, requestSha256,
                        updatedConditions, previousResult, limits, traceId, now);
                Runnable hook = afterClarificationCommit.getAndSet(null);
                if (hook != null) {
                    hook.run();
                }
                return resumed;
            }

            @Override
            public RuleAgentTaskStore.Accepted recordCancelRequest(
                    Owner taskOwner, UUID taskId, UUID runId, long snapshotVersion,
                    String idempotencyKey, String requestSha256, RuleAgentTaskStore.Limits limits,
                    String traceId, Instant now) {
                return repository.recordCancelRequest(taskOwner, taskId, runId, snapshotVersion,
                        idempotencyKey, requestSha256, limits, traceId, now);
            }

            @Override
            public TaskRecord findTask(Owner taskOwner, UUID taskId, Instant now) {
                return repository.findTask(taskOwner, taskId, now);
            }

            @Override
            public Optional<TaskRecord> findTaskForExecution(UUID taskId) {
                return repository.findTaskForExecution(taskId);
            }

            @Override
            public RuleAgentTaskStore.Accepted lookupIdempotency(
                    Owner taskOwner, RuleAgentContract.RequestAction action, String idempotencyKey, Instant now) {
                return repository.lookupIdempotency(taskOwner, action, idempotencyKey, now);
            }

            @Override
            public List<RuleAgentTaskStateRepository.ReapedTask> reapExpiredLeases(Instant now, int batchLimit) {
                return repository.reapExpiredLeases(now, batchLimit);
            }

            @Override
            public List<RuleAgentTaskStateRepository.ClaimedExecution> claimOrphanQueuedTasks(
                    Instant now, Duration minQueueAge, Duration leaseDuration, int batchLimit) {
                return repository.claimOrphanQueuedTasks(now, minQueueAge, leaseDuration, batchLimit);
            }

            @Override
            public boolean releaseClaimedExecutionToQueued(
                    UUID taskId, UUID expectedRunId, long claimedDbVersion, Instant now, String traceId) {
                return repository.releaseClaimedExecutionToQueued(taskId, expectedRunId, claimedDbVersion, now, traceId);
            }

            @Override
            public List<AuditEvent> listAuditEvents(UUID taskId) {
                return repository.listAuditEvents(taskId);
            }
        };

        try (var exec = new BoundedVirtualTaskExecutor(4, 16);
             var msgStore = new RuleAgentTaskStore(
                     exec, (actor, task) -> deterministicWork(actor, task, new AtomicInteger()),
                     clock, RuleAgentTaskStore.DEFAULT_LIMITS, hookedPgRepo, leaseConfig);
             var msgReaper = new RuleAgentLeaseReaper(msgStore, false, 0)) {
            var first = msgStore.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                    "pg16-r3-msg-1", "trace-pg16-r3-msg-1");
            TaskSnapshot waiting = awaitStatus(msgStore, owner, first.taskId(), TaskStatus.WAITING_USER);

            afterClarificationCommit.set(() -> {
                clockNow.set(tMsg.plusSeconds(10));
                assertThat(msgReaper.reapOnce().recovered()).isEqualTo(1);
                try {
                    awaitStatus(msgStore, owner, first.taskId(), TaskStatus.RESOLVED);
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            });
            msgStore.message(owner, first.taskId(),
                    new Message("A", waiting.continuationToken(), waiting.version(), UUID.randomUUID()),
                    "pg16-r3-msg-2", "trace-pg16-r3-msg-2");

            List<RuleAgentTaskStore.Turn> history = msgStore.history(owner, first.taskId());
            assertThat(history).hasSize(2);
            assertThat(history.get(1).message()).isEqualTo("A");
            assertThat(history.get(1).status()).isEqualTo(TaskStatus.RESOLVED);
            assertThat(history.get(1).attempts()).isPositive();
            awaitExecutorIdle(exec, 20);
            jdbc.update("DELETE FROM rule_agent_task WHERE task_id = ?", first.taskId());
        }

        // 3. PG16 下 exact now == expiresAt < leaseExpiresAt 的 RUNNING 任务立即直转 FAILED/TASK_EXPIRED，且 exact expiresAt QUEUED 两种抢占均拒绝。
        Instant tExact = clockNow.get().plusSeconds(10);
        clockNow.set(tExact);
        var runningTtlEarly = repository.createTask(
                owner, "课程类别是什么？", "pg16-r3-running-exact-ttl", "0".repeat(64),
                Map.of(), tExact.plusSeconds(30), 2, RuleAgentTaskStore.DEFAULT_LIMITS,
                "trace-pg16-r3-running-exact", tExact).createdTask();
        assertThat(repository.claimForExecution(
                runningTtlEarly.taskId(), runningTtlEarly.runId(), runningTtlEarly.dbVersion(),
                Duration.ofSeconds(120), tExact, "trace-pg16-r3-running-exact")).isPresent();

        var queuedExact = repository.createTask(
                owner, "课程类别是什么？", "pg16-r3-queued-exact-ttl", "0".repeat(64),
                Map.of(), tExact.plusSeconds(30), 2, RuleAgentTaskStore.DEFAULT_LIMITS,
                "trace-pg16-r3-queued-exact", tExact).createdTask();

        clockNow.set(tExact.plusSeconds(30));
        assertThat(repository.claimForExecution(
                queuedExact.taskId(), queuedExact.runId(), queuedExact.dbVersion(),
                Duration.ofSeconds(30), clockNow.get(), "trace-pg16-r3-queued-exact")).isEmpty();
        assertThat(repository.claimOrphanQueuedTasks(
                clockNow.get(), Duration.ZERO, Duration.ofSeconds(30), 16)).isEmpty();

        var reaped = repository.reapExpiredLeases(clockNow.get(), 16);
        assertThat(reaped).hasSize(2);
        assertThat(reaped).allSatisfy(item -> assertThat(item.action())
                .isEqualTo(RuleAgentTaskStateRepository.ReapAction.FAILED));
        var runningRow = jdbc.queryForMap(
                "SELECT status, failure_code, retry_count FROM rule_agent_task WHERE task_id = ?",
                runningTtlEarly.taskId());
        assertThat(runningRow.get("status")).isEqualTo("FAILED");
        assertThat(runningRow.get("failure_code")).isEqualTo("TASK_EXPIRED");
        assertThat(((Number) runningRow.get("retry_count")).intValue()).isZero();
        assertThat(repository.listAuditEvents(runningTtlEarly.taskId())).extracting(AuditEvent::eventType)
                .contains("TASK_EXPIRED_FAILED");
        jdbc.update("DELETE FROM rule_agent_task WHERE task_id IN (?, ?)",
                runningTtlEarly.taskId(), queuedExact.taskId());
    }

    @Test
    void round4HardeningFixesDispatchCancelRaceVersionHighWaterAndFactoryThrowOnPostgres16()
            throws Exception {
        var leaseConfig = new ReliabilityConfig(Duration.ofSeconds(30), 2, 16, Duration.ofSeconds(5));
        AgentRunObservationDispatcher dispatcher = AgentRunObservationDispatcher.createOwned();
        try {
            var obsEvents = new CopyOnWriteArrayList<AgentRunEvent>();
            var dispatchHook = new AtomicReference<Runnable>();
            var foregroundDeferred = new CopyOnWriteArrayList<Runnable>();
            var workRuns = new AtomicInteger();

            RuleAgentTaskStore.PermitAwareExecutor rejectingPermitExecutor =
                    new RuleAgentTaskStore.PermitAwareExecutor() {
                        @Override
                        public List<? extends RuleAgentTaskStore.ExecutionPermit> tryReserveExecutionPermits(
                                int maxCount) {
                            return List.of(() -> { });
                        }

                        @Override
                        public void executeReserved(RuleAgentTaskStore.ExecutionPermit permit, Runnable command) {
                            Runnable hook = dispatchHook.getAndSet(null);
                            if (hook != null) {
                                hook.run();
                            }
                            throw new RejectedExecutionException("pg16 synthetic dispatch rejection");
                        }

                        @Override
                        public void execute(Runnable command) {
                            foregroundDeferred.add(command);
                        }
                    };

            // 1a (Order 1 & Order 2): PG16 下孤儿派发拒绝与 cancel() 双向交错均不得泄漏观察器。
            Instant t0 = clockNow.get().plusSeconds(10);
            clockNow.set(t0);
            var orphan1 = repository.createTask(
                    owner, "课程类别是什么？", "pg16-r4-order1", "0".repeat(64),
                    Map.of(), t0.plusSeconds(300), 2, RuleAgentTaskStore.DEFAULT_LIMITS,
                    "trace-pg16-r4-o1", t0).createdTask();

            try (var store = new RuleAgentTaskStore(
                    rejectingPermitExecutor,
                    (actor, task) -> {
                        workRuns.incrementAndGet();
                        return deterministicWork(actor, task, new AtomicInteger());
                    },
                    clock, RuleAgentTaskStore.DEFAULT_LIMITS, obsEvents::add, dispatcher, repository, leaseConfig);
                 var reaper = new RuleAgentLeaseReaper(store, false, 0)) {
                clockNow.set(t0.plusSeconds(10));
                dispatchHook.set(() -> store.cancel(
                        owner, orphan1.taskId(),
                        new Cancel(orphan1.runId(), orphan1.snapshotVersion(), UUID.randomUUID()),
                        "pg16-r4-o1-cancel", "trace-pg16-r4-o1-cancel"));
                var summary1 = reaper.reapOnce();
                assertThat(summary1.recovered()).isZero();
                assertThat(summary1.stopped()).isEqualTo(1);
                awaitCondition(() -> dispatcher.status().registeredCount() == 0
                        && dispatcher.status().inFlightCount() == 0
                        && dispatcher.status().ticketCount() == 0);
                assertThat(repository.listAuditEvents(orphan1.taskId())).extracting(AuditEvent::eventType)
                        .contains("TASK_DISPATCH_RELEASED", "TASK_STOPPED");

                Instant t1 = clockNow.get().plusSeconds(10);
                clockNow.set(t1);
                var orphan2 = repository.createTask(
                        owner, "课程类别是什么？", "pg16-r4-order2", "0".repeat(64),
                        Map.of(), t1.plusSeconds(300), 2, RuleAgentTaskStore.DEFAULT_LIMITS,
                        "trace-pg16-r4-o2", t1).createdTask();
                clockNow.set(t1.plusSeconds(10));
                assertThat(reaper.reapOnce().recovered()).isZero();
                store.cancel(owner, orphan2.taskId(),
                        new Cancel(orphan2.runId(), orphan2.snapshotVersion(), UUID.randomUUID()),
                        "pg16-r4-o2-cancel", "trace-pg16-r4-o2-cancel");
                assertThat(dispatcher.status().registeredCount()).isZero();
                assertThat(reaper.reapOnce().stopped()).isEqualTo(1);
                jdbc.update("DELETE FROM rule_agent_task WHERE task_id IN (?, ?)",
                        orphan1.taskId(), orphan2.taskId());
            }

            // 2. PG16 下派发失败清槽后，activeDbVersion 高水位阻止晚到 create(v0) 倒退版本号。
            Instant tVer = clockNow.get().plusSeconds(10);
            clockNow.set(tVer);
            foregroundDeferred.clear();
            var afterCreateHook = new AtomicReference<Runnable>();
            RuleAgentTaskStateRepository hookedPgRepo = new RuleAgentTaskStateRepository() {
                @Override
                public CreateOutcome createTask(
                        Owner taskOwner, String question, String idempotencyKey, String requestSha256,
                        Map<String, String> initialConditions, Instant expiresAt, int maxRetries,
                        RuleAgentTaskStore.Limits limits, String traceId, Instant now) {
                    CreateOutcome created = repository.createTask(
                            taskOwner, question, idempotencyKey, requestSha256,
                            initialConditions, expiresAt, maxRetries, limits, traceId, now);
                    Runnable hook = afterCreateHook.getAndSet(null);
                    if (hook != null) {
                        hook.run();
                    }
                    return created;
                }

                @Override
                public Optional<ClaimedExecution> claimForExecution(
                        UUID taskId, UUID expectedRunId, long expectedDbVersion,
                        Duration leaseDuration, Instant now, String traceId) {
                    return repository.claimForExecution(
                            taskId, expectedRunId, expectedDbVersion, leaseDuration, now, traceId);
                }

                @Override
                public boolean completeExecution(
                        UUID taskId, UUID expectedRunId, long claimedDbVersion, DbTaskStatus targetStatus,
                        TaskSnapshot snapshot, UUID continuationToken, Instant waitingExpiresAt,
                        int clarificationCount, int totalModelAttempts, String failureCode,
                        String traceId, long latencyMs, String tokenUsageJson, String detailJson, Instant now) {
                    return repository.completeExecution(
                            taskId, expectedRunId, claimedDbVersion, targetStatus, snapshot,
                            continuationToken, waitingExpiresAt, clarificationCount, totalModelAttempts,
                            failureCode, traceId, latencyMs, tokenUsageJson, detailJson, now);
                }

                @Override
                public boolean completeExecution(
                        UUID taskId, UUID expectedRunId, long claimedDbVersion, DbTaskStatus targetStatus,
                        TaskSnapshot snapshot, UUID continuationToken, Instant waitingExpiresAt,
                        int clarificationCount, int totalModelAttempts, String failureCode,
                        String traceId, long latencyMs, String tokenUsageJson, String detailJson, Instant now,
                        List<RuleAgentRunner.SupplementaryAudit> preCompletionAudits) {
                    return repository.completeExecution(
                            taskId, expectedRunId, claimedDbVersion, targetStatus, snapshot,
                            continuationToken, waitingExpiresAt, clarificationCount, totalModelAttempts,
                            failureCode, traceId, latencyMs, tokenUsageJson, detailJson, now, preCompletionAudits);
                }

                @Override
                public ClarificationPreparation prepareClarification(
                        Owner taskOwner, UUID taskId, UUID continuationToken, long expectedSnapshotVersion,
                        String idempotencyKey, String requestSha256, Instant now) {
                    return repository.prepareClarification(taskOwner, taskId, continuationToken,
                            expectedSnapshotVersion, idempotencyKey, requestSha256, now);
                }

                @Override
                public ClarificationOutcome submitClarification(
                        Owner taskOwner, UUID taskId, UUID continuationToken, long expectedDbVersion,
                        long expectedSnapshotVersion, String idempotencyKey, String requestSha256,
                        Map<String, String> updatedConditions, ResultEnvelope previousResult,
                        RuleAgentTaskStore.Limits limits, String traceId, Instant now) {
                    return repository.submitClarification(taskOwner, taskId, continuationToken, expectedDbVersion,
                            expectedSnapshotVersion, idempotencyKey, requestSha256, updatedConditions,
                            previousResult, limits, traceId, now);
                }

                @Override
                public RuleAgentTaskStore.Accepted recordCancelRequest(
                        Owner taskOwner, UUID taskId, UUID runId, long snapshotVersion,
                        String idempotencyKey, String requestSha256, RuleAgentTaskStore.Limits limits,
                        String traceId, Instant now) {
                    return repository.recordCancelRequest(taskOwner, taskId, runId, snapshotVersion,
                            idempotencyKey, requestSha256, limits, traceId, now);
                }

                @Override
                public TaskRecord findTask(Owner taskOwner, UUID taskId, Instant now) {
                    return repository.findTask(taskOwner, taskId, now);
                }

                @Override
                public Optional<TaskRecord> findTaskForExecution(UUID taskId) {
                    return repository.findTaskForExecution(taskId);
                }

                @Override
                public RuleAgentTaskStore.Accepted lookupIdempotency(
                        Owner taskOwner, RuleAgentContract.RequestAction action, String idempotencyKey, Instant now) {
                    return repository.lookupIdempotency(taskOwner, action, idempotencyKey, now);
                }

                @Override
                public List<RuleAgentTaskStateRepository.ReapedTask> reapExpiredLeases(Instant now, int batchLimit) {
                    return repository.reapExpiredLeases(now, batchLimit);
                }

                @Override
                public List<RuleAgentTaskStateRepository.ClaimedExecution> claimOrphanQueuedTasks(
                        Instant now, Duration minQueueAge, Duration leaseDuration, int batchLimit) {
                    return repository.claimOrphanQueuedTasks(now, minQueueAge, leaseDuration, batchLimit);
                }

                @Override
                public boolean releaseClaimedExecutionToQueued(
                        UUID taskId, UUID expectedRunId, long claimedDbVersion, Instant now, String traceId) {
                    return repository.releaseClaimedExecutionToQueued(
                            taskId, expectedRunId, claimedDbVersion, now, traceId);
                }

                @Override
                public List<AuditEvent> listAuditEvents(UUID taskId) {
                    return repository.listAuditEvents(taskId);
                }
            };
            try (var store = new RuleAgentTaskStore(
                    rejectingPermitExecutor,
                    (actor, task) -> {
                        workRuns.incrementAndGet();
                        return deterministicWork(actor, task, new AtomicInteger());
                    },
                    clock, RuleAgentTaskStore.DEFAULT_LIMITS, obsEvents::add, dispatcher, hookedPgRepo, leaseConfig);
                 var reaper = new RuleAgentLeaseReaper(store, false, 0)) {
                afterCreateHook.set(() -> {
                    clockNow.set(tVer.plusSeconds(10));
                    assertThat(reaper.reapOnce().recovered()).isZero();
                });
                var accepted = store.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                        "pg16-r4-ver-hwm", "trace-pg16-r4-ver");
                store.cancel(owner, accepted.taskId(),
                        new Cancel(accepted.runId(), accepted.version(), UUID.randomUUID()),
                        "pg16-r4-ver-cancel", "trace-pg16-r4-ver-cancel");
                assertThat(dispatcher.status().registeredCount()).isZero();
                foregroundDeferred.forEach(Runnable::run);
                assertThat(dispatcher.status().registeredCount()).isZero();
                assertThat(reaper.reapOnce().stopped()).isEqualTo(1);
                jdbc.update("DELETE FROM rule_agent_task WHERE task_id = ?", accepted.taskId());
            }

            // 3. PG16 下 maxRetries=0 时 factory.open() 因巡检终态中断抛异常，必须走 LEASE_LOST 清理且不写事务 B。
            Instant tFactoryThrow = clockNow.get().plusSeconds(10);
            clockNow.set(tFactoryThrow);
            var zeroRetryConfig = new ReliabilityConfig(Duration.ofSeconds(30), 0, 16, Duration.ofSeconds(5));
            var throwQueue = new ArrayList<Runnable>();
            var storeRef = new AtomicReference<RuleAgentTaskStore>();
            RuleAgentTaskStore.Factory throwingFactory = (actor, task) -> {
                clockNow.set(tFactoryThrow.plusSeconds(31));
                assertThat(storeRef.get().reapExpiredLeases().failed()).isEqualTo(1);
                RuleAgentRunDeadline.checkActive();
                throw new AssertionError("unreachable");
            };
            try (var store = new RuleAgentTaskStore(
                    throwQueue::add, throwingFactory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                    obsEvents::add, dispatcher, repository, zeroRetryConfig)) {
                storeRef.set(store);
                var accepted = store.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                        "pg16-r4-factory-throw", "trace-pg16-r4-factory-throw");
                assertThat(throwQueue).hasSize(1);
                throwQueue.removeFirst().run();
                awaitCondition(() -> dispatcher.status().registeredCount() == 0
                        && dispatcher.status().inFlightCount() == 0
                        && dispatcher.status().ticketCount() == 0);
                var row = jdbc.queryForMap(
                        "SELECT status, failure_code FROM rule_agent_task WHERE task_id = ?",
                        accepted.taskId());
                assertThat(row.get("status")).isEqualTo("FAILED");
                assertThat(row.get("failure_code")).isEqualTo("LEASE_EXPIRED_MAX_RETRIES");
                assertThat(repository.listAuditEvents(accepted.taskId())).extracting(AuditEvent::eventType)
                        .contains("LEASE_REAPED_FAILED")
                        .doesNotContain("TASK_STALE_WRITE_DISCARDED");
            }
            assertThat(dispatcher.status().registeredCount()).isZero();
            assertThat(workRuns).hasValue(0);
        } finally {
            dispatcher.close(Duration.ofSeconds(1));
            awaitCondition(() -> dispatcher.status().liveThreadCount() == 0);
        }
    }

    @Test
    void round5HardeningFixesCloseOrphanRaceProbeAndErrorCleanupAndConcurrentCancelOnPostgres16()
            throws Exception {
        var leaseConfig = new ReliabilityConfig(Duration.ofSeconds(30), 2, 16, Duration.ofSeconds(5));
        AgentRunObservationDispatcher dispatcher = AgentRunObservationDispatcher.createOwned();
        ExecutorService racePool = Executors.newFixedThreadPool(2);
        try {
            var obsEvents = new CopyOnWriteArrayList<AgentRunEvent>();
            var factoryCalls = new AtomicInteger();
            var workRuns = new AtomicInteger();

            // 1. PG16 下孤儿派发失败清槽后二次补捞在 claimOrphanQueuedTasks 后遇 close()：回退 QUEUED 且 0 工厂调用。
            Instant tClose = clockNow.get().plusSeconds(10);
            clockNow.set(tClose);
            var orphanClose = repository.createTask(
                    owner, "课程类别是什么？", "pg16-r5-close-race", "0".repeat(64),
                    Map.of(), tClose.plusSeconds(300), 2, RuleAgentTaskStore.DEFAULT_LIMITS,
                    "trace-pg16-r5-close", tClose).createdTask();

            var rejectOnce = new AtomicBoolean(true);
            var hookAfterClaim = new AtomicReference<Runnable>();
            var failProbe = new AtomicBoolean(false);
            var deferredQueue = new CopyOnWriteArrayList<Runnable>();
            RuleAgentTaskStateRepository hookPgRepo = new RuleAgentTaskStateRepository() {
                @Override
                public CreateOutcome createTask(
                        Owner taskOwner, String question, String idempotencyKey, String requestSha256,
                        Map<String, String> initialConditions, Instant expiresAt, int maxRetries,
                        RuleAgentTaskStore.Limits limits, String traceId, Instant now) {
                    return repository.createTask(taskOwner, question, idempotencyKey, requestSha256,
                            initialConditions, expiresAt, maxRetries, limits, traceId, now);
                }

                @Override
                public Optional<ClaimedExecution> claimForExecution(
                        UUID taskId, UUID expectedRunId, long expectedDbVersion,
                        Duration leaseDuration, Instant now, String traceId) {
                    return repository.claimForExecution(
                            taskId, expectedRunId, expectedDbVersion, leaseDuration, now, traceId);
                }

                @Override
                public boolean completeExecution(
                        UUID taskId, UUID expectedRunId, long claimedDbVersion, DbTaskStatus targetStatus,
                        TaskSnapshot snapshot, UUID continuationToken, Instant waitingExpiresAt,
                        int clarificationCount, int totalModelAttempts, String failureCode,
                        String traceId, long latencyMs, String tokenUsageJson, String detailJson, Instant now) {
                    return repository.completeExecution(
                            taskId, expectedRunId, claimedDbVersion, targetStatus, snapshot,
                            continuationToken, waitingExpiresAt, clarificationCount, totalModelAttempts,
                            failureCode, traceId, latencyMs, tokenUsageJson, detailJson, now);
                }

                @Override
                public boolean completeExecution(
                        UUID taskId, UUID expectedRunId, long claimedDbVersion, DbTaskStatus targetStatus,
                        TaskSnapshot snapshot, UUID continuationToken, Instant waitingExpiresAt,
                        int clarificationCount, int totalModelAttempts, String failureCode,
                        String traceId, long latencyMs, String tokenUsageJson, String detailJson, Instant now,
                        List<RuleAgentRunner.SupplementaryAudit> preCompletionAudits) {
                    return repository.completeExecution(
                            taskId, expectedRunId, claimedDbVersion, targetStatus, snapshot,
                            continuationToken, waitingExpiresAt, clarificationCount, totalModelAttempts,
                            failureCode, traceId, latencyMs, tokenUsageJson, detailJson, now, preCompletionAudits);
                }

                @Override
                public ClarificationPreparation prepareClarification(
                        Owner taskOwner, UUID taskId, UUID continuationToken, long expectedSnapshotVersion,
                        String idempotencyKey, String requestSha256, Instant now) {
                    return repository.prepareClarification(taskOwner, taskId, continuationToken,
                            expectedSnapshotVersion, idempotencyKey, requestSha256, now);
                }

                @Override
                public ClarificationOutcome submitClarification(
                        Owner taskOwner, UUID taskId, UUID continuationToken, long expectedDbVersion,
                        long expectedSnapshotVersion, String idempotencyKey, String requestSha256,
                        Map<String, String> updatedConditions, ResultEnvelope previousResult,
                        RuleAgentTaskStore.Limits limits, String traceId, Instant now) {
                    return repository.submitClarification(taskOwner, taskId, continuationToken, expectedDbVersion,
                            expectedSnapshotVersion, idempotencyKey, requestSha256, updatedConditions,
                            previousResult, limits, traceId, now);
                }

                @Override
                public RuleAgentTaskStore.Accepted recordCancelRequest(
                        Owner taskOwner, UUID taskId, UUID runId, long snapshotVersion,
                        String idempotencyKey, String requestSha256, RuleAgentTaskStore.Limits limits,
                        String traceId, Instant now) {
                    return repository.recordCancelRequest(taskOwner, taskId, runId, snapshotVersion,
                            idempotencyKey, requestSha256, limits, traceId, now);
                }

                @Override
                public TaskRecord findTask(Owner taskOwner, UUID taskId, Instant now) {
                    return repository.findTask(taskOwner, taskId, now);
                }

                @Override
                public Optional<TaskRecord> findTaskForExecution(UUID taskId) {
                    if (failProbe.compareAndSet(true, false)) {
                        throw new IllegalStateException("pg16 synthetic probe read failure");
                    }
                    return repository.findTaskForExecution(taskId);
                }

                @Override
                public RuleAgentTaskStore.Accepted lookupIdempotency(
                        Owner taskOwner, RuleAgentContract.RequestAction action, String idempotencyKey, Instant now) {
                    return repository.lookupIdempotency(taskOwner, action, idempotencyKey, now);
                }

                @Override
                public List<RuleAgentTaskStateRepository.ReapedTask> reapExpiredLeases(Instant now, int batchLimit) {
                    return repository.reapExpiredLeases(now, batchLimit);
                }

                @Override
                public List<RuleAgentTaskStateRepository.ClaimedExecution> claimOrphanQueuedTasks(
                        Instant now, Duration minQueueAge, Duration leaseDuration, int batchLimit) {
                    List<RuleAgentTaskStateRepository.ClaimedExecution> claimed =
                            repository.claimOrphanQueuedTasks(now, minQueueAge, leaseDuration, batchLimit);
                    Runnable hook = hookAfterClaim.getAndSet(null);
                    if (hook != null) {
                        hook.run();
                    }
                    return claimed;
                }

                @Override
                public boolean releaseClaimedExecutionToQueued(
                        UUID taskId, UUID expectedRunId, long claimedDbVersion, Instant now, String traceId) {
                    return repository.releaseClaimedExecutionToQueued(
                            taskId, expectedRunId, claimedDbVersion, now, traceId);
                }

                @Override
                public List<AuditEvent> listAuditEvents(UUID taskId) {
                    return repository.listAuditEvents(taskId);
                }
            };

            RuleAgentTaskStore.PermitAwareExecutor closeExec = new RuleAgentTaskStore.PermitAwareExecutor() {
                @Override
                public List<? extends RuleAgentTaskStore.ExecutionPermit> tryReserveExecutionPermits(int maxCount) {
                    return List.of(() -> { });
                }

                @Override
                public void executeReserved(RuleAgentTaskStore.ExecutionPermit permit, Runnable command) {
                    if (rejectOnce.compareAndSet(true, false)) {
                        throw new RejectedExecutionException("pg16 reject wave 1");
                    }
                    command.run();
                }

                @Override
                public void execute(Runnable command) {
                    deferredQueue.add(command);
                }
            };

            try (var closeStore = new RuleAgentTaskStore(
                    closeExec,
                    (actor, task) -> {
                        factoryCalls.incrementAndGet();
                        workRuns.incrementAndGet();
                        return deterministicWork(actor, task, new AtomicInteger());
                    },
                    clock, RuleAgentTaskStore.DEFAULT_LIMITS, obsEvents::add, dispatcher, hookPgRepo, leaseConfig);
                 var closeReaper = new RuleAgentLeaseReaper(closeStore, false, 0)) {
                clockNow.set(tClose.plusSeconds(10));
                assertThat(closeReaper.reapOnce().recovered()).isZero();
                clockNow.set(tClose.plusSeconds(20));
                hookAfterClaim.set(closeStore::close);
                assertThat(closeReaper.reapOnce().recovered()).isZero();
            }
            assertThat(factoryCalls).hasValue(0);
            assertThat(workRuns).hasValue(0);
            var rolledRow = jdbc.queryForMap(
                    "SELECT status, version, retry_count FROM rule_agent_task WHERE task_id = ?",
                    orphanClose.taskId());
            assertThat(rolledRow.get("status")).isEqualTo("QUEUED");
            assertThat(((Number) rolledRow.get("version")).longValue()).isEqualTo(4L);
            assertThat(((Number) rolledRow.get("retry_count")).intValue()).isZero();
            assertThat(repository.listAuditEvents(orphanClose.taskId())).extracting(AuditEvent::eventType)
                    .contains("TASK_DISPATCH_RELEASED");
            jdbc.update("DELETE FROM rule_agent_task WHERE task_id = ?", orphanClose.taskId());

            // 2a & 2b. PG16 下 factory.open() 抛取消后复查抛 RuntimeException，以及直接抛 Error，均清槽并排空观察器。
            Instant tProbe = clockNow.get().plusSeconds(10);
            clockNow.set(tProbe);
            var zeroRetryConfig = new ReliabilityConfig(Duration.ofSeconds(30), 0, 16, Duration.ofSeconds(5));
            var probeQueue = new ArrayList<Runnable>();
            var probeStoreRef = new AtomicReference<RuleAgentTaskStore>();
            RuleAgentTaskStore.Factory probeFactory = (actor, task) -> {
                clockNow.set(tProbe.plusSeconds(31));
                assertThat(probeStoreRef.get().reapExpiredLeases().failed()).isEqualTo(1);
                failProbe.set(true);
                RuleAgentRunDeadline.checkActive();
                throw new AssertionError("unreachable");
            };
            try (var probeStore = new RuleAgentTaskStore(
                    probeQueue::add, probeFactory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                    obsEvents::add, dispatcher, hookPgRepo, zeroRetryConfig)) {
                probeStoreRef.set(probeStore);
                var accepted = probeStore.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                        "pg16-r5-probe-throw", "trace-pg16-r5-probe");
                Runnable queuedProbeTask = probeQueue.removeFirst();
                queuedProbeTask.run();
                // 显式消费 Future，确认 probe 复核抛异常路径没有向调用线程泄漏未处理异常。
                ((Future<?>) queuedProbeTask).get();
                assertThat(failProbe.get()).isFalse();
                awaitCondition(() -> dispatcher.status().registeredCount() == 0
                        && dispatcher.status().inFlightCount() == 0
                        && dispatcher.status().ticketCount() == 0);
                assertThat(probeStore.activeJobs()).isZero();
                jdbc.update("DELETE FROM rule_agent_task WHERE task_id = ?", accepted.taskId());
            }

            Instant tErr = clockNow.get().plusSeconds(10);
            clockNow.set(tErr);
            var errQueue = new ArrayList<Runnable>();
            var errStoreRef = new AtomicReference<RuleAgentTaskStore>();
            RuleAgentTaskStore.Factory errFactory = (actor, task) -> {
                clockNow.set(tErr.plusSeconds(31));
                assertThat(errStoreRef.get().reapExpiredLeases().failed()).isEqualTo(1);
                throw new AssertionError("pg16 fatal factory error");
            };
            try (var errStore = new RuleAgentTaskStore(
                    errQueue::add, errFactory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                    obsEvents::add, dispatcher, repository, zeroRetryConfig)) {
                errStoreRef.set(errStore);
                var accepted = errStore.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                        "pg16-r5-factory-err", "trace-pg16-r5-err");
                Runnable queuedErrTask = errQueue.removeFirst();
                queuedErrTask.run();
                assertThatThrownBy(() -> ((Future<?>) queuedErrTask).get())
                        .isInstanceOf(java.util.concurrent.ExecutionException.class)
                        .hasCauseInstanceOf(AssertionError.class);
                awaitCondition(() -> dispatcher.status().registeredCount() == 0
                        && dispatcher.status().inFlightCount() == 0
                        && dispatcher.status().ticketCount() == 0);
                assertThat(errStore.activeJobs()).isZero();
                jdbc.update("DELETE FROM rule_agent_task WHERE task_id = ?", accepted.taskId());
            }

            // 3. PG16 下 12 轮双线程 CyclicBarrier 并发交错 cancel() 与孤儿派发拒绝，验证零观察器泄漏。
            var barrierRef = new AtomicReference<CyclicBarrier>();
            RuleAgentTaskStore.PermitAwareExecutor concurrentRejectExec =
                    new RuleAgentTaskStore.PermitAwareExecutor() {
                        @Override
                        public List<? extends RuleAgentTaskStore.ExecutionPermit> tryReserveExecutionPermits(
                                int maxCount) {
                            return List.of(() -> { });
                        }

                        @Override
                        public void executeReserved(RuleAgentTaskStore.ExecutionPermit permit, Runnable command) {
                            CyclicBarrier barrier = barrierRef.get();
                            if (barrier != null) {
                                try {
                                    barrier.await(5, TimeUnit.SECONDS);
                                } catch (Exception e) {
                                    throw new AssertionError(e);
                                }
                            }
                            throw new RejectedExecutionException("pg16 concurrent stress reject");
                        }

                        @Override
                        public void execute(Runnable command) {
                            deferredQueue.add(command);
                        }
                    };

            try (var raceStore = new RuleAgentTaskStore(
                    concurrentRejectExec,
                    (actor, task) -> {
                        workRuns.incrementAndGet();
                        return deterministicWork(actor, task, new AtomicInteger());
                    },
                    clock, RuleAgentTaskStore.DEFAULT_LIMITS, obsEvents::add, dispatcher, repository, leaseConfig);
                 var raceReaper = new RuleAgentLeaseReaper(raceStore, false, 0)) {
                for (int iter = 0; iter < 12; iter++) {
                    Instant tIter = clockNow.get().plusSeconds(310);
                    clockNow.set(tIter);
                    var orphan = repository.createTask(
                            owner, "课程类别是什么？", "pg16-r5-stress-" + iter, "0".repeat(64),
                            Map.of(), tIter.plusSeconds(300), 2, RuleAgentTaskStore.DEFAULT_LIMITS,
                            "trace-pg16-r5-stress-" + iter, tIter).createdTask();
                    clockNow.set(tIter.plusSeconds(10));
                    var gate = new CyclicBarrier(2);
                    barrierRef.set(gate);
                    Future<?> reapFuture = racePool.submit(() -> raceReaper.reapOnce());
                    final int iterNum = iter;
                    Future<?> cancelFuture = racePool.submit(() -> {
                        try {
                            gate.await(5, TimeUnit.SECONDS);
                        } catch (Exception e) {
                            throw new AssertionError(e);
                        }
                        return raceStore.cancel(
                                owner, orphan.taskId(),
                                new Cancel(orphan.runId(), orphan.snapshotVersion(), UUID.randomUUID()),
                                "pg16-r5-stress-cancel-" + iterNum, "trace-pg16-r5-stress-cancel-" + iterNum);
                    });
                    reapFuture.get(5, TimeUnit.SECONDS);
                    cancelFuture.get(5, TimeUnit.SECONDS);
                    barrierRef.set(null);
                    jdbc.update("DELETE FROM rule_agent_task WHERE task_id = ?", orphan.taskId());
                }
                awaitCondition(() -> dispatcher.status().registeredCount() == 0
                        && dispatcher.status().inFlightCount() == 0
                        && dispatcher.status().ticketCount() == 0);
                assertThat(workRuns).hasValue(0);
            }
            assertThat(dispatcher.status().registeredCount()).isZero();
        } finally {
            racePool.shutdownNow();
            dispatcher.close(Duration.ofSeconds(1));
            awaitCondition(() -> dispatcher.status().liveThreadCount() == 0);
        }
    }

    /**
     * P0-B-2：在真实 PG16 上同一数据库、同一数据量对比 V29 原子容量锁（开关 false/true）。
     *
     * <p>旧基线依赖 READ COMMITTED 下的 count(*) 先查后插，天然存在超发窗口；V29 通过 GLOBAL +
     * ACTOR 锁行把“判容量 + 插入”串行化。基线只记录事实不强行断言必然超发（调度可能偶然不撞车），
     * 候选则必须每轮零超发，否则说明锁没有真正覆盖插入事务。</p>
     */
    @Test
    void atomicCapacityLockEliminatesOversubscriptionAndDedupsAtCapacityOnPostgres16() throws Exception {
        var baselineRepo = new JdbcRuleAgentTaskStateRepository(dataSource, txManager, false);
        var lockedRepo = repository;
        int rounds = 8;
        int threads = 10;
        var actors = List.of(
                new Owner(UUID.randomUUID(), UUID.randomUUID()),
                new Owner(UUID.randomUUID(), UUID.randomUUID()),
                new Owner(UUID.randomUUID(), UUID.randomUUID()),
                new Owner(UUID.randomUUID(), UUID.randomUUID()));
        // Limits 强制 maxTasksPerActor <= maxTasks：题目原本的 3/10 非法，这里取 3/3，
        // 让全局上限成为唯一绑定约束；场景 A 保持 50/2 以单独验证主体上限。
        var globalLimits = new RuleAgentTaskStore.Limits(3, 3, 4096);
        var actorLimits = new RuleAgentTaskStore.Limits(50, 2, 4096);
        var candidateLatenciesMs = new CopyOnWriteArrayList<Long>();

        int baselineGlobalOversubscribedRounds = 0;
        int baselineGlobalMaxActive = 0;
        int lockedGlobalMaxActive = 0;
        int baselineActorOversubscribedRounds = 0;
        int baselineActorMaxActive = 0;
        int lockedActorMaxActive = 0;
        int crossActionKeyOversub = 0;

        try (ExecutorService pool = Executors.newFixedThreadPool(Math.max(threads, 12))) {
            for (int round = 0; round < rounds; round++) {
                Instant t0 = Instant.parse("2026-11-27T09:00:00Z").plusSeconds(round * 120L);
                final int roundIndex = round;
                final Instant roundStart = t0;
                clockNow.set(t0);

                // 场景 G 基线：无锁 10 并发、4 主体、10 个不同键，观察是否突破全局 3。
                cleanReliabilityTables();
                var baselineGlobal = barrierBurst(pool, threads, new CyclicBarrier(threads), index ->
                        timedCreate(baselineRepo, actors.get(index % actors.size()),
                                "p0b2-baseline-global-" + roundIndex + "-" + index, roundStart, globalLimits,
                                "trace-p0b2-baseline-global", candidateLatenciesMs, false));
                assertNoNonCapacityFailure(baselineGlobal);
                int baselineActive = countActiveRows(t0);
                baselineGlobalMaxActive = Math.max(baselineGlobalMaxActive, baselineActive);
                if (baselineActive > globalLimits.maxTasks()) {
                    baselineGlobalOversubscribedRounds++;
                }

                // 场景 G 候选：V29 锁必须每轮恰好放行 3 个。
                cleanReliabilityTables();
                var lockedGlobal = barrierBurst(pool, threads, new CyclicBarrier(threads), index ->
                        timedCreate(lockedRepo, actors.get(index % actors.size()),
                                "p0b2-locked-global-" + roundIndex + "-" + index, roundStart, globalLimits,
                                "trace-p0b2-locked-global", candidateLatenciesMs, true));
                assertCapacityBurst(lockedGlobal, 3);
                int lockedActive = countActiveRows(t0);
                assertThat(lockedActive).as("全局锁候选每轮活动任务数必须恰好为 3").isEqualTo(3);
                lockedGlobalMaxActive = Math.max(lockedGlobalMaxActive, lockedActive);

                // 场景 A 基线：单主体 10 并发、perActor=2，记录是否超发。
                cleanReliabilityTables();
                var baselineActor = barrierBurst(pool, threads, new CyclicBarrier(threads), index ->
                        timedCreate(baselineRepo, owner,
                                "p0b2-baseline-actor-" + roundIndex + "-" + index, roundStart, actorLimits,
                                "trace-p0b2-baseline-actor", candidateLatenciesMs, false));
                assertNoNonCapacityFailure(baselineActor);
                int baselineActorActive = countActiveRowsForActor(owner, t0);
                baselineActorMaxActive = Math.max(baselineActorMaxActive, baselineActorActive);
                if (baselineActorActive > actorLimits.maxTasksPerActor()) {
                    baselineActorOversubscribedRounds++;
                }

                // 场景 A 候选：V29 锁必须每轮恰好放行 2 个。
                cleanReliabilityTables();
                var lockedActor = barrierBurst(pool, threads, new CyclicBarrier(threads), index ->
                        timedCreate(lockedRepo, owner,
                                "p0b2-locked-actor-" + roundIndex + "-" + index, roundStart, actorLimits,
                                "trace-p0b2-locked-actor", candidateLatenciesMs, true));
                assertCapacityBurst(lockedActor, 2);
                int lockedActorActive = countActiveRowsForActor(owner, t0);
                assertThat(lockedActorActive).as("主体锁候选每轮主体活动任务数必须恰好为 2")
                        .isEqualTo(2);
                lockedActorMaxActive = Math.max(lockedActorMaxActive, lockedActorActive);
            }

            // 紧容量（1/1）下 10 个线程发送完全相同的幂等键，必须全部拿到同一任务且零 CAPACITY。
            cleanReliabilityTables();
            Instant dupNow = clockNow.get().plusSeconds(10);
            clockNow.set(dupNow);
            var dupLimits = new RuleAgentTaskStore.Limits(1, 1, 64);
            String dupKey = "p0b2-dup-cap-pg16";
            String dupSha = "c".repeat(64);
            var dupResults = barrierBurst(pool, threads, new CyclicBarrier(threads), index -> lockedRepo.createTask(
                    owner, "课程类别是什么？", dupKey, dupSha, Map.of(),
                    dupNow.plusSeconds(600), 2, dupLimits, "trace-p0b2-dup-" + index, dupNow));
            assertNoNonCapacityFailure(dupResults);
            var dupAccepted = acceptedOutcomes(dupResults);
            assertThat(dupAccepted).hasSize(threads);
            assertThat(dupAccepted.stream().filter(outcome -> !outcome.accepted().duplicate()).count())
                    .as("紧容量同键并发只允许 1 个创建者").isEqualTo(1L);
            assertThat(dupAccepted.stream().filter(outcome -> outcome.accepted().duplicate()).count())
                    .isEqualTo(9L);
            assertThat(dupAccepted).extracting(outcome -> outcome.accepted().taskId())
                    .containsOnly(dupAccepted.getFirst().accepted().taskId());
            assertThat(capacityFailures(dupResults)).as("满容量同键重放不得被误判 CAPACITY").isEmpty();
            assertThat(countActiveRows(dupNow)).isEqualTo(1);
            assertThatThrownBy(() -> lockedRepo.createTask(
                    owner, "课程类别是什么？", dupKey, "d".repeat(64), Map.of(),
                    dupNow.plusSeconds(600), 2, dupLimits, "trace-p0b2-dup-conflict", dupNow))
                    .isInstanceOfSatisfying(RuleAgentTaskStore.Failure.class,
                            failure -> assertThat(failure.code).isEqualTo(RuleAgentTaskStore.Code.CONFLICT));

            // 混合突发：3 主体 x 12 线程，前 6 个共享同主体幂等键，后 6 个使用不同键。
            cleanReliabilityTables();
            Instant mixedNow = clockNow.get().plusSeconds(10);
            clockNow.set(mixedNow);
            var mixedLimits = new RuleAgentTaskStore.Limits(4, 2, 64);
            var mixedActors = List.of(
                    new Owner(UUID.randomUUID(), UUID.randomUUID()),
                    new Owner(UUID.randomUUID(), UUID.randomUUID()),
                    new Owner(UUID.randomUUID(), UUID.randomUUID()));
            var taskIdByKey = new ConcurrentHashMap<String, UUID>();
            var mixedResults = barrierBurst(pool, 12, new CyclicBarrier(12), index -> {
                int actorIndex = index % mixedActors.size();
                String key = index < 6
                        ? "p0b2-mix-dup-" + actorIndex
                        : "p0b2-mix-dist-" + index;
                Object outcome = lockedRepo.createTask(
                        mixedActors.get(actorIndex), "课程类别是什么？", key, "e".repeat(64), Map.of(),
                        mixedNow.plusSeconds(600), 2, mixedLimits, "trace-p0b2-mix-" + index, mixedNow);
                if (outcome instanceof RuleAgentTaskStateRepository.CreateOutcome created) {
                    UUID existing = taskIdByKey.putIfAbsent(key, created.accepted().taskId());
                    if (existing != null) {
                        assertThat(existing).as("同幂等键并发必须复用同一 taskId").isEqualTo(created.accepted().taskId());
                    }
                }
                return outcome;
            });
            assertNoNonCapacityFailure(mixedResults);
            long mixedCreated = acceptedOutcomes(mixedResults).stream()
                    .filter(outcome -> !outcome.accepted().duplicate())
                    .count();
            int mixedActive = countActiveRows(mixedNow);
            assertThat(mixedActive).as("全局 maxTasks=4 必须限制混合突发").isLessThanOrEqualTo(4);
            assertThat((long) mixedActive).as("去重后的真实新建数必须等于活动行数").isEqualTo(mixedCreated);
            for (var actor : mixedActors) {
                assertThat(countActiveRowsForActor(actor, mixedNow))
                        .as("每个主体都不得超过 maxTasksPerActor=2").isLessThanOrEqualTo(2);
            }

            // P1 #1：跨动作（新建 vs 取消 / 澄清）共享同一 maxRequestKeys。每轮预置 1 个键，
            // 只留 1 个键位，两个动作同栅栏起跑；必须严格 1 胜 1 败且零 SQL 死锁。
            var crossLimits = new RuleAgentTaskStore.Limits(10, 10, 2);
            var crossConfig = new ReliabilityConfig(Duration.ofSeconds(30), 2, 32, Duration.ofSeconds(5));
            int crossActionRounds = 5;
            for (int round = 0; round < crossActionRounds; round++) {
                final int roundIndex = round;
                Instant now = clockNow.get().plusSeconds(10);
                clockNow.set(now);

                cleanReliabilityTables();
                var seeded = lockedRepo.createTask(
                        owner, "课程类别是什么？", "p0b2-xkey-cancel-seed-" + roundIndex, "0".repeat(64),
                        Map.of("kind", "A"), now.plusSeconds(600), 2, crossLimits,
                        "trace-p0b2-xkey-cancel-seed", now).createdTask();
                var cancelResults = barrierBurst(pool, 2, new CyclicBarrier(2), index -> {
                    if (index == 0) {
                        return lockedRepo.createTask(
                                owner, "课程类别是什么？", "p0b2-xkey-create-cancel-" + roundIndex,
                                "1".repeat(64), Map.of(), now.plusSeconds(600), 2, crossLimits,
                                "trace-p0b2-xkey-create-cancel", now);
                    }
                    return lockedRepo.recordCancelRequest(
                            owner, seeded.taskId(), seeded.runId(), seeded.snapshotVersion(),
                            "p0b2-xkey-cancel-" + roundIndex, "2".repeat(64), crossLimits,
                            "trace-p0b2-xkey-cancel", now);
                });
                assertCrossActionExactlyOneWinner(cancelResults);
                int cancelRows = idempotencyRowCount();
                assertThat(cancelRows).as("新建 vs 取消不得突破 maxRequestKeys=2")
                        .isLessThanOrEqualTo(crossLimits.maxRequestKeys());
                if (cancelRows > crossLimits.maxRequestKeys()) {
                    crossActionKeyOversub++;
                }

                cleanReliabilityTables();
                final TaskSnapshot waitingSnapshot;
                try (var waitingStore = new RuleAgentTaskStore(
                        executor,
                        (actor, task) -> deterministicWork(actor, task, new AtomicInteger()),
                        clock, crossLimits, repository, crossConfig)) {
                    var waitingAccepted = waitingStore.create(
                            owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                            "p0b2-xkey-wait-" + roundIndex, "trace-p0b2-xkey-wait");
                    waitingSnapshot = awaitStatus(
                            waitingStore, owner, waitingAccepted.taskId(), TaskStatus.WAITING_USER);
                }
                final var waitingRow = repository.findTaskForExecution(waitingSnapshot.taskId()).orElseThrow();
                var clarifyResults = barrierBurst(pool, 2, new CyclicBarrier(2), index -> {
                    if (index == 0) {
                        return lockedRepo.createTask(
                                owner, "课程类别是什么？", "p0b2-xkey-create-clarify-" + roundIndex,
                                "3".repeat(64), Map.of(), now.plusSeconds(600), 2, crossLimits,
                                "trace-p0b2-xkey-create-clarify", now);
                    }
                    return lockedRepo.submitClarification(
                            owner, waitingRow.taskId(), waitingRow.continuationToken(),
                            waitingRow.dbVersion(), waitingRow.snapshotVersion(),
                            "p0b2-xkey-clarify-" + roundIndex, "4".repeat(64),
                            Map.of("kind", "A"), waitingSnapshot.result(), crossLimits,
                            "trace-p0b2-xkey-clarify", now);
                });
                assertCrossActionExactlyOneWinner(clarifyResults);
                int clarifyRows = idempotencyRowCount();
                assertThat(clarifyRows).as("新建 vs 澄清不得突破 maxRequestKeys=2")
                        .isLessThanOrEqualTo(crossLimits.maxRequestKeys());
                if (clarifyRows > crossLimits.maxRequestKeys()) {
                    crossActionKeyOversub++;
                }
            }
        }

        var sortedLatencies = candidateLatenciesMs.stream().sorted().toList();
        assertThat(sortedLatencies).isNotEmpty();
        long candidateP50 = percentileMillis(sortedLatencies, 0.50);
        long candidateP95 = percentileMillis(sortedLatencies, 0.95);
        long candidateMax = sortedLatencies.getLast();

        System.out.printf(
                "P0B2_CAPACITY_METRIC baseline_global_oversub_rounds=%d baseline_global_max_active=%d "
                        + "baseline_actor_oversub_rounds=%d baseline_actor_max_active=%d "
                        + "candidate_global_oversub_rounds=0 candidate_global_max_active=%d "
                        + "candidate_actor_oversub_rounds=0 candidate_actor_max_active=%d "
                        + "dup_at_cap_created=1 dup_at_cap_reused=9 cross_action_key_oversub=%d "
                        + "candidate_p50_ms=%d candidate_p95_ms=%d candidate_max_ms=%d%n",
                baselineGlobalOversubscribedRounds, baselineGlobalMaxActive,
                baselineActorOversubscribedRounds, baselineActorMaxActive,
                lockedGlobalMaxActive, lockedActorMaxActive,
                crossActionKeyOversub,
                candidateP50, candidateP95, candidateMax);
    }

    /**
     * P0-B-2：三个真实崩溃点 + 双宿主竞争必须最终只完成一次，并用 (runId, dbVersion) CAS 栅栏拦截迟到写。
     *
     * <p>崩溃点分别覆盖提交后未入队、已入队未抢占、抢占后租约过期重排但重派再次崩溃；
     * 任何一步若缺少孤儿补捞或缺少双栅栏，都会表现为永久 QUEUED/RUNNING 或重复终态。</p>
     */
    @Test
    void threeCrashPointsAndDualHostFencingRecoverWithRecordedTimingsOnPostgres16() throws Exception {
        var config = new ReliabilityConfig(Duration.ofSeconds(30), 2, 32, Duration.ofSeconds(5));
        // 本用例同一 owner 会依次产生 3 个崩溃任务 + 6 个双宿主任务，默认 perActor=8 会在批量阶段误报 CAPACITY。
        var crashLimits = new RuleAgentTaskStore.Limits(64, 64, 512);
        RuleAgentTaskStore.Factory factory = (actor, task) -> deterministicWork(actor, task, new AtomicInteger());
        var hostBRepo = new JdbcRuleAgentTaskStateRepository(dataSource, txManager);
        var hostBExecutor = new BoundedVirtualTaskExecutor(4, 16);
        // Crash 2 的任务由 store.create 从首问文本建行，conditions_json 为空；用真实 Runner 夹具补齐
        // 用户已声明的 kind=A，避免再用 raw SQL 改库把“执行器未派发”验证变成测试夹具造假。
        var crash2TaskRef = new AtomicReference<UUID>();
        // Crash 3 需要在恢复任务真正处于 RUNNING 时注入迟到写，门闩只对该任务生效。
        var crash3Gate = new RunningGate();
        RuleAgentTaskStore.Factory hostBFactory = (actor, task) -> {
            if (task.equals(crash2TaskRef.get())) {
                return seededKindAWork(deterministicWork(actor, task, new AtomicInteger()));
            }
            if (task.equals(crash3Gate.taskId.get())) {
                return gatedWork(deterministicWork(actor, task, new AtomicInteger()), crash3Gate);
            }
            return deterministicWork(actor, task, new AtomicInteger());
        };
        long crash1RecoveryMs;
        long crash2RecoveryMs;
        long crash3RecoveryMs;

        try (var hostBStore = new RuleAgentTaskStore(
                hostBExecutor, hostBFactory, clock, crashLimits, hostBRepo, config);
             var hostBReaper = new RuleAgentLeaseReaper(hostBStore, false, 0)) {

            // 崩溃点 1：createTask 已提交 QUEUED，但进程在 store.schedule(...) 前崩溃，DB 无租约。
            Instant c1 = clock.instant();
            var crash1Task = repository.createTask(
                    owner, "课程类别是什么？", "p0b2-crash1", "0".repeat(64), Map.of("kind", "A"),
                    c1.plusSeconds(600), 2, crashLimits, "trace-p0b2-crash1", c1)
                    .createdTask();
            var crash1Before = repository.findTaskForExecution(crash1Task.taskId()).orElseThrow();
            assertThat(crash1Before.status()).isEqualTo(DbTaskStatus.QUEUED);
            assertThat(crash1Before.dbVersion()).isZero();
            assertThat(crash1Before.leaseExpiresAt()).isNull();
            assertThat(crash1Before.runId()).isEqualTo(crash1Task.runId());

            clockNow.set(c1.plusSeconds(6));
            long crash1StartedNs = System.nanoTime();
            var crash1Summary = hostBReaper.reapOnce();
            var crash1Snapshot = awaitStatus(hostBStore, owner, crash1Task.taskId(), TaskStatus.RESOLVED);
            crash1RecoveryMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - crash1StartedNs);
            assertThat(crash1Summary.recovered()).isEqualTo(1);
            assertThat(crash1Snapshot.taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            var crash1Row = repository.findTaskForExecution(crash1Task.taskId()).orElseThrow();
            assertThat(crash1Row.status()).isEqualTo(DbTaskStatus.RESOLVED);
            assertThat(crash1Row.dbVersion()).as("孤儿抢占 + 完成各推进一次版本").isEqualTo(2L);
            assertThat(crash1Row.runId()).isEqualTo(crash1Task.runId());
            assertThat(crash1Row.runCount()).isEqualTo(1);
            assertThat(crash1Row.retryCount()).isZero();
            assertThat(auditEventCount(crash1Task.taskId(), "TASK_COMPLETED")).isEqualTo(1L);

            // 崩溃点 2：任务已提交并交给执行器，但执行器在 claimForExecution 前丢弃命令，仍是无租约 QUEUED。
            Instant c2 = clock.instant().plusSeconds(10);
            clockNow.set(c2);
            RuleAgentTaskStore.Accepted crash2Accepted;
            var crash2DispatchedCount = new AtomicInteger();
            var droppingExecutor = (Executor) command -> {
                // 模拟进程/线程池在真正 claim 前丢失任务：命令被静默丢弃，但必须留下“确实调度过”的证据。
                crash2DispatchedCount.incrementAndGet();
            };
            var hostARepo = new JdbcRuleAgentTaskStateRepository(dataSource, txManager);
            try (var hostAStore = new RuleAgentTaskStore(
                    droppingExecutor, factory, clock, crashLimits, hostARepo, config)) {
                crash2Accepted = hostAStore.create(
                        owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                        "p0b2-crash2", "trace-p0b2-crash2");
            }
            crash2TaskRef.set(crash2Accepted.taskId());
            // 必须在 Host B 回收前证明 store.create 真的调用了 schedule；否则“已入队未抢占”退化成 Crash 1。
            assertThat(crash2DispatchedCount.get())
                    .as("store.create 必须真实调用 schedule 并提交到执行器一次").isEqualTo(1);
            var crash2Before = repository.findTaskForExecution(crash2Accepted.taskId()).orElseThrow();
            assertThat(crash2Before.status()).isEqualTo(DbTaskStatus.QUEUED);
            assertThat(crash2Before.dbVersion()).isZero();
            assertThat(crash2Before.leaseExpiresAt()).isNull();
            assertThat(crash2Before.runId()).isEqualTo(crash2Accepted.runId());

            clockNow.set(c2.plusSeconds(6));
            long crash2StartedNs = System.nanoTime();
            var crash2Summary = hostBReaper.reapOnce();
            var crash2Snapshot = awaitStatus(hostBStore, owner, crash2Accepted.taskId(), TaskStatus.RESOLVED);
            crash2RecoveryMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - crash2StartedNs);
            assertThat(crash2Summary.recovered()).isEqualTo(1);
            assertThat(crash2Snapshot.taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            var crash2Row = repository.findTaskForExecution(crash2Accepted.taskId()).orElseThrow();
            assertThat(crash2Row.status()).isEqualTo(DbTaskStatus.RESOLVED);
            assertThat(crash2Row.dbVersion()).isEqualTo(2L);
            assertThat(crash2Row.runId()).isEqualTo(crash2Accepted.runId());
            assertThat(crash2Row.runCount()).isEqualTo(1);
            assertThat(crash2Row.retryCount()).isZero();

            // 崩溃点 3：Host A 抢占后僵死，租约回收把行重置为 QUEUED（retry 新 runId）但重派再次崩溃；
            // Host B 从孤儿队列补捞完成，Host A 的旧 (runId, dbVersion) 迟到写必须被 CAS 拒绝。
            Instant c3 = clock.instant().plusSeconds(10);
            clockNow.set(c3);
            var crash3Task = repository.createTask(
                    owner, "课程类别是什么？", "p0b2-crash3", "0".repeat(64), Map.of("kind", "A"),
                    c3.plusSeconds(600), 2, crashLimits, "trace-p0b2-crash3", c3)
                    .createdTask();
            var crash3Claim = repository.claimForExecution(
                    crash3Task.taskId(), crash3Task.runId(), crash3Task.dbVersion(),
                    Duration.ofSeconds(30), c3, "trace-p0b2-crash3-claim").orElseThrow();

            clockNow.set(c3.plusSeconds(35));
            var crash3Reaped = repository.reapExpiredLeases(clock.instant(), 32);
            assertThat(crash3Reaped).hasSize(1);
            assertThat(crash3Reaped.getFirst().action()).isEqualTo(RuleAgentTaskStateRepository.ReapAction.RETRY);
            UUID crash3RetryRunId = crash3Reaped.getFirst().newRunId();
            assertThat(crash3RetryRunId).isNotEqualTo(crash3Task.runId());
            var crash3Queued = repository.findTaskForExecution(crash3Task.taskId()).orElseThrow();
            assertThat(crash3Queued.status()).isEqualTo(DbTaskStatus.QUEUED);
            assertThat(crash3Queued.dbVersion()).isEqualTo(2L);
            assertThat(crash3Queued.runId()).isEqualTo(crash3RetryRunId);
            assertThat(crash3Queued.retryCount()).isEqualTo(1);
            assertThat(crash3Queued.leaseExpiresAt()).isNull();

            // 不再调度重试，模拟重派前进程再次崩溃；Host B 在宽限期后补捞同一 retry run。
            clockNow.set(c3.plusSeconds(42));
            crash3Gate.taskId.set(crash3Task.taskId());
            long crash3StartedNs = System.nanoTime();
            var crash3Summary = hostBReaper.reapOnce();
            // 在 Host B 已抢占、worker 仍处于 RUNNING 时注入两类迟到写，验证栅栏不是只在终态后才生效。
            assertThat(crash3Gate.arrived.await(10, TimeUnit.SECONDS))
                    .as("Host B worker 必须真正进入 RUNNING 后再注入迟到写").isTrue();
            var crash3Running = repository.findTaskForExecution(crash3Task.taskId()).orElseThrow();
            assertThat(crash3Running.status()).isEqualTo(DbTaskStatus.RUNNING);
            assertThat(crash3Running.runId()).isEqualTo(crash3RetryRunId);
            UUID crash3ActiveRunId = crash3Running.runId();
            long crash3ActiveDbVersion = crash3Running.dbVersion();
            long crash3ActiveSnapshotVersion = crash3Running.snapshotVersion();
            try {
                boolean wrongRunStale = repository.completeExecution(
                        crash3Task.taskId(), UUID.randomUUID(), crash3ActiveDbVersion,
                        DbTaskStatus.RESOLVED,
                        staleWriteSnapshot(crash3Task.taskId(), crash3Running.turnId(),
                                UUID.randomUUID(), crash3ActiveSnapshotVersion + 1),
                        null, null, 0, 0, null, "trace-p0b2-crash3-wrong-run",
                        1L, null, "{}", clock.instant());
                assertThat(wrongRunStale)
                        .as("RUNNING 中仅 runId 错误、dbVersion 精确的写回也必须被拒绝").isFalse();
                assertThat(repository.findTaskForExecution(crash3Task.taskId()).orElseThrow().status())
                        .as("迟到写被拒绝后状态必须保持 RUNNING").isEqualTo(DbTaskStatus.RUNNING);
                assertThat(auditEventCount(crash3Task.taskId(), "TASK_STALE_WRITE_DISCARDED"))
                        .as("第一次迟到写必须留下消歧审计").isEqualTo(1L);

                boolean staleVersionStale = repository.completeExecution(
                        crash3Task.taskId(), crash3ActiveRunId, crash3ActiveDbVersion - 1,
                        DbTaskStatus.RESOLVED,
                        staleWriteSnapshot(crash3Task.taskId(), crash3Running.turnId(),
                                crash3ActiveRunId, crash3ActiveSnapshotVersion + 1),
                        null, null, 0, 0, null, "trace-p0b2-crash3-stale-version",
                        1L, null, "{}", clock.instant());
                assertThat(staleVersionStale)
                        .as("RUNNING 中仅 dbVersion 落后、runId 精确的写回也必须被拒绝").isFalse();
                assertThat(repository.findTaskForExecution(crash3Task.taskId()).orElseThrow().status())
                        .as("第二次迟到写被拒绝后状态必须保持 RUNNING").isEqualTo(DbTaskStatus.RUNNING);
                assertThat(auditEventCount(crash3Task.taskId(), "TASK_STALE_WRITE_DISCARDED"))
                        .as("第二次迟到写必须再追加一条消歧审计").isEqualTo(2L);
            } finally {
                crash3Gate.release.countDown();
            }
            var crash3Snapshot = awaitStatus(hostBStore, owner, crash3Task.taskId(), TaskStatus.RESOLVED);
            crash3RecoveryMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - crash3StartedNs);
            assertThat(crash3Summary.recovered()).isEqualTo(1);
            assertThat(crash3Snapshot.result()).as("正常完成后必须有有效结果快照").isNotNull();
            var crash3Final = repository.findTaskForExecution(crash3Task.taskId()).orElseThrow();
            assertThat(crash3Final.status()).isEqualTo(DbTaskStatus.RESOLVED);
            assertThat(crash3Final.runId()).as("Host B 必须在 reaper 生成的 retry run 上完成")
                    .isEqualTo(crash3RetryRunId);
            assertThat(crash3Final.dbVersion())
                    .as("被拒绝的迟到写不得推进版本，正常完成只推进一次")
                    .isEqualTo(crash3ActiveDbVersion + 1);
            assertThat(crash3Final.runCount()).isEqualTo(1);
            assertThat(crash3Final.retryCount()).isEqualTo(1);
            assertThat(auditEventCount(crash3Task.taskId(), "TASK_COMPLETED")).isEqualTo(1L);

            boolean staleCommitted = repository.completeExecution(
                    crash3Task.taskId(), crash3Claim.runId(), crash3Claim.dbVersion(),
                    DbTaskStatus.RESOLVED, crash3Snapshot, null, null, 0, 0,
                    null, "trace-p0b2-crash3-stale", 1L, null, "{}", clock.instant());
            assertThat(staleCommitted).as("旧 runId + 旧 dbVersion 的迟到写必须被 CAS 栅栏拒绝").isFalse();
            assertThat(auditEventCount(crash3Task.taskId(), "TASK_STALE_WRITE_DISCARDED"))
                    .as("终态后的迟到写继续追加审计").isEqualTo(3L);
            assertThat(repository.findTaskForExecution(crash3Task.taskId()).orElseThrow().status())
                    .isEqualTo(DbTaskStatus.RESOLVED);

            // 双宿主竞争：一批无租约 QUEUED 孤儿由两个宿主同时巡检，每个任务只能完成一次。
            Instant c4 = clock.instant().plusSeconds(10);
            clockNow.set(c4);
            int batchSize = 6;
            List<TaskRecordOrphanRef> batch = new ArrayList<>();
            for (int i = 0; i < batchSize; i++) {
                var created = repository.createTask(
                        owner, "课程类别是什么？", "p0b2-dual-" + i, "0".repeat(64), Map.of("kind", "A"),
                        c4.plusSeconds(600), 2, crashLimits,
                        "trace-p0b2-dual-" + i, c4).createdTask();
                batch.add(new TaskRecordOrphanRef(created.taskId(), created.runId(), created.dbVersion()));
            }
            clockNow.set(c4.plusSeconds(6));

            var repoA = new JdbcRuleAgentTaskStateRepository(dataSource, txManager);
            var repoB = new JdbcRuleAgentTaskStateRepository(dataSource, txManager);
            var execA = new BoundedVirtualTaskExecutor(4, 4);
            var execB = new BoundedVirtualTaskExecutor(4, 4);
            var executionsPerTask = new ConcurrentHashMap<UUID, AtomicInteger>();
            final var firstRef = batch.getFirst();
            // 双宿主也必须验证“RUNNING 中”的迟到写，而不是只靠任务完成后的终态拒绝。
            var dualGate = new RunningGate();
            dualGate.taskId.set(firstRef.taskId());
            RuleAgentTaskStore.Factory countingFactory = (actor, task) -> {
                executionsPerTask.computeIfAbsent(task, ignored -> new AtomicInteger()).incrementAndGet();
                var work = deterministicWork(actor, task, new AtomicInteger());
                return task.equals(dualGate.taskId.get()) ? gatedWork(work, dualGate) : work;
            };
            int hostACount;
            int hostBCount;
            long dualHostBatchMs;
            try (var storeA = new RuleAgentTaskStore(
                    execA, countingFactory, clock, crashLimits, repoA, config);
                 var storeB = new RuleAgentTaskStore(
                         execB, countingFactory, clock, crashLimits, repoB, config);
                 var reaperA = new RuleAgentLeaseReaper(storeA, false, 0);
                 var reaperB = new RuleAgentLeaseReaper(storeB, false, 0);
                 var callers = Executors.newFixedThreadPool(2)) {
                var barrier = new CyclicBarrier(2);
                long dualStartedNs = System.nanoTime();
                var futureA = callers.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return reaperA.reapOnce();
                });
                var futureB = callers.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return reaperB.reapOnce();
                });
                var summaryA = futureA.get(15, TimeUnit.SECONDS);
                var summaryB = futureB.get(15, TimeUnit.SECONDS);
                hostACount = summaryA.recovered();
                hostBCount = summaryB.recovered();

                assertThat(dualGate.arrived.await(10, TimeUnit.SECONDS))
                        .as("双宿主抢占后 worker 必须真正进入 RUNNING 才能验证在途栅栏").isTrue();
                var dualRunning = repository.findTaskForExecution(firstRef.taskId()).orElseThrow();
                assertThat(dualRunning.status()).isEqualTo(DbTaskStatus.RUNNING);
                assertThat(dualRunning.runId()).isEqualTo(firstRef.runId());
                UUID dualActiveRunId = dualRunning.runId();
                long dualActiveDbVersion = dualRunning.dbVersion();
                long dualActiveSnapshotVersion = dualRunning.snapshotVersion();
                try {
                    boolean dualWrongRunStale = repoB.completeExecution(
                            firstRef.taskId(), UUID.randomUUID(), dualActiveDbVersion,
                            DbTaskStatus.RESOLVED,
                            staleWriteSnapshot(firstRef.taskId(), dualRunning.turnId(),
                                    UUID.randomUUID(), dualActiveSnapshotVersion + 1),
                            null, null, 0, 0, null, "trace-p0b2-dual-wrong-run",
                            1L, null, "{}", clock.instant());
                    assertThat(dualWrongRunStale)
                            .as("双宿主 RUNNING 中仅 runId 错误的写回必须被拒绝").isFalse();
                    assertThat(repository.findTaskForExecution(firstRef.taskId()).orElseThrow().status())
                            .isEqualTo(DbTaskStatus.RUNNING);
                    assertThat(auditEventCount(firstRef.taskId(), "TASK_STALE_WRITE_DISCARDED"))
                            .isEqualTo(1L);

                    boolean dualStaleVersion = repoB.completeExecution(
                            firstRef.taskId(), dualActiveRunId, dualActiveDbVersion - 1,
                            DbTaskStatus.RESOLVED,
                            staleWriteSnapshot(firstRef.taskId(), dualRunning.turnId(),
                                    dualActiveRunId, dualActiveSnapshotVersion + 1),
                            null, null, 0, 0, null, "trace-p0b2-dual-stale-version",
                            1L, null, "{}", clock.instant());
                    assertThat(dualStaleVersion)
                            .as("双宿主 RUNNING 中仅 dbVersion 落后的写回必须被拒绝").isFalse();
                    assertThat(repository.findTaskForExecution(firstRef.taskId()).orElseThrow().status())
                            .isEqualTo(DbTaskStatus.RUNNING);
                    assertThat(auditEventCount(firstRef.taskId(), "TASK_STALE_WRITE_DISCARDED"))
                            .isEqualTo(2L);
                } finally {
                    dualGate.release.countDown();
                }

                for (var ref : batch) {
                    awaitStatus(storeA, owner, ref.taskId(), TaskStatus.RESOLVED);
                }
                dualHostBatchMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - dualStartedNs);
                awaitExecutorIdle(execA, 8);
                awaitExecutorIdle(execB, 8);

                assertThat(hostACount + hostBCount).as("两宿主补捞总数必须等于批次大小").isEqualTo(batchSize);
                for (var ref : batch) {
                    assertThat(executionsPerTask.get(ref.taskId())).hasValue(1);
                    assertThat(auditEventCount(ref.taskId(), "TASK_COMPLETED")).isEqualTo(1L);
                }
                assertThat(repository.findTaskForExecution(firstRef.taskId()).orElseThrow().dbVersion())
                        .as("双宿主在途迟到写不得推进版本，正常完成只推进一次")
                        .isEqualTo(dualActiveDbVersion + 1);

                boolean dualStaleWrite = repoB.completeExecution(
                        firstRef.taskId(), firstRef.runId(), firstRef.initialDbVersion() + 1,
                        DbTaskStatus.FAILED, storeA.snapshot(owner, firstRef.taskId()),
                        null, null, 0, 0, "LATE_DUAL_HOST", "trace-p0b2-dual-stale",
                        1L, null, "{}", clock.instant());
                assertThat(dualStaleWrite).as("双宿主迟到写同样必须被 (runId, dbVersion) 栅栏拒绝").isFalse();
                assertThat(auditEventCount(firstRef.taskId(), "TASK_STALE_WRITE_DISCARDED"))
                        .as("终态后迟到写继续追加审计").isEqualTo(3L);
            } finally {
                execA.shutdownNow();
                execB.shutdownNow();
                execA.awaitTermination(5, TimeUnit.SECONDS);
                execB.awaitTermination(5, TimeUnit.SECONDS);
            }

            System.out.printf(
                    "P0B2_CRASH_METRIC crash1_recovery_ms=%d crash2_recovery_ms=%d crash3_recovery_ms=%d "
                            + "dual_host_batch_ms=%d dual_host_tasks=%d hostA_count=%d hostB_count=%d%n",
                    crash1RecoveryMs, crash2RecoveryMs, crash3RecoveryMs,
                    dualHostBatchMs, batchSize, hostACount, hostBCount);
        } finally {
            hostBExecutor.shutdownNow();
            hostBExecutor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @FunctionalInterface
    private interface BarrierBurstCall {
        Object run(int index) throws Exception;
    }

    private static List<Object> barrierBurst(
            ExecutorService pool, int threads, CyclicBarrier barrier, BarrierBurstCall call) throws Exception {
        List<Future<Object>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            final int index = i;
            futures.add(pool.submit(() -> {
                barrier.await(15, TimeUnit.SECONDS);
                try {
                    return call.run(index);
                } catch (Throwable failure) {
                    return failure;
                }
            }));
        }
        List<Object> results = new ArrayList<>(threads);
        for (Future<Object> future : futures) {
            results.add(future.get(30, TimeUnit.SECONDS));
        }
        return results;
    }

    /**
     * 计时包装：候选延迟样本只取 V29 锁路径（包含成功与 CAPACITY 失败），
     * 避免把旧基线也算进去而虚高 p50/p95。
     */
    private static Object timedCreate(
            RuleAgentTaskStateRepository repo, Owner actor, String key, Instant now,
            RuleAgentTaskStore.Limits limits, String traceId,
            List<Long> latenciesMs, boolean recordLatency) {
        long startedNs = System.nanoTime();
        try {
            return repo.createTask(actor, "课程类别是什么？", key, "0".repeat(64), Map.of(),
                    now.plusSeconds(600), 2, limits, traceId, now);
        } catch (RuleAgentTaskStore.Failure failure) {
            return failure;
        } finally {
            if (recordLatency) {
                latenciesMs.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs));
            }
        }
    }

    private static List<RuleAgentTaskStateRepository.CreateOutcome> acceptedOutcomes(List<Object> results) {
        return results.stream()
                .filter(RuleAgentTaskStateRepository.CreateOutcome.class::isInstance)
                .map(RuleAgentTaskStateRepository.CreateOutcome.class::cast)
                .toList();
    }

    private static List<RuleAgentTaskStore.Failure> capacityFailures(List<Object> results) {
        List<RuleAgentTaskStore.Failure> failures = results.stream()
                .filter(RuleAgentTaskStore.Failure.class::isInstance)
                .map(RuleAgentTaskStore.Failure.class::cast)
                .toList();
        assertThat(failures).allSatisfy(failure ->
                assertThat(failure.code).isEqualTo(RuleAgentTaskStore.Code.CAPACITY));
        return failures;
    }

    private static void assertNoNonCapacityFailure(List<Object> results) {
        var unexpected = results.stream()
                .filter(item -> !(item instanceof RuleAgentTaskStateRepository.CreateOutcome)
                        && !(item instanceof RuleAgentTaskStore.Failure))
                .toList();
        assertThat(unexpected).as("并发创建不得出现 SQL 死锁或其他非 CAPACITY 异常").isEmpty();
        capacityFailures(results);
    }

    private static void assertCapacityBurst(List<Object> results, int expectedCreated) {
        assertNoNonCapacityFailure(results);
        assertThat(acceptedOutcomes(results)).hasSize(expectedCreated);
        assertThat(capacityFailures(results)).hasSize(results.size() - expectedCreated);
    }

    /** 跨动作共享容量竞态的成功结果可能是创建、取消或澄清，统一按“业务成功”归类。 */
    private static void assertCrossActionExactlyOneWinner(List<Object> results) {
        assertThat(results).as("并发竞态必须恰好返回两条结果，出现 SQL 死锁或其他异常说明锁顺序不一致")
                .hasSize(2);
        long successes = results.stream().filter(RuleAgentTaskReliabilityTempDbTest::isCrossActionSuccess).count();
        assertThat(successes).as("跨动作共享同一请求键配额时只能有 1 个成功").isEqualTo(1);
        Object winner = results.stream().filter(RuleAgentTaskReliabilityTempDbTest::isCrossActionSuccess).findFirst().orElseThrow();
        boolean duplicate = winner instanceof RuleAgentTaskStateRepository.CreateOutcome created
                ? created.accepted().duplicate()
                : winner instanceof RuleAgentTaskStore.Accepted accepted
                        ? accepted.duplicate()
                        : ((RuleAgentTaskStateRepository.ClarificationOutcome) winner).accepted().duplicate();
        assertThat(duplicate).as("胜出者必须是真正的新请求键，而不是幂等重放").isFalse();
        var failures = results.stream()
                .filter(RuleAgentTaskStore.Failure.class::isInstance)
                .map(RuleAgentTaskStore.Failure.class::cast)
                .toList();
        assertThat(failures).as("唯一失败方必须显式返回 CAPACITY").hasSize(1);
        assertThat(failures.getFirst().code).isEqualTo(RuleAgentTaskStore.Code.CAPACITY);
    }

    private static boolean isCrossActionSuccess(Object item) {
        return item instanceof RuleAgentTaskStateRepository.CreateOutcome
                || item instanceof RuleAgentTaskStore.Accepted
                || item instanceof RuleAgentTaskStateRepository.ClarificationOutcome;
    }

    private int idempotencyRowCount() {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM rule_agent_task_idempotency", Integer.class);
        return count == null ? 0 : count;
    }

    private static long percentileMillis(List<Long> sortedSamples, double percentile) {
        int rank = (int) Math.ceil(percentile * sortedSamples.size());
        int index = Math.min(sortedSamples.size() - 1, Math.max(0, rank - 1));
        return sortedSamples.get(index);
    }

    private int countActiveRows(Instant now) {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM rule_agent_task WHERE expires_at > ? OR status IN ('QUEUED', 'RUNNING')",
                Integer.class, Timestamp.from(now));
        return count == null ? 0 : count;
    }

    private int countActiveRowsForActor(Owner actor, Instant now) {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM rule_agent_task WHERE owner_actor_id = ? "
                        + "AND (expires_at > ? OR status IN ('QUEUED', 'RUNNING'))",
                Integer.class, actor.actorId(), Timestamp.from(now));
        return count == null ? 0 : count;
    }

    /** 只清业务三表与主体锁行，保留 GLOBAL 种子，避免清空后把“缺种子失败”误当成容量回归。 */
    private void cleanReliabilityTables() {
        jdbc.update("DELETE FROM task_audit_events");
        jdbc.update("DELETE FROM rule_agent_task_idempotency");
        jdbc.update("DELETE FROM rule_agent_task");
        jdbc.update("DELETE FROM rule_agent_capacity_lock WHERE scope_key <> 'GLOBAL'");
    }

    private long auditEventCount(UUID taskId, String eventType) {
        return repository.listAuditEvents(taskId).stream()
                .filter(event -> eventType.equals(event.eventType()))
                .count();
    }

    private static void awaitCondition(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    private static void awaitExecutorIdle(BoundedVirtualTaskExecutor target, int expectedSlots) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            if (target.availableAdmissionSlots() == expectedSlots && target.activePermits() == 0) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("执行器未归还全部许可: available="
                + target.availableAdmissionSlots() + ", active=" + target.activePermits());
    }

    private record TaskRecordOrphanRef(UUID taskId, UUID runId, long initialDbVersion) {
    }

    private UUID createExpiredLease(Instant claimedAt) {
        var created = repository.createTask(owner, "租约竞争测试？", UUID.randomUUID().toString(), "0".repeat(64),
                Map.of(), clock.instant().plusSeconds(300), 2, RuleAgentTaskStore.DEFAULT_LIMITS,
                "trace-expired", claimedAt).createdTask();
        assertThat(repository.claimForExecution(created.taskId(), created.runId(), created.dbVersion(),
                Duration.ofSeconds(30), claimedAt, "trace-expired")).isPresent();
        return created.taskId();
    }

    private TaskSnapshot awaitStatus(
            RuleAgentTaskStore store,
            Owner actor,
            UUID taskId,
            TaskStatus expectedStatus) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        TaskSnapshot latest = null;
        while (System.nanoTime() < deadline) {
            latest = store.snapshot(actor, taskId);
            if (latest.taskStatus() == expectedStatus) {
                return latest;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("等待状态超时，期望=" + expectedStatus + "，实际=" + latest);
    }

    /**
     * 把指定任务卡在“已被抢占、DB 状态为 RUNNING”的窗口里，供测试注入在途迟到写。
     * 只对该任务生效，避免拖慢同一批次中的其他孤儿恢复。
     */
    private static final class RunningGate {
        private final AtomicReference<UUID> taskId = new AtomicReference<>();
        private final CountDownLatch arrived = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
    }

    private static RuleAgentTaskStore.Work gatedWork(
            RuleAgentTaskStore.Work delegate, RunningGate gate) {
        return new RuleAgentTaskStore.Work() {
            @Override
            public RuleAgentRunner.Outcome run(AgentRunContext context, RuleAgentRunner.Input input) {
                gate.arrived.countDown();
                try {
                    if (!gate.release.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("等待在途迟到写注入超时");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("在途迟到写注入被中断", interrupted);
                }
                return delegate.run(context, input);
            }

            @Override
            public boolean revalidate(ResultEnvelope previous) {
                return delegate.revalidate(previous);
            }
        };
    }

    /**
     * 仅在测试夹具层补齐“用户已声明 kind=A”，不修改数据库行。
     * 这样 store.create 建出的空条件任务仍能通过真实 Runner 正常完成，聚焦验证调度与崩溃点。
     */
    private static RuleAgentTaskStore.Work seededKindAWork(RuleAgentTaskStore.Work delegate) {
        return new RuleAgentTaskStore.Work() {
            @Override
            public RuleAgentRunner.Outcome run(AgentRunContext context, RuleAgentRunner.Input input) {
                var merged = new java.util.HashMap<>(input.userConditions());
                merged.putIfAbsent("kind", "A");
                var seeded = new RuleAgentRunner.Input(
                        input.owner(), input.taskId(), input.version(),
                        input.question(), input.questions(), Map.copyOf(merged));
                return delegate.run(context, seeded);
            }

            @Override
            public boolean revalidate(ResultEnvelope previous) {
                return delegate.revalidate(previous);
            }
        };
    }

    /** 构造与目标任务同身份的合法终态快照，用于验证 CAS 拒绝时不会写入错误内容。 */
    private static TaskSnapshot staleWriteSnapshot(
            UUID taskId, UUID turnId, UUID runId, long version) {
        String quote = "synthetic-stale-evidence";
        var claim = new Claim("c1", "fact", "合成确认内容", Map.of(), ConditionSource.USER_DECLARED);
        var subquestion = new Subquestion("q1", Coverage.COMPLETE, List.of(claim), List.of(), List.of());
        var evidence = new Evidence(
                "e1", UUID.randomUUID(), UUID.randomUUID(), "2025.9.2", "a".repeat(64),
                0, quote.length(), quote, UUID.randomUUID());
        var relation = new EvidenceRelation("e1", "q1", EvidenceRole.CLAIM, "c1");
        var result = new ResultEnvelope(
                version, runId, "synthetic-catalogue", "2025.9.2", Coverage.COMPLETE,
                List.of(subquestion), List.of(evidence), List.of(relation));
        return new TaskSnapshot(
                3, taskId, turnId, runId, version, TaskStatus.RESOLVED,
                AgentRunState.SUCCEEDED, true, result, null,
                new Execution(Mode.ONLINE, 1, 1, false,
                        AnswerSource.VERIFIED_RULE_ONLY, ReplayCoverage.NOT_APPLICABLE));
    }

    private RuleAgentTaskStore.Work deterministicWork(Owner actor, UUID task, AtomicInteger decisions) {
        try {
            UUID source = UUID.randomUUID();
            UUID chunk = UUID.randomUUID();
            String text = "合成类别规则，A类可核对。";
            String hash = HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
            var binding = new RuleCheckRuleTemplate.EvidenceBinding(
                    source, chunk, "2025.9.2", hash, 0, text.length(), text);
            var fact = new RuleCheckRuleTemplate.Fact("fact", "A类合成解释", true, Map.of("kind", "A"), List.of(binding));
            var rule = new RuleCheckRuleTemplate(
                    "r", "2025.9.2", RuleCheckRuleTemplate.ReviewState.APPROVED, "synthetic",
                    LocalDate.of(2026, 10, 13), List.of(fact),
                    List.of(new RuleCheckRuleTemplate.Condition("kind", "请选择类别", List.of("A", "B"))),
                    List.of(), List.of());
            var entry = new RuleCheckApplicationService.CatalogEntry(
                    rule, "合成类别范围",
                    new RuleCheckApplicabilityGuard.Coverage(Set.of(RuleCheckApplicabilityGuard.Audience.UNDERGRADUATE)),
                    RuleCheckTopicGuard.Coverage.declared(RuleCheckTopicGuard.Topic.CATEGORY));
            var snapshot = new RuleCheckEvidenceSnapshot("current", source, chunk, "2025.9.2", hash, text, true);
            var candidate = new RetrievedChunk(chunk, text, "synthetic", "synthetic", 1, "2025.9.2", hash, source);
            var tools = new RuleAgentEvidenceTools(
                    actor, task, new RuleCheckRuntimeSettings("p", "c", "s", "2025.9.2", 20, 5),
                    () -> List.of(entry), (q, n) -> List.of(candidate),
                    (s, c) -> Optional.of(snapshot), r -> { }, clock);
            return new RuleAgentTaskStore.Work() {
                @Override
                public RuleAgentRunner.Outcome run(AgentRunContext context, RuleAgentRunner.Input input) {
                    RuleAgentRunner.DecisionPort port = (v, t) -> {
                        decisions.incrementAndGet();
                        NextAction action;
                        if (v.observations().isEmpty()) {
                            action = new Search("q1", "类别");
                        } else if (v.facts().isEmpty()) {
                            action = new Read("q1", List.of(v.observations().getLast().candidates().getFirst().handle()));
                        } else if (!v.userConditions().containsKey("kind")) {
                            action = new Ask("q1", "kind", "必要条件", List.of("r:fact"));
                        } else {
                            action = new Finish(List.of(new Proposal("q1", List.of("r:fact"), List.of(), null)));
                        }
                        try {
                            return new RuleAgentRunner.Reply(new ObjectMapper().writeValueAsString(action), false);
                        } catch (Exception e) {
                            throw new IllegalStateException(e);
                        }
                    };
                    return new RuleAgentRunner(port, new RuleActionBroker(tools), clock).run(context, input);
                }

                @Override
                public boolean revalidate(ResultEnvelope result) {
                    return result.evidence().stream().allMatch(e -> tools.original(actor, task, e.originalToken()).isPresent());
                }
            };
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
