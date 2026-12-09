package com.zhku.knowledge.ruleagent;

import com.zhku.agent.agent.runtime.AgentRunContext;
import com.zhku.agent.agent.runtime.AgentRunState;
import com.zhku.agent.agent.runtime.AgentStopReason;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.RetrievalTelemetry;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.TimedRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalPort;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalRequest;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.VersionConflict;
import com.zhku.knowledge.ruleagent.RuleAgentContract.CreateTask;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Owner;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskStatus;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.AuditEvent;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.ReliabilityConfig;
import com.zhku.knowledge.ruleagent.RuleChatClient.ChatRequest;
import com.zhku.knowledge.ruleagent.RuleChatClient.ChatResponse;
import com.zhku.knowledge.ruleagent.RuleChatClient.TokenUsage;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.MDC;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

/**
 * Step 3 并发上下文与补检索子问离线验收。
 *
 * <p>覆盖 {@link RuleAgentExecutionContext} 的虚拟线程快照传播与清理、{@link RuleAgentProviderCallBudget}
 * 补充作用域的 CAS 上限、{@link SubquestionRetrievalPlanner} 多子问并发补检索的确定性顺序，以及
 * 主链 TTFT 在 H2 {@code V24..V31} 上的落库与诊断面暴露。</p>
 *
 * <p>为什么全部离线：这些断言只关心线程/本地上下文与确定性合并顺序，真实 PG16 并发与约束由
 * {@code PgHybridParallelRetrievalAndTtftTempDbTest} 单独验收，避免把两侧失败混在一起。</p>
 */
@Timeout(120)
class RuleAgentConcurrentContextAndSubqueryTest {

    private static final UUID SOURCE_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final String ANSWER_STATEMENT =
            "学生无故不参加期末考试按旷考认定，成绩以零分记入成绩档案，不得参加正常补考。";

    private Owner owner;
    private Queue<Runnable> executorQueue;
    private JdbcTemplate jdbc;
    private JdbcRuleAgentTaskStateRepository repository;
    private Clock clock;

