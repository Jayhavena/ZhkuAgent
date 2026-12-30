package com.zhku.knowledge.security;

import java.nio.CharBuffer;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

/** 身份只读边界；许可快照不代替Run/Session各自事务内的当前许可。 */
public final class PreviewIdentityRepository implements AutoCloseable {
    public enum Code { AUTH_REVOKED, ROLE_DENIED, IDENTITY_UNAVAILABLE, INVALID_INPUT, LOGIN_EXISTS, BAD_PASSWORD }
    public static final class Failure extends RuntimeException {
        private final Code code;
        public Failure(Code code) {
            // 只携带固定分类，不携SQL/驱动cause、用户名、密码或hash。
            super(code.name(), null, false, false);
            this.code = code;
        }
        public Code code() { return code; }
    }
    public record Status(boolean closed, int inFlight, int liveThreads) { }

    public static final int DEFAULT_MIN_PASSWORD_LENGTH = 16;
    public static final int MIN_ALLOWED_PASSWORD_LENGTH = 8;
    public static final int MAX_PASSWORD_LENGTH = 64;

    private static final long OPERATION_NANOS = TimeUnit.SECONDS.toNanos(2);
    private final DataSource source;
    private final int minPasswordLength;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();
    private final String dummyHash;
    private final Semaphore slots = new Semaphore(2);
    private final Object admission = new Object();
    private int waiting;
    private static final int MAX_WAITING = 32;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Set<Thread> live = ConcurrentHashMap.newKeySet();
    private final ThreadPoolExecutor workers;

    public PreviewIdentityRepository(DataSource source) {
        this(source, DEFAULT_MIN_PASSWORD_LENGTH);
    }

