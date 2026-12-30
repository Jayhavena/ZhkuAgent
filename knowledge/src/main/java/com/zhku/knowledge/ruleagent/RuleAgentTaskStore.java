package com.zhku.knowledge.ruleagent;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhku.agent.agent.runtime.AgentRunContext;
import com.zhku.agent.agent.runtime.AgentRunObservationDispatcher;
import com.zhku.agent.agent.runtime.AgentRunState;
import com.zhku.agent.agent.runtime.AgentRunTask;
import com.zhku.agent.agent.runtime.AgentStopReason;
import com.zhku.agent.agent.runtime.contract.AgentRunEvent;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.AuditEvent;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.ClaimedExecution;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.DbTaskStatus;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.ReapAction;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.ReapedTask;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.ReliabilityConfig;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.TaskRecord;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import static com.zhku.knowledge.ruleagent.RuleAgentContract.*;

/**
 * 异步查证任务调度协调器：强制"短事务 A（CAS 抢占）→ 无事务异步执行 → 短事务 B（CAS 写回与审计）"三段式边界。
 *
 * <p>为什么将状态迁移从纯内存锁替换为状态仓储 CAS：
 * <ul>
 *   <li>外调模型/检索必须在数据库连接事务之外执行，避免长耗时 I/O 占死 DB 连接池；</li>
 *   <li>乐观锁 {@code version} + {@code runId} 双重栅栏确保僵尸租约回收后旧线程迟到结果被安全丢弃；</li>
 *   <li>保留 {@code observer}/{@code dispatcher} 与内存 {@code RuntimeSlot}，兼容全部既有观测与取消契约。</li>
 * </ul>
 */