    @BeforeEach
    void setUp() {
        owner = new Owner(UUID.randomUUID(), UUID.randomUUID());
        executorQueue = new ConcurrentLinkedQueue<>();
        clock = Clock.systemUTC();

        String dbName = "zhku_step3_context_" + UUID.randomUUID().toString().replace("-", "");
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:" + dbName
                        + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1",
                "sa", "");
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V24__create_rule_agent_task_reliability_tables.sql"),
                new ClassPathResource("db/migration/V26__add_rule_agent_observability_columns.sql"),
                new ClassPathResource("db/migration/V27__persist_rule_agent_cancel_intent.sql"),
                new ClassPathResource("db/migration/V28__add_rule_agent_orphan_queued_index.sql"),
                new ClassPathResource("db/migration/V29__add_rule_agent_capacity_lock.sql"),
                new ClassPathResource("db/migration/V31__add_ttft_ms_and_sse_stream_audit.sql"))
                .execute(dataSource);
        repository = new JdbcRuleAgentTaskStateRepository(
                dataSource, new DataSourceTransactionManager(dataSource));
        jdbc = new JdbcTemplate(dataSource);
    }

    // ------------------------------------------------------------------ 1

    @Test
    void contextSnapshotPropagatesDeadlineBudgetTraceAndMdcThenClearsChildLocalsOnThrow() throws Exception {
        var context = AgentRunContext.create("上下文传播");
        var deadline = new RuleAgentRunDeadline(context, Duration.ofSeconds(30));
        var budget = RuleAgentProviderCallBudget.bounded(5);
        String traceId = "trace-context-propagation";

        deadline.start();
        try (var subWindow = RuleAgentRunDeadline.capWindow(Duration.ofMillis(500));
             var scope = budget.enterSupplementaryScope(1, 3);
             var trace = RuleAgentTraceContext.bind(traceId)) {
            var captured = RuleAgentExecutionContext.capture();
            var thrown = new AtomicReference<Throwable>();
            var cleanupFailure = new AtomicReference<Throwable>();

            Thread child = Thread.ofVirtual().name("zhku-step3-context").start(() -> {
                try {
                    captured.wrap(() -> {
                        assertThat(RuleAgentRunDeadline.isBoundTo(context))
                                .as("子虚拟线程必须绑定父线程的同一截止点引用").isTrue();
                        assertThat(RuleAgentRunDeadline.remainingMillis())
                                .isBetween(1L, 30_000L);
                        // 子时间窗口也必须随快照进入子线程，且不能被重新计时放大。
                        assertThat(RuleAgentRunDeadline.limit(Duration.ofSeconds(20)).toMillis())
                                .isBetween(1L, 500L);
                        assertThat(RuleAgentProviderCallBudget.snapshotSupplementaryScope())
                                .as("补充调用作用域必须传递到子线程").isNotNull();
                        budget.acquire("context-child");
                        assertThat(MDC.get(RuleAgentTraceContext.MDC_KEY)).isEqualTo(traceId);
                        throw new IllegalStateException("boom");
                    }).call();
                } catch (Throwable failure) {
                    thrown.set(failure);
                }
                // finally 必须清除子线程上的 ThreadLocal 与 MDC，避免虚拟线程复用造成的串扰。
                try {
                    var snapshot = RuleAgentRunDeadline.snapshot();
                    assertThat(snapshot.deadline()).isNull();
                    assertThat(snapshot.subDeadlineNanos()).isNull();
                    assertThat(RuleAgentProviderCallBudget.snapshotSupplementaryScope()).isNull();
                    assertThat(MDC.get(RuleAgentTraceContext.MDC_KEY)).isNull();
                } catch (Throwable failure) {
                    cleanupFailure.set(failure);
                }
            });
            child.join(5_000);
            assertThat(child.isAlive()).isFalse();
            assertThat(thrown.get()).isInstanceOf(IllegalStateException.class).hasMessage("boom");
            assertThat(cleanupFailure.get()).isNull();
            assertThat(budget.snapshot().consumed()).isEqualTo(1);
        } finally {
            deadline.close();
        }
    }

    // ------------------------------------------------------------------ 2

    @Test
    void expiredOuterDeadlineAndExpiredSubDeadlineRaiseDeadlineExceptionsInChildThreads() throws Exception {
        // 外层截止点到期：子线程共享绝对截止点后必须抛出 CancellationException，而不是继续执行。
        var outerContext = AgentRunContext.create("外层截止");
        var outer = new RuleAgentRunDeadline(outerContext, Duration.ofMillis(120));
        outer.start();
        AtomicReference<Throwable> outerFailure = new AtomicReference<>();
        try {
            sleepIgnoringInterrupts(200);
            Thread.interrupted();
            var captured = RuleAgentExecutionContext.capture();
            Thread child = Thread.ofVirtual().start(() -> {
                try {
                    captured.wrap(() -> {
                        RuleAgentRunDeadline.checkActive();
                        return null;
                    }).call();
                } catch (Throwable failure) {
                    outerFailure.set(failure);
                }
            });
            child.join(5_000);
            assertThat(outerFailure.get())
                    .as("外层截止点到期必须在子虚拟线程内显式失败")
                    .isInstanceOf(java.util.concurrent.CancellationException.class);
            assertThat(outerContext.stopReason()).isEqualTo(AgentStopReason.RUN_TIMEOUT);
        } finally {
            Thread.interrupted();
            outer.close();
        }

        // 子时间窗口到期：只应抛出 SubBudgetExceededException，不得把外层运行标记为停止。
        var innerContext = AgentRunContext.create("子窗口截止");
        var inner = new RuleAgentRunDeadline(innerContext, Duration.ofSeconds(5));
        inner.start();
        AtomicReference<Throwable> innerFailure = new AtomicReference<>();
        AtomicReference<Duration> restoredLimit = new AtomicReference<>();
        try {
            var captured = RuleAgentExecutionContext.capture();
            Thread child = Thread.ofVirtual().start(() -> {
                try {
                    captured.wrap(() -> {
                        try (var ignored = RuleAgentRunDeadline.capWindow(Duration.ofMillis(30))) {
                            sleepIgnoringInterrupts(60);
                            RuleAgentRunDeadline.limit(Duration.ofSeconds(1));
                            fail("子时间窗口到期必须抛出 SubBudgetExceededException");
                        } catch (RuleAgentRunDeadline.SubBudgetExceededException expected) {
                            innerFailure.set(expected);
                        }
                        restoredLimit.set(RuleAgentRunDeadline.limit(Duration.ofSeconds(1)));
                        return null;
                    }).call();
                } catch (Throwable failure) {
                    innerFailure.compareAndSet(null, failure);
                }
            });
            child.join(5_000);
            assertThat(innerFailure.get())
                    .isInstanceOf(RuleAgentRunDeadline.SubBudgetExceededException.class);
            assertThat(restoredLimit.get()).isEqualTo(Duration.ofSeconds(1));
            assertThat(innerContext.isStopRequested()).isFalse();
        } finally {
            inner.close();
        }
    }

    // ------------------------------------------------------------------ 3

    @Test
    void supplementaryScopeCasNeverOversubscribesAndRefundRestoresAvailabilitySafely() throws Exception {
        var budget = RuleAgentProviderCallBudget.bounded(10);
        try (var scope = budget.enterSupplementaryScope(1, 2)) {
            var captured = RuleAgentExecutionContext.capture();
            int workers = 16;
            var ready = new CountDownLatch(workers);
            var go = new CountDownLatch(1);
            var acquired = new AtomicInteger();
            var rejected = new AtomicInteger();
            var failures = new CopyOnWriteArrayList<Throwable>();
            List<Thread> threads = new ArrayList<>(workers);
            for (int i = 0; i < workers; i++) {
                threads.add(Thread.ofVirtual().name("zhku-step3-budget-" + i).start(() -> {
                    ready.countDown();
                    try {
                        go.await();
                        captured.wrap(() -> {
                            budget.acquire("cas-scope");
                            acquired.incrementAndGet();
                            return null;
                        }).call();
                    } catch (RuleAgentProviderCallBudget.ExhaustedException expected) {
                        rejected.incrementAndGet();
                    } catch (Throwable failure) {
                        failures.add(failure);
                    }
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Thread thread : threads) {
                thread.join(5_000);
            }
            assertThat(failures).isEmpty();
            assertThat(acquired.get()).as("maxCallsInScope=2 必须精确封顶，不能超发").isEqualTo(2);
            assertThat(rejected.get()).isEqualTo(14);
            assertThat(budget.snapshot().consumed()).isEqualTo(2);
            assertThat(budget.snapshot().remaining())
                    .as("全局余额必须始终尊重 minRemainingAfterAcquire=1")
                    .isEqualTo(8)
                    .isGreaterThanOrEqualTo(1);

            budget.refundUnused();
            budget.refundUnused();
            assertThat(budget.snapshot().consumed()).isZero();
            assertThat(budget.snapshot().remaining()).isEqualTo(10);

            // 退还后必须恢复可用：同一作用域再次占用一次，证明容量回滚而非永久封死。
            captured.wrap(() -> {
                budget.acquire("after-refund");
                return null;
            }).call();
            assertThat(budget.snapshot().consumed()).isEqualTo(1);
            assertThat(budget.snapshot().remaining()).isEqualTo(9);
        }
    }

    // ------------------------------------------------------------------ 4

    @Test
    void supplementarySubqueriesRunConcurrentlyAndMergeInSubqueryIndexOrderRegardlessOfCompletionOrder()
            throws Exception {
        String question = "公共选修课重修有什么规定？国家奖学金申请条件是什么？转专业需要满足哪些条件？";
        var input = RuleAgentRunner.Input.single(owner, UUID.randomUUID(), question);
        List<SubquestionRetrievalPlanner.SubquestionSpec> specs =
                SubquestionRetrievalPlanner.decompose(question, input.questions());
        assertThat(specs).as("三个分句必须拆出三个子问").hasSize(3);

        RulePassage primary = passage("handbook", "公共选修课重修", contentFor(specs.get(0), specs));
        RulePassage scholarship = passage("scholarship", "国家奖学金",
                contentFor(specs.get(1), specs));
        RulePassage major = passage("major", "转专业", contentFor(specs.get(2), specs));

        Scenario first = runSupplementaryScenario(question, input, primary, scholarship, major,
                Map.of("国家奖学金", 80L, "转专业", 5L));
        Scenario second = runSupplementaryScenario(question, input, primary, scholarship, major,
                Map.of("国家奖学金", 5L, "转专业", 80L));

        for (Scenario scenario : List.of(first, second)) {
            assertThat(scenario.supplementaryCalls()).isEqualTo(2);
            assertThat(scenario.maxConcurrency())
                    .as("两个补检索子问必须在额度允许时并发执行")
                    .isGreaterThanOrEqualTo(2);
            assertThat(scenario.overlapped()).isTrue();
            assertThat(scenario.passages()).extracting(RulePassage::chunkId)
                    .as("合并顺序必须按子问索引固定，而不是按线程完成顺序")
                    .containsExactly(primary.chunkId(), scholarship.chunkId(), major.chunkId());
        }
        assertThat(second.passages()).extracting(RulePassage::chunkId)
                .containsExactlyElementsOf(first.passages().stream().map(RulePassage::chunkId).toList());

        // 单子问问题不得产生任何补检索外调。
        String single = "公共选修课重修有什么规定";
        var singleInput = RuleAgentRunner.Input.single(owner, UUID.randomUUID(), single);
        AtomicInteger singleCalls = new AtomicInteger();
        RuleRetrievalPort countingSingle = request -> {
            singleCalls.incrementAndGet();
            return new TimedRetrievalResult(new RuleRetrievalResult(
                    List.of(primary), List.of(), true, true, false, false, null), 1L, 1L);
        };
        var singleTrace = new RuleAgentTraceInspection(true);
        pipeline(countingSingle, pipelineConfig(), RuleAgentProviderCallBudget.unlimited())
                .inspect(AgentRunContext.create(single), singleInput, singleTrace);
        assertThat(singleCalls.get()).isEqualTo(1);
        assertThat(singleTrace.effectivePassages()).containsExactly(primary);
    }

    @Test
    void supplementaryBudgetAndSubDeadlineExhaustionDegradeWithoutCancellingOuterContext() throws Exception {
        String question = "公共选修课重修有什么规定？国家奖学金申请条件是什么？转专业需要满足哪些条件？";
        var input = RuleAgentRunner.Input.single(owner, UUID.randomUUID(), question);
        var specs = SubquestionRetrievalPlanner.decompose(question, input.questions());
        RulePassage primary = passage("handbook", "公共选修课重修", contentFor(specs.get(0), specs));

        // 1) 共享额度只剩 1：并发波次直接跳过，不外调、不抛错、不取消外层运行。
        AtomicInteger budgetedCalls = new AtomicInteger();
        RuleRetrievalPort budgeted = request -> {
            budgetedCalls.incrementAndGet();
            return new TimedRetrievalResult(new RuleRetrievalResult(
                    List.of(primary), List.of(), true, true, false, false, null), 1L, 1L);
        };
        var budgetContext = AgentRunContext.create(question);
        var budgetTrace = new RuleAgentTraceInspection(true);
        pipeline(budgeted, pipelineConfig(), RuleAgentProviderCallBudget.bounded(1))
                .inspect(budgetContext, input, budgetTrace);
        assertThat(budgetedCalls.get()).as("额度不足时只允许主检索一次外调").isEqualTo(1);
        assertThat(budgetTrace.effectivePassages()).containsExactly(primary);
        assertHealthyOuterContext(budgetContext);

        // 2) 子时间窗口在补检索执行中耗尽：异常只能被当作该子问降级，不能穿透取消整轮。
        AtomicInteger dispatched = new AtomicInteger();
        RuleRetrievalPort failingSupplementary = request -> {
            if (request.query().equals(question)) {
                return new TimedRetrievalResult(new RuleRetrievalResult(
                        List.of(primary), List.of(), true, true, false, false, null), 1L, 1L);
            }
            dispatched.incrementAndGet();
            throw new RuleAgentRunDeadline.SubBudgetExceededException("补检索子窗口已耗尽");
        };
        var failedContext = AgentRunContext.create(question);
        var failedTrace = new RuleAgentTraceInspection(true);
        pipeline(failingSupplementary, pipelineConfig(), RuleAgentProviderCallBudget.unlimited())
                .inspect(failedContext, input, failedTrace);
        assertThat(dispatched.get()).isEqualTo(2);
        assertThat(failedTrace.effectivePassages()).containsExactly(primary);
        assertHealthyOuterContext(failedContext);
    }

    @Test
    void postFailureWaveOutcomeIsAuditedButExcludedFromBusinessMergeAndConflictDetection() {
        String question = "公共选修课重修有什么规定？国家奖学金申请条件是什么？转专业需要满足哪些条件？";
        var input = RuleAgentRunner.Input.single(owner, UUID.randomUUID(), question);
        var specs = SubquestionRetrievalPlanner.decompose(question, input.questions());
        RulePassage primary = passage("handbook", "公共选修课重修",
                ANSWER_STATEMENT + " " + contentFor(specs.get(0), specs));
        RulePassage lateMajor = passage("major", "转专业", contentFor(specs.get(2), specs));
        VersionConflict conflict = new VersionConflict("major", List.of("2024版", "2025版"), List.of("2024", "2025"));

        // 首路补检索（国家奖学金）返回 TIMEOUT，次路补检索（转专业）成功并返回版本冲突；
        // 按串行遇错即停语义，次路不得参与业务合并与澄清冲突触发，同时调用审计必须完整留痕。
        RuleRetrievalPort firstRejectedSecondConflict = request -> {
            if (request.query().equals(question)) {
                return new TimedRetrievalResult(new RuleRetrievalResult(
                        List.of(primary), List.of(), true, true, false, false, null), 1L, 0L);
            }
            if (request.query().contains("国家奖学金")) {
                throw new RuleAgentRunDeadline.SubBudgetExceededException("子问 1 子窗口耗尽");
            }
            RetrievalTelemetry supplementaryTelemetry = new RetrievalTelemetry(
                    3L, 0L, 0L, 0L, 0L,
                    1, 0, 1,
                    "stub-embedding", 12, 12,
                    null, 0, 0, 0,
                    Map.of());
            return new TimedRetrievalResult(new RuleRetrievalResult(
                    List.of(lateMajor), List.of(conflict), true, true, false, false, null),
                    3L, 0L, supplementaryTelemetry);
        };

        var trace = new RuleAgentTraceInspection(false);
        var context = AgentRunContext.create(question);
        var config = pipelineConfig();
        var outcomeOpt = new HybridOnlineRuleAgentPipeline(
                firstRejectedSecondConflict, new IoSafeChat(0L), config, "stub-embedding", "stub-rerank")
                .inspect(context, input, trace);
        var outcome = outcomeOpt.orElseThrow();

        assertHealthyOuterContext(context);
        assertThat(trace.effectivePassages()).containsExactly(primary);
        assertThat(outcome.snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);
        assertThat(outcome.snapshot().result().items())
                .allSatisfy(item -> assertThat(item.clarification()).isEmpty());
        assertThat(trace.render(RuleAgentTraceInspectCli.Settings.onlineDefaults("step3-test", config), outcomeOpt))
                .doesNotContain("major");
        assertThat(outcome.auditDetail()).containsEntry("supplementary_degraded", true);
        assertThat(outcome.auditDetail()).containsEntry("supplementary_queries_count", 2);
        assertThat(outcome.auditDetail()).containsEntry("supplementary_added_passages", 0);
        assertThat(outcome.auditDetail()).containsEntry("timeout_rejected", true);
        assertThat(outcome.tokenUsageJson()).contains("supplementary_embedding_2");
    }

    @Test
    void closedOrCancelledDeadlineRejectsCapturedExecutionContextInChildThread() {
        var parentContext = AgentRunContext.create("已取消父轮次");
        RuleAgentExecutionContext snapshot;
        try (var deadline = new RuleAgentRunDeadline(parentContext, Duration.ofSeconds(5)).start()) {
            snapshot = RuleAgentExecutionContext.capture();
            assertThat(parentContext.requestStop(AgentStopReason.USER_REQUEST)).isTrue();
            assertThat(parentContext.finish(AgentRunState.CANCELLED)).isTrue();
            assertThat(parentContext.state()).isEqualTo(AgentRunState.CANCELLED);
        }

        AtomicBoolean invoked = new AtomicBoolean(false);
        assertThatThrownBy(() -> snapshot.wrap(() -> {
            invoked.set(true);
            return "should-not-run";
        }).call()).isInstanceOf(CancellationException.class);
        assertThat(invoked).as("父轮已取消/关闭后，子线程包裹任务绝不能继续执行业务").isFalse();
    }

    @Test
    void lexicalTimeoutFallbackReasonPropagatesToAuditTelemetry() {
        String question = "公共选修课重修有什么规定";
        var input = RuleAgentRunner.Input.single(owner, UUID.randomUUID(), question);
        RulePassage primary = passage("handbook", "第二十四条", ANSWER_STATEMENT);
        RuleRetrievalPort lexicalTimeoutRetriever = request -> new TimedRetrievalResult(new RuleRetrievalResult(
                List.of(primary), List.of(), true, false, false, false, null, null, "TIMEOUT"), 5L, 0L);

        var config = pipelineConfig().withSupplementaryRetrieval(false, 0);
        var outcome = new HybridOnlineRuleAgentPipeline(
                lexicalTimeoutRetriever, new IoSafeChat(5L), config, "stub-embedding", "stub-rerank")
                .inspect(AgentRunContext.create(question), input, new RuleAgentTraceInspection(false))
                .orElseThrow();

        assertThat(outcome.auditDetail()).containsEntry("timeout_rejected", true);
        assertThat(outcome.auditDetail()).containsEntry("degradation_reason", "LEXICAL_TIMEOUT");
    }

    // ------------------------------------------------------------------ 5

    @Test
    void mainChainTtftIsPersistedAndQueryableByTraceIdAndSurfacedThroughInspection() throws Exception {
        var config = pipelineConfig().withSupplementaryRetrieval(false, 0);
        RuleRetrievalPort retriever = request -> new TimedRetrievalResult(new RuleRetrievalResult(
                List.of(passage("handbook", "第二十三条", ANSWER_STATEMENT)), List.of(),
                true, true, false, false, null), 4L, 0L);
        IoSafeChat chat = new IoSafeChat(40L);
        var factory = new HybridOnlineRuleAgentFactory(
                retriever, chat, config, "stub-embedding", "stub-rerank");
        String traceId = "trace-mainchain-ttft";

        try (var store = new RuleAgentTaskStore(
                executorQueue::add, factory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                repository, ReliabilityConfig.defaults())) {
            var created = store.create(owner, new CreateTask("无故旷考怎么处理？", UUID.randomUUID()),
                    UUID.randomUUID().toString(), traceId);
            drainQueue();

            assertThat(store.snapshot(owner, created.taskId()).taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            List<AuditEvent> byTrace = repository.listAuditEventsByTraceId(traceId);
            assertThat(byTrace).isNotEmpty();
            AuditEvent completed = byTrace.getLast();
            assertThat(completed.eventType()).isEqualTo("TASK_COMPLETED");
            assertThat(completed.ttftMs())
                    .as("完成审计必须持久化主链 TTFT，且包含受控 40ms 生成延迟")
                    .isNotNull()
                    .isGreaterThanOrEqualTo(20L);

            Long stored = jdbc.queryForObject(
                    "SELECT ttft_ms FROM task_audit_events WHERE trace_id = ? AND event_type = 'TASK_COMPLETED'",
                    Long.class, traceId);
            assertThat(stored).isEqualTo(completed.ttftMs());
        }

        // RuleAgentTraceInspection.render 直接读取 outcome.auditDetail().get("ttft_ms")，
        // 因此这里对同一来源字段做强断言，确保诊断面与落库值不会分叉。
        var trace = new RuleAgentTraceInspection(false);
        var outcomeOpt = new HybridOnlineRuleAgentPipeline(
                retriever, new IoSafeChat(40L), config, "stub-embedding", "stub-rerank")
                .inspect(AgentRunContext.create("无故旷考怎么处理？"),
                        RuleAgentRunner.Input.single(owner, UUID.randomUUID(), "无故旷考怎么处理？"), trace);
        var outcome = outcomeOpt.orElseThrow();
        Object surfaced = outcome.auditDetail().get("ttft_ms");
        assertThat(surfaced).isInstanceOf(Long.class);
        assertThat((Long) surfaced).isGreaterThanOrEqualTo(20L);
        String renderedReport = trace.render(
                RuleAgentTraceInspectCli.Settings.onlineDefaults("step3-test", config), outcomeOpt);
        assertThat(renderedReport).contains("ttftMs=" + surfaced);
    }

    // ------------------------------------------------------------------ harness

    private record Scenario(List<RulePassage> passages, int supplementaryCalls, int maxConcurrency,
                            boolean overlapped) {
    }

    private Scenario runSupplementaryScenario(String question, RuleAgentRunner.Input input,
                                              RulePassage primary, RulePassage scholarship, RulePassage major,
                                              Map<String, Long> delays) throws Exception {
        var supplementaryCalls = new AtomicInteger();
        var concurrency = new AtomicInteger();
        var maxConcurrency = new AtomicInteger();
        var bothStarted = new CountDownLatch(2);
        var overlapped = new AtomicBoolean();
        RuleRetrievalPort retriever = request -> {
            if (request.query().equals(question)) {
                return new TimedRetrievalResult(new RuleRetrievalResult(
                        List.of(primary), List.of(), true, true, false, false, null), 1L, 1L);
            }
            supplementaryCalls.incrementAndGet();
            maxConcurrency.accumulateAndGet(concurrency.incrementAndGet(), Math::max);
            bothStarted.countDown();
            // 两个子问必须同时进入（并发）才能一起通过闩锁；串行实现会在这里暴露超时。
            overlapped.set(awaitQuietly(bothStarted, 2, TimeUnit.SECONDS));
            try {
                for (var entry : delays.entrySet()) {
                    if (request.query().contains(entry.getKey())) {
                        sleepIgnoringInterrupts(entry.getValue());
                    }
                }
            } finally {
                concurrency.decrementAndGet();
            }
            RulePassage hit = request.query().contains("国家奖学金") ? scholarship : major;
            return new TimedRetrievalResult(new RuleRetrievalResult(
                    List.of(hit), List.of(), true, true, false, false, null), 1L, 1L);
        };

        var trace = new RuleAgentTraceInspection(true);
        pipeline(retriever, pipelineConfig(), RuleAgentProviderCallBudget.unlimited())
                .inspect(AgentRunContext.create(question), input, trace);
        return new Scenario(trace.effectivePassages(), supplementaryCalls.get(),
                maxConcurrency.get(), overlapped.get());
    }

    /**
     * 用某个子问的“区分词”拼出正文：保证主检索只覆盖首个子问，后两个子问必须走补检索，
     * 从而让合并顺序可被精确断言，而不依赖真实分词器的偶然命中。
     */
    private static String contentFor(SubquestionRetrievalPlanner.SubquestionSpec spec,
                                     List<SubquestionRetrievalPlanner.SubquestionSpec> all) {
        boolean academic = !spec.academicTerms().isEmpty();
        List<String> terms = SubquestionRetrievalPlanner.distinctiveTerms(spec, all, academic);
        return String.join(" ", terms);
    }

    private static HybridOnlineRuleAgentPipeline pipeline(
            RuleRetrievalPort retriever, HybridOnlinePipelineConfig config,
            RuleAgentProviderCallBudget budget) {
        return new HybridOnlineRuleAgentPipeline(retriever, new NeverCalledChat(), config,
                "stub-embedding", "stub-rerank", budget);
    }

    private static HybridOnlinePipelineConfig pipelineConfig() {
        return new HybridOnlinePipelineConfig(0.0, 0.0, 8, 4, 0, "step3-test", "2025.9.2")
                .withQualificationPublishingConstraint(false)
                .withSupplementaryRetrieval(true, 2);
    }

    private static RulePassage passage(String family, String clause, String content) {
        UUID chunkId = UUID.nameUUIDFromBytes((family + "|" + clause).getBytes(StandardCharsets.UTF_8));
        return new RulePassage(
                chunkId, chunkId, SOURCE_ID, "学生手册（测试）", family, "2025.9.2", List.of("ALL"),
                clause, family + " > " + clause, "第1页", 1,
                content, content, "a".repeat(64), 0.5, null, null, null);
    }

    private void drainQueue() {
        Runnable job;
        while ((job = executorQueue.poll()) != null) {
            job.run();
        }
    }

    private static void assertHealthyOuterContext(AgentRunContext context) {
        assertThat(context.isStopRequested()).isFalse();
        assertThat(context.stopReason()).isEqualTo(AgentStopReason.NONE);
        assertThat(context.state()).isIn(AgentRunState.SUCCEEDED, AgentRunState.INCOMPLETE);
    }

    private static boolean awaitQuietly(CountDownLatch latch, long timeout, TimeUnit unit) {
        try {
            return latch.await(timeout, unit);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static void sleepIgnoringInterrupts(long millis) {        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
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
                remaining = TimeUnit.NANOSECONDS.toMillis(left) + 1;
            }
        }
    }

    /** 补检索/仅检索用例绝不能进入生成；一旦进入说明管线边界被破坏。 */
    private static final class NeverCalledChat implements RuleChatClient {
        @Override
        public ChatResponse complete(ChatRequest request) {
            throw new AssertionError("仅检索模式不应调用生成客户端");
        }

        @Override
        public String model() {
            return "stub-chat";
        }
    }

    /** 受控生成延迟，用于验证主链 TTFT 来自真实单调时钟而非常量。 */
    private static final class IoSafeChat implements RuleChatClient {
        private final long delayMillis;

        private IoSafeChat(long delayMillis) {
            this.delayMillis = delayMillis;
        }

        @Override
        public ChatResponse complete(ChatRequest request) {
            sleepIgnoringInterrupts(delayMillis);
            return new ChatResponse("""
                    {
                      "decision":"ANSWER",
                      "claims":[{
                        "conclusion_type":"PROCESS_GUIDE",
                        "applicability_condition":"",
                        "statement":"%s",
                        "spanIds":["P1-S1"]
                      }],
                      "unaddressed_gaps":[]
                    }
                    """.formatted(ANSWER_STATEMENT),
                    "qwen-plus", new TokenUsage(120, 30, 150), delayMillis, "stop");
        }

        @Override
        public String model() {
            return "qwen-plus";
        }
    }
}
