package com.zhku.knowledge.ruleagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zhku.knowledge.retrieval.RetrieverUnavailableException;
import com.zhku.knowledge.retrieval.structured.DashScopeEmbeddingConfig;
import com.zhku.knowledge.retrieval.structured.DashScopeHttpEmbeddingClient;
import com.zhku.knowledge.retrieval.structured.DashScopeHttpRulePassageReranker;
import com.zhku.knowledge.retrieval.structured.DashScopeRerankConfig;
import com.zhku.knowledge.retrieval.structured.DashScopeRerankConfig.Protocol;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.TimedRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalPort;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Cancel;
import com.zhku.knowledge.ruleagent.RuleAgentContract.CreateTask;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Owner;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskSnapshot;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskStatus;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.AuditEvent;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.ReliabilityConfig;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.MDC;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * P1-A 离线回环压测：验证共享 {@link RuleAgentProviderCallBudget} 对外发重试/备用模型切换的封顶、
 * 单调时钟预算到期后不再追加外发，以及外调 HTTP 期间绝不占用 Hikari 数据库连接。
 *
 * <p>为什么全部使用 127.0.0.1 上的 {@link HttpServer} 而不是打桩客户端：
 * 只有让真实 {@link DashScopeHttpTransport} 参与，才能观察 429 重试、主备重排切换和中断取消的真实
 * 请求放大；同时离线套件严禁访问公网或读取真实 {@code DASHSCOPE_API_KEY}。</p>
 */