    public PreviewIdentityRepository(DataSource source, int minPasswordLength) {
        if (minPasswordLength < MIN_ALLOWED_PASSWORD_LENGTH || minPasswordLength > MAX_PASSWORD_LENGTH) {
            throw new IllegalArgumentException(
                    "密码最小长度必须位于 " + MIN_ALLOWED_PASSWORD_LENGTH + ".." + MAX_PASSWORD_LENGTH);
        }
        this.source = bounded(Objects.requireNonNull(source));
        this.minPasswordLength = minPasswordLength;
        char[] dummy = UUID.randomUUID().toString().replace("-", "").toCharArray();
        try { dummyHash = encoder.encode(CharBuffer.wrap(dummy)); }
        finally { Arrays.fill(dummy, '\0'); }
        workers = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS, new SynchronousQueue<>(), task -> {
            // 保留Thread引用直到isAlive真实为false，不能在run的finally提前宣称物理退出。
            live.removeIf(thread -> thread.getState() == Thread.State.TERMINATED);
            Thread thread = new Thread(task, "zhku-preview-identity");
            live.add(thread);
            return thread;
        }, new ThreadPoolExecutor.AbortPolicy());
    }

    public int minPasswordLength() {
        return minPasswordLength;
    }

    public Optional<PreviewPrincipal> authenticate(String loginName, char[] password) {
        char[] copy = null;
        boolean handedOff = false;
        try {
            if (loginName == null || !loginName.matches("[a-z][a-z0-9-]{2,31}") || !validPassword(password))
                return Optional.empty();
            copy = password.clone();
            final char[] transientPassword = copy;
            Work<Optional<PreviewPrincipal>> work = new Work<>(() -> Arrays.fill(transientPassword, '\0'));
            handedOff = true;
            return execute(work, (connection, budget) -> {
                // SHARE与账号变更序列化；身份事务不反向获取Run宿主owner锁。
                connection.setAutoCommit(false);
                try {
                    TrustedActor actor = null;
                    boolean enabled = false;
                    String hash = dummyHash;
                    budget.check();
                    try (var statement = connection.prepareStatement(
                            "SELECT user_id,role,auth_revision,enabled,password_hash FROM preview_identity WHERE login_name=? FOR SHARE")) {
                        statement.setQueryTimeout(1);
                        statement.setString(1, loginName);
                        try (var row = statement.executeQuery()) {
                            if (row.next()) {
                                actor = new TrustedActor(row.getObject(1, UUID.class),
                                        TrustedActor.Role.valueOf(row.getString(2)), row.getLong(3));
                                enabled = row.getBoolean(4);
                                hash = row.getString(5);
                            }
                        }
                    }
                    boolean matched = encoder.matches(CharBuffer.wrap(transientPassword), hash);
                    budget.check();
                    connection.commit();
                    return actor != null && enabled && matched ? Optional.of(new PreviewPrincipal(actor)) : Optional.empty();
                } catch (Exception failure) {
                    try { connection.rollback(); } catch (SQLException ignored) { }
                    throw failure;
                }
            });
        } finally {
            if (password != null) Arrays.fill(password, '\0');
            if (!handedOff && copy != null) Arrays.fill(copy, '\0');
        }
    }

    public record Account(UUID userId, String loginName, String username, String accountStatus, java.time.Instant createdAt) { }

    /** 注册只产生USER；数据库唯一约束而非先查后插负责并发去重。 */
    public Account register(String login, char[] password) {
        if (login == null || !login.matches("[a-z][a-z0-9-]{2,31}") || !validPassword(password))
            throw new Failure(Code.INVALID_INPUT);
        char[] secret = password.clone();
        Arrays.fill(password, '\0');
        return execute(new Work<>(() -> Arrays.fill(secret, '\0')), (connection, budget) -> {
            String hash = encoder.encode(CharBuffer.wrap(secret));
            budget.check();
            UUID id = UUID.randomUUID();
            try (var statement = connection.prepareStatement("INSERT INTO preview_identity(user_id,login_name,password_hash,role) VALUES (?,?,?,'USER')")) {
                statement.setQueryTimeout(1); statement.setObject(1,id); statement.setString(2,login); statement.setString(3,hash);
                try { statement.executeUpdate(); }
                catch (SQLException ex) { if ("23505".equals(ex.getSQLState())) throw new Failure(Code.LOGIN_EXISTS); throw ex; }
            }
            return new Account(id,login,login,"ACTIVE",null);
        });
    }

    public Account account(TrustedActor actor) {
        return execute(new Work<>(() -> {}), (connection,budget) -> {
            try (var statement=connection.prepareStatement("SELECT login_name,created_at FROM preview_identity WHERE user_id=? AND role=? AND enabled AND auth_revision=?")) {
                statement.setQueryTimeout(1); statement.setObject(1,actor.userId()); statement.setString(2,actor.role().name()); statement.setLong(3,actor.authRevision());
                try (var row=statement.executeQuery()) { if (!row.next()) throw new Failure(Code.AUTH_REVOKED); String name=row.getString(1); return new Account(actor.userId(),name,name,"ACTIVE",row.getTimestamp(2).toInstant()); }
            }
        // 只读主键核验与requireCurrent共享有界等待预算，避免正常并发读在SQL执行前被503拒绝。
        }, true);
    }

    public StudentMemory memory(TrustedActor actor) {
        return execute(new Work<>(() -> {}), (connection, budget) -> readMemory(connection, actor), true);
    }

    private StudentMemory readMemory(Connection connection, TrustedActor actor) throws SQLException {
        try (var st = connection.prepareStatement("""
                SELECT m.cohort, m.education_level, coalesce(m.detail,'BRIEF')
                FROM preview_identity i LEFT JOIN student_memory m ON i.user_id=m.user_id
                WHERE i.user_id=? AND i.enabled AND i.role='USER' AND i.auth_revision=?
                """)) {
            st.setQueryTimeout(1);
            st.setObject(1, actor.userId());
            st.setLong(2, actor.authRevision());
            try (var row = st.executeQuery()) {
                if (!row.next()) throw new Failure(Code.AUTH_REVOKED);
                return new StudentMemory(row.getString(1), row.getString(2), row.getString(3));
            }
        }
    }

    public void updateMemory(TrustedActor actor, Optional<StudentMemory> replacement) {
        updateMemory(actor, replacement, Optional.empty());
    }

    public boolean updateMemory(TrustedActor actor, Optional<StudentMemory> replacement,
                                Optional<StudentMemory> expected) {
        return execute(new Work<Boolean>(() -> {}), (connection, budget) -> {
            connection.setAutoCommit(false);
            try {
                // 与改密、撤销登录串行化，避免旧页面的迟到写入。
                try (var check = connection.prepareStatement("""
                        SELECT 1 FROM preview_identity
                        WHERE user_id=? AND enabled AND role='USER' AND auth_revision=? FOR UPDATE
                        """)) {
                    check.setQueryTimeout(1);
                    check.setObject(1, actor.userId());
                    check.setLong(2, actor.authRevision());
                    try (var row = check.executeQuery()) {
                        if (!row.next()) throw new Failure(Code.AUTH_REVOKED);
                    }
                }
                // 身份行锁也串行化无记忆记录时的写入。锁到手后再取快照，避免等待期间读到旧值。
                if (expected.isPresent() && !expected.get().equals(readMemory(connection, actor))) {
                    connection.rollback();
                    return false;
                }
                String sql = replacement.isEmpty() ? "DELETE FROM student_memory WHERE user_id=?" : """
                        INSERT INTO student_memory(user_id,cohort,education_level,detail) VALUES (?,?,?,?)
                        ON CONFLICT(user_id) DO UPDATE SET cohort=excluded.cohort,
                            education_level=excluded.education_level, detail=excluded.detail, updated_at=clock_timestamp()
                        """;
                try (var st = connection.prepareStatement(sql)) {
                    st.setQueryTimeout(1);
                    st.setObject(1, actor.userId());
                    if (replacement.isPresent()) {
                        var memory = replacement.get();
                        st.setString(2, memory.cohort());
                        st.setString(3, memory.educationLevel());
                        st.setString(4, memory.detail());
                    }
                    st.executeUpdate();
                }
                budget.check();
                connection.commit();
                return true;
            } catch (Exception ex) {
                connection.rollback();
                throw ex;
            }
        });
    }

    public void changePassword(TrustedActor actor, char[] oldPassword, char[] newPassword) {
        if (!validPassword(oldPassword) || !validPassword(newPassword)) throw new Failure(Code.INVALID_INPUT);
        char[] oldCopy=oldPassword.clone(), newCopy=newPassword.clone();
        Arrays.fill(oldPassword,'\0'); Arrays.fill(newPassword,'\0');
        execute(new Work<Void>(() -> { Arrays.fill(oldCopy,'\0'); Arrays.fill(newCopy,'\0'); }), (connection,budget) -> {
            connection.setAutoCommit(false);
            try {
                String hash;
                try (var statement=connection.prepareStatement("SELECT password_hash FROM preview_identity WHERE user_id=? AND role='USER' AND enabled AND auth_revision=? FOR UPDATE")) {
                    statement.setQueryTimeout(1); statement.setObject(1,actor.userId()); statement.setLong(2,actor.authRevision());
                    try (var row=statement.executeQuery()) { if (!row.next()) throw new Failure(Code.AUTH_REVOKED); hash=row.getString(1); }
                }
                if (!encoder.matches(CharBuffer.wrap(oldCopy),hash)) throw new Failure(Code.BAD_PASSWORD);
                String replacement=encoder.encode(CharBuffer.wrap(newCopy)); budget.check();
                try (var statement=connection.prepareStatement("UPDATE preview_identity SET password_hash=?,auth_revision=auth_revision+1 WHERE user_id=?")) {
                    statement.setQueryTimeout(1); statement.setString(1,replacement); statement.setObject(2,actor.userId()); statement.executeUpdate();
                }
                try (var statement=connection.prepareStatement("DELETE FROM preview_persistent_login WHERE user_id=?")) {
                    statement.setQueryTimeout(1); statement.setObject(1,actor.userId()); statement.executeUpdate();
                }
                budget.check(); connection.commit(); return null;
            } catch (Exception ex) { try { connection.rollback(); } catch (SQLException ignored) {} throw ex; }
        });
    }

    public void createPersistent(TrustedActor actor, String digest) {
        execute(new Work<Void>(() -> {}), (connection,budget) -> {
            try (var statement=connection.prepareStatement("INSERT INTO preview_persistent_login(token_hash,user_id,auth_revision,expires_at) SELECT ?,user_id,auth_revision,clock_timestamp()+interval '30 days' FROM preview_identity WHERE user_id=? AND role='USER' AND enabled AND auth_revision=?")) {
                statement.setQueryTimeout(1); statement.setString(1,digest); statement.setObject(2,actor.userId()); statement.setLong(3,actor.authRevision());
                if (statement.executeUpdate()!=1) throw new Failure(Code.AUTH_REVOKED);
            }
            return null;
        });
    }

    /** 相同Cookie的并发窗口共享凭据；原子续期避免轮换响应乱序使合法窗口失效。 */
    public Optional<PreviewPrincipal> renewPersistent(String digest) {
        return execute(new Work<>(() -> {}), (connection,budget) -> {
            try (var statement=connection.prepareStatement("UPDATE preview_persistent_login p SET expires_at=clock_timestamp()+interval '30 days' FROM preview_identity i WHERE p.token_hash=? AND p.expires_at>clock_timestamp() AND i.user_id=p.user_id AND i.role='USER' AND i.enabled AND i.auth_revision=p.auth_revision RETURNING p.user_id,p.auth_revision")) {
                statement.setQueryTimeout(1); statement.setString(1,digest);
                try (var row=statement.executeQuery()) {
                    if (!row.next()) return Optional.empty();
                    return Optional.of(new PreviewPrincipal(new TrustedActor(row.getObject(1,UUID.class),TrustedActor.Role.USER,row.getLong(2))));
                }
            }
        // 与requireCurrent/requirePersistent共享2秒预算与32等待上限，避免仅携remember Cookie的并发恢复被立即拒绝为503。
        }, true);
    }

    /** 按数据库时间原子节流；条件更新不会重建已撤销的凭据，也不会把旧请求的期限写短。 */
    public boolean slidePersistent(String digest, TrustedActor actor) {
        if (actor.role()!=TrustedActor.Role.USER) return false;
        return execute(new Work<>(() -> {}), (connection,budget) -> {
            try (var statement=connection.prepareStatement("UPDATE preview_persistent_login p SET expires_at=clock_timestamp()+interval '30 days' FROM preview_identity i WHERE p.token_hash=? AND p.user_id=? AND p.auth_revision=? AND p.expires_at>clock_timestamp() AND p.expires_at<=clock_timestamp()+interval '29 days' AND i.user_id=p.user_id AND i.role='USER' AND i.enabled AND i.auth_revision=p.auth_revision")) {
                statement.setQueryTimeout(1); statement.setString(1,digest); statement.setObject(2,actor.userId()); statement.setLong(3,actor.authRevision());
                return statement.executeUpdate()==1;
            }
        // 与requireCurrent共享2秒总预算与32等待上限，避免正常并发下在SQL执行前被立即拒绝为503。
        }, true);
    }

    /** 持久登录建立的会话每次重新检查凭据，防止并发恢复在注销后继续授权。 */
    public void requirePersistent(String digest, TrustedActor actor) {
        execute(new Work<Void>(() -> {}), (connection,budget) -> {
            try (var statement=connection.prepareStatement("SELECT 1 FROM preview_persistent_login WHERE token_hash=? AND user_id=? AND auth_revision=? AND expires_at>clock_timestamp()")) {
                statement.setQueryTimeout(1); statement.setString(1,digest); statement.setObject(2,actor.userId()); statement.setLong(3,actor.authRevision());
                try (var row=statement.executeQuery()) { if (!row.next()) throw new Failure(Code.AUTH_REVOKED); }
            }
            return null;
        // 每次仍执行fresh SQL复核；仅在2物理并发短暂占满时有界等待，真实过载或超时仍抛IDENTITY_UNAVAILABLE。
        }, true);
    }

    public void revokePersistent(String digest) {
        execute(new Work<Void>(() -> {}), (connection,budget) -> {
            try (var statement=connection.prepareStatement("DELETE FROM preview_persistent_login WHERE token_hash=?")) {
                statement.setQueryTimeout(1); statement.setString(1,digest); statement.executeUpdate();
            }
            return null;
        });
    }

    public void requireCurrent(TrustedActor actor) {
        Objects.requireNonNull(actor);
        execute(new Work<Void>(() -> { }), (connection, budget) -> {
            budget.check();
            // 不在主体中缓存账号许可，停用再启用也不能复活旧Cookie。
            try (var statement = connection.prepareStatement(
                    "SELECT role,auth_revision,enabled FROM preview_identity WHERE user_id=?")) {
                statement.setQueryTimeout(1);
                statement.setObject(1, actor.userId());
                try (var row = statement.executeQuery()) {
                    if (!row.next() || !row.getBoolean(3) || row.getLong(2) != actor.authRevision()
                            || !actor.role().name().equals(row.getString(1)))
                        throw new Failure(Code.AUTH_REVOKED);
                }
            }
            return null;
        }, true);
    }

    private <T> T execute(Work<T> work, Job<T> job) {
        return execute(work, job, false);
    }

    private void acquire(Work<?> work, boolean allowWait) {
        synchronized (admission) {
            work.check();
            if (closed.get()) throw new Failure(Code.IDENTITY_UNAVAILABLE);
            if (slots.tryAcquire()) return;
            if (!allowWait || waiting >= MAX_WAITING) throw new Failure(Code.IDENTITY_UNAVAILABLE);
            waiting++;
            try {
                while (true) {
                    work.check();
                    if (closed.get()) throw new Failure(Code.IDENTITY_UNAVAILABLE);
                    if (slots.tryAcquire()) return;
                    // 等待包含在原2秒预算；只登记调用者，绝不保存/共享已经完成的许可。
                    TimeUnit.NANOSECONDS.timedWait(admission,
                            Math.max(1, Math.min(TimeUnit.MILLISECONDS.toNanos(10), work.deadline - System.nanoTime())));
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new Failure(Code.IDENTITY_UNAVAILABLE);
            } finally { waiting--; }
        }
    }

    private void releaseSlot() {
        synchronized (admission) { slots.release(); admission.notifyAll(); }
    }

    private <T> T execute(Work<T> work, Job<T> job, boolean allowWait) {
        try { acquire(work, allowWait); }
        catch (Failure failure) {
            work.clearSecret.run();
            throw failure;
        }
        Runnable task = () -> {
                T result = null;
                Failure failure = null;
                Thread.interrupted();
                synchronized (work) { work.runner = Thread.currentThread(); }
                try {
                    work.check();
                    try (var connection = source.getConnection()) {
                        work.check();
                        result = job.run(connection, work);
                        work.check();
                    }
                } catch (Failure expected) { failure = expected; }
                catch (Exception unavailable) { failure = new Failure(Code.IDENTITY_UNAVAILABLE); }
                finally {
                    work.clearSecret.run();
                    synchronized (work) { work.runner = null; }
                    // 只有I/O和close实际返回才归还名额；取消/超时不增加新线程或放空槽位。
                    Thread.interrupted();
                    releaseSlot();
                }
                if (failure == null) work.result.complete(result);
                else work.result.completeExceptionally(failure);
            };
        boolean delivered = false;
        try {
            int handoffAttempts = 0;
            while (!delivered) {
                work.check();
                if (closed.get() || workers.isShutdown()) throw new Failure(Code.IDENTITY_UNAVAILABLE);
                try { workers.execute(task); delivered = true; }
                catch (RejectedExecutionException rejected) {
                    if (closed.get() || workers.isShutdown()) throw new Failure(Code.IDENTITY_UNAVAILABLE);
                    // SynchronousQueue交接窗口：调用方已通过acquire拿到名额，但前一个worker在releaseSlot后
                    // 可能尚未返回take；无论allowWait真假，只重交尚未接受的Runnable，不重做SQL，不增加队列/线程，
                    // 且严格受原work.deadline约束。
                    long remainingNanos = work.deadline - System.nanoTime();
                    if (remainingNanos <= 0) throw new Failure(Code.IDENTITY_UNAVAILABLE);
                    if (++handoffAttempts <= 4) {
                        Thread.yield();
                    } else {
                        TimeUnit.NANOSECONDS.sleep(Math.min(TimeUnit.MILLISECONDS.toNanos(1), remainingNanos));
                    }
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new Failure(Code.IDENTITY_UNAVAILABLE);
        } finally {
            if (!delivered) { releaseSlot(); work.clearSecret.run(); }
        }
        try {
            return work.result.get(Math.max(1, work.deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            work.cancel();
            Thread.currentThread().interrupt();
            throw new Failure(Code.IDENTITY_UNAVAILABLE);
        } catch (TimeoutException timeout) {
            work.cancel();
            throw new Failure(Code.IDENTITY_UNAVAILABLE);
        } catch (ExecutionException error) {
            if (error.getCause() instanceof Failure failure) throw failure;
            throw new Failure(Code.IDENTITY_UNAVAILABLE);
        }
    }

    private boolean validPassword(char[] password) {
        if (password == null || password.length < minPasswordLength || password.length > MAX_PASSWORD_LENGTH) return false;
        for (char value : password) if (value < 32 || value > 126) return false;
        return true;
    }

    private static DataSource bounded(DataSource original) {
        if (!(original instanceof DriverManagerDataSource driver)) return original;
        var copy = new DriverManagerDataSource(driver.getUrl(), driver.getUsername(), driver.getPassword());
        var settings = new Properties();
        if (driver.getConnectionProperties() != null) settings.putAll(driver.getConnectionProperties());
        settings.setProperty("connectTimeout", "1");
        settings.setProperty("socketTimeout", "2");
        settings.setProperty("cancelSignalTimeout", "1");
        copy.setConnectionProperties(settings);
        return copy;
    }

    public Status status() {
        return new Status(closed.get(), 2 - slots.availablePermits(), (int) live.stream().filter(Thread::isAlive).count());
    }

    public void close(Duration budget) {
        Objects.requireNonNull(budget);
        if (budget.isNegative() || budget.compareTo(Duration.ofSeconds(2)) > 0)
            throw new IllegalArgumentException("身份资源关闭预算须在0至2秒内");
        synchronized (admission) { closed.set(true); admission.notifyAll(); }
        workers.shutdownNow();
        try { workers.awaitTermination(budget.toNanos(), TimeUnit.NANOSECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }

    @Override public void close() { close(Duration.ofSeconds(2)); }

    @FunctionalInterface private interface Job<T> {
        T run(Connection connection, Work<T> budget) throws Exception;
    }
    private static final class Work<T> {
        final long deadline = System.nanoTime() + OPERATION_NANOS;
        final CompletableFuture<T> result = new CompletableFuture<>();
        final Runnable clearSecret;
        volatile boolean cancelled;
        Thread runner;
        Work(Runnable clearSecret) { this.clearSecret = clearSecret; }
        void check() {
            if (cancelled || Thread.currentThread().isInterrupted() || System.nanoTime() >= deadline)
                throw new Failure(Code.IDENTITY_UNAVAILABLE);
        }
        synchronized void cancel() {
            cancelled = true;
            // runner清空与中断在同一锁内，避免迟到超时中断线程随后承接的其他请求。
            if (runner != null) runner.interrupt();
        }
    }
}
