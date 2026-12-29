package com.zhku.knowledge.ruleagent;

import com.zhku.agent.agent.runtime.AgentRunContext;
import com.zhku.agent.agent.runtime.AgentStopReason;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;

@Timeout(15)
class RuleAgentStopScopeTest {
    @Test
    void supplementStopReachesNestedBranchButNotSiblingOrOwner() throws Exception {
        try (var deadline = new RuleAgentRunDeadline(AgentRunContext.create("scope"), Duration.ofSeconds(10)).start()) {
            var supplement = RuleAgentExecutionContext.capture();
            var sibling = RuleAgentExecutionContext.capture();
            var capture = new FutureTask<>(supplement.wrap(RuleAgentExecutionContext::capture));
            Thread.startVirtualThread(capture);
            var branch = capture.get(2, TimeUnit.SECONDS);
            var ready = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var task = new FutureTask<>(branch.wrap(() -> {
                try (var outer = RuleAgentRunDeadline.jdbcWindow()) {
                    try (var inner = RuleAgentRunDeadline.jdbcWindow()) {
                        ready.countDown();
                        assertThat(release.await(4, TimeUnit.SECONDS)).isTrue();
                    }
                    assertThat(Thread.currentThread().isInterrupted()).isFalse();
                    assertThatThrownBy(RuleAgentRunDeadline::checkActive).isInstanceOf(CancellationException.class);
                }
                assertThat(Thread.interrupted()).isTrue();
                assertThatThrownBy(RuleAgentRunDeadline::checkActive).isInstanceOf(CancellationException.class);
                return true;
            }));
            var worker = Thread.startVirtualThread(task);
            assertThat(ready.await(2, TimeUnit.SECONDS)).isTrue();
            supplement.stop();
            supplement.stop();
            release.countDown();
            assertThat(worker.join(Duration.ofSeconds(5))).isTrue();
            assertThat(task.get()).isTrue();
            assertThatThrownBy(() -> branch.wrap(() -> true).call()).isInstanceOf(CancellationException.class);
            assertThat(sibling.wrap(() -> true).call()).isTrue();
            RuleAgentRunDeadline.checkActive();
        }
    }