@Timeout(120)
class RuleAgentProviderBudgetAndTailLatencyTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DUMMY_KEY = "sk-offline-loopback-synthetic-key";
    private static final UUID SOURCE_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final String PASSAGE =
            "第二十三条 学生无故不参加期末考试按旷考认定，成绩以零分记入成绩档案，不得参加正常补考。";
    private static final String QUESTION = "无故旷考怎么处理？";
    private static final int EMBEDDING_DIMENSIONS = 8;

    // 断言用答案：statement 必须能由 P1-S1 逐字回溯，qualification 约束要求显式 conclusion_type。
    private static final String ANSWER_CONTENT = """
            {"decision":"ANSWER","claims":[{
              "conclusion_type":"PROCESS_GUIDE",
              "applicability_condition":"",
              "statement":"学生无故不参加期末考试按旷考认定，成绩以零分记入成绩档案，不得参加正常补考。",
              "spanIds":["P1-S1"]
            }],"unaddressed_gaps":[]}
            """.strip();

    private MockDashScopeServer server;
    private HikariDataSource hikari;
    private TrackingDataSource trackingDataSource;
    private JdbcRuleAgentTaskStateRepository repository;
    private BoundedVirtualTaskExecutor executor;
    private JdbcTemplate jdbc;
    private Clock clock;
    private Owner owner;

    @BeforeEach
    void setUp() throws Exception {
        server = new MockDashScopeServer();
        hikari = new HikariDataSource(hikariConfig());
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V24__create_rule_agent_task_reliability_tables.sql"),
                new ClassPathResource("db/migration/V26__add_rule_agent_observability_columns.sql"),
                new ClassPathResource("db/migration/V27__persist_rule_agent_cancel_intent.sql"),
                new ClassPathResource("db/migration/V28__add_rule_agent_orphan_queued_index.sql"),
                new ClassPathResource("db/migration/V29__add_rule_agent_capacity_lock.sql"),
                new ClassPathResource("db/migration/V31__add_ttft_ms_and_sse_stream_audit.sql"))
                .execute(hikari);
        trackingDataSource = new TrackingDataSource(hikari);
        repository = new JdbcRuleAgentTaskStateRepository(trackingDataSource,
                new DataSourceTransactionManager(trackingDataSource));
        executor = new BoundedVirtualTaskExecutor(4, 16);
        jdbc = new JdbcTemplate(hikari);
        clock = Clock.systemUTC();
        owner = new Owner(UUID.randomUUID(), UUID.randomUUID());
    }

    @AfterEach
    void tearDown() throws Exception {
        if (server != null) {
            // HTTP 回调里对 trace 与非空响应头做硬断言；统一在这里收口，避免服务线程断言被吞掉。
            server.assertNoHandlerFailures();
            server.close();
        }
        if (executor != null) {
            executor.shutdownNow();
            executor.awaitTermination(3, TimeUnit.SECONDS);
        }
        if (hikari != null) {
            hikari.close();
        }
    }

    // ------------------------------------------------------------------ 1

    @Test
    void baselineUnlimitedVsBoundedCallAllowanceStopsHttp429RetryAndFailoverStorm() throws Exception {
        int allowance = 6;
        int taskCount = 12;
        server.rerank429 = true;
        server.chat429 = true;

        // Baseline：无额度上限，429 会触发重排主备切换与对话三次重试，真实请求数被放大。
        server.resetCounters();
        Scenario baseline = runScenario(taskCount, RuleAgentProviderCallBudget.unlimited(), 2, httpRetriever);

        // Candidate：同一回环服务、同一客户端配置，仅把共享额度收紧到 allowance。
        server.resetCounters();
        RuleAgentProviderCallBudget candidateBudget = RuleAgentProviderCallBudget.bounded(allowance);
        Scenario candidate = runScenario(taskCount, candidateBudget, 2, httpRetriever);
        RuleAgentProviderCallBudget.Snapshot snapshot = candidateBudget.snapshot();

        long candidateBudgetRejectedTasks = candidate.results.stream()
                .filter(r -> r.detail() != null && r.detail().path("budget_rejected").asBoolean())
                .count();
        long candidateWithCallBudget = candidate.results.stream()
                .filter(r -> r.detail() != null && r.detail().path("call_budget").isObject())
                .count();
        long candidateWithDegradationReason = candidate.results.stream()
                .filter(r -> r.detail() != null && r.detail().hasNonNull("degradation_reason"))
                .count();
        // 生产 PgHybridRuleRetriever 会把嵌入额度耗尽转成向量路降级，绝不让 RetrieverUnavailableException 穿透管线；
        // 因此被拒绝任务里必须出现“向量不可用 + CALL_BUDGET_EXHAUSTED”这一真实降级归因，而不是伪造异常出口。
        long candidateEmbeddingBudgetDegraded = candidate.results.stream()
                .filter(r -> r.detail() != null && r.detail().path("retrieval_availability").isObject())
                .map(r -> r.detail().path("retrieval_availability"))
                .filter(availability -> availability.hasNonNull("vectorAvailable"))
                .filter(availability -> !availability.path("vectorAvailable").asBoolean())
                .filter(availability -> "CALL_BUDGET_EXHAUSTED"
                        .equals(availability.path("vectorFallbackReason").asText()))
                .count();

        assertThat(baseline.httpCalls()).as("baseline 应因重试/换模产生请求放大")
                .isGreaterThan(allowance);
        assertThat(candidate.httpCalls())
                .as("额度耗尽后不得再有任何 HTTP 请求（acquire 先于 sendAsync）")
                .isLessThanOrEqualTo(allowance)
                .isLessThan(baseline.httpCalls());
        assertThat(candidate.httpCalls()).isEqualTo(allowance);
        assertThat(snapshot.remaining()).isZero();
        assertThat(snapshot.rejected()).as("必须有任务在额度耗尽后被拒绝").isPositive();
        assertThat(candidateBudgetRejectedTasks).as("V26 detail_json 必须记录预算拒绝").isPositive();
        assertThat(candidateWithCallBudget).isEqualTo(taskCount);
        assertThat(candidateWithDegradationReason).isEqualTo(taskCount);
        assertThat(candidateEmbeddingBudgetDegraded)
                .as("嵌入额度耗尽必须走 PgHybridRuleRetriever 的向量降级契约并留下 CALL_BUDGET_EXHAUSTED")
                .isPositive();
        assertThat(candidate.results).allSatisfy(r -> {
            assertThat(r.status()).isIn(TaskStatus.FAILED, TaskStatus.STOPPED);
            assertThat(r.detail()).isNotNull();
        });
        assertThat(candidate.results.stream()
                .filter(r -> r.detail() != null && r.detail().path("budget_rejected").asBoolean())
                .map(r -> r.detail().path("call_budget"))
                .toList()).allSatisfy(budget -> {
                    assertThat(budget.path("bounded").asBoolean()).isTrue();
                    assertThat(budget.path("limit").asInt()).isEqualTo(allowance);
                });

        // 候选方案的拒绝任务必须有明确的降级原因，避免把额度问题伪装成普通上游错误。
        assertThat(candidate.results.stream()
                .filter(r -> r.detail() != null && r.detail().path("budget_rejected").asBoolean())
                .map(r -> r.detail().path("degradation_reason").asText())
                .toList()).allSatisfy(reason -> assertThat(reason).isNotBlank());

        long baselineDegraded = baseline.results.stream()
                .filter(r -> r.status() == TaskStatus.FAILED || r.status() == TaskStatus.STOPPED)
                .count();

        System.out.printf(Locale.ROOT,
                "P1A_BUDGET_METRIC baseline_http_calls=%d candidate_http_calls=%d allowance=%d "
                        + "candidate_rejected=%d baseline_degraded=%d candidate_budget_rejected_tasks=%d "
                        + "candidate_embedding_budget_degraded=%d%n",
                baseline.httpCalls(), candidate.httpCalls(), allowance, snapshot.rejected(),
                baselineDegraded, candidateBudgetRejectedTasks, candidateEmbeddingBudgetDegraded);
    }

    // ------------------------------------------------------------------ 2

    @Test
    void embeddingBudgetExhaustionDegradesThroughPgRetrieverContractAndPersistsTypedAuditDetail() throws Exception {
        RuleAgentProviderCallBudget budget = RuleAgentProviderCallBudget.bounded(0);
        DashScopeHttpEmbeddingClient embedding = embeddingClient(budget);
        // 显式复刻 PgHybridRuleRetriever.retrieveVectorBranch 的降级契约：额度耗尽只返回向量不可用，
        // 让词法/重排按空候选短路；一旦这里重新抛出异常，就证明测试仍在走“异常穿透”的伪路径。
        RuleRetrievalPort retriever = request -> {
            long embedStart = System.nanoTime();
            try {
                embedding.embedAll(List.of(request.query()));
            } catch (RetrieverUnavailableException unavailable) {
                assertThat(RuleAgentProviderCallBudget.isExhaustion(unavailable))
                        .as("嵌入客户端必须把额度耗尽包装成 RetrieverUnavailableException")
                        .isTrue();
                return new TimedRetrievalResult(
                        new RuleRetrievalResult(List.of(), List.of(), false, false,
                                false, false, null, "CALL_BUDGET_EXHAUSTED"),
                        elapsedMs(embedStart), 0L);
            }
            throw new AssertionError("bounded(0) 的嵌入额度不可能放行任何外发");
        };
        RuleAgentTaskStore store = store(retriever, chatClient(budget, Duration.ofSeconds(2), 0),
                budget, Duration.ofSeconds(5));

        try (store) {
            UUID taskId = submitTask(store, QUESTION + "(EMBEDDING_BUDGET)");
            StressTaskResult result = awaitTerminalResult(store, taskId, Duration.ofSeconds(10));

            assertThat(result.status()).isEqualTo(TaskStatus.FAILED);
            assertThat(result.detailJson()).as("V26 detail_json 必须落盘").isNotBlank();
            assertThat(result.detail().path("budget_rejected").asBoolean())
                    .as("嵌入额度耗尽必须在 V26 标记 budget_rejected")
                    .isTrue();
            assertThat(result.detail().path("timeout_rejected").asBoolean()).isFalse();

            JsonNode availability = result.detail().path("retrieval_availability");
            assertThat(availability.isObject()).as("必须保留检索可用性归因").isTrue();
            assertThat(availability.path("vectorAvailable").asBoolean()).isFalse();
            assertThat(availability.path("lexicalAvailable").asBoolean()).isFalse();
            assertThat(availability.path("vectorFallbackReason").asText())
                    .isEqualTo("CALL_BUDGET_EXHAUSTED");

            // 这里没有 fail_safe_code 覆盖，degradation_reason 应直接来自轮次检索归因，明确指向嵌入额度耗尽。
            String degradationReason = result.detail().path("degradation_reason").asText();
            assertThat(degradationReason).isEqualTo("EMBEDDING_CALL_BUDGET_EXHAUSTED");
            assertThat(result.detail().path("intercept_stage").asText())
                    .isEqualTo("RETRIEVAL_FULLY_DEGRADED");
            assertThat(result.detail().hasNonNull("fail_safe_code")).isFalse();
            assertThat(result.issues()).contains("RETRIEVAL_UNAVAILABLE");

            // bounded(0) 在 sendAsync 之前就拒绝，既不应产生真实 HTTP，也不应消耗额度。
            assertThat(server.totalRequests.get()).isZero();
            assertThat(budget.snapshot().consumed()).isZero();
            assertThat(budget.snapshot().rejected()).isPositive();
        }
    }

    // ------------------------------------------------------------------ 3

    @Test
    void slowDownstreamRespectsMonotonicDeadlineWithoutPostExpiryBudgetBurn() throws Exception {
        server.chatDelayMs = 1500L;
        RuleAgentProviderCallBudget budget = RuleAgentProviderCallBudget.bounded(10);
        DashScopeHttpRuleChatClient chat = chatClient(budget, Duration.ofSeconds(5), 2);
        RuleAgentTaskStore store = store(fixedRetriever(), chat, budget, Duration.ofMillis(300));

        long startedNanos = System.nanoTime();
        try (store) {
            UUID taskId = submitTask(store, QUESTION);
            StressTaskResult result = awaitTerminalResult(store, taskId, Duration.ofSeconds(10));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);

            // 1500ms 下游远长于 300ms 预算：必须在预算点被单调时钟中断，而不是等满下游超时。
            assertThat(elapsedMs).as("任务应在预算到期即收口，绝不等满 1500ms 下游")
                    .isLessThan(1200L);
            assertThat(result.status()).isEqualTo(TaskStatus.STOPPED);
            assertThat(result.detail()).isNotNull();
            assertThat(result.detail().path("timeout_rejected").asBoolean())
                    .as("RUN_TIMEOUT 必须落 timeout_rejected")
                    .isTrue();
            // RUN_TIMEOUT 与供应商额度耗尽共用 BUDGET_EXCEEDED 结果码，审计必须按停止来源严格区分，
            // 否则运维会把本机截止误判为上游额度问题。
            assertThat(result.detail().path("budget_rejected").asBoolean())
                    .as("RUN_TIMEOUT 绝不能同时标记 budget_rejected")
                    .isFalse();
            assertThat(result.detail().path("queue_wait_ms").asLong()).isGreaterThanOrEqualTo(0L);
            assertThat(result.detail().path("exec_ms").asLong()).isGreaterThanOrEqualTo(0L);
            assertThat(result.detail().hasNonNull("degradation_reason")).isTrue();
            assertThat(result.detail().path("degradation_reason").asText()).isEqualTo("RUN_TIMEOUT");
            assertThat(result.issues()).anyMatch(issue -> "BUDGET_EXCEEDED".equals(issue));

            // 超时后即便客户端 maxRetries=2 也不得再发出重试；只允许最初那一次对话请求。
            assertThat(server.chatRequests.get())
                    .as("预算到期后中断必须阻止重试，绝不能再烧额度")
                    .isEqualTo(1);
            assertThat(server.totalRequests.get()).isEqualTo(1);
            assertThat(budget.snapshot().consumed()).isEqualTo(1);
            assertThat(budget.snapshot().rejected()).isZero();
            // 若“已取额度但尚未 sendAsync”的取消竞态发生，传输层只能退还、绝不额外消耗；
            // 因此剩余额度下限必须等于总量减去真实在飞请求数。
            assertThat(budget.snapshot().remaining()).isGreaterThanOrEqualTo(9);

            assertThat(hikari.getHikariPoolMXBean().getActiveConnections()).isZero();
            awaitActivePermitsZero(Duration.ofSeconds(2));
            assertThat(store.activeJobs()).isZero();
        }
    }

    // ------------------------------------------------------------------ 4

    @Test
    void midFlightCancelUnderSlowDownstreamInterruptsHttpAndReleasesPool() throws Exception {
        server.enableChatGate();
        RuleAgentProviderCallBudget budget = RuleAgentProviderCallBudget.bounded(10);
        DashScopeHttpRuleChatClient chat = chatClient(budget, Duration.ofSeconds(10), 0);
        RuleAgentTaskStore store = store(fixedRetriever(), chat, budget, Duration.ofSeconds(60));

        try (store) {
            UUID taskId = submitTask(store, QUESTION);
            assertThat(server.chatArrived.await(5, TimeUnit.SECONDS)).isTrue();

            // 等 HTTP 请求真正到达服务端，并确认数据库行已 RUNNING、连接池在本轮外调期间为 0。
            Map<String, Object> row = awaitRunningRow(taskId);
            assertThat(row.get("status")).isEqualTo("RUNNING");
            assertThat(hikari.getHikariPoolMXBean().getActiveConnections()).isZero();
            assertThat(trackingDataSource.activeForTrace(String.valueOf(row.get("trace_id")))).isZero();

            Cancel cancel = new Cancel(
                    UUID.fromString(String.valueOf(row.get("run_id"))),
                    ((Number) row.get("version")).longValue(),
                    UUID.randomUUID());
            store.cancel(owner, taskId, cancel);

            try {
                // 关键顺序：服务端仍卡在 chatGate 上，必须先看到客户端取消把任务收口为 STOPPED，
                // 才能证明中断真的终止了阻塞中的 HTTP 交换，而不是等服务端放行后才“碰巧”停止。
                StressTaskResult result = awaitTerminalResult(store, taskId, Duration.ofSeconds(10));
                assertThat(result.status()).isEqualTo(TaskStatus.STOPPED);
                assertThat(result.issues()).contains("CANCELLED");
                assertThat(result.detail()).isNotNull();
                assertThat(result.detail().path("cancel_rejected").asBoolean()).isTrue();
                assertThat(result.detail().path("queue_wait_ms").asLong()).isGreaterThanOrEqualTo(0L);
                assertThat(result.detail().path("exec_ms").asLong()).isGreaterThanOrEqualTo(0L);
                assertThat(server.chatHandled.getCount())
                        .as("服务端尚未放行响应时任务必须已 STOPPED，证明取消中断了真实 HTTP 交换")
                        .isEqualTo(1L);

                assertThat(hikari.getHikariPoolMXBean().getActiveConnections()).isZero();
                // 许可在 command.run() 返回后才释放，必须给 BoundedVirtualTaskExecutor 有界时间收尾。
                awaitActivePermitsZero(Duration.ofSeconds(2));
                assertThat(store.activeJobs()).isZero();
                assertThat(store.auditEvents(taskId)).extracting(AuditEvent::eventType)
                        .contains("TASK_STOPPED");
            } finally {
                // 只在清理阶段放行服务端，避免放行动作掩盖“客户端中断已生效”的证明。
                server.releaseChatGate();
            }
            assertThat(server.chatHandled.await(3, TimeUnit.SECONDS))
                    .as("放行后服务端处理线程应能及时收尾")
                    .isTrue();
        }
    }

    // ------------------------------------------------------------------ 5

    @Test
    void hikariPoolContentionMixedWorkloadReportsThroughputP95AndZeroDbConnectionsInHttp() throws Exception {
        server.slowDelayMs = 900L;
        server.holdRateFirstWave = true;
        server.expectedFirstWave = 16;
        RuleAgentProviderCallBudget budget = RuleAgentProviderCallBudget.bounded(18);
        DashScopeHttpRuleChatClient chat = chatClient(budget, Duration.ofSeconds(5), 1);

        List<UUID> taskIds = new CopyOnWriteArrayList<>();
        List<String> modes = new CopyOnWriteArrayList<>();
        long startedNanos = System.nanoTime();
        try (RuleAgentTaskStore store = store(fixedRetriever(), chat, budget, Duration.ofMillis(450))) {
            // 8 正常 + 4 慢响应 + 4 限流，提交顺序保证慢/限流任务在后，便于稳定观察 450ms 截止行为。
            for (int i = 0; i < 8; i++) {
                modes.add("NORMAL");
                taskIds.add(submitTask(store, QUESTION + "(NORMAL_CASE_" + i + ")"));
            }
            for (int i = 0; i < 4; i++) {
                modes.add("SLOW");
                taskIds.add(submitTask(store, QUESTION + "(SLOW_CASE_" + i + ")"));
            }
            for (int i = 0; i < 4; i++) {
                modes.add("RATE");
                taskIds.add(submitTask(store, QUESTION + "(RATE_CASE_" + i + ")"));
            }

            List<StressTaskResult> results = awaitAllTerminal(store, taskIds, Duration.ofSeconds(20));
            long elapsedNanos = System.nanoTime() - startedNanos;
            assertThat(results).hasSize(16);
            assertThat(results).allSatisfy(r -> assertThat(r.status())
                    .isIn(TaskStatus.RESOLVED, TaskStatus.FAILED, TaskStatus.STOPPED));

            // 关键不变量：每个任务的 HTTP 外调进行中，该任务自身不得持有任何 Hikari 连接。
            assertThat(server.maxHikariActiveDuringHttp.get())
                    .as("HTTP 外调期间任务自身 Hikari 活跃连接数必须为 0")
                    .isZero();
            // 全局池计数会包含其他并发任务毫秒级的 claim/complete 短事务，因此只校验不超过池容量；
            // 真正需要证明的“本次外调不持连接”由上面的按 trace 计数承担。
            assertThat(server.maxGlobalHikariActiveDuringHttp.get())
                    .as("全局活跃连接数永远不能超过池容量")
                    .isBetween(0, 4);
            assertThat(hikari.getHikariPoolMXBean().getActiveConnections()).isZero();
            awaitActivePermitsZero(Duration.ofSeconds(2));
            assertThat(store.activeJobs()).isZero();

            List<Long> queueWaits = new ArrayList<>();
            List<Long> execs = new ArrayList<>();
            long budgetRejected = 0;
            long timeoutRejected = 0;
            long degraded = 0;
            long promptTokens = 0;
            long completionTokens = 0;
            long totalTokens = 0;
            long resolved = 0;
            long stopped = 0;
            long failed = 0;
            for (StressTaskResult result : results) {
                if (result.status() == TaskStatus.RESOLVED) {
                    resolved++;
                } else if (result.status() == TaskStatus.STOPPED) {
                    stopped++;
                } else if (result.status() == TaskStatus.FAILED) {
                    failed++;
                }
                if (result.detail() != null) {
                    // V26 计时字段是审计与容量评估的硬契约：缺键必须立即失败，绝不能 asLong() 静默归零。
                    assertThat(result.detailJson()).as("V26 detail_json 必须非空").isNotBlank();
                    assertThat(result.detail().hasNonNull("queue_wait_ms"))
                            .as("detail_json 必须包含 queue_wait_ms").isTrue();
                    assertThat(result.detail().hasNonNull("claim_ms"))
                            .as("detail_json 必须包含 claim_ms").isTrue();
                    assertThat(result.detail().hasNonNull("exec_ms"))
                            .as("detail_json 必须包含 exec_ms").isTrue();
                    queueWaits.add(result.detail().get("queue_wait_ms").asLong());
                    execs.add(result.detail().get("exec_ms").asLong());
                    if (result.detail().path("budget_rejected").asBoolean()) {
                        budgetRejected++;
                    }
                    if (result.detail().path("timeout_rejected").asBoolean()) {
                        timeoutRejected++;
                    }
                    if (result.detail().hasNonNull("degradation_reason")) {
                        degraded++;
                    }
                }
                if (result.tokens() != null) {
                    promptTokens += result.tokens().path("prompt_tokens").asLong();
                    completionTokens += result.tokens().path("completion_tokens").asLong();
                    totalTokens += result.tokens().path("total_tokens").asLong();
                }
            }

            assertThat(resolved)
                    .as("正常 200 任务必须完成逐字核验并 RESOLVED，削弱并发导致的串扰")
                    .isPositive();
            assertThat(stopped).as("900ms 慢响应应触发 450ms RUN_TIMEOUT").isPositive();
            assertThat(timeoutRejected).as("V26 必须记录 timeout_rejected").isPositive();
            assertThat(budgetRejected).as("共享额度收紧后应有任务被预算拒绝").isPositive();
            assertThat(degraded).isPositive();
            assertThat(results.stream().filter(r -> r.status() == TaskStatus.RESOLVED).count())
                    .isEqualTo(resolved);
            assertThat(modes).hasSize(16);

            double tps = elapsedNanos <= 0 ? 0.0 : 16.0 / (elapsedNanos / 1_000_000_000.0);
            long queueP50 = percentile(queueWaits, 50.0);
            long queueP95 = percentile(queueWaits, 95.0);
            long execP50 = percentile(execs, 50.0);
            long execP95 = percentile(execs, 95.0);
            long execMax = execs.stream().mapToLong(Long::longValue).max().orElse(0L);

            System.out.printf(Locale.ROOT,
                    "P1A_STRESS_METRIC tasks=16 throughput_tps=%.2f queue_wait_p50_ms=%d "
                            + "queue_wait_p95_ms=%d exec_p50_ms=%d exec_p95_ms=%d exec_max_ms=%d "
                            + "budget_rejected_tasks=%d timeout_rejected_tasks=%d degraded_tasks=%d "
                            + "total_prompt_tokens=%d total_completion_tokens=%d total_tokens=%d "
                            + "max_hikari_active_during_http=%d%n",
                    tps, queueP50, queueP95, execP50, execP95, execMax,
                    budgetRejected, timeoutRejected, degraded,
                    promptTokens, completionTokens, totalTokens,
                    server.maxHikariActiveDuringHttp.get());
        }
    }

    // ------------------------------------------------------------------ harness

    private Scenario runScenario(int taskCount, RuleAgentProviderCallBudget budget, int chatRetries,
                                 HttpRetrieverFactory retrieverFactory) throws Exception {
        DashScopeHttpEmbeddingClient embedding = embeddingClient(budget);
        DashScopeHttpRulePassageReranker reranker = reranker(budget);
        DashScopeHttpRuleChatClient chat = chatClient(budget, Duration.ofSeconds(5), chatRetries);
        RuleRetrievalPort retriever = retrieverFactory.create(embedding, reranker);
        RuleAgentTaskStore store = store(retriever, chat, budget, Duration.ofSeconds(60));
        List<UUID> ids = new ArrayList<>();
        try (store) {
            for (int i = 0; i < taskCount; i++) {
                ids.add(submitTask(store, QUESTION));
            }
            List<StressTaskResult> results = awaitAllTerminal(store, ids, Duration.ofSeconds(30));
            return new Scenario(server.totalRequests.get(), results);
        }
    }

    @FunctionalInterface
    private interface HttpRetrieverFactory {
        RuleRetrievalPort create(DashScopeHttpEmbeddingClient embedding, DashScopeHttpRulePassageReranker reranker);
    }

    /** 真实调用嵌入与重排 HTTP 适配器的检索端口：让压测覆盖完整外发链路而非只测对话。 */
    private final HttpRetrieverFactory httpRetriever = (embedding, reranker) -> request -> {
        long embedStart = System.nanoTime();
        try {
            embedding.embedAll(List.of(request.query()));
        } catch (RetrieverUnavailableException unavailable) {
            long embedMs = elapsedMs(embedStart);
            // 复刻 PgHybridRuleRetriever.retrieveVectorBranch：嵌入失败只降级向量路并保留归因，
            // 不能把 RetrieverUnavailableException 穿过检索端口，否则会伪造一条生产不存在的异常出口。
            String fallbackReason = RuleAgentProviderCallBudget.isExhaustion(unavailable)
                    ? "CALL_BUDGET_EXHAUSTED" : "EMBEDDING_UNAVAILABLE";
            return new TimedRetrievalResult(
                    new RuleRetrievalResult(List.of(), List.of(), false, false,
                            false, false, null, fallbackReason),
                    embedMs, 0L);
        }
        long embedMs = elapsedMs(embedStart);
        long rerankStart = System.nanoTime();
        var outcome = reranker.rerankWithUsage(
                request.query(), List.of(passage(PASSAGE, 0.95)), 1, request.traceId());
        long rerankMs = elapsedMs(rerankStart);
        return new TimedRetrievalResult(
                new RuleRetrievalResult(outcome.outcome().passages(), List.of(),
                        true, true, outcome.outcome().applied(), outcome.outcome().degraded(),
                        outcome.outcome().fallbackReason()),
                embedMs, rerankMs);
    };

    /** 纯内存检索端口，用于精确控制“只让对话走回环 HTTP”的截止/取消/混合负载场景。 */
    private RuleRetrievalPort fixedRetriever() {
        RulePassage p = passage(PASSAGE, 0.95);
        return request -> new TimedRetrievalResult(
                new RuleRetrievalResult(List.of(p), List.of(), true, true, true, false, null), 1L, 1L);
    }

    private RuleAgentTaskStore store(RuleRetrievalPort retriever, RuleChatClient chat,
                                     RuleAgentProviderCallBudget budget, Duration runBudget) {
        var factory = new HybridOnlineRuleAgentFactory(
                retriever, chat, HybridOnlinePipelineConfig.defaults(),
                "qwen3.7-text-embedding-flash", "qwen3.7-text-rerank",
                evidence -> true, budget);
        // 每任务上限放宽到 64，避免 DEFAULT_LIMITS.maxTasksPerActor=8 把并发压测任务提前拒绝。
        return new RuleAgentTaskStore(executor, factory, clock,
                new RuleAgentTaskStore.Limits(128, 64, 512),
                repository, ReliabilityConfig.defaults(), runBudget);
    }

    private DashScopeHttpEmbeddingClient embeddingClient(RuleAgentProviderCallBudget budget) {
        var config = new DashScopeEmbeddingConfig(
                server.embeddingsUrl(), "qwen3.7-text-embedding-flash", EMBEDDING_DIMENSIONS,
                "DASHSCOPE_API_KEY", 8, Duration.ofSeconds(2), Duration.ofSeconds(5), 2);
        return new DashScopeHttpEmbeddingClient(config, key -> DUMMY_KEY, budget);
    }

    private DashScopeHttpRulePassageReranker reranker(RuleAgentProviderCallBudget budget) {
        var config = new DashScopeRerankConfig(
                true, server.rerankUrl(), "qwen3.7-text-rerank", "DASHSCOPE_API_KEY",
                8, DashScopeRerankConfig.DEFAULT_INSTRUCT,
                Duration.ofSeconds(2), Duration.ofSeconds(5), Protocol.OPENAI_COMPATIBLE, "qwen3-rerank");
        return new DashScopeHttpRulePassageReranker(config, key -> DUMMY_KEY, Clock.systemUTC(), budget);
    }

    private DashScopeHttpRuleChatClient chatClient(RuleAgentProviderCallBudget budget,
                                                   Duration readTimeout, int maxRetries) {
        var config = new DashScopeChatConfig(
                server.chatUrl(), "qwen-plus", "DASHSCOPE_API_KEY",
                0.0, 1200, Duration.ofSeconds(2), readTimeout, maxRetries);
        return new DashScopeHttpRuleChatClient(config, key -> DUMMY_KEY, budget);
    }

    private List<StressTaskResult> awaitAllTerminal(RuleAgentTaskStore store, List<UUID> ids, Duration timeout)
            throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        List<StressTaskResult> results = new ArrayList<>(ids.size());
        for (UUID id : ids) {
            results.add(awaitTerminalResult(store, id, Duration.ofNanos(
                    Math.max(1L, deadline - System.nanoTime()))));
        }
        return results;
    }

    /**
     * 提交任务时显式绑定 trace_id，并在任务启动前登记到 Mock 服务端。
     *
     * <p>这样 HTTP 回调可以严格校验 {@code X-Trace-Id} 属于本测试提交的任务；若沿用随机生成再查库补登记，
     * 首个外调可能先于登记到达服务端，导致“未知 trace 被静默归零”的假通过。</p>
     */
    private UUID submitTask(RuleAgentTaskStore store, String question) {
        String traceId = UUID.randomUUID().toString();
        server.rememberTrace(traceId);
        return store.create(owner, new CreateTask(question, UUID.randomUUID()),
                UUID.randomUUID().toString(), traceId).taskId();
    }

    private StressTaskResult awaitTerminalResult(RuleAgentTaskStore store, UUID taskId, Duration timeout)
            throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            TaskSnapshot snapshot = store.snapshot(owner, taskId);
            if (snapshot.taskStatus() != TaskStatus.ACTIVE) {
                List<AuditEvent> events = store.auditEvents(taskId);
                AuditEvent terminal = events.getLast();
                String detailJson = terminal.detailJson();
                JsonNode detail = detailJson == null ? JSON.readTree("{}") : JSON.readTree(detailJson);
                JsonNode tokens = terminal.tokenUsageJson() == null
                        ? JSON.readTree("{}") : JSON.readTree(terminal.tokenUsageJson());
                List<String> issues = snapshot.result() == null ? List.of()
                        : snapshot.result().items().stream()
                                .flatMap(item -> item.issues().stream())
                                .map(issue -> issue.reasonCode().name())
                                .toList();
                return new StressTaskResult(taskId, snapshot.taskStatus(), detailJson, detail, tokens, issues);
            }
            Thread.sleep(10L);
        }
        fail("任务未在超时内收敛: " + taskId);
        throw new IllegalStateException("unreachable");
    }

    /** 许可在 run() 返回后才归还，终态写入与许可释放存在毫秒级窗口，必须有界轮询而非立即断言。 */
    private void awaitActivePermitsZero(Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (executor.activePermits() != 0 && System.nanoTime() < deadline) {
            Thread.sleep(5L);
        }
        assertThat(executor.activePermits()).as("执行许可必须全部释放").isZero();
    }

    private Map<String, Object> awaitRunningRow(UUID taskId) throws InterruptedException {
        for (int i = 0; i < 500; i++) {
            Map<String, Object> row = jdbc.queryForMap(
                    "SELECT status, run_id, version, trace_id FROM rule_agent_task WHERE task_id = ?", taskId);
            if ("RUNNING".equals(row.get("status"))) {
                return row;
            }
            Thread.sleep(10L);
        }
        fail("任务未进入 RUNNING: " + taskId);
        throw new IllegalStateException("unreachable");
    }

    private static long percentile(List<Long> values, double percentile) {
        if (values.isEmpty()) {
            return 0L;
        }
        List<Long> sorted = new ArrayList<>(values);
        sorted.sort(Comparator.naturalOrder());
        int rank = (int) Math.ceil(percentile / 100.0 * sorted.size());
        return sorted.get(Math.max(0, Math.min(sorted.size() - 1, rank - 1)));
    }

    private static long elapsedMs(long startedNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos));
    }

    private static RulePassage passage(String content, double rerankScore) {
        UUID chunkId = UUID.randomUUID();
        return new RulePassage(
                chunkId, chunkId, SOURCE_ID, "学生手册测试",
                "student_handbook_academic", "2025.9.2", List.of("ALL"),
                "第二十三条", "student_handbook_academic > 第二十三条", "第1页", 1,
                content, content, sha256(content), 0.032, rerankScore, 1, 1);
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    private static HikariConfig hikariConfig() {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:zhku_p1a_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1");
        config.setUsername("sa");
        config.setPassword("");
        config.setMaximumPoolSize(4);
        config.setMinimumIdle(0);
        config.setPoolName("zhku-p1a-stress");
        return config;
    }

    private record Scenario(int httpCalls, List<StressTaskResult> results) { }

    private record StressTaskResult(UUID taskId, TaskStatus status, String detailJson, JsonNode detail,
                                    JsonNode tokens, List<String> issues) { }

    /**
     * 只为验证“同一任务的外调 HTTP 期间不持有数据库连接”而做的追踪 DataSource。
     *
     * <p>为什么不直接断言全局 {@code getActiveConnections()==0}：并发场景下其他任务的毫秒级
     * claim/complete 事务可能恰好借用连接，全局计数会把正常并发误判成违规。按 trace 维度统计
     * 才能精确证明“正在外调的这个任务”没有占用连接，且仍复用真实 Hikari 池。</p>
     */
    private static final class TrackingDataSource implements DataSource {
        private final HikariDataSource delegate;
        private final Map<String, AtomicInteger> activeByTrace = new ConcurrentHashMap<>();

        TrackingDataSource(HikariDataSource delegate) {
            this.delegate = delegate;
        }

        int activeForTrace(String traceId) {
            AtomicInteger counter = activeByTrace.get(traceId);
            return counter == null ? 0 : counter.get();
        }

        @Override
        public Connection getConnection() throws SQLException {
            return track(delegate.getConnection());
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return track(delegate.getConnection(username, password));
        }

        private Connection track(Connection raw) {
            String traceId = MDC.get(RuleAgentTraceContext.MDC_KEY);
            String key = traceId == null ? "<no-trace>" : traceId;
            activeByTrace.computeIfAbsent(key, ignored -> new AtomicInteger()).incrementAndGet();
            AtomicBoolean closed = new AtomicBoolean();
            return (Connection) Proxy.newProxyInstance(
                    Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                    (proxy, method, args) -> {
                        if ("close".equals(method.getName())) {
                            if (closed.compareAndSet(false, true)) {
                                AtomicInteger counter = activeByTrace.get(key);
                                if (counter != null) {
                                    counter.decrementAndGet();
                                }
                                raw.close();
                            }
                            return null;
                        }
                        if ("isClosed".equals(method.getName()) && closed.get()) {
                            return true;
                        }
                        try {
                            return method.invoke(raw, args);
                        } catch (InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    });
        }

        @Override
        public PrintWriter getLogWriter() throws SQLException {
            return delegate.getLogWriter();
        }

        @Override
        public void setLogWriter(PrintWriter out) throws SQLException {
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

    /**
     * 回环百炼 Mock：真实解析请求体、真实返回 OpenAI 兼容 JSON，并按路径记录请求数。
     *
     * <p>所有行为均由测试显式开关驱动，绝无公网访问；{@code slow}/{@code gate} 用于制造尾延迟，
     * {@code 429} 用于观察重试与主备切换放大。</p>
     */
    private final class MockDashScopeServer implements AutoCloseable {
        private final HttpServer http;
        private final ExecutorService handlers = Executors.newCachedThreadPool();
        final AtomicInteger totalRequests = new AtomicInteger();
        final AtomicInteger embeddingRequests = new AtomicInteger();
        final AtomicInteger rerankRequests = new AtomicInteger();
        final AtomicInteger chatRequests = new AtomicInteger();
        final AtomicInteger maxHikariActiveDuringHttp = new AtomicInteger();
        final AtomicInteger maxGlobalHikariActiveDuringHttp = new AtomicInteger();
        // 只接受测试显式登记过的 trace_id；未知/空值必须失败，不能用 "<no-trace>" 兜底成 0 连接。
        private final Set<String> knownTraceIds = ConcurrentHashMap.newKeySet();
        private final List<Throwable> handlerFailures = new CopyOnWriteArrayList<>();
        final CountDownLatch chatArrived = new CountDownLatch(1);
        final CountDownLatch chatHandled = new CountDownLatch(1);
        volatile boolean rerank429;
        volatile boolean chat429;
        volatile long chatDelayMs;
        volatile long slowDelayMs;
        volatile boolean holdRateFirstWave;
        volatile int expectedFirstWave = 16;
        private volatile CountDownLatch chatGate;
        private final Object rateLock = new Object();

        MockDashScopeServer() throws IOException {
            http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 64);
            http.setExecutor(handlers);
            http.createContext("/embeddings", this::handleEmbeddings);
            http.createContext("/rerank", this::handleRerank);
            http.createContext("/chat/completions", this::handleChat);
            http.start();
        }

        String embeddingsUrl() {
            return "http://127.0.0.1:" + http.getAddress().getPort() + "/embeddings";
        }

        String rerankUrl() {
            return "http://127.0.0.1:" + http.getAddress().getPort() + "/rerank";
        }

        String chatUrl() {
            return "http://127.0.0.1:" + http.getAddress().getPort() + "/chat/completions";
        }

        void resetCounters() {
            totalRequests.set(0);
            embeddingRequests.set(0);
            rerankRequests.set(0);
            chatRequests.set(0);
            maxHikariActiveDuringHttp.set(0);
            maxGlobalHikariActiveDuringHttp.set(0);
        }

        void rememberTrace(String traceId) {
            knownTraceIds.add(traceId);
        }

        void assertNoHandlerFailures() {
            assertThat(handlerFailures).as("HTTP 回调中的断言失败不能被服务线程吞掉").isEmpty();
        }

        void enableChatGate() {
            chatGate = new CountDownLatch(1);
        }

        void releaseChatGate() {
            CountDownLatch gate = chatGate;
            if (gate != null) {
                gate.countDown();
            }
        }

        private void handleEmbeddings(HttpExchange exchange) throws IOException {
            totalRequests.incrementAndGet();
            embeddingRequests.incrementAndGet();
            sampleConnections(exchange);
            try {
                JsonNode request = JSON.readTree(exchange.getRequestBody().readAllBytes());
                JsonNode input = request.path("input");
                int count = input.isArray() ? input.size() : 1;
                StringBuilder data = new StringBuilder("[");
                for (int i = 0; i < count; i++) {
                    if (i > 0) {
                        data.append(',');
                    }
                    data.append("{\"index\":").append(i).append(",\"embedding\":[");
                    for (int d = 0; d < EMBEDDING_DIMENSIONS; d++) {
                        if (d > 0) {
                            data.append(',');
                        }
                        data.append(String.format(Locale.ROOT, "%.4f", 0.01 * (i + 1) + 0.001 * d));
                    }
                    data.append("]}");
                }
                data.append(']');
                String body = "{\"data\":" + data + ",\"usage\":{\"prompt_tokens\":11,\"total_tokens\":11}}";
                respond(exchange, 200, body);
            } catch (RuntimeException invalid) {
                respond(exchange, 500, "{\"error\":{\"message\":\"invalid embedding request\"}}");
            }
        }

        private void handleRerank(HttpExchange exchange) throws IOException {
            totalRequests.incrementAndGet();
            rerankRequests.incrementAndGet();
            sampleConnections(exchange);
            try {
                JsonNode request = JSON.readTree(exchange.getRequestBody().readAllBytes());
                if (rerank429) {
                    respond(exchange, 429, "{\"error\":{\"message\":\"rate limit\"}}");
                    return;
                }
                int count = Math.max(1, request.path("documents").size());
                StringBuilder results = new StringBuilder("[");
                for (int i = 0; i < count; i++) {
                    if (i > 0) {
                        results.append(',');
                    }
                    results.append("{\"index\":").append(i).append(",\"relevance_score\":")
                            .append(String.format(Locale.ROOT, "%.4f", 0.95 - i * 0.01)).append('}');
                }
                results.append(']');
                respond(exchange, 200,
                        "{\"results\":" + results + ",\"usage\":{\"total_tokens\":20}}");
            } catch (RuntimeException invalid) {
                respond(exchange, 500, "{\"error\":{\"message\":\"invalid rerank request\"}}");
            }
        }

        private void handleChat(HttpExchange exchange) throws IOException {
            totalRequests.incrementAndGet();
            int attempt = chatRequests.incrementAndGet();
            sampleConnections(exchange);
            try {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                boolean gate = chatGate != null;
                if (gate) {
                    chatArrived.countDown();
                    try {
                        // 由测试在 finally 放行；给取消链路充足窗口，避免把服务端 5s 超时误当成客户端中断生效。
                        chatGate.await(30, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
                boolean rateCase = body.contains("RATE_CASE_");
                boolean slowCase = body.contains("SLOW_CASE_");
                if (rateCase && holdRateFirstWave && attempt <= expectedFirstWave) {
                    awaitFirstWave();
                }
                if (slowCase) {
                    sleepQuietly(slowDelayMs);
                } else if (rateCase || chat429) {
                    respond(exchange, 429, "{\"error\":{\"message\":\"rate limit\"}}");
                    return;
                } else if (chatDelayMs > 0L) {
                    sleepQuietly(chatDelayMs);
                }
                String bodyOut = "{\"id\":\"chatcmpl-loopback\",\"model\":\"qwen-plus\",\"choices\":[{\"index\":0,"
                        + "\"message\":{\"role\":\"assistant\",\"content\":"
                        + JSON.writeValueAsString(ANSWER_CONTENT)
                        + "},\"finish_reason\":\"stop\"}],"
                        + "\"usage\":{\"prompt_tokens\":120,\"completion_tokens\":30,\"total_tokens\":150}}";
                respond(exchange, 200, bodyOut);
                if (gate) {
                    // 客户端取消后写回可能失败，但只要能及时返回就证明服务端没有被永久挂住。
                    chatHandled.countDown();
                }
            } catch (RuntimeException invalid) {
                respond(exchange, 500, "{\"error\":{\"message\":\"invalid chat request\"}}");
            }
        }

        private void awaitFirstWave() {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            synchronized (rateLock) {
                while (chatRequests.get() < expectedFirstWave && System.nanoTime() < deadline) {
                    try {
                        rateLock.wait(50L);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        }

        private void sampleConnections(HttpExchange exchange) {
            String traceId = exchange.getRequestHeaders().getFirst(RuleAgentTraceContext.TRACE_HEADER);
            try {
                assertThat(traceId)
                        .as("全部外调 HTTP 必须携带非空 X-Trace-Id，禁止回退成 <no-trace>")
                        .isNotBlank();
                assertThat(knownTraceIds)
                        .as("X-Trace-Id 必须属于本测试显式提交的任务，未知 trace 不能被静默归零")
                        .contains(traceId);
            } catch (AssertionError failure) {
                handlerFailures.add(failure);
                throw failure;
            }
            int global = hikari.getHikariPoolMXBean().getActiveConnections();
            maxGlobalHikariActiveDuringHttp.accumulateAndGet(global, Math::max);
            int active = trackingDataSource.activeForTrace(traceId);
            maxHikariActiveDuringHttp.accumulateAndGet(active, Math::max);
        }

        private boolean respond(HttpExchange exchange, int status, String body) {
            try {
                // 写回响应前再次采样：确认真实外调直到响应落盘都没有借用 Hikari 连接。
                sampleConnections(exchange);
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                exchange.sendResponseHeaders(status, bytes.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
                return true;
            } catch (IOException disconnected) {
                return false;
            } finally {
                exchange.close();
            }
        }

        private void sleepQuietly(long millis) {
            if (millis <= 0L) {
                return;
            }
            try {
                Thread.sleep(millis);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public void close() {
            http.stop(0);
            handlers.shutdownNow();
        }
    }
}