public final class RuleAgentTaskStore implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(RuleAgentTaskStore.class);
    private static final ObjectMapper CANONICAL_JSON = new ObjectMapper();

    /** 可自动关闭的执行许可句柄，用于“先锁定本地并发执行槽再查询数据库”的反压保护。 */
    public interface ExecutionPermit extends AutoCloseable {
        @Override
        void close();
    }

    /** 只有显式支持预留执行许可的执行器才能参与后台孤儿补捞与背压重派，防止未受控自定义执行器绕过反压。 */
    public interface PermitAwareExecutor extends Executor {
        List<? extends ExecutionPermit> tryReserveExecutionPermits(int maxCount);

        void executeReserved(ExecutionPermit permit, Runnable command);
    }

    public enum Code {
        NOT_AVAILABLE, CONFLICT, EXPIRED, CAPACITY,
        DAILY_QUOTA_EXCEEDED, RATE_LIMITED,
        NEEDS_CONFIRMATION, NEW_TASK_REQUIRED, CLOSED
    }

    public static final class Failure extends RuntimeException {
        public final Code code;

        public Failure(Code code) {
            super(code.name(), null, false, false);
            this.code = code;
        }
    }

    public record Limits(int maxTasks, int maxTasksPerActor, int maxRequestKeys) {
        public Limits {
            if (maxTasks < 1 || maxTasks > 2048 || maxTasksPerActor < 1 || maxTasksPerActor > maxTasks
                    || maxRequestKeys < 1 || maxRequestKeys > 8192) {
                throw new IllegalArgumentException("任务容量无效");
            }
        }
    }

    public static final Limits DEFAULT_LIMITS = new Limits(128, 8, 512);

    /** 每任务只留最近4次已接受运行，防止澄清链和异常重试造成无界内存增长。 */
    static final int MAX_TRACES_PER_TASK = 4;

    public record Accepted(UUID taskId, UUID turnId, UUID runId, long version, boolean duplicate) { }

    public record Turn(UUID turnId, UUID runId, String message, Map<String, String> conditions,
                       TaskStatus status, int attempts) {
        public Turn {
            conditions = Map.copyOf(conditions);
        }
    }

    public interface Work {
        RuleAgentRunner.Outcome run(AgentRunContext context, RuleAgentRunner.Input input);
        boolean revalidate(ResultEnvelope previous);
    }

    public interface Factory {
        Work open(Owner owner, UUID task);
    }

    private static final class RuntimeSlot {
        final Owner owner;
        final String question;
        final List<RuleAgentRunner.Question> questions;
        final List<RuleAgentQuestionConditions.Declared> firstQuestionDeclarations;
        final List<Turn> history = new ArrayList<>();
        volatile List<RuleAgentRunTrace> traces = List.of();
        volatile Work work;
        volatile AgentRunContext activeContext;
        private long activeDbVersion = -1L;

        RuntimeSlot(Owner owner, String question, List<RuleAgentRunner.Question> questions,
                    List<RuleAgentQuestionConditions.Declared> declarations) {
            this.owner = owner;
            this.question = question;
            this.questions = questions;
            this.firstQuestionDeclarations = declarations;
        }

        synchronized void ensureTurnRecorded(Turn turn, boolean authoritativeMessage) {
            for (int i = history.size() - 1; i >= 0; i--) {
                Turn existing = history.get(i);
                if (existing.runId().equals(turn.runId())) {
                    if (authoritativeMessage && !Objects.equals(existing.message(), turn.message())) {
                        // 补捞先于前台 message() 注册时只能暂填任务首问；前台恢复后补回真实用户回复，同时保留已推进的状态与尝试次数。
                        history.set(i, new Turn(
                                existing.turnId(),
                                existing.runId(),
                                turn.message(),
                                existing.conditions(),
                                existing.status(),
                                existing.attempts()));
                    }
                    return;
                }
            }
            history.add(turn);
        }

        synchronized void activate(AgentRunContext context, long dbVersion) {
            // 无论当前 activeContext 是否已被清空，都严格要求 dbVersion 高于历史高水位（初始 -1L），防止晚到低版本前台注册倒退版本号或重新挂回废弃句柄。
            if (dbVersion <= activeDbVersion) {
                return;
            }
            if (activeContext != null
                    && activeContext.runId().equals(context.runId())
                    && activeContext.isStopRequested()
                    && !context.isStopRequested()) {
                AgentStopReason reason = activeContext.stopReason();
                context.requestStop(reason == AgentStopReason.NONE ? AgentStopReason.USER_REQUEST : reason);
            }
            activeContext = context;
            activeDbVersion = dbVersion;
        }

        /** 与 abandon* 共用槽位锁下发本地停止信号，避免 cancel/reap 读到旧句柄后在派发失败清理之后才触发 STOP_REQUESTED 泄漏观察器登记。 */
        synchronized boolean requestStopIfActive(UUID runId, AgentStopReason reason) {
            AgentRunContext current = activeContext;
            if (current != null && runId.equals(current.runId())) {
                return current.requestStop(reason);
            }
            return false;
        }

        synchronized void requestStopActive(AgentStopReason reason) {
            AgentRunContext current = activeContext;
            if (current != null && !current.state().isTerminal()) {
                try {
                    current.requestStop(reason);
                } catch (IllegalStateException ignored) {
                    // 上下文可能已同时跃迁到终态
                }
            }
        }

        /** 清理尚未启动的工作上下文句柄，并返回在清槽前是否已收到停止请求（若是则必须由调用方排空终态）。 */
        synchronized boolean abandonUnstartedContext(AgentRunContext context) {
            if (activeContext == context) {
                activeContext = null;
            }
            return context.isStopRequested();
        }

        /** 抢占落空出口：若当前仍是活跃句柄或已收到停止请求，则清槽并返回 true 交由调用方终止排空。 */
        synchronized boolean abandonIfActiveOrStopped(AgentRunContext context) {
            boolean wasActive = activeContext == context;
            if (wasActive) {
                activeContext = null;
            }
            return wasActive || context.isStopRequested();
        }

        synchronized void clearIfActive(AgentRunContext context) {
            // 仅清空已退出或未派发的旧句柄引用，保留 activeDbVersion 单调高水位，防止过期版本反向覆盖。
            if (activeContext == context) {
                activeContext = null;
            }
        }

        synchronized void rememberWork(AgentRunContext context, Work opened) {
            // 租约回收后，旧轮次迟到的工厂结果不能覆盖新轮次已选用的 Work。
            if (activeContext == context && work == null) {
                work = opened;
            }
        }

        synchronized void updateLastTurn(UUID runId, TaskStatus status, int attempts) {
            for (int i = history.size() - 1; i >= 0; i--) {
                Turn old = history.get(i);
                if (old.runId().equals(runId)) {
                    history.set(i, new Turn(old.turnId(), old.runId(), old.message(), old.conditions(), status, attempts));
                    return;
                }
            }
        }

        synchronized List<Turn> snapshotHistory() {
            return List.copyOf(history);
        }

        synchronized void appendTrace(RuleAgentRunTrace trace) {
            traces = retainTrace(traces, trace);
        }
    }

    private record Ticket(
            Owner owner,
            UUID taskId,
            UUID turnId,
            UUID runId,
            long dbVersion,
            long snapshotVersion,
            String question,
            List<RuleAgentRunner.Question> questions,
            Map<String, String> conditions,
            String traceId,
            AgentRunContext context,
            RuntimeSlot slot,
            long enqueuedNanos) {
    }

    private record ClaimTiming(long queueWaitMs, long claimMs) {
        static ClaimTiming measure(Ticket ticket, long claimStartedNanos, long claimFinishedNanos) {
            return new ClaimTiming(
                    elapsedMillis(ticket.enqueuedNanos(), claimStartedNanos),
                    elapsedMillis(claimStartedNanos, claimFinishedNanos));
        }

        void writeTo(Map<String, Object> detail, long execMs) {
            detail.put("queue_wait_ms", queueWaitMs);
            detail.put("claim_ms", claimMs);
            detail.put("exec_ms", execMs);
        }
    }

    private static long elapsedMillis(long startNanos, long endNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(endNanos - startNanos));
    }

    private final Executor executor;
    private final Factory factory;
    private final Clock clock;
    private final Limits limits;
    private final Consumer<AgentRunEvent> observer;
    private final AgentRunObservationDispatcher dispatcher;
    private final RuleAgentTaskStateRepository stateRepository;
    private final ReliabilityConfig reliabilityConfig;
    private final Duration runBudget;
    private final RuleAgentQuotaRepository quotaRepository;
    private final RuleAgentTaskQuotaPolicy quotaPolicy;
    private final Map<UUID, RuntimeSlot> runtimes = new ConcurrentHashMap<>();
    private final Object lifecycleLock = new Object();
    private final AtomicInteger jobs = new AtomicInteger();
    private volatile boolean closed;

    public RuleAgentTaskStore(Executor executor, Factory factory, Clock clock, Limits limits) {
        this(executor, factory, clock, limits, new InMemoryRuleAgentTaskStateRepository(), ReliabilityConfig.defaults());
    }

    /**
     * 可选旁路入口：仅在OBS集成获批后，由T08宿主注入隐私安全的消费者。
     * dispatcher由宿主管理；TaskStore只管理RunContext，绝不关闭借用资源（包括processDefault）。
     */
    public RuleAgentTaskStore(
            Executor executor,
            Factory factory,
            Clock clock,
            Limits limits,
            Consumer<AgentRunEvent> observer,
            AgentRunObservationDispatcher dispatcher) {
        this(executor, factory, clock, limits, observer, dispatcher,
                new InMemoryRuleAgentTaskStateRepository(), ReliabilityConfig.defaults());
    }

    public RuleAgentTaskStore(
            Executor executor,
            Factory factory,
            Clock clock,
            Limits limits,
            RuleAgentTaskStateRepository stateRepository,
            ReliabilityConfig reliabilityConfig) {
        this(executor, factory, clock, limits, stateRepository, reliabilityConfig, RuleAgentRunDeadline.DEFAULT);
    }

    public RuleAgentTaskStore(
            Executor executor,
            Factory factory,
            Clock clock,
            Limits limits,
            RuleAgentTaskStateRepository stateRepository,
            ReliabilityConfig reliabilityConfig,
            Duration runBudget) {
        this(executor, factory, clock, limits, null, null, stateRepository, reliabilityConfig, runBudget, null, null);
    }

    public RuleAgentTaskStore(
            Executor executor,
            Factory factory,
            Clock clock,
            Limits limits,
            RuleAgentTaskStateRepository stateRepository,
            ReliabilityConfig reliabilityConfig,
            Duration runBudget,
            RuleAgentQuotaRepository quotaRepository,
            RuleAgentTaskQuotaPolicy quotaPolicy) {
        this(executor, factory, clock, limits, null, null, stateRepository, reliabilityConfig, runBudget,
                quotaRepository, quotaPolicy);
    }

    public RuleAgentTaskStore(
            Executor executor,
            Factory factory,
            Clock clock,
            Limits limits,
            Consumer<AgentRunEvent> observer,
            AgentRunObservationDispatcher dispatcher,
            RuleAgentTaskStateRepository stateRepository,
            ReliabilityConfig reliabilityConfig) {
        this(executor, factory, clock, limits, Objects.requireNonNull(observer), Objects.requireNonNull(dispatcher),
                stateRepository, reliabilityConfig, RuleAgentRunDeadline.DEFAULT, null, null);
    }

    private RuleAgentTaskStore(
            Executor executor, Factory factory, Clock clock, Limits limits,
            Consumer<AgentRunEvent> observer, AgentRunObservationDispatcher dispatcher,
            RuleAgentTaskStateRepository stateRepository, ReliabilityConfig reliabilityConfig, Duration runBudget,
            RuleAgentQuotaRepository quotaRepository, RuleAgentTaskQuotaPolicy quotaPolicy) {
        this.executor = Objects.requireNonNull(executor);
        this.factory = Objects.requireNonNull(factory);
        this.clock = Objects.requireNonNull(clock);
        this.limits = Objects.requireNonNull(limits);
        this.observer = observer;
        this.dispatcher = dispatcher;
        this.stateRepository = Objects.requireNonNull(stateRepository);
        this.reliabilityConfig = Objects.requireNonNull(reliabilityConfig);
        this.runBudget = RuleAgentRunDeadline.validate(runBudget);
        this.quotaRepository = quotaRepository;
        this.quotaPolicy = quotaPolicy;
    }

    // subscribe只建立订阅，不调用消费者；避免在锁或事务内执行用户代码。
    private AgentRunContext newContext(UUID runId, String question) {
        return observer == null
                ? AgentRunContext.create(runId, question)
                : AgentRunContext.create(runId, question, observer, dispatcher);
    }

    public Accepted create(Owner owner, CreateTask request) {
        Objects.requireNonNull(request);
        return create(owner, request, request.clientRequestId().toString(), RuleAgentTraceContext.currentOrGenerate());
    }

    public Accepted create(Owner owner, CreateTask request, String idempotencyKey, String traceId) {
        return create(owner, request, idempotencyKey, traceId, TaskOptions.NONE);
    }

    public Accepted create(Owner owner, CreateTask request, String idempotencyKey, String traceId, TaskOptions options) {
        return create(owner, request, idempotencyKey, traceId, options, RuleAgentTaskStateRepository.SessionBinding.NONE);
    }

    public Accepted create(
            Owner owner,
            CreateTask request,
            String idempotencyKey,
            String traceId,
            TaskOptions options,
            RuleAgentTaskStateRepository.SessionBinding sessionBinding) {
        ensureOpen();
        Objects.requireNonNull(owner);
        Objects.requireNonNull(request);
        Objects.requireNonNull(idempotencyKey);
        RuleAgentTaskStateRepository.SessionBinding resolvedBinding =
                sessionBinding == null ? RuleAgentTaskStateRepository.SessionBinding.NONE : sessionBinding;

        String resolvedTrace = RuleAgentTraceContext.resolveOrGenerate(traceId);
        List<RuleAgentRunner.Question> questions = splitQuestions(request.question());
        List<RuleAgentQuestionConditions.Declared> declarations =
                RuleAgentQuestionConditions.extract(request.question(), questions);
        var declared = new LinkedHashMap<String, String>();
        declarations.forEach(d -> declared.put(d.conditionId(), d.value()));

        Instant now = clock.instant();
        Instant expiresAt = now.plusMillis(DEFAULT_BUDGET.taskTtlMillis());
        Object hashInput;
        if (!resolvedBinding.enabled()) {
            hashInput = TaskOptions.NONE.equals(options)
                    ? List.of(request.question())
                    : List.of(request.question(), options);
        } else {
            // 将目标会话意图（显式 sessionId 或稳定的 AUTO_CREATE）纳入幂等摘要，
            // 保证同键同参数安全恢复，同键切换目标会话直接 409 拒绝。
            hashInput = TaskOptions.NONE.equals(options)
                    ? List.of(request.question(), resolvedBinding.canonicalIntent())
                    : List.of(request.question(), options, resolvedBinding.canonicalIntent());
        }
        String requestSha256 = sha256(canonicalPayload(hashInput));

        // 幂等重放或同键载荷冲突不得重复扣减单用户日配额与滑窗频控；并发冲突未建新任务时在 finally 立即退还。
        boolean knownExistingIdempotency = false;
        if (options.parentTaskId() != null || (quotaRepository != null && quotaPolicy != null)) {
            try {
                stateRepository.lookupIdempotency(owner, RequestAction.CREATE, idempotencyKey, now);
                knownExistingIdempotency = true;
            } catch (Failure missingOrExpired) {
                if (missingOrExpired.code != Code.NOT_AVAILABLE && missingOrExpired.code != Code.EXPIRED) {
                    throw missingOrExpired;
                }
            }
        }

        // 重放仍由 createTask 核对原请求摘要。父任务可能已先过期，不能因此改变已受理请求的结果。
        if (!knownExistingIdempotency && !TaskOptions.NONE.equals(options)) {
            StudentFollowUp previous = StudentFollowUp.EMPTY;
            if (options.parentTaskId() != null) {
                var parent = stateRepository.findTask(owner, options.parentTaskId(), now);
                if (parent.status() != DbTaskStatus.RESOLVED) throw new Failure(Code.CONFLICT);
                previous = StudentFollowUp.from(parent.question(), parent.conditions(), request.question());
            }
            options.freeze(request.question(), declared, previous);
        }
        Map<String, String> initialConditions = Map.copyOf(declared);

        RuleAgentQuotaRepository.TaskSubmissionReservation reservation = null;
        if (quotaRepository != null && quotaPolicy != null && !knownExistingIdempotency) {
            LocalDate quotaDate = now.atZone(quotaPolicy.quotaZone()).toLocalDate();
            var decision = quotaRepository.tryReserveActorTaskSubmission(
                    quotaDate,
                    owner.actorId(),
                    quotaPolicy.actorDailyTaskLimit(),
                    quotaPolicy.actorWindowTaskLimit(),
                    quotaPolicy.actorRateWindow(),
                    now);
            if (!decision.allowed()) {
                throw new Failure(
                        decision.rejectionReason() == RuleAgentQuotaRepository.TaskRejectionReason.DAILY_TASK_QUOTA_EXCEEDED
                                ? Code.DAILY_QUOTA_EXCEEDED
                                : Code.RATE_LIMITED);
            }
            reservation = decision.reservation();
        }

        RuleAgentTaskStateRepository.CreateOutcome outcome;
        boolean createdNewTask = false;
        try {
            outcome = stateRepository.createTask(
                    owner,
                    request.question(),
                    idempotencyKey,
                    requestSha256,
                    initialConditions,
                    expiresAt,
                    reliabilityConfig.maxRetries(),
                    limits,
                    resolvedTrace,
                    now,
                    resolvedBinding);
            createdNewTask = outcome.createdTask() != null;
        } finally {
            if (reservation != null && !createdNewTask) {
                quotaRepository.releaseActorTaskSubmission(reservation, clock.instant());
            }
        }

        if (outcome.createdTask() == null) {
            return outcome.accepted();
        }

        TaskRecord created = outcome.createdTask();
        AgentRunContext context = newContext(created.runId(), created.question());
        RuntimeSlot slot = runtimes.computeIfAbsent(
                created.taskId(),
                id -> new RuntimeSlot(owner, created.question(), questions, declarations));
        slot.activate(context, created.dbVersion());
        slot.ensureTurnRecorded(new Turn(created.turnId(), created.runId(), created.question(),
                initialConditions, TaskStatus.ACTIVE, 0), true);

        Ticket ticket = new Ticket(
                owner,
                created.taskId(),
                created.turnId(),
                created.runId(),
                created.dbVersion(),
                created.snapshotVersion(),
                created.question(),
                questions,
                initialConditions,
                resolvedTrace,
                context,
                slot,
                System.nanoTime());
        schedule(ticket);
        return outcome.accepted();
    }

    public Accepted message(Owner owner, UUID taskId, Message request) {
        Objects.requireNonNull(request);
        return message(owner, taskId, request, request.clientRequestId().toString(),
                RuleAgentTraceContext.currentOrGenerate());
    }

    public Accepted message(Owner owner, UUID taskId, Message request, String idempotencyKey, String traceId) {
        ensureOpen();
        Objects.requireNonNull(owner);
        Objects.requireNonNull(taskId);
        Objects.requireNonNull(request);
        Objects.requireNonNull(idempotencyKey);

        String resolvedTrace = RuleAgentTraceContext.resolveOrGenerate(traceId);
        String requestSha256 = sha256(canonicalPayload(
                List.of(taskId, request.message(), request.continuationToken(), request.expectedVersion())));
        Instant now = clock.instant();

        var prep = stateRepository.prepareClarification(
                owner, taskId, request.continuationToken(), request.expectedVersion(),
                idempotencyKey, requestSha256, now);
        if (prep.duplicateAccepted() != null) {
            return prep.duplicateAccepted();
        }

        TaskRecord waiting = prep.waitingTask();
        String resolvedValue = resolve(request.message(), prep.clarification());

        // 真实证据重验必须在锁与数据库事务之外完成。
        Work work = resolveOrOpenWork(owner, taskId);
        boolean valid;
        try {
            valid = work != null && work.revalidate(prep.previousResult());
        } catch (RuntimeException unavailable) {
            throw new Failure(Code.NEEDS_CONFIRMATION);
        }
        if (!valid) {
            throw new Failure(Code.EXPIRED);
        }

        if (waiting.runCount() >= DEFAULT_BUDGET.maxTaskRuns()
                || waiting.clarificationCount() > DEFAULT_BUDGET.maxClarificationTurns()
                || waiting.modelAttempts() + DEFAULT_BUDGET.maxModelAttemptsPerRun() > DEFAULT_BUDGET.maxModelAttemptsPerTask()
                || waiting.snapshotVersion() + 2 > MAX_SAFE_VERSION) {
            throw new Failure(Code.CAPACITY);
        }

        var nextConditions = new LinkedHashMap<>(waiting.conditions());
        nextConditions.put(prep.clarification().conditionId(), resolvedValue);
        Map<String, String> immutableConditions = Map.copyOf(nextConditions);

        var outcome = stateRepository.submitClarification(
                owner,
                taskId,
                request.continuationToken(),
                waiting.dbVersion(),
                waiting.snapshotVersion(),
                idempotencyKey,
                requestSha256,
                immutableConditions,
                prep.previousResult(),
                limits,
                resolvedTrace,
                clock.instant());

        if (outcome.resumedTask() == null) {
            return outcome.accepted();
        }

        TaskRecord resumed = outcome.resumedTask();
        RuntimeSlot slot = getOrInitRuntimeSlot(resumed);
        AgentRunContext nextContext = newContext(resumed.runId(), resumed.question());
        slot.activate(nextContext, resumed.dbVersion());
        slot.ensureTurnRecorded(new Turn(resumed.turnId(), resumed.runId(), request.message(),
                immutableConditions, TaskStatus.ACTIVE, 0), true);

        Ticket ticket = new Ticket(
                owner,
                resumed.taskId(),
                resumed.turnId(),
                resumed.runId(),
                resumed.dbVersion(),
                resumed.snapshotVersion(),
                resumed.question(),
                slot.questions,
                immutableConditions,
                resolvedTrace,
                nextContext,
                slot,
                System.nanoTime());
        schedule(ticket);
        return outcome.accepted();
    }

    public Accepted cancel(Owner owner, UUID taskId, Cancel request) {
        Objects.requireNonNull(request);
        return cancel(owner, taskId, request, request.clientRequestId().toString(),
                RuleAgentTraceContext.currentOrGenerate());
    }

    public Accepted cancel(Owner owner, UUID taskId, Cancel request, String idempotencyKey, String traceId) {
        ensureOpen();
        Objects.requireNonNull(owner);
        Objects.requireNonNull(taskId);
        Objects.requireNonNull(request);
        Objects.requireNonNull(idempotencyKey);

        String resolvedTrace = RuleAgentTraceContext.resolveOrGenerate(traceId);
        String requestSha256 = sha256(canonicalPayload(List.of(taskId, request.runId(), request.expectedVersion())));
        Instant now = clock.instant();

        Accepted accepted = stateRepository.recordCancelRequest(
                owner, taskId, request.runId(), request.expectedVersion(), idempotencyKey,
                requestSha256, limits, resolvedTrace, now);

        // 本地句柄加速中断。只有仓储提交成功后才在槽位锁下通知，跨实例仍由持久化意图驱动。
        RuntimeSlot slot = runtimes.get(taskId);
        if (slot != null) {
            slot.requestStopIfActive(accepted.runId(), AgentStopReason.USER_REQUEST);
        }
        return accepted;
    }

    public record StudentCheck(
            String tool,
            String status,
            @JsonInclude(JsonInclude.Include.NON_NULL) String sourceClause,
            @JsonInclude(JsonInclude.Include.NON_NULL) String targetClause) {
        public StudentCheck(String tool, String status) {
            this(tool, status, null, null);
        }
    }

    public record StudentContext(String skill, String version, UUID parentTaskId, Map<String, String> suggestions,
                                 @JsonInclude(JsonInclude.Include.NON_EMPTY) List<StudentCheck> checks) {}

    public StudentContext studentContext(Owner owner, UUID taskId) {
        return studentContext(owner, taskId, false);
    }

    /** 只读投影不外发任务条件、原问题或技能正文。提议由学生明确确认后才通过账号接口保存。 */
    public StudentContext studentContext(Owner owner, UUID taskId, boolean includeChecks) {
        ensureOpen();
        Instant now = clock.instant();
        var row = stateRepository.findTask(owner, taskId, now);
        var stored = row.conditions();
        String parent = stored.get("@parentTaskId");
        return new StudentContext(stored.get("@skill"), stored.get("@version"),
                parent == null ? null : UUID.fromString(parent), StudentProfilePolicy.suggestions(row.question()),
                includeChecks ? StudentCheckProjection.read(row, now, stateRepository::listAuditEvents) : List.of());
    }

    public TaskSnapshot snapshot(Owner owner, UUID taskId) {
        ensureOpen();
        Objects.requireNonNull(owner);
        Objects.requireNonNull(taskId);

        TaskRecord row = stateRepository.findTask(owner, taskId, clock.instant());
        if (row.snapshot() != null) {
            return row.snapshot();
        }
        AgentRunState runState = row.status() == DbTaskStatus.RUNNING ? AgentRunState.RUNNING : AgentRunState.CREATED;
        RuntimeSlot slot = runtimes.get(taskId);
        AgentRunContext context = slot == null ? null : slot.activeContext;
        if (row.cancelRequestedAt() != null) {
            // 读请求落到其他实例时，仍能通过 v3 现有运行状态表达已受理的取消。
            runState = AgentRunState.STOP_REQUESTED;
        } else if (context != null && row.runId().equals(context.runId())) {
            runState = context.state();
        }
        return new TaskSnapshot(
                SCHEMA_VERSION,
                row.taskId(),
                row.turnId(),
                row.runId(),
                row.snapshotVersion(),
                TaskStatus.ACTIVE,
                runState,
                false,
                row.previousResult(),
                null,
                new Execution(Mode.ONLINE, 0, 0, false, AnswerSource.NONE, ReplayCoverage.NOT_APPLICABLE));
    }

    /** 已终止且归属当前会话的回答定位元数据，供反馈入口解析服务端权威运行 traceId。 */
    public record TerminalAnswerTarget(UUID taskId, UUID runId, String traceId) { }

    /** 校验任务归属、终态与运行版本一致，并返回对应运行的服务端权威 traceId。 */
    public TerminalAnswerTarget terminalAnswerTarget(Owner owner, UUID taskId, UUID expectedRunId) {
        ensureOpen();
        Objects.requireNonNull(owner);
        Objects.requireNonNull(taskId);
        Objects.requireNonNull(expectedRunId);

        TaskRecord row = stateRepository.findTask(owner, taskId, clock.instant());
        TaskSnapshot snap = row.snapshot();
        // 等待澄清也会结束当前运行，但任务还没有可评价的终态回答。
        if (snap == null || !snap.terminated() || snap.taskStatus() == TaskStatus.WAITING_USER
                || !snap.runId().equals(expectedRunId)) {
            throw new Failure(Code.CONFLICT);
        }
        String resolvedTrace = row.traceId();
        if (resolvedTrace == null || resolvedTrace.isBlank()) {
            throw new IllegalStateException("终态任务缺少运行 traceId");
        }
        return new TerminalAnswerTarget(row.taskId(), snap.runId(), resolvedTrace);
    }

    public Accepted lookup(Owner owner, RequestAction action, UUID key) {
        Objects.requireNonNull(key);
        return lookup(owner, action, key.toString());
    }

    public Accepted lookup(Owner owner, RequestAction action, String idempotencyKey) {
        ensureOpen();
        Objects.requireNonNull(owner);
        Objects.requireNonNull(action);
        Objects.requireNonNull(idempotencyKey);
        return stateRepository.lookupIdempotency(owner, action, idempotencyKey, clock.instant());
    }

    public List<Turn> history(Owner owner, UUID taskId) {
        ensureOpen();
        stateRepository.findTask(owner, taskId, clock.instant());
        RuntimeSlot slot = runtimes.get(taskId);
        return slot == null ? List.of() : slot.snapshotHistory();
    }

    /** 跨度始终指向任务首问，不指向后续Turn.message；沿用Owner隔离，不扩展HTTP协议。 */
    public List<RuleAgentQuestionConditions.Declared> firstQuestionDeclarations(Owner owner, UUID taskId) {
        ensureOpen();
        TaskRecord row = stateRepository.findTask(owner, taskId, clock.instant());
        RuntimeSlot slot = runtimes.get(taskId);
        if (slot != null) {
            return slot.firstQuestionDeclarations;
        }
        return RuleAgentQuestionConditions.extract(row.question(), splitQuestions(row.question()));
    }

    /** 评测侧只读入口：Owner必须完全匹配；返回副本，元素为不可变投影，跨Owner读取直接失败。 */
    public List<RuleAgentRunTrace> traceHistory(Owner owner, UUID taskId) {
        ensureOpen();
        stateRepository.findTask(owner, taskId, clock.instant());
        RuntimeSlot slot = runtimes.get(taskId);
        return slot == null ? List.of() : List.copyOf(slot.traces);
    }

    /** 查询指定任务的只追加审计事件（按发生时间升序）。 */
    public List<AuditEvent> auditEvents(UUID taskId) {
        Objects.requireNonNull(taskId);
        return stateRepository.listAuditEvents(taskId);
    }

    /** 先按本地并发余量补捞超期普通 {@code QUEUED} 孤儿任务，再回收过期租约与已取消的孤立排队任务。 */
    public RuleAgentLeaseReaper.ReapSummary reapExpiredLeases() {
        if (closed) {
            return new RuleAgentLeaseReaper.ReapSummary(0, 0, 0, 0);
        }
        // 先补捞既有超期孤儿再回收过期租约：即便配置零宽限期，也不会在同一拍内提前抢走刚重置为 QUEUED 的重试任务。
        int recovered = recoverOrphanQueuedTasks();
        if (closed) {
            return new RuleAgentLeaseReaper.ReapSummary(0, 0, 0, recovered);
        }
        List<ReapedTask> reaped = stateRepository.reapExpiredLeases(
                clock.instant(), reliabilityConfig.reaperBatchSize());
        int retried = 0;
        int failed = 0;
        int stopped = 0;
        // 仓储已提交整批回收，必须先通知所有旧上下文停止，避免一次重派异常遗漏后续任务。
        for (ReapedTask item : reaped) {
            RuntimeSlot slot = runtimes.get(item.taskId());
            if (slot != null) {
                // 在槽位锁下通知僵死线程上的旧上下文停止，与清槽操作严格串行化。
                slot.requestStopIfActive(item.previousRunId(), item.action() == ReapAction.STOPPED
                        ? AgentStopReason.USER_REQUEST : AgentStopReason.RUN_TIMEOUT);
            }
            if (item.action() == ReapAction.STOPPED) {
                stopped++;
                if (slot != null) {
                    slot.updateLastTurn(item.previousRunId(), TaskStatus.STOPPED, 0);
                }
            } else if (item.action() != ReapAction.RETRY) {
                failed++;
                if (slot != null) {
                    slot.updateLastTurn(item.previousRunId(), TaskStatus.FAILED, 0);
                }
            }
        }
        Throwable firstFailure = null;
        VirtualMachineError vmFailure = null;
        for (ReapedTask item : reaped) {
            if (item.action() != ReapAction.RETRY) {
                continue;
            }
            retried++;
            try {
                synchronized (lifecycleLock) {
                    if (!closed) {
                        RuntimeSlot targetSlot = getOrInitRuntimeSlot(item);
                        AgentRunContext nextContext = newContext(item.newRunId(), item.question());
                        boolean retryScheduled = false;
                        try {
                            targetSlot.activate(nextContext, item.newDbVersion());
                            targetSlot.updateLastTurn(item.previousRunId(), TaskStatus.ACTIVE, 0);
                            targetSlot.ensureTurnRecorded(new Turn(item.turnId(), item.newRunId(), item.question(),
                                    item.conditions(), TaskStatus.ACTIVE, 0), false);
                            Ticket retryTicket = new Ticket(
                                    item.owner(),
                                    item.taskId(),
                                    item.turnId(),
                                    item.newRunId(),
                                    item.newDbVersion(),
                                    item.snapshotVersion(),
                                    item.question(),
                                    targetSlot.questions,
                                    item.conditions(),
                                    item.traceId(),
                                    nextContext,
                                    targetSlot,
                                    System.nanoTime());
                            retryScheduled = scheduleRetry(retryTicket);
                        } finally {
                            // 派发抛出拒绝以外的异常时也要在 close() 前清除活跃句柄，并释放已登记的停止观察器名额。
                            if (!retryScheduled && targetSlot.abandonUnstartedContext(nextContext)) {
                                terminateAbandonedContext(nextContext);
                            }
                        }
                    }
                }
            } catch (RuntimeException | Error failure) {
                if (failure instanceof VirtualMachineError vmError) {
                    // Failure 等异常会关闭 suppression；独立追踪虚拟机错误以免被首个业务异常吞没。
                    if (vmFailure == null) {
                        vmFailure = vmError;
                    } else if (vmFailure != vmError) {
                        vmFailure.addSuppressed(vmError);
                    }
                } else if (firstFailure == null) {
                    firstFailure = failure;
                } else if (firstFailure != failure) {
                    firstFailure.addSuppressed(failure);
                }
            }
        }
        if (vmFailure != null) {
            if (firstFailure != null && firstFailure != vmFailure) {
                vmFailure.addSuppressed(firstFailure);
            }
            throw vmFailure;
        }
        if (firstFailure instanceof RuntimeException runtimeFailure) {
            throw runtimeFailure;
        }
        if (firstFailure instanceof Error error) {
            throw error;
        }
        return new RuleAgentLeaseReaper.ReapSummary(retried, failed, stopped, recovered);
    }

    private enum PreWorkCheck { PROCEED, CANCELLED, LEASE_LOST }

    private int recoverOrphanQueuedTasks() {
        if (closed) {
            return 0;
        }
        if (!(executor instanceof PermitAwareExecutor permitExecutor)) {
            // 自定义未实现许可预留契约的执行器一律跳过后台孤儿补捞，防止满载时无界抢占 DB 任务。
            return 0;
        }
        List<? extends ExecutionPermit> permits =
                permitExecutor.tryReserveExecutionPermits(reliabilityConfig.reaperBatchSize());
        if (permits.isEmpty()) {
            // 反压优先：无本地实际执行许可时绝不查库抢占普通 QUEUED 任务。
            return 0;
        }
        try {
            if (closed) {
                return 0;
            }
            // 补捞只能度量本进程的抢占，原先排队的单调时间不能跨进程恢复。
            long claimStartedNanos = System.nanoTime();
            List<ClaimedExecution> claimed = stateRepository.claimOrphanQueuedTasks(
                    clock.instant(),
                    reliabilityConfig.orphanQueueGracePeriod(),
                    reliabilityConfig.leaseDuration(),
                    permits.size());
            return claimAndDispatchOrphans(claimed, permits, permitExecutor, claimStartedNanos, System.nanoTime());
        } finally {
            permits.forEach(ExecutionPermit::close);
        }
    }

    private int claimAndDispatchOrphans(
            List<ClaimedExecution> claimedList,
            List<? extends ExecutionPermit> permits,
            PermitAwareExecutor permitExecutor,
            long claimStartedNanos,
            long claimFinishedNanos) {
        int dispatched = 0;
        for (int i = 0; i < claimedList.size(); i++) {
            ClaimedExecution claimed = claimedList.get(i);
            boolean submitted = false;
            try {
                // 与 close() 共用 lifecycleLock：确保已关闭后不再激活槽位或调用工厂，未派发抢占退回 DB QUEUED。
                synchronized (lifecycleLock) {
                    if (!closed) {
                        Ticket ticket = null;
                        try {
                            ticket = prepareClaimedTicket(claimed, claimStartedNanos);
                            Ticket dispatchedTicket = ticket;
                            var deadline = new RuleAgentRunDeadline(dispatchedTicket.context(), runBudget);
                            ClaimTiming timing = ClaimTiming.measure(ticket, claimStartedNanos, claimFinishedNanos);
                            var task = AgentRunTask.createScoped(
                                    dispatchedTicket.context(),
                                    () -> executeClaimedWithTrace(dispatchedTicket, claimed, deadline, timing),
                                    deadline::interruptWorker);
                            permitExecutor.executeReserved(permits.get(i), task);
                            submitted = true;
                        } catch (RuntimeException | Error dispatchFailure) {
                            cleanupFailedOrphanTicket(ticket);
                            throw dispatchFailure;
                        }
                    }
                }
                if (submitted) {
                    dispatched++;
                } else {
                    releaseClaimedOrphan(claimed);
                }
            } catch (RuntimeException failure) {
                releaseClaimedOrphan(claimed);
            } catch (Error error) {
                releaseClaimedOrphan(claimed);
                for (int j = i + 1; j < claimedList.size(); j++) {
                    releaseClaimedOrphan(claimedList.get(j));
                }
                throw error;
            }
        }
        return dispatched;
    }

    private Ticket prepareClaimedTicket(ClaimedExecution claimed, long enqueuedNanos) {
        RuntimeSlot slot = getOrInitRuntimeSlot(claimed.taskId(), claimed.owner(), claimed.question());
        AgentRunContext context = newContext(claimed.runId(), claimed.question());
        slot.activate(context, claimed.dbVersion());
        slot.ensureTurnRecorded(new Turn(
                claimed.turnId(), claimed.runId(), claimed.question(),
                claimed.conditions(), TaskStatus.ACTIVE, claimed.modelAttempts()), false);
        return new Ticket(
                claimed.owner(),
                claimed.taskId(),
                claimed.turnId(),
                claimed.runId(),
                claimed.dbVersion(),
                claimed.snapshotVersion(),
                claimed.question(),
                slot.questions,
                claimed.conditions(),
                claimed.traceId(),
                context,
                slot,
                enqueuedNanos);
    }

    private void releaseClaimedOrphan(ClaimedExecution claimed) {
        try {
            stateRepository.releaseClaimedExecutionToQueued(
                    claimed.taskId(),
                    claimed.runId(),
                    claimed.dbVersion(),
                    clock.instant(),
                    claimed.traceId());
        } catch (RuntimeException releaseFailure) {
            LOG.warn("释放孤儿任务本地派发失败回退状态异常: taskId={}, runId={}, err={}",
                    claimed.taskId(), claimed.runId(), releaseFailure.getMessage());
        }
    }

    /** 轨迹随任务Slot删除而释放；只保留最近MAX_TRACES_PER_TASK条，超限淘汰最旧。 */
    static List<RuleAgentRunTrace> retainTrace(List<RuleAgentRunTrace> existing, RuleAgentRunTrace trace) {
        var kept = new ArrayList<RuleAgentRunTrace>(existing);
        kept.add(Objects.requireNonNull(trace));
        while (kept.size() > MAX_TRACES_PER_TASK) {
            kept.removeFirst();
        }
        return List.copyOf(kept);
    }

    public int activeJobs() {
        return jobs.get();
    }

    static List<RuleAgentRunner.Question> splitQuestions(String question) {
        var result = new ArrayList<RuleAgentRunner.Question>();
        for (String text : question.split("[；;]")) {
            if (!text.isBlank()) {
                result.add(new RuleAgentRunner.Question("q" + (result.size() + 1), text.trim()));
            }
        }
        if (result.isEmpty() || result.size() > 4) {
            throw new Failure(Code.NEEDS_CONFIRMATION);
        }
        return List.copyOf(result);
    }

    private void schedule(Ticket ticket) {
        var deadline = new RuleAgentRunDeadline(ticket.context(), runBudget);
        var task = AgentRunTask.createScoped(ticket.context(), () -> execute(ticket, deadline), deadline::interruptWorker);
        try {
            executor.execute(task);
        } catch (RejectedExecutionException rejected) {
            try (var ignored = RuleAgentTraceContext.bind(ticket.traceId())) {
                long claimStartedNanos = System.nanoTime();
                var claimedOpt = stateRepository.claimForExecution(
                        ticket.taskId(),
                        ticket.runId(),
                        ticket.dbVersion(),
                        reliabilityConfig.leaseDuration(),
                        clock.instant(),
                        ticket.traceId());
                if (claimedOpt.isPresent()) {
                    ClaimTiming timing = ClaimTiming.measure(ticket, claimStartedNanos, System.nanoTime());
                    completeWithFailure(ticket, claimedOpt.get(), null, 0L, timing);
                } else {
                    releaseAbandonedLocalContext(ticket);
                }
            }
        }
    }

    private boolean scheduleRetry(Ticket retryTicket) {
        var deadline = new RuleAgentRunDeadline(retryTicket.context(), runBudget);
        var task = AgentRunTask.createScoped(
                retryTicket.context(), () -> execute(retryTicket, deadline), deadline::interruptWorker);
        if (executor instanceof PermitAwareExecutor permitExecutor) {
            List<? extends ExecutionPermit> permits =
                    permitExecutor.tryReserveExecutionPermits(1);
            if (permits.isEmpty()) {
                // 本地无可用执行许可时保留 DB 中的 QUEUED 重试状态，交由后续宽限期满后安全补捞或过期收尾。
                return false;
            }
            ExecutionPermit permit = permits.getFirst();
            try {
                permitExecutor.executeReserved(permit, task);
                return true;
            } catch (RejectedExecutionException rejected) {
                // 不将满载拒绝的任务直接误判为 FAILED，保留 QUEUED 等待空闲执行槽或过期收尾。
                return false;
            } finally {
                permit.close();
            }
        }
        try {
            executor.execute(task);
            return true;
        } catch (RejectedExecutionException rejected) {
            // 保留 QUEUED 等待后续收敛。
            return false;
        }
    }

    /**
     * 三段式异步执行：
     * 1) 事务 A：毫秒级 CAS 抢占 QUEUED -> RUNNING（立即释放连接）；
     * 2) 无事务层：执行实际 Work.run（禁止任何 DB 事务包裹）；
     * 3) 事务 B：CAS 写回状态与只追加审计事件。
     */
    private void execute(Ticket ticket, RuleAgentRunDeadline deadline) {
        try (var traceScope = RuleAgentTraceContext.bind(ticket.traceId())) {
            long claimStartedNanos = System.nanoTime();
            var claimedOpt = stateRepository.claimForExecution(
                    ticket.taskId(),
                    ticket.runId(),
                    ticket.dbVersion(),
                    reliabilityConfig.leaseDuration(),
                    clock.instant(),
                    ticket.traceId());
            ClaimTiming timing = ClaimTiming.measure(ticket, claimStartedNanos, System.nanoTime());
            if (claimedOpt.isEmpty()) {
                releaseAbandonedLocalContext(ticket);
                return;
            }
            ClaimedExecution claimed = claimedOpt.get();
            ticket.slot().activate(ticket.context(), claimed.dbVersion());
            executeClaimed(ticket, claimed, deadline, timing);
        }
    }

    private void executeClaimedWithTrace(Ticket ticket, ClaimedExecution claimed,
                                         RuleAgentRunDeadline deadline, ClaimTiming timing) {
        try (var traceScope = RuleAgentTraceContext.bind(ticket.traceId())) {
            executeClaimed(ticket, claimed, deadline, timing);
        }
    }

    private void executeClaimed(Ticket ticket, ClaimedExecution claimed,
                                RuleAgentRunDeadline deadline, ClaimTiming timing) {
        jobs.incrementAndGet();
        long startedNanos = System.nanoTime();
        RuleAgentRunner.Outcome outcome = null;
        boolean workFailed = false;
        boolean leaseLost = false;
        boolean workInvoked = false;
        boolean restoreInterrupt = false;
        boolean decrementedJobs = false;
        ReasonCode preWorkForcedReason = null;
        try {
            // 在抢占提交且取得执行槽位后开始计时。排队和事务 B 有独立的生命周期。
            try {
                PreWorkCheck initialCheck = checkPreWorkState(ticket, claimed);
                if (initialCheck == PreWorkCheck.LEASE_LOST) {
                    leaseLost = true;
                } else if (initialCheck == PreWorkCheck.CANCELLED) {
                    preWorkForcedReason = ticket.context().isStopRequested() ? null : ReasonCode.CANCELLED;
                    workFailed = true;
                } else {
                    try (var ignored = deadline.start()) {
                        RuleAgentRunDeadline.checkActive();
                        Work work = resolveOrOpenWork(ticket.owner(), ticket.taskId(), ticket.context());
                        PreWorkCheck beforeRun;
                        try (var read = deadline.preWorkRead()) {
                            beforeRun = checkPreWorkState(ticket, claimed);
                        }
                        if (beforeRun == PreWorkCheck.LEASE_LOST) {
                            leaseLost = true;
                        } else if (beforeRun == PreWorkCheck.CANCELLED) {
                            preWorkForcedReason = ticket.context().isStopRequested() ? null : ReasonCode.CANCELLED;
                            workFailed = true;
                        } else {
                            RuleAgentRunDeadline.checkActive();
                            var input = new RuleAgentRunner.Input(
                                    ticket.owner(),
                                    ticket.taskId(),
                                    ticket.snapshotVersion() + 1,
                                    ticket.question(),
                                    ticket.questions(),
                                    ticket.conditions());
                            workInvoked = true;
                            outcome = work.run(ticket.context(), input);
                            if (!ticket.context().state().isTerminal()) {
                                RuleAgentRunDeadline.checkActive();
                            }
                        }
                    }
                }
            } catch (RuntimeException failure) {
                workFailed = true;
            } finally {
                jobs.decrementAndGet();
                decrementedJobs = true;
                // 客户端必须恢复中断位。事务 B 进入 JDBC 前清掉它，避免连接获取被立刻打断；
                // 本轮 deadline 主动发出的中断由本次收尾消费，外部中断则在事务 B 后恢复。
                restoreInterrupt = Thread.interrupted() && !deadline.interruptedWorker();
            }

            if (!leaseLost && workFailed && !workInvoked) {
                try {
                    if (checkPreWorkState(ticket, claimed) == PreWorkCheck.LEASE_LOST) {
                        // factory.open() 期间因租约已被巡检回收/中断而抛出异常时，按失去租约路径清槽并终止本地上下文，不再尝试事务 B 写回。
                        leaseLost = true;
                    }
                } catch (RuntimeException probeFailure) {
                    // 状态复查本身异常时，保守按失去租约退出，确保外层 finally 终止上下文并排空观察器。
                    leaseLost = true;
                }
            }
            if (leaseLost) {
                ticket.slot().clearIfActive(ticket.context());
                terminateAbandonedContext(ticket.context());
            } else {
                long elapsed = elapsedMillis(startedNanos, System.nanoTime());
                if (workFailed || (outcome == null && ticket.context().isStopRequested())) {
                    completeWithFailure(ticket, claimed, preWorkForcedReason, elapsed, timing,
                            outcome == null ? null : outcome.auditDetail());
                } else if (outcome != null) {
                    completeOutcome(ticket, claimed, outcome, elapsed, timing);
                }
            }
        } finally {
            if (!decrementedJobs) {
                jobs.decrementAndGet();
            }
            // 兜底覆盖 Error、checkPreWorkState 或事务 B 异常等全部退出路径：保证清槽并发布终态，绝不遗留观察器 32 名额泄漏。
            ticket.slot().clearIfActive(ticket.context());
            terminateAbandonedContext(ticket.context());
            if (restoreInterrupt) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void cleanupFailedOrphanTicket(Ticket ticket) {
        if (ticket == null) {
            return;
        }
        if (ticket.slot().abandonUnstartedContext(ticket.context())) {
            terminateAbandonedContext(ticket.context());
        }
    }

    private void releaseAbandonedLocalContext(Ticket ticket) {
        if (ticket.slot().abandonIfActiveOrStopped(ticket.context())) {
            terminateAbandonedContext(ticket.context());
        }
    }

    /** 释放因开跑前失去租约、抢占落空或派发失败而退出的本地上下文，防止后续 requestStop 触发观察器登记泄漏。 */
    private static void terminateAbandonedContext(AgentRunContext context) {
        if (context == null) {
            return;
        }
        if (!context.state().isTerminal()) {
            if (context.isStopRequested() || !context.finishUnlessStopped(AgentRunState.FAILED)) {
                if (!context.state().isTerminal()) {
                    context.finish(AgentRunState.CANCELLED);
                }
            }
        }
        context.cleanupOnce(() -> { });
        context.signalTermination();
        context.publishTermination();
    }

    private PreWorkCheck checkPreWorkState(Ticket ticket, ClaimedExecution claimed) {
        var current = stateRepository.findTaskForExecution(claimed.taskId());
        if (current.isEmpty()) {
            return PreWorkCheck.LEASE_LOST;
        }
        TaskRecord row = current.get();
        Instant now = clock.instant();
        // 即使租约巡检尚未改写数据库行，只要本地时钟已到达租约到期时间或任务总有效期，旧轮次也已失去执行资格。
        if (row.status() != DbTaskStatus.RUNNING
                || !row.runId().equals(claimed.runId())
                || row.dbVersion() != claimed.dbVersion()
                || row.leaseExpiresAt() == null
                || !now.isBefore(row.leaseExpiresAt())
                || !now.isBefore(row.expiresAt())) {
            return PreWorkCheck.LEASE_LOST;
        }
        if (ticket.context().isStopRequested() || row.cancelRequestedAt() != null) {
            return PreWorkCheck.CANCELLED;
        }
        return PreWorkCheck.PROCEED;
    }

    private boolean isCancellationRequested(ClaimedExecution claimed) {
        return stateRepository.findTaskForExecution(claimed.taskId())
                .filter(row -> row.status() == DbTaskStatus.RUNNING
                        && row.runId().equals(claimed.runId()) && row.dbVersion() == claimed.dbVersion())
                .filter(row -> row.cancelRequestedAt() != null)
                .isPresent();
    }

    private void completeOutcome(
            Ticket ticket,
            ClaimedExecution claimed,
            RuleAgentRunner.Outcome outcome,
            long latencyMs,
            ClaimTiming timing) {
        TaskSnapshot result = outcome.snapshot();
        if (!result.taskId().equals(ticket.taskId())
                || !result.runId().equals(ticket.runId())
                || !result.terminated()
                || !ticket.context().termination().isDone()
                || result.version() != ticket.snapshotVersion() + 1) {
            throw new Failure(Code.CONFLICT);
        }

        // 停止先赢得运行态后，仍须走事务 B。租约已回收时由 version + runId 拒绝旧写入。
        ReasonCode stop = stopCode(ticket.context());
        if (stop != null && (ticket.context().isStopRequested() || ticket.context().state() == AgentRunState.CANCELLED)
                && (result.taskStatus() != TaskStatus.STOPPED || !stop.name().equals(extractFailureCode(result)))) {
            completeWithFailure(ticket, claimed, null, latencyMs, timing, outcome.auditDetail());
            return;
        }

        int clarificationCount = claimed.clarificationCount();
        // 第三轮可以完成答案，但不能发出已没有续答额度的第三次追问。
        if (result.taskStatus() == TaskStatus.WAITING_USER
                && clarificationCount >= DEFAULT_BUDGET.maxClarificationTurns()) {
            var issue = new Issue(
                    "clarification-budget",
                    IssueKind.PROCESSING_FAILURE,
                    ReasonCode.BUDGET_EXCEEDED,
                    "本任务已达到必要澄清次数上限，尚未完成的部分不作结论。",
                    "请整理已知条件后重新发起查证。");
            var limited = new ResultEnvelope(
                    result.version(),
                    result.runId(),
                    result.result().catalogueVersion(),
                    result.result().referenceRevision(),
                    Coverage.NONE,
                    ticket.questions().stream()
                            .map(q -> new Subquestion(q.id(), Coverage.NONE, List.of(), List.of(issue), List.of()))
                            .toList(),
                    List.of(),
                    List.of());
            var execution = result.execution();
            result = new TaskSnapshot(
                    SCHEMA_VERSION,
                    ticket.taskId(),
                    ticket.turnId(),
                    result.runId(),
                    result.version(),
                    TaskStatus.STOPPED,
                    result.runState(),
                    true,
                    limited,
                    null,
                    new Execution(
                            execution.mode(),
                            execution.modelAttemptCount(),
                            execution.toolStepCount(),
                            execution.providerResponseReceived(),
                            AnswerSource.NONE,
                            execution.replayCoverage()));
        }

        TaskSnapshot normalized = new TaskSnapshot(
                SCHEMA_VERSION,
                ticket.taskId(),
                ticket.turnId(),
                result.runId(),
                result.version(),
                result.taskStatus(),
                result.runState(),
                true,
                result.result(),
                result.continuationToken(),
                result.execution());

        DbTaskStatus targetStatus = mapToDbStatus(normalized.taskStatus());
        Instant now = clock.instant();
        Instant waitingExpiresAt = normalized.taskStatus() == TaskStatus.WAITING_USER
                ? now.plusMillis(DEFAULT_BUDGET.waitingTtlMillis())
                : null;
        int nextClarificationCount = normalized.taskStatus() == TaskStatus.WAITING_USER
                ? clarificationCount + 1
                : clarificationCount;
        int totalAttempts = claimed.modelAttempts() + normalized.execution().modelAttemptCount();
        String failureCode = extractFailureCode(normalized);
        var detailMap = new LinkedHashMap<String, Object>();
        detailMap.put("turnId", normalized.turnId().toString());
        detailMap.put("runId", normalized.runId().toString());
        detailMap.put("snapshotVersion", normalized.version());
        detailMap.put("taskStatus", normalized.taskStatus().name());
        detailMap.put("runState", normalized.runState().name());
        detailMap.put("modelAttempts", normalized.execution().modelAttemptCount());
        detailMap.put("toolSteps", normalized.execution().toolStepCount());
        if (outcome.auditDetail() != null && !outcome.auditDetail().isEmpty()) {
            detailMap.putAll(outcome.auditDetail());
        }
        // 为非混合管线执行器（如旧在线工厂与工程模拟）兜底补齐 coverage 与 issue 归因字段，保证 SQL 聚合口径统一。
        if (normalized.result() != null) {
            detailMap.putIfAbsent("coverage", normalized.result().coverage().name());
            detailMap.putIfAbsent("issue_kinds", normalized.result().items().stream()
                    .flatMap(q -> q.issues().stream())
                    .map(i -> i.kind().name())
                    .distinct()
                    .toList());
            detailMap.putIfAbsent("issue_reason_codes", normalized.result().items().stream()
                    .flatMap(q -> q.issues().stream())
                    .map(i -> i.reasonCode().name())
                    .distinct()
                    .toList());
        }
        timing.writeTo(detailMap, latencyMs);
        boolean timeoutRejected = ticket.context().stopReason() == AgentStopReason.RUN_TIMEOUT;
        detailMap.putIfAbsent("timeout_rejected", timeoutRejected);
        detailMap.putIfAbsent("cancel_rejected", ReasonCode.CANCELLED.name().equals(failureCode));
        detailMap.putIfAbsent("budget_rejected", !timeoutRejected && ReasonCode.BUDGET_EXCEEDED.name().equals(failureCode));
        if (failureCode != null) {
            detailMap.putIfAbsent("degradation_reason", failureCode);
        }
        String detailJson = canonicalPayload(detailMap);

        boolean committed = stateRepository.completeExecution(
                ticket.taskId(),
                ticket.runId(),
                claimed.dbVersion(),
                targetStatus,
                normalized,
                normalized.continuationToken(),
                waitingExpiresAt,
                nextClarificationCount,
                totalAttempts,
                failureCode,
                ticket.traceId(),
                latencyMs,
                outcome.tokenUsageJson(),
                detailJson,
                now,
                outcome.supplementaryAudits());

        if (committed) {
            updateRuntimeSlotAfterCommit(ticket, normalized, outcome.events(), false);
        } else if (isCancellationRequested(claimed)) {
            // 意图可能在工作结束后、事务 B 写回前落盘。以原运行身份再提交一次取消终态。
            completeWithFailure(ticket, claimed, ReasonCode.CANCELLED, latencyMs, timing, outcome.auditDetail());
        }
    }

    private void completeWithFailure(
            Ticket ticket,
            ClaimedExecution claimed,
            ReasonCode forcedReason,
            long latencyMs,
            ClaimTiming timing) {
        completeWithFailure(ticket, claimed, forcedReason, latencyMs, timing, null);
    }

    private void completeWithFailure(
            Ticket ticket,
            ClaimedExecution claimed,
            ReasonCode forcedReason,
            long latencyMs,
            ClaimTiming timing,
            Map<String, Object> existingAuditDetail) {
        var context = ticket.context();
        ReasonCode reason = forcedReason;
        if (reason == null) {
            if (context.isStopRequested() || context.state() == AgentRunState.CANCELLED) {
                reason = stopCode(context);
            } else if (isCancellationRequested(claimed)) {
                reason = ReasonCode.CANCELLED;
            } else if (!context.finishUnlessStopped(AgentRunState.FAILED)
                    && (context.isStopRequested() || context.state() == AgentRunState.CANCELLED)) {
                // finishUnlessStopped 竞态期间收到本地停止信号，按停止原因收尾。
                reason = stopCode(context);
            } else {
                reason = ReasonCode.TASK_EXECUTION_UNAVAILABLE;
            }
        }
        if (reason == null) {
            reason = ReasonCode.TASK_EXECUTION_UNAVAILABLE;
        }
        boolean userCancelled = reason == ReasonCode.CANCELLED;
        boolean stopped = userCancelled || reason == ReasonCode.BUDGET_EXCEEDED;
        if (userCancelled && context.requestStop(AgentStopReason.USER_REQUEST)) {
            // 跨实例意图由当前工作线程自行收尾；离开业务区间后再清一次中断位，保护同线程 JDBC 写回。
            Thread.interrupted();
        }
        context.finish(stopped ? AgentRunState.CANCELLED : AgentRunState.FAILED);
        context.cleanupOnce(() -> { });
        context.signalTermination();
        context.publishTermination();

        var issue = new Issue(
                "failure",
                reason.kind,
                reason,
                stopped ? "本轮已停止，未完成的部分不作结论。" : "本轮任务执行失败，不代表资料没有规定。",
                "请查询任务状态后重新查证，不自动重复提交。");
        long nextSnapshotVersion = ticket.snapshotVersion() + 1;
        var result = new ResultEnvelope(
                nextSnapshotVersion,
                context.runId(),
                "unavailable",
                "2025.9.2",
                Coverage.NONE,
                ticket.questions().stream()
                        .map(q -> new Subquestion(q.id(), Coverage.NONE, List.of(), List.of(issue), List.of()))
                        .toList(),
                List.of(),
                List.of());
        TaskSnapshot snapshot = new TaskSnapshot(
                SCHEMA_VERSION,
                ticket.taskId(),
                ticket.turnId(),
                context.runId(),
                nextSnapshotVersion,
                stopped ? TaskStatus.STOPPED : TaskStatus.FAILED,
                stopped ? AgentRunState.CANCELLED : context.state(),
                true,
                result,
                null,
                new Execution(
                        Mode.ONLINE,
                        Math.min(context.currentStep(), DEFAULT_BUDGET.maxModelAttemptsPerRun()),
                        0,
                        false,
                        AnswerSource.NONE,
                        ReplayCoverage.NOT_APPLICABLE));

        DbTaskStatus targetStatus = stopped ? DbTaskStatus.STOPPED : DbTaskStatus.FAILED;
        int totalAttempts = claimed.modelAttempts() + snapshot.execution().modelAttemptCount();
        var failureDetail = new LinkedHashMap<String, Object>();
        // 取消竞态只替换终态，保留管线已记录的调用和耗时事实。
        if (existingAuditDetail != null) {
            failureDetail.putAll(existingAuditDetail);
        }
        failureDetail.put("taskStatus", snapshot.taskStatus().name());
        failureDetail.put("runState", snapshot.runState().name());
        failureDetail.put("turnId", snapshot.turnId().toString());
        failureDetail.put("runId", snapshot.runId().toString());
        failureDetail.put("snapshotVersion", snapshot.version());
        failureDetail.put("reasonCode", reason.name());
        failureDetail.put("exceptionalFailure", !stopped);
        failureDetail.put("intercept_stage", stopped ? reason.name() : "TASK_STORE_FAILURE");
        failureDetail.put("coverage", Coverage.NONE.name());
        failureDetail.put("issue_kinds", List.of(reason.kind.name()));
        failureDetail.put("issue_reason_codes", List.of(reason.name()));
        timing.writeTo(failureDetail, latencyMs);
        // 单轮超时和供应商额度耗尽共用结果码，审计依据停止来源区分。
        boolean timeoutRejected = reason == ReasonCode.BUDGET_EXCEEDED && context.stopReason() == AgentStopReason.RUN_TIMEOUT;
        boolean budgetRejected = !timeoutRejected && reason == ReasonCode.BUDGET_EXCEEDED;
        failureDetail.put("timeout_rejected", timeoutRejected || Boolean.TRUE.equals(failureDetail.get("timeout_rejected")));
        failureDetail.put("cancel_rejected", userCancelled);
        failureDetail.put("budget_rejected", budgetRejected || Boolean.TRUE.equals(failureDetail.get("budget_rejected")));
        failureDetail.putIfAbsent("degradation_reason", timeoutRejected ? "RUN_TIMEOUT" : reason.name());
        String detailJson = canonicalPayload(failureDetail);

        boolean committed = stateRepository.completeExecution(
                ticket.taskId(),
                ticket.runId(),
                claimed.dbVersion(),
                targetStatus,
                snapshot,
                null,
                null,
                claimed.clarificationCount(),
                totalAttempts,
                reason.name(),
                ticket.traceId(),
                latencyMs,
                null,
                detailJson,
                clock.instant());
        if (committed) {
            // 失败出口没有步骤；含停止的空轨迹也标记异常，防止评估器视为正常完成。数据库明细仍区分停止。
            updateRuntimeSlotAfterCommit(ticket, snapshot, List.of(), true);
        } else if (!userCancelled && isCancellationRequested(claimed)) {
            // 超时或执行失败与持久化取消意图竞态时，以原运行身份补交用户取消终态，避免任务滞留 RUNNING。
            completeWithFailure(ticket, claimed, ReasonCode.CANCELLED, latencyMs, timing, failureDetail);
        }
    }

    private void updateRuntimeSlotAfterCommit(
            Ticket ticket,
            TaskSnapshot committedSnapshot,
            List<RuleAgentRunner.Event> events,
            boolean exceptionalFailure) {
        RuntimeSlot slot = runtimes.get(ticket.taskId());
        if (slot == null) {
            return;
        }
        slot.appendTrace(RuleAgentRunTrace.project(committedSnapshot, ticket.turnId(), events, exceptionalFailure));
        slot.updateLastTurn(ticket.runId(), committedSnapshot.taskStatus(),
                committedSnapshot.execution().modelAttemptCount());
        if (closed) {
            runtimes.remove(ticket.taskId());
        }
    }

    private Work resolveOrOpenWork(Owner owner, UUID taskId) {
        return resolveOrOpenWork(owner, taskId, null);
    }

    private Work resolveOrOpenWork(Owner owner, UUID taskId, AgentRunContext context) {
        RuntimeSlot slot = runtimes.get(taskId);
        AgentRunContext current = context != null || slot == null ? context : slot.activeContext;
        if (slot != null && slot.work != null) {
            return slot.work;
        }
        Work opened = Objects.requireNonNull(factory.open(owner, taskId));
        if (slot != null) {
            slot.rememberWork(current, opened);
        }
        return opened;
    }

    private RuntimeSlot getOrInitRuntimeSlot(TaskRecord task) {
        return getOrInitRuntimeSlot(task.taskId(), task.owner(), task.question());
    }

    private RuntimeSlot getOrInitRuntimeSlot(ReapedTask reaped) {
        return getOrInitRuntimeSlot(reaped.taskId(), reaped.owner(), reaped.question());
    }

    private RuntimeSlot getOrInitRuntimeSlot(UUID taskId, Owner owner, String question) {
        return runtimes.computeIfAbsent(taskId, id -> {
            List<RuleAgentRunner.Question> questions = splitQuestions(question);
            List<RuleAgentQuestionConditions.Declared> declarations =
                    RuleAgentQuestionConditions.extract(question, questions);
            return new RuntimeSlot(owner, question, questions, declarations);
        });
    }

    private static DbTaskStatus mapToDbStatus(TaskStatus status) {
        return switch (status) {
            case ACTIVE -> DbTaskStatus.RUNNING;
            case WAITING_USER -> DbTaskStatus.WAITING_USER;
            case RESOLVED -> DbTaskStatus.RESOLVED;
            case STOPPED -> DbTaskStatus.STOPPED;
            case FAILED -> DbTaskStatus.FAILED;
        };
    }

    private static String extractFailureCode(TaskSnapshot snapshot) {
        if (snapshot.taskStatus() != TaskStatus.FAILED && snapshot.taskStatus() != TaskStatus.STOPPED) {
            return null;
        }
        return snapshot.result().items().stream()
                .flatMap(q -> q.issues().stream())
                .map(i -> i.reasonCode().name())
                .findFirst()
                .orElse(null);
    }

    static ReasonCode stopCode(AgentRunContext context) {
        return switch (context.stopReason()) {
            case NONE -> null;
            case RUN_TIMEOUT -> ReasonCode.BUDGET_EXCEEDED;
            default -> ReasonCode.CANCELLED;
        };
    }

    private void ensureOpen() {
        if (closed) {
            throw new Failure(Code.CLOSED);
        }
    }

    private static String canonicalPayload(Object value) {
        try {
            return CANONICAL_JSON.writeValueAsString(value);
        } catch (Exception invalid) {
            throw new Failure(Code.CONFLICT);
        }
    }

    private static String sha256(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception unavailable) {
            throw new IllegalStateException("SHA-256 不可用", unavailable);
        }
    }

    private static String resolve(String message, Clarification condition) {
        String text = message.trim();
        if (condition.allowedValues().contains(text)) {
            return text;
        }
        if (text.matches("^(?:改问|换个问题|另外问|我想问|我要问).+")) {
            throw new Failure(Code.NEW_TASK_REQUIRED);
        }
        // 只接受明确的完整补充，不从否定或混合请求中摘一个关键词认定条件。
        if (condition.conditionId().equals("courseType")) {
            if (condition.allowedValues().contains("PUBLIC")
                    && text.matches("^(?:我这门课是|这门课是|课程属于|是)?(?:公共选修课|公共选修|公选课|公选)[。！!]?$")) {
                return "PUBLIC";
            }
            if (condition.allowedValues().contains("PROFESSIONAL")
                    && text.matches("^(?:我这门课是|这门课是|课程属于|是)?(?:专业选修课|专业选修|专选课|专选)[。！!]?$")) {
                return "PROFESSIONAL";
            }
            if (condition.allowedValues().contains("REQUIRED")
                    && text.matches("^(?:我这门课是|这门课是|课程属于|是)?(?:必修课|专业必修课|公共必修课|必修)[。！!]?$")) {
                return "REQUIRED";
            }
        }
        if (condition.conditionId().equals("cohort")) {
            var found = HybridSlotGapAnalyzer.extract(text).declaredConditions().get("cohort");
            if (found != null && condition.allowedValues().contains(found)) return found;
        }
        if (condition.conditionId().equals("assessmentStatus")) {
            if (condition.allowedValues().contains("ABSENT")
                    && text.matches("^(?:我是|属于|是)?(?:无故缺考|无故没去|旷考|没办缓考直接没去)[。！!]?$")) {
                return "ABSENT";
            }
            if (condition.allowedValues().contains("DEFERRED")
                    && text.matches("^(?:我是|属于|是)?(?:缓考|已办缓考|急病住院缓考|补办缓考)[。！!]?$")) {
                return "DEFERRED";
            }
            if (condition.allowedValues().contains("FIRST_FAIL")
                    && text.matches("^(?:我是|属于|是)?(?:首次考核|首次挂科|正常考试没过|第一次挂科|初考不合格)[。！!]?$")) {
                return "FIRST_FAIL";
            }
            if (condition.allowedValues().contains("MAKEUP_FAIL")
                    && text.matches("^(?:我是|属于|是)?(?:补考不及格|补考没过|补考不合格)[。！!]?$")) {
                return "MAKEUP_FAIL";
            }
            if (condition.allowedValues().contains("DISQUALIFIED")
                    && text.matches("^(?:我是|属于|是)?(?:取消考试资格|取消考核资格|被取消考试资格)[。！!]?$")) {
                return "DISQUALIFIED";
            }
            if (condition.allowedValues().contains("DISCIPLINARY_VIOLATION")
                    && text.matches("^(?:我是|属于|是)?(?:违纪|作弊|考试违纪|考试作弊)[。！!]?$")) {
                return "DISCIPLINARY_VIOLATION";
            }
        }
        if (condition.conditionId().equals("educationLevel")) {
            if (condition.allowedValues().contains("UNDERGRADUATE")
                    && text.matches("^(?:我是|属于|是)?(?:本科|本科生|全日制本科|全日制普通本科)[。！!]?$")) {
                return "UNDERGRADUATE";
            }
            if (condition.allowedValues().contains("UPGRADE")
                    && text.matches("^(?:我是|属于|是)?(?:专升本|专升本学生)[。！!]?$")) {
                return "UPGRADE";
            }
            if (condition.allowedValues().contains("GRADUATE")
                    && text.matches("^(?:我是|属于|是)?(?:研究生|硕士|硕士研究生)[。！!]?$")) {
                return "GRADUATE";
            }
        }
        throw new Failure(Code.NEEDS_CONFIRMATION);
    }

    @Override
    public void close() {
        synchronized (lifecycleLock) {
            if (closed) {
                return;
            }
            closed = true;
            List<RuntimeSlot> slots = List.copyOf(runtimes.values());
            slots.forEach(slot -> slot.requestStopActive(AgentStopReason.USER_REQUEST));
            runtimes.clear();
        }
    }
}
