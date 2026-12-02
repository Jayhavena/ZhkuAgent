package com.zhku.knowledge.ruleagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhku.agent.agent.runtime.AgentRunState;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.TimedRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalPort;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Cancel;
import com.zhku.knowledge.ruleagent.RuleAgentContract.CreateTask;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Owner;
import com.zhku.knowledge.ruleagent.RuleAgentContract.ReasonCode;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskSnapshot;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskStatus;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.AuditEvent;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.ReliabilityConfig;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class RuleAgentRunDeadlineTest {
    private static final TimedRetrievalResult EMPTY = new TimedRetrievalResult(
            new RuleRetrievalResult(List.of(), List.of(), true, true, false, false, null), 0, 0);
    private final Owner owner = new Owner(UUID.randomUUID(), UUID.randomUUID());

    @Test
    void hardDeadlineInterruptsBlockedRetrievalAndReleasesBothSlots() throws Exception {
        var entered = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var secondEntered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        RuleRetrievalPort retriever = request -> {
            if (calls.getAndIncrement() == 0) {
                blockUntilInterrupted(entered, interrupted, release);
            } else {
                secondEntered.countDown();
            }
            return EMPTY;
        };
        try (var executor = new BoundedVirtualTaskExecutor(1, 1);
             var store = store(executor, retriever, Clock.systemUTC(), Duration.ofMillis(500))) {
            try {
                var first = create(store);
                assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
                var next = create(store);
                assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(secondEntered.await(2, TimeUnit.SECONDS)).isTrue();
                assertStopped(store.snapshot(owner, first.taskId()), ReasonCode.BUDGET_EXCEEDED);
                await(() -> executor.availableAdmissionSlots() == 2);
                assertThat(executor.activePermits()).isZero();
                assertThat(store.activeJobs()).isZero();
                assertThat(store.snapshot(owner, next.taskId()).taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void fallbackBudgetStopMarksEmptyTraceExceptionalWhileKeepingAuditDetailNonExceptional() throws Exception {
        var entered = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        RuleAgentTaskStore.Factory rawFactory = (actor, taskId) -> new RuleAgentTaskStore.Work() {
            @Override
            public RuleAgentRunner.Outcome run(com.zhku.agent.agent.runtime.AgentRunContext context,
                                               RuleAgentRunner.Input input) {
                context.start();
                blockUntilInterrupted(entered, interrupted, release);
                throw new AssertionError("不应正常返回");
            }

            @Override
            public boolean revalidate(RuleAgentContract.ResultEnvelope result) {
                return false;
            }
        };
        try (var executor = new BoundedVirtualTaskExecutor(1, 0);
             var store = new RuleAgentTaskStore(executor, rawFactory, Clock.systemUTC(),
                     RuleAgentTaskStore.DEFAULT_LIMITS, new InMemoryRuleAgentTaskStateRepository(),
                     new ReliabilityConfig(Duration.ofSeconds(5), 1, 16), Duration.ofMillis(300))) {
            try {
                var first = create(store);
                assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
                await(() -> executor.availableAdmissionSlots() == 1);
                assertThat(executor.activePermits()).isZero();
                assertThat(store.activeJobs()).isZero();

                assertStopped(store.snapshot(owner, first.taskId()), ReasonCode.BUDGET_EXCEEDED);
                // 兜底失败出口没有步骤：空运行轨迹标记 exceptionalFailure=true 防止评估器误判完成，持久化明细仍保留 false。
                assertThat(store.traceHistory(owner, first.taskId())).singleElement().satisfies(trace -> {
                    assertThat(trace.taskStatus()).isEqualTo("STOPPED");
                    assertThat(trace.actions()).isEmpty();
                    assertThat(trace.exceptionalFailure()).isTrue();
                });
                var stoppedAudit = store.auditEvents(first.taskId()).stream()
                        .filter(event -> "TASK_STOPPED".equals(event.eventType()))
                        .findFirst()
                        .orElseThrow();
                var detail = new ObjectMapper().readTree(stoppedAudit.detailJson());
                assertThat(detail.path("reasonCode").asText()).isEqualTo(ReasonCode.BUDGET_EXCEEDED.name());
                assertThat(detail.has("exceptionalFailure")).isTrue();
                assertThat(detail.path("exceptionalFailure").asBoolean()).isFalse();
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void userCancellationInterruptsWorkerAndAllowsAnotherTaskWithNoQueue() throws Exception {
        var entered = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        RuleRetrievalPort retriever = request -> {
            if (calls.getAndIncrement() == 0) {
                blockUntilInterrupted(entered, interrupted, release);
            }
            return EMPTY;
        };
        try (var executor = new BoundedVirtualTaskExecutor(1, 0);
             var store = store(executor, retriever, Clock.systemUTC(), Duration.ofSeconds(30))) {
            try {
                var first = create(store);
                assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
                store.cancel(owner, first.taskId(), new Cancel(first.runId(), first.version(), UUID.randomUUID()));
                assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
                await(() -> executor.availableAdmissionSlots() == 1);
                assertThat(executor.activePermits()).isZero();
                assertStopped(store.snapshot(owner, first.taskId()), ReasonCode.CANCELLED);

                var next = create(store);
                await(() -> executor.availableAdmissionSlots() == 1);
                assertThat(store.snapshot(owner, next.taskId()).taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void leaseRecoveryInterruptsOldWorkerAndKeepsNewRunAfterStaleCas() throws Exception {
        var entered = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var allowOldExit = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var now = new AtomicReference<>(Instant.parse("2026-12-01T00:00:00Z"));
        Clock clock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
            @Override public Instant instant() { return now.get(); }
        };
        RuleRetrievalPort retriever = request -> {
            if (calls.getAndIncrement() == 0) {
                try {
                    blockUntilInterrupted(entered, interrupted, release);
                } catch (CancellationException stopped) {
                    // 先让新轮次完成，再放行旧轮次的事务 B，显式固定 CAS 竞态顺序。
                    Thread.interrupted();
                    try {
                        if (!allowOldExit.await(5, TimeUnit.SECONDS)) {
                            throw new AssertionError("新轮次未完成");
                        }
                    } catch (InterruptedException unexpected) {
                        throw new AssertionError(unexpected);
                    } finally {
                        Thread.currentThread().interrupt();
                    }
                    throw stopped;
                }
            }
            return EMPTY;
        };
        try (var executor = new BoundedVirtualTaskExecutor(2, 0);
             var store = store(executor, retriever, clock, Duration.ofSeconds(30))) {
            try {
                var first = create(store);
                assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
                now.updateAndGet(time -> time.plusSeconds(6));
                assertThat(store.reapExpiredLeases().retried()).isEqualTo(1);
                assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
                await(() -> store.snapshot(owner, first.taskId()).taskStatus() == TaskStatus.RESOLVED);
                var replacement = store.snapshot(owner, first.taskId());
                assertThat(replacement.runId()).isNotEqualTo(first.runId());
                allowOldExit.countDown();
                await(() -> executor.availableAdmissionSlots() == 2);
                assertThat(executor.activePermits()).isZero();
                assertThat(store.snapshot(owner, first.taskId())).isEqualTo(replacement);
                assertThat(store.traceHistory(owner, first.taskId())).singleElement()
                        .satisfies(trace -> assertThat(trace.runId()).isEqualTo(replacement.runId()));
                assertThat(store.auditEvents(first.taskId())).extracting(AuditEvent::eventType)
                        .contains("LEASE_REAPED_RETRY", "TASK_STALE_WRITE_DISCARDED");
            } finally {
                release.countDown();
                allowOldExit.countDown();
            }
        }
    }

    @Test
    void deadlineTimeoutConvergesToUserCancelledWhenCrossInstanceCancelPersisted() throws Exception {
        var entered = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var allowAfterCrossCancel = new CountDownLatch(1);
        var sharedRepo = new InMemoryRuleAgentTaskStateRepository();
        RuleRetrievalPort retriever = request -> {
            try {
                blockUntilInterrupted(entered, interrupted, release);
            } catch (CancellationException stopped) {
                // 在超时中断已发生但事务 B 尚未写回的窗口，由另一无本地句柄实例落库取消意图。
                Thread.interrupted();
                try {
                    if (!allowAfterCrossCancel.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("等待跨实例取消落库超时");
                    }
                } catch (InterruptedException unexpected) {
                    throw new AssertionError(unexpected);
                } finally {
                    Thread.currentThread().interrupt();
                }
                throw stopped;
            }
            return EMPTY;
        };
        try (var executorA = new BoundedVirtualTaskExecutor(1, 0);
             var executorB = new BoundedVirtualTaskExecutor(1, 0);
             var storeA = store(executorA, retriever, Clock.systemUTC(), sharedRepo, Duration.ofMillis(300));
             var storeB = store(executorB, retriever, Clock.systemUTC(), sharedRepo, Duration.ofSeconds(30))) {
            try {
                var first = create(storeA);
                assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
                storeB.cancel(owner, first.taskId(), new Cancel(first.runId(), first.version(), UUID.randomUUID()));
                allowAfterCrossCancel.countDown();

                await(() -> executorA.availableAdmissionSlots() == 1);
                assertThat(executorA.activePermits()).isZero();
                assertThat(storeA.activeJobs()).isZero();
                assertStopped(storeA.snapshot(owner, first.taskId()), ReasonCode.CANCELLED);
                assertStopped(storeB.snapshot(owner, first.taskId()), ReasonCode.CANCELLED);
                assertThat(storeA.auditEvents(first.taskId())).extracting(AuditEvent::eventType)
                        .contains("TASK_CANCEL_REQUESTED", "TASK_STOPPED")
                        .doesNotContain("TASK_STALE_WRITE_DISCARDED");
            } finally {
                release.countDown();
                allowAfterCrossCancel.countDown();
            }
        }
    }

    @Test
    void rawExceptionAfterDeadlineTimeoutConvergesToUserCancelledOnDbFence() throws Exception {
        var entered = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var allowAfterCrossCancel = new CountDownLatch(1);
        var sharedRepo = new InMemoryRuleAgentTaskStateRepository();
        RuleAgentTaskStore.Factory rawThrowingFactory = (actor, taskId) -> new RuleAgentTaskStore.Work() {
            @Override
            public RuleAgentRunner.Outcome run(com.zhku.agent.agent.runtime.AgentRunContext context,
                                               RuleAgentRunner.Input input) {
                context.start();
                try {
                    blockUntilInterrupted(entered, interrupted, release);
                    throw new AssertionError("不应正常返回");
                } catch (CancellationException stopped) {
                    Thread.interrupted();
                    try {
                        if (!allowAfterCrossCancel.await(5, TimeUnit.SECONDS)) {
                            throw new AssertionError("等待跨实例取消落库超时");
                        }
                    } catch (InterruptedException unexpected) {
                        throw new AssertionError(unexpected);
                    } finally {
                        Thread.currentThread().interrupt();
                    }
                    throw stopped;
                }
            }

            @Override
            public boolean revalidate(RuleAgentContract.ResultEnvelope previous) {
                return true;
            }
        };
        try (var executorA = new BoundedVirtualTaskExecutor(1, 0);
             var executorB = new BoundedVirtualTaskExecutor(1, 0);
             var storeA = new RuleAgentTaskStore(executorA, rawThrowingFactory, Clock.systemUTC(),
                     RuleAgentTaskStore.DEFAULT_LIMITS, sharedRepo,
                     new ReliabilityConfig(Duration.ofSeconds(5), 1, 16), Duration.ofMillis(300));
             var storeB = new RuleAgentTaskStore(executorB, rawThrowingFactory, Clock.systemUTC(),
                     RuleAgentTaskStore.DEFAULT_LIMITS, sharedRepo,
                     new ReliabilityConfig(Duration.ofSeconds(5), 1, 16), Duration.ofSeconds(30))) {
            try {
                var first = create(storeA);
                assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
                storeB.cancel(owner, first.taskId(), new Cancel(first.runId(), first.version(), UUID.randomUUID()));
                allowAfterCrossCancel.countDown();

                await(() -> executorA.availableAdmissionSlots() == 1);
                assertThat(executorA.activePermits()).isZero();
                assertThat(storeA.activeJobs()).isZero();
                assertStopped(storeA.snapshot(owner, first.taskId()), ReasonCode.CANCELLED);
                assertStopped(storeB.snapshot(owner, first.taskId()), ReasonCode.CANCELLED);
                assertThat(storeA.auditEvents(first.taskId())).extracting(AuditEvent::eventType)
                        .contains("TASK_CANCEL_REQUESTED", "TASK_STOPPED")
                        .doesNotContain("TASK_STALE_WRITE_DISCARDED");
            } finally {
                release.countDown();
                allowAfterCrossCancel.countDown();
            }
        }
    }

    private static void blockUntilInterrupted(CountDownLatch entered, CountDownLatch interrupted,
                                              CountDownLatch release) {
        assertThat(Thread.currentThread().isVirtual()).isTrue();
        entered.countDown();
        try {
            release.await(30, TimeUnit.SECONDS);
            throw new AssertionError("阻塞请求未被中断");
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            interrupted.countDown();
            throw new CancellationException("阻塞请求已中断");
        }
    }

    private static RuleAgentTaskStore store(BoundedVirtualTaskExecutor executor, RuleRetrievalPort retriever,
                                            Clock clock, Duration budget) {
        return store(executor, retriever, clock, new InMemoryRuleAgentTaskStateRepository(), budget);
    }

    private static RuleAgentTaskStore store(BoundedVirtualTaskExecutor executor, RuleRetrievalPort retriever,
                                            Clock clock, RuleAgentTaskStateRepository repository, Duration budget) {
        RuleChatClient unusedChat = new RuleChatClient() {
            @Override public ChatResponse complete(ChatRequest request) { throw new AssertionError("不应调用生成"); }
            @Override public String model() { return "offline"; }
        };
        return new RuleAgentTaskStore(executor,
                new HybridOnlineRuleAgentFactory(retriever, unusedChat, HybridOnlinePipelineConfig.defaults(),
                        "offline", "offline"),
                clock, RuleAgentTaskStore.DEFAULT_LIMITS, repository,
                new ReliabilityConfig(Duration.ofSeconds(5), 1, 16), budget);
    }

    private RuleAgentTaskStore.Accepted create(RuleAgentTaskStore store) {
        return store.create(owner, new CreateTask("请问图书馆开放时间？", UUID.randomUUID()));
    }

    private static void assertStopped(TaskSnapshot snapshot, ReasonCode reason) {
        assertThat(snapshot.taskStatus()).isEqualTo(TaskStatus.STOPPED);
        assertThat(snapshot.runState()).isEqualTo(AgentRunState.CANCELLED);
        assertThat(snapshot.result().items().getFirst().issues().getFirst().reasonCode()).isEqualTo(reason);
        assertThat(snapshot.result().evidence()).isEmpty();
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }
}
