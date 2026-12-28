package com.zhku.knowledge.security;

import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import javax.sql.DataSource;
import org.junit.jupiter.api.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 使用真实身份执行器和受控 JDBC 屏障；不是实际数据库/供应商效果证明。 */
@Timeout(15)
class PreviewIdentityCurrentConcurrencyTest {
    private static final TrustedActor A = new TrustedActor(UUID.randomUUID(), TrustedActor.Role.USER, 0);
    private static final TrustedActor B = new TrustedActor(UUID.randomUUID(), TrustedActor.Role.USER, 0);

    @Test void sameIdentityWaitsAndEveryCallerPerformsFreshQuery() throws Exception {
        try (var f = new Fixture(false)) {
            var first=f.call(A);var second=f.call(A);f.entered();
            var late=f.call(A);assertThatThrownBy(()->late.get(100,TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            assertThat(f.opened).hasValue(2);f.release.countDown();
            assertThat(first.get(2250,TimeUnit.MILLISECONDS)).isNull();assertThat(second.get(2250,TimeUnit.MILLISECONDS)).isNull();
            assertThat(late.get(2250,TimeUnit.MILLISECONDS)).isNull();
            assertThat(f.queries).hasValue(3);assertThat(f.maximumPhysical.get()).isLessThanOrEqualTo(2);
        }
    }

    @Test void distinctUsersAndRoleAreNotShared() throws Exception {
        try(var f=new Fixture(false)) {
            var first=f.call(A);var second=f.call(A);f.entered();
            var validB=f.call(B);var wrongRole=f.call(new TrustedActor(B.userId(),TrustedActor.Role.MAINTAINER,0));
            assertThatThrownBy(()->validB.get(100,TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            f.release.countDown();first.get(2250,TimeUnit.MILLISECONDS);second.get(2250,TimeUnit.MILLISECONDS);
            assertThat(validB.get(2250,TimeUnit.MILLISECONDS)).isNull();
            assertThat(wrongRole.get(2250,TimeUnit.MILLISECONDS)).isEqualTo(PreviewIdentityRepository.Code.AUTH_REVOKED);
            assertThat(f.queries).hasValue(4);
        }
    }

    @Test void lateJoinChecksChangedRevisionAndNeverCachesCompletedPermission() throws Exception {
        try(var f=new Fixture(false)) {
            var first=f.call(A);var second=f.call(A);f.entered();var late=f.call(A);
            assertThatThrownBy(()->late.get(100,TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            f.rows.put(A.userId(),new Row("USER",1,true));f.release.countDown();
            first.get(2250,TimeUnit.MILLISECONDS);second.get(2250,TimeUnit.MILLISECONDS);
            assertThat(late.get(2250,TimeUnit.MILLISECONDS)).isEqualTo(PreviewIdentityRepository.Code.AUTH_REVOKED);
            assertThat(f.call(A).get(2250,TimeUnit.MILLISECONDS)).isEqualTo(PreviewIdentityRepository.Code.AUTH_REVOKED);
            assertThat(f.call(new TrustedActor(A.userId(),TrustedActor.Role.USER,1)).get(2250,TimeUnit.MILLISECONDS)).isNull();
            assertThat(f.queries).hasValue(5);
        }
    }

    @Test void disabledAccountCannotBorrowEarlierPermission() throws Exception {
        try(var f=new Fixture(false)) {
            var first=f.call(A);var second=f.call(A);f.entered();var late=f.call(A);
            assertThatThrownBy(()->late.get(100,TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            f.rows.put(A.userId(),new Row("USER",0,false));f.release.countDown();
            first.get(2250,TimeUnit.MILLISECONDS);second.get(2250,TimeUnit.MILLISECONDS);
            assertThat(late.get(2250,TimeUnit.MILLISECONDS)).isEqualTo(PreviewIdentityRepository.Code.AUTH_REVOKED);
            assertThat(f.call(A).get(2250,TimeUnit.MILLISECONDS)).isEqualTo(PreviewIdentityRepository.Code.AUTH_REVOKED);
            assertThat(f.queries).hasValue(4);
        }
    }

    @Test void cancellingOneWaitingCallerDoesNotInterruptOtherQueriesOrReleasePhysicalSlots() throws Exception {
        try(var f=new Fixture(false)) {
            var first=f.call(A);var second=f.call(A);f.entered();
            var started=new CountDownLatch(1);var exited=new CountDownLatch(1);var code=new AtomicReference<PreviewIdentityRepository.Code>();
            var caller=new Thread(()->{started.countDown();try{code.set(f.check(A));}finally{exited.countDown();}},"identity-test-cancel-waiter");
            caller.start();assertThat(started.await(425,TimeUnit.MILLISECONDS)).isTrue();
            assertThat(exited.await(100,TimeUnit.MILLISECONDS)).isFalse();caller.interrupt();
            assertThat(exited.await(425,TimeUnit.MILLISECONDS)).isTrue();caller.join(425);
            assertThat(code.get()).isEqualTo(PreviewIdentityRepository.Code.IDENTITY_UNAVAILABLE);
            assertThat(f.repository.status().inFlight()).isEqualTo(2);assertThat(f.opened).hasValue(2);
            var remaining=f.call(B);f.release.countDown();
            assertThat(first.get(2250,TimeUnit.MILLISECONDS)).isNull();assertThat(second.get(2250,TimeUnit.MILLISECONDS)).isNull();
            assertThat(remaining.get(2250,TimeUnit.MILLISECONDS)).isNull();assertThat(f.queries).hasValue(3);
        }
    }

    @Test void waitingIsBoundedTo32AndPasswordsRemainFailFast() throws Exception {
        try(var f=new Fixture(false)) {
            f.call(A);f.call(A);f.entered();var waiting=new ArrayList<Future<PreviewIdentityRepository.Code>>();
            var ready=new CountDownLatch(32);var waitingThreads=ConcurrentHashMap.<Thread>newKeySet();
            for(int i=0;i<32;i++)waiting.add(f.callers.submit(()->{waitingThreads.add(Thread.currentThread());ready.countDown();return f.check(A);}));
            assertThat(ready.await(425,TimeUnit.MILLISECONDS)).isTrue();
            long until=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(425);
            while(waitingThreads.stream().anyMatch(t->t.getState()!=Thread.State.TIMED_WAITING)&&System.nanoTime()<until)Thread.sleep(1);
            assertThat(waiting).allMatch(x->!x.isDone());
            long began=System.nanoTime();assertThat(f.check(B)).isEqualTo(PreviewIdentityRepository.Code.IDENTITY_UNAVAILABLE);
            assertThat(Duration.ofNanos(System.nanoTime()-began)).isLessThan(Duration.ofMillis(425));
            began=System.nanoTime();char[] password="Synthetic-valid-password".toCharArray();
            assertThatThrownBy(()->f.repository.authenticate("user-a",password)).isInstanceOf(PreviewIdentityRepository.Failure.class);
            assertThat(Duration.ofNanos(System.nanoTime()-began)).isLessThan(Duration.ofMillis(425));
            assertThat(password).containsOnly('\0');assertThat(f.opened).hasValue(2);
            f.release.countDown();for(var w:waiting)assertThat(w.get(2250,TimeUnit.MILLISECONDS)).isNull();
            assertThat(f.queries).hasValue(34);assertThat(f.maximumPhysical.get()).isLessThanOrEqualTo(2);
        }
    }

    @Test void closeWakesWaitingCallersButRetainsBlockedQuerySlotsUntilPhysicalExit() throws Exception {
        closeWithBlockedIo(false);
    }

    @Test void connectionCloseCannotBeMistakenForPhysicalRelease() throws Exception {
        closeWithBlockedIo(true);
    }

    @Test void nonWaitingPersistentOperationsSurviveConcurrentSynchronousQueueHandoff() throws Exception {
        var physical = new AtomicInteger();
        var maxPhysical = new AtomicInteger();
        var blockOnConnect = new AtomicBoolean();
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        DataSource fastSource = handoffStubDataSource(physical, maxPhysical, blockOnConnect, entered, release);
        var callers = Executors.newFixedThreadPool(2);
        var repository = new PreviewIdentityRepository(fastSource);
        try {
            String digest = "a".repeat(64);
            var ready = new CountDownLatch(2);
            var start = new CountDownLatch(1);
            List<Future<Integer>> runs = new ArrayList<>(2);
            for (int t = 0; t < 2; t++) {
                runs.add(callers.submit(() -> {
                    ready.countDown();
                    assertThat(start.await(2, TimeUnit.SECONDS)).isTrue();
                    int ok = 0;
                    for (int i = 0; i < 300; i++) {
                        switch (i % 3) {
                            case 0 -> assertThat(repository.renewPersistent(digest)).isPresent();
                            case 1 -> repository.requirePersistent(digest, A);
                            default -> assertThat(repository.slidePersistent(digest, A)).isTrue();
                        }
                        ok++;
                    }
                    return ok;
                }));
            }
            assertThat(ready.await(2, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (var run : runs) {
                assertThat(run.get(10, TimeUnit.SECONDS)).isEqualTo(300);
            }
            assertThat(maxPhysical.get()).isLessThanOrEqualTo(2);
            assertThat(repository.status().inFlight()).isZero();

            // 确认真实满槽时 allowWait=false 的写操作仍保持快速失败，不被交接重试变成排队等待。
            blockOnConnect.set(true);
            var hold1 = callers.submit(() -> repository.renewPersistent(digest));
            var hold2 = callers.submit(() -> { repository.requirePersistent(digest, A); return null; });
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            long began = System.nanoTime();
            assertThatThrownBy(() -> repository.revokePersistent(digest))
                    .isInstanceOf(PreviewIdentityRepository.Failure.class)
                    .extracting(e -> ((PreviewIdentityRepository.Failure) e).code())
                    .isEqualTo(PreviewIdentityRepository.Code.IDENTITY_UNAVAILABLE);
            assertThat(Duration.ofNanos(System.nanoTime() - began)).isLessThan(Duration.ofMillis(425));
            release.countDown();
            assertThat(hold1.get(2250, TimeUnit.MILLISECONDS)).isPresent();
            assertThat(hold2.get(2250, TimeUnit.MILLISECONDS)).isNull();
        } finally {
            release.countDown();
            repository.close(Duration.ofSeconds(2));
            callers.shutdownNow();
            assertThat(callers.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
        }
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (repository.status().liveThreads() != 0 && System.nanoTime() < until) Thread.sleep(1);
        assertThat(repository.status().liveThreads()).isZero();
        assertThat(repository.status().inFlight()).isZero();
        assertThat(physical).hasValue(0);
    }

    @Test void persistentCheckAndSlideWaitBoundedlyAndFailWhenQueueFull() throws Exception {
        var physical = new AtomicInteger();
        var maxPhysical = new AtomicInteger();
        var blockOnConnect = new AtomicBoolean(true);
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        DataSource stub = handoffStubDataSource(physical, maxPhysical, blockOnConnect, entered, release);
        var callers = Executors.newFixedThreadPool(38);
        var repository = new PreviewIdentityRepository(stub);
        try {
            String digest = "b".repeat(64);
            var hold1 = callers.submit(() -> { repository.requirePersistent(digest, A); return null; });
            var hold2 = callers.submit(() -> repository.slidePersistent(digest, A));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();

            var waiter = callers.submit(() -> { repository.requirePersistent(digest, A); return true; });
            var slideWaiter = callers.submit(() -> repository.slidePersistent(digest, A));
            var renewWaiter = callers.submit(() -> repository.renewPersistent(digest).isPresent());
            assertThatThrownBy(() -> waiter.get(100, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            assertThatThrownBy(() -> slideWaiter.get(100, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            assertThatThrownBy(() -> renewWaiter.get(100, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);

            // 填满剩余 29 个等待名额，验证真实过载时第 33 个等待者（含 renewPersistent）仍快速拒绝。
            var extraWaiters = new ArrayList<Future<Boolean>>(29);
            var extraThreads = ConcurrentHashMap.<Thread>newKeySet();
            var extraReady = new CountDownLatch(29);
            for (int i = 0; i < 29; i++) {
                extraWaiters.add(callers.submit(() -> {
                    extraThreads.add(Thread.currentThread());
                    extraReady.countDown();
                    repository.requirePersistent(digest, A);
                    return true;
                }));
            }
            assertThat(extraReady.await(2, TimeUnit.SECONDS)).isTrue();
            long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(425);
            while (extraThreads.stream().anyMatch(t -> t.getState() != Thread.State.TIMED_WAITING) && System.nanoTime() < until) {
                Thread.sleep(1);
            }
            long began = System.nanoTime();
            assertThatThrownBy(() -> repository.renewPersistent(digest))
                    .isInstanceOf(PreviewIdentityRepository.Failure.class)
                    .extracting(e -> ((PreviewIdentityRepository.Failure) e).code())
                    .isEqualTo(PreviewIdentityRepository.Code.IDENTITY_UNAVAILABLE);
            assertThat(Duration.ofNanos(System.nanoTime() - began)).isLessThan(Duration.ofMillis(425));

            blockOnConnect.set(false);
            release.countDown();
            assertThat(hold1.get(2250, TimeUnit.MILLISECONDS)).isNull();
            assertThat(hold2.get(2250, TimeUnit.MILLISECONDS)).isTrue();
            assertThat(waiter.get(2250, TimeUnit.MILLISECONDS)).isTrue();
            assertThat(slideWaiter.get(2250, TimeUnit.MILLISECONDS)).isTrue();
            assertThat(renewWaiter.get(2250, TimeUnit.MILLISECONDS)).isTrue();
            for (var extra : extraWaiters) {
                assertThat(extra.get(2250, TimeUnit.MILLISECONDS)).isTrue();
            }
            assertThat(maxPhysical.get()).isLessThanOrEqualTo(2);
        } finally {
            release.countDown();
            repository.close(Duration.ofSeconds(2));
            callers.shutdownNow();
            assertThat(callers.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
        }
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (repository.status().liveThreads() != 0 && System.nanoTime() < until) Thread.sleep(1);
        assertThat(repository.status().liveThreads()).isZero();
        assertThat(repository.status().inFlight()).isZero();
        assertThat(physical).hasValue(0);
    }

    private static DataSource handoffStubDataSource(
            AtomicInteger physical,
            AtomicInteger maxPhysical,
            AtomicBoolean blockOnConnect,
            CountDownLatch entered,
            CountDownLatch release) {
        return (DataSource) java.lang.reflect.Proxy.newProxyInstance(
                DataSource.class.getClassLoader(),
                new Class<?>[] { DataSource.class },
                (dsProxy, dsMethod, dsArgs) -> {
                    if ("getConnection".equals(dsMethod.getName())) {
                        maxPhysical.accumulateAndGet(physical.incrementAndGet(), Math::max);
                        if (blockOnConnect.get()) {
                            entered.countDown();
                            while (release.getCount() != 0) {
                                try { release.await(); } catch (InterruptedException ignored) { }
                            }
                        }
                        return java.lang.reflect.Proxy.newProxyInstance(
                                Connection.class.getClassLoader(),
                                new Class<?>[] { Connection.class },
                                (cProxy, cMethod, cArgs) -> switch (cMethod.getName()) {
                                    case "prepareStatement" -> java.lang.reflect.Proxy.newProxyInstance(
                                            PreparedStatement.class.getClassLoader(),
                                            new Class<?>[] { PreparedStatement.class },
                                            (pProxy, pMethod, pArgs) -> switch (pMethod.getName()) {
                                                case "executeQuery" -> java.lang.reflect.Proxy.newProxyInstance(
                                                        ResultSet.class.getClassLoader(),
                                                        new Class<?>[] { ResultSet.class },
                                                        (rProxy, rMethod, rArgs) -> switch (rMethod.getName()) {
                                                            case "next" -> true;
                                                            case "getObject" -> A.userId();
                                                            case "getLong" -> A.authRevision();
                                                            case "equals" -> rProxy == rArgs[0];
                                                            case "hashCode" -> System.identityHashCode(rProxy);
                                                            case "toString" -> "StubResultSet";
                                                            default -> null;
                                                        });
                                                case "executeUpdate" -> 1;
                                                case "equals" -> pProxy == pArgs[0];
                                                case "hashCode" -> System.identityHashCode(pProxy);
                                                case "toString" -> "StubPreparedStatement";
                                                default -> null;
                                            });
                                    case "close" -> { physical.decrementAndGet(); yield null; }
                                    case "getAutoCommit" -> true;
                                    case "isClosed", "isWrapperFor" -> false;
                                    case "equals" -> cProxy == cArgs[0];
                                    case "hashCode" -> System.identityHashCode(cProxy);
                                    case "toString" -> "StubConnection";
                                    default -> null;
                                });
                    }
                    return switch (dsMethod.getName()) {
                        case "equals" -> dsProxy == dsArgs[0];
                        case "hashCode" -> System.identityHashCode(dsProxy);
                        case "toString" -> "StubDataSource";
                        case "isWrapperFor" -> false;
                        default -> null;
                    };
                });
    }

    private void closeWithBlockedIo(boolean blockClose) throws Exception {
        try(var f=new Fixture(blockClose)) {
            var first=f.call(A);var second=f.call(A);f.entered();var waiting=f.call(B);
            assertThatThrownBy(()->waiting.get(100,TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            long began=System.nanoTime();f.repository.close(Duration.ZERO);
            assertThat(waiting.get(425,TimeUnit.MILLISECONDS)).isEqualTo(PreviewIdentityRepository.Code.IDENTITY_UNAVAILABLE);
            assertThat(Duration.ofNanos(System.nanoTime()-began)).isLessThan(Duration.ofMillis(425));
            assertThat(first.get(2250,TimeUnit.MILLISECONDS)).isEqualTo(PreviewIdentityRepository.Code.IDENTITY_UNAVAILABLE);
            assertThat(second.get(2250,TimeUnit.MILLISECONDS)).isEqualTo(PreviewIdentityRepository.Code.IDENTITY_UNAVAILABLE);
            assertThat(f.repository.status().inFlight()).isEqualTo(2);assertThat(f.physical).hasValue(2);assertThat(f.opened).hasValue(2);
            assertThat(f.check(A)).isEqualTo(PreviewIdentityRepository.Code.IDENTITY_UNAVAILABLE);
            f.release.countDown();
        }
    }

    private record Row(String role,long revision,boolean enabled) { }
    private static final class Fixture implements AutoCloseable {
        final CountDownLatch held=new CountDownLatch(2),release=new CountDownLatch(1);
        final AtomicInteger opened=new AtomicInteger(),queries=new AtomicInteger(),physical=new AtomicInteger(),maximumPhysical=new AtomicInteger();
        final Map<UUID,Row> rows=new ConcurrentHashMap<>();
        final ExecutorService callers=Executors.newFixedThreadPool(34);
        final PreviewIdentityRepository repository;
        Fixture(boolean blockClose)throws Exception {
            rows.put(A.userId(),new Row("USER",0,true));rows.put(B.userId(),new Row("USER",0,true));
            var source=mock(DataSource.class);
            // Mockito装配不属于数据库行为，预先准备有限连接，避免装配耗时占用生产2秒预算。
            var connections=new ArrayList<Connection>();
            for(int i=1;i<=36;i++) {
                final int number=i;
                var connection=mock(Connection.class);var statement=mock(PreparedStatement.class);var id=new AtomicReference<UUID>();
                var result=mock(ResultSet.class);var snapshot=new AtomicReference<Row>();
                when(result.next()).thenAnswer(x->snapshot.get()!=null);
                when(result.getString(1)).thenAnswer(x->snapshot.get().role());
                when(result.getLong(2)).thenAnswer(x->snapshot.get().revision());
                when(result.getBoolean(3)).thenAnswer(x->snapshot.get().enabled());
                when(connection.prepareStatement(anyString())).thenReturn(statement);
                doAnswer(x->{id.set(x.getArgument(1));return null;}).when(statement).setObject(eq(1),any());
                when(statement.executeQuery()).thenAnswer(x->{
                    queries.incrementAndGet();snapshot.set(rows.get(id.get()));
                    if(number<=2&&!blockClose){held.countDown();uncooperativeWait();}
                    return result;
                });
                doAnswer(x->{if(number<=2&&blockClose){held.countDown();uncooperativeWait();}physical.decrementAndGet();return null;}).when(connection).close();
                connections.add(connection);
            }
            when(source.getConnection()).thenAnswer(inv->{
                int number=opened.incrementAndGet();maximumPhysical.accumulateAndGet(physical.incrementAndGet(),Math::max);
                return connections.get(number-1);
            });repository=new PreviewIdentityRepository(source);
        }
        void uncooperativeWait(){while(release.getCount()!=0){try{release.await();}catch(InterruptedException ignored){}}}
        void entered()throws Exception {assertThat(held.await(2,TimeUnit.SECONDS)).isTrue();}
        PreviewIdentityRepository.Code check(TrustedActor actor){try{repository.requireCurrent(actor);return null;}catch(PreviewIdentityRepository.Failure e){return e.code();}}
        Future<PreviewIdentityRepository.Code> call(TrustedActor actor){return callers.submit(()->check(actor));}
        @Override public void close()throws Exception {
            release.countDown();repository.close(Duration.ofSeconds(2));callers.shutdownNow();assertThat(callers.awaitTermination(2,TimeUnit.SECONDS)).isTrue();
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
            while(repository.status().liveThreads()!=0&&System.nanoTime()<until)Thread.sleep(1);
            assertThat(repository.status().liveThreads()).isZero();assertThat(repository.status().inFlight()).isZero();assertThat(physical).hasValue(0);
        }
    }
}