    @Test
    void cancellationDuringReservationReturnsUnusedCallWithoutDispatchOrTimerLock() throws Exception {
        var context = AgentRunContext.create("reserve");
        var deadline = new RuleAgentRunDeadline(context, Duration.ofSeconds(10));
        var quota = mock(RuleAgentQuotaRepository.class);
        var client = mock(HttpClient.class);
        var budget = RuleAgentProviderCallBudget.persistentDaily(3, quota, Clock.systemUTC());
        var ready = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(quota.tryReserveDailyProviderCall(any(), anyInt(), any())).thenAnswer(call -> {
            ready.countDown();
            assertThat(release.await(4, TimeUnit.SECONDS)).isTrue();
            return true;
        });
        doAnswer(call -> {
            assertThat(Thread.currentThread().isInterrupted()).isFalse();
            return null;
        }).when(quota).refundDailyProviderCall(any(), any());
        var task = new FutureTask<>(() -> {
            try (var ignored = deadline.start()) {
                assertThatThrownBy(() -> DashScopeHttpTransport.send(client,
                        HttpRequest.newBuilder(URI.create("http://127.0.0.1/")), Duration.ofSeconds(5), budget, "test"))
                        .isInstanceOf(CancellationException.class);
                return Thread.currentThread().isInterrupted();
            }
        });
        var worker = Thread.startVirtualThread(task);
        assertThat(ready.await(3, TimeUnit.SECONDS)).isTrue();
        context.requestStop(AgentStopReason.USER_REQUEST);
        deadline.interruptWorker();
        release.countDown();
        assertThat(worker.join(Duration.ofSeconds(5))).isTrue();
        assertThat(task.get()).isTrue();
        verify(quota).refundDailyProviderCall(any(), any());
        verifyNoInteractions(client);
    }
    @Test
    void sameThreadRootStopDefersAcrossReentry() throws Exception {
        try (var deadline = new RuleAgentRunDeadline(AgentRunContext.create("nested"), Duration.ofSeconds(5)).start()) {
            var child = RuleAgentExecutionContext.capture();
            try (var outer = RuleAgentRunDeadline.jdbcWindow()) {
                child.wrap(() -> {
                    try (var inner = RuleAgentRunDeadline.jdbcWindow()) {
                        deadline.interruptWorker();
                        assertThat(Thread.currentThread().isInterrupted()).isFalse();
                    }
                    return null;
                }).call();
                assertThat(Thread.currentThread().isInterrupted()).isFalse();
            }
            assertThat(Thread.interrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void unprotectedOuterBindingCannotBreakInnerJdbc() throws Exception {
        try (var deadline = new RuleAgentRunDeadline(AgentRunContext.create("nested"), Duration.ofSeconds(5)).start()) {
            RuleAgentExecutionContext.capture().wrap(() -> {
                try (var inner = RuleAgentRunDeadline.jdbcWindow()) {
                    deadline.interruptWorker();
                    assertThat(Thread.currentThread().isInterrupted()).isFalse();
                }
                assertThat(Thread.interrupted()).isTrue();
                return null;
            }).call();
            assertThat(deadline.interruptedWorker()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void expiredRequestRefundsReservationAndNeverDispatches() {
        var quota = mock(RuleAgentQuotaRepository.class);
        var client = mock(HttpClient.class);
        var budget = RuleAgentProviderCallBudget.persistentDaily(3, quota, Clock.systemUTC());
        when(quota.tryReserveDailyProviderCall(any(), anyInt(), any())).thenReturn(true);
        try (var deadline = new RuleAgentRunDeadline(AgentRunContext.create("expired"), Duration.ofSeconds(10)).start()) {
            assertThatThrownBy(() -> DashScopeHttpTransport.send(client,
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1/")), Duration.ofNanos(1), budget, "test"))
                    .isInstanceOf(java.net.http.HttpTimeoutException.class);
            RuleAgentRunDeadline.checkActive();
        }
        verify(quota).refundDailyProviderCall(any(), any());
        verifyNoInteractions(client);
    }

    @Test
    void closeWaitsForCooperativeChildCleanup() throws Exception {
        var deadline = new RuleAgentRunDeadline(AgentRunContext.create("drain"), Duration.ofSeconds(5)).start();
        var ready = new CountDownLatch(1);
        var cleanup = new CountDownLatch(1);
        var task = new FutureTask<>(RuleAgentExecutionContext.capture().wrap(() -> {
            ready.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException stopped) {
                cleanup.await(40, TimeUnit.MILLISECONDS);
            }
            return true;
        }));
        var worker = Thread.startVirtualThread(task);
        try (deadline) {
            assertThat(ready.await(2, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(deadline.outstandingAtClose()).isZero();
        assertThat(worker.isAlive()).isFalse();
        assertThat(task.get()).isTrue();
    }

    @Test
    void stuckJdbcChildRemainsObservableAndExitsOnlyAfterRelease() throws Exception {
        var deadline = new RuleAgentRunDeadline(AgentRunContext.create("stuck"), Duration.ofSeconds(5)).start();
        var ready = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var group = RuleAgentExecutionContext.capture();
        var task = new FutureTask<>(group.wrap(() -> {
            try (var ignored = RuleAgentRunDeadline.jdbcWindow()) {
                ready.countDown();
                assertThat(release.await(4, TimeUnit.SECONDS)).isTrue();
            }
            return Thread.currentThread().isInterrupted();
        }));
        group.start("stuck-jdbc", task);
        try {
            assertThat(ready.await(2, TimeUnit.SECONDS)).isTrue();
            group.stop();
            long start = System.nanoTime();
            try (deadline) {
                assertThat(RuleAgentRunDeadline.beforeTerminalAudit()).isOne();
            }
            assertThat(System.nanoTime() - start).isLessThan(TimeUnit.SECONDS.toNanos(1));
            assertThat(deadline.outstandingAtClose()).isOne();
            assertThat(task.isDone()).isFalse();
        } finally {
            release.countDown();
        }
        assertThat(task.get(2, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void admittedExchangeIsCancelledWithoutRefund() {
        var client = mock(HttpClient.class);
        var budget = RuleAgentProviderCallBudget.bounded(2);
        var exchange = new java.util.concurrent.CompletableFuture<java.net.http.HttpResponse<String>>();
        var context = AgentRunContext.create("in-flight");
        try (var deadline = new RuleAgentRunDeadline(context, Duration.ofSeconds(5)).start()) {
            when(client.sendAsync(any(HttpRequest.class), any(java.net.http.HttpResponse.BodyHandler.class)))
                    .thenAnswer(call -> {
                        context.requestStop(AgentStopReason.USER_REQUEST);
                        deadline.interruptWorker();
                        return exchange;
                    });
            assertThatThrownBy(() -> DashScopeHttpTransport.send(client,
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1/")), Duration.ofSeconds(2), budget, "test"))
                    .isInstanceOf(CancellationException.class);
            assertThat(Thread.interrupted()).isTrue();
            assertThat(exchange.isCancelled()).isTrue();
            assertThat(budget.snapshot().consumed()).isOne();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void uncertainSendKeepsChargeAndExpiredPreDispatchRestoresSubBudget() {
        var client = mock(HttpClient.class);
        var budget = RuleAgentProviderCallBudget.bounded(2);
        when(client.sendAsync(any(HttpRequest.class), any(java.net.http.HttpResponse.BodyHandler.class)))
                .thenThrow(new IllegalStateException("uncertain"));
        try (var ignored = budget.enterSupplementaryScope(1, 1)) {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1/"));
            assertThatThrownBy(() -> DashScopeHttpTransport.send(client, request, Duration.ofNanos(1), budget, "test"))
                    .isInstanceOf(java.net.http.HttpTimeoutException.class);
            assertThat(budget.snapshot().consumed()).isZero();
            assertThatThrownBy(() -> DashScopeHttpTransport.send(client, request, Duration.ofSeconds(2), budget, "test"))
                    .hasMessage("uncertain");
            assertThat(budget.snapshot().consumed()).isOne();
            verify(client).sendAsync(any(HttpRequest.class), any(java.net.http.HttpResponse.BodyHandler.class));
        }
    }
}
