# ADR-023 SSE 生命周期心跳、按发送超时释放与反脏写栅栏

## 1. Context & Constraints

- **业务目标**：补齐 Milestone 5 的 P2。会话作答从一次性 JSON 扩展为 `text/event-stream` 后，长连接把「业务作答」和「传输生命周期」绑在一起，P2 前的实现（`7700b7f6`）留下四类可复现缺陷：
  1. **慢消费者占住有界工作线程**：`SseEmitter.send(...)` 在客户端不读或 TCP 窗口耗尽时会阻塞；工作线程池只有 `zhku.streaming.worker-threads=2`，两次阻塞即可让后续请求连 `accepted` 都发不出去，形成整站流式假死。
  2. **中间代理/浏览器在静默期断开**：没有心跳时，长连接在网关空闲超时后被动断开，客户端与服务端对「仍在作答」的认知不一致。
  3. **`/cancel` 与在途流脱节**：取消只写会话状态，未先阻止正在执行的作答；下游忽略中断并返回后仍可能补写 `pending_*` 与遥测。
  4. **超时/断连后的迟到写入**：`savePending`、`clearPending`、遥测写入没有以「当前运行是否已停止」为前置条件；JDBC/PG 侧匿名 `cancel` 走通用 `UPDATED` 结果，调用方无法区分「取消成功」与「普通更新」。
- **问题证据**：P2 新增的 6 个真实嵌入式 Tomcat HTTP/Socket 场景 + 9 个同 JVM 生命周期用例，在被打断/被断开/被超时/慢消费者的下游上重复尝试迟到写，实测 `dirty_db_writes=0`、`dirty_telemetry_writes=0`、`leaked_active_streams=0`、`double_cleanups=0`（原始行见 §3.7 与 `metrics.json`）。
- **硬约束**：
  - **不引入 WebFlux**：本机预览沿用 Spring MVC + `SseEmitter`，不能为一条本地演示链路重写整个 Web 栈；`ZhkuLocalPreviewConversationController` 的返回类型必须保留 `ResponseEntity<SseEmitter>`，否则 Spring 会退回普通消息转换器并在 SSE 协商时稳定 500。
  - **不新增 DDL、不改公共契约**：不新增 Flyway 迁移，`schemaVersion=3`、`ConversationReply` 既有字段与错误码语义不变；新增字段只按「只追加」原则加入 `ConversationStreamEvent`。
  - **默认零后台线程**：SSE 仍由 `zhku.local-preview.enabled=true` + `zhku.streaming.enabled=true` 双重显式开关启用；未启用时不得创建执行器、看门狗或流对象。
  - **资源上限显式**：工作线程、队列、超时、心跳、发送超时均由配置给出，非法值在装配期拒绝，不能靠调用方自觉。
  - **诚实边界**：本轮没有真实公网模型、真实 WAN 浏览器取消、真实多实例 PG16 + 完整 `SseConversationStreamer` 的联合运行；相关项一律标 `PENDING_ONLINE_EVAL`。

## 2. Options Considered

| 候选方案 | 效果与能力 | 资源、延迟与契约影响 | 运维复杂度与可逆性 |
| --- | --- | --- | --- |
| **方案 A（弃选）**：只用 `SseEmitter` 原生超时（`new SseEmitter(timeoutMillis)`），不心跳、不按发送超时、不加运行守卫 | 只能保证「到点关闭」，无法阻止慢消费者阻塞工作线程；静默期无心跳，网关先断；取消/超时后迟到写仍可落库 | 零新增线程与代码；但一条阻塞发送即可占满 2 个工作槽，P95 直接退化为「挂起」；错误只能靠容器默认行为 | 最低实现成本，但故障不可观测、不可收敛；没有可回退开关，因为根本没有防线 |
| **方案 B（弃选）**：改写成 Spring WebFlux / Reactor 全响应式链路 | 背压与取消模型天然完整，慢消费者不会占线程 | 需要重写控制器、门面、会话存储的阻塞 JDBC 调用或做线程池桥接；引入 Reactor 依赖与一整套调试/观测方式；与本机预览既有 Spring MVC 测试夹具不兼容 | 高：迁移面覆盖 Web 层与数据访问层，回退需整体回滚；单兵维护成本与收益不匹配 |
| **方案 C（选型）**：`AgentRunContext` 统一运行态 + `ScheduledThreadPoolExecutor` 单线程看门狗 + 每条发送独立虚拟线程与 `send-timeout` 兜底 + `ConversationRunGuard` 线程级反脏写栅栏 | 心跳、超时、取消、断连、慢消费者五类终止都能收敛到同一 `StreamRunOutcome`；迟到写入被 `CancellationException` 拒绝；错误帧固定映射；快照查询与中止顺序都落在看门狗/锁的确定窗口内 | 新增 1 个 daemon 看门狗线程 + 每条流至多 1 个心跳虚拟线程；发送在虚拟线程执行，工作线程最多等 `2 × sendTimeout`；不改契约、不加 DDL | 低：`zhku.streaming.*` 可逐项关闭/调参；新增 `ConversationRunGuard` 一个类；失败路径只降级为固定错误帧 |

## 3. Decision

采用 **方案 C**：以 `AgentRunContext` 作为唯一运行态事实源，把「受理 → 心跳 → 作答 → 终止帧 → 清理」全部收口到 `SseConversationStreamer`，并用 `ConversationRunGuard` 把「运行已停止」传播到会话存储与遥测写入边界。

### 3.1 改动清单（8 个修改 + 1 个新增生产文件；4 个修改 + 2 个新增测试文件；6 个文档；共 21 个文件）

- **生产文件（修改 8）**：
  1. [`JdbcConversationStore.java`](../../../knowledge/src/main/java/com/zhku/knowledge/conversation/JdbcConversationStore.java)
  2. [`InMemoryConversationStore.java`](../../../knowledge/src/main/java/com/zhku/knowledge/conversation/InMemoryConversationStore.java)
  3. [`LocalPreviewConversationFacade.java`](../../../knowledge/src/main/java/com/zhku/knowledge/web/LocalPreviewConversationFacade.java)
  4. [`ZhkuLocalPreviewConversationController.java`](../../../knowledge/src/main/java/com/zhku/knowledge/web/ZhkuLocalPreviewConversationController.java)
  5. [`ConversationStreamEvent.java`](../../../knowledge/src/main/java/com/zhku/knowledge/web/streaming/ConversationStreamEvent.java)
  6. [`ConversationStreamProcessor.java`](../../../knowledge/src/main/java/com/zhku/knowledge/web/streaming/ConversationStreamProcessor.java)
  7. [`SseConversationStreamer.java`](../../../knowledge/src/main/java/com/zhku/knowledge/web/streaming/SseConversationStreamer.java)
  8. [`ZhkuLocalPreviewStreamingConfiguration.java`](../../../knowledge/src/main/java/com/zhku/knowledge/web/streaming/ZhkuLocalPreviewStreamingConfiguration.java)
- **生产文件（新增 1）**：
  1. [`ConversationRunGuard.java`](../../../knowledge/src/main/java/com/zhku/knowledge/conversation/ConversationRunGuard.java)
- **测试文件（修改 4 + 新增 2）**：
  1. [`ConversationStoreContractTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/conversation/ConversationStoreContractTest.java)（+1 `jdbcUpdateActiveDoesNotRestoreAutoCommitWhenRollbackFails`，共 12 例）
  2. [`JdbcConversationStoreContractTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/conversation/JdbcConversationStoreContractTest.java)（+1 匿名 `UPDATE` 行锁等待回滚用例，共 13 例，其中 `firstCancel.outcome() == CANCELLED` 被显式断言）
  3. [`OwnedJdbcConversationStoreContractTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/conversation/OwnedJdbcConversationStoreContractTest.java)（+1 受控 `captureCheck()` 拒绝 + 停止后 `Mutation.CANCEL → CANCELLED` 用例，共 10 例）
  4. [`ZhkuLocalPreviewStreamingConfigurationTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/web/streaming/ZhkuLocalPreviewStreamingConfigurationTest.java)（+1 `shouldBindHeartbeatAndSendTimeoutProperties`，共 3 例）
  5. [`SseConversationLifecycleHttpTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/web/streaming/SseConversationLifecycleHttpTest.java)（新增，6 个真实 Tomcat HTTP/Socket 场景；`App` 内注册 `streamingAsyncDispatchConfigurer`）
  6. [`SseConversationStreamerLifecycleTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/web/streaming/SseConversationStreamerLifecycleTest.java)（新增，9 个同 JVM 生命周期用例）

### 3.2 配置：5 个流式参数，全部有默认值与装配期校验

| 属性 | 默认值 | 作用 |
| --- | --- | --- |
| `zhku.streaming.timeout-millis` | `30000` | 应用层作答截止；`SseEmitter` 实际超时取 `timeoutMillis + 1000L`，给应用层 `error` 帧留发送窗口，Servlet 超时只作外层兜底 |
| `zhku.streaming.heartbeat-interval-millis` | `10000` | 心跳间隔；仅在 `accepted` 已发出且运行仍为 `RUNNING` 时发送 |
| `zhku.streaming.send-timeout-millis` | `5000` | 单次发送的锁等待、看门狗中断与工作线程等待上限 |
| `zhku.streaming.worker-threads` | `2` | 有界 `ThreadPoolExecutor` 工作线程数 |
| `zhku.streaming.queue-capacity` | `16` | 有界队列容量；拒绝策略 `AbortPolicy`，控制器映射为 503 |

`ZhkuLocalPreviewStreamingConfiguration` 对 `workerThreads <= 0 || queueCapacity <= 0` 直接抛 `IllegalArgumentException`；`SseConversationStreamer` 构造期校验三个时间参数必须为正数。未显式配置时保留 `DEFAULT_HEARTBEAT_INTERVAL_MILLIS=10_000L`、`DEFAULT_SEND_TIMEOUT_MILLIS=5_000L`，避免新参数悄悄改写既有入口。

### 3.3 流生命周期与并发收口（`SseConversationStreamer`）

- **受理阶段**：`stream(...)` 在 `lifecycleLock` 内检查 `closed`、创建 `SseEmitter`、`StreamHandle`、`AgentRunTask.create(handle.context, ...)`，先登记 `onCompletion/onTimeout/onError`、`activeStreams`、心跳与截止任务，再 `executor.execute(task)`。同步执行器可能在 `execute` 返回前完成，因此回调与定时器必须先登记。`stream(...)` 还会抓取当前请求的 `AsyncDispatchGate` 并挂接中止动作，供异步分派屏障使用。
- **异步分派屏障（`asyncDispatchInterceptor` + `AsyncDispatchGate`）**：`SseConversationStreamer.asyncDispatchInterceptor()` 在非 `ASYNC` 分派的 `preHandle` 中向请求写入 `AsyncDispatchGate`，在 `afterConcurrentHandlingStarted`（严格发生在 `ResponseBodyEmitter.initialize(handler)` 之后）`markDispatched()` 放行；若 `afterCompletion` 在未分派前先到，则 `completeWithoutDispatch()` 触发中止，工作线程干净退出。`completeWithoutDispatch()` 用 `aborting` 标志在锁内占位，先执行 `abortAction`（`SEND_FAILURE`），**之后**才发布 `aborted=true` 并 `changed.signalAll()`；若顺序反过来，工作线程可能先看到 `aborted` 而收敛成 `FAILED/NONE`，与 `CANCELLED/SEND_FAILURE` 形成终态竞争。该拦截器由 `ZhkuLocalPreviewStreamingConfiguration.zhkuLocalPreviewStreamingMvcConfigurer` 注册到 `/zhku/local-preview/conversations/*/messages`，并由 `SseConversationLifecycleHttpTest$App` 的 `streamingAsyncDispatchConfigurer` 复刻。`runStream` 在 `context.start()` 后先 `handle.awaitDispatch()`，因此首帧永远不会落入 `ResponseBodyEmitter.earlySendAttempts` 绕过 `sendTimeoutMillis` 看门狗。`Runnable::run`、同步调用线程以及未装配拦截器的单元测试不满足 `requiresDispatchBarrier()`，会直接跳过屏障。
- **单终止帧不变量（`framesCompleted`）**：`complete` 在 `sendLock` 内写出成功后立即置 `framesCompleted=true`，并同步取消 `deadline` 与 `heartbeat`。`deadline` 触发前检查 `framesCompleted`，`cancelSession` 跳过已完成流，`sendErrorEvent` 经 `canSendToEmitter()` 拒绝，`sendWithTimeout` 遇 `framesCompleted` 直接返回，`runStream` 的 `finally` 也只在未完成时补发错误帧。由此 `cancel`/`deadline` 即使在 `complete` 之后并发到达，也只能收敛上下文终态，绝不会再写出第二个终止 `error` 帧。
- **心跳**：单线程 `ScheduledThreadPoolExecutor`（daemon，`setRemoveOnCancelPolicy(true)`）只负责派发；实际发送在独立虚拟线程，`heartbeatInFlight` CAS 保证每条流至多一个心跳在途，避免慢写把看门狗拖住。心跳仅在 `accepted` 已发出、`framesCompleted=false`、传输未坏、运行仍为 `RUNNING` 时发送。
- **看门狗内的延迟快照（`Supplier`）**：`writeFrame` 与 `sendWithTimeout` 接收 `Supplier<ConversationStreamEvent>`，`sendErrorEvent` 和 `dispatchHeartbeat` 把 `processor.currentStateOrNull(...)` 放进 supplier，在 `sendDeadline` 看门狗启动**之后**才求值。若像旧写法那样先构造 payload 再进入 `writeFrame`，一次吞掉中断的存储查询就会在工作线程上越过 `sendTimeoutMillis`，把已收敛的流重新拖住；`SseConversationStreamerLifecycleTest#blockedStoreLookupDuringErrorFrameRespectsSendTimeoutAndReleasesWorker` 用不可中断的 `store.find` 锁定该边界。**快照返回后仍要复查**：`sendWithTimeout` 在 `payloadSupplier.get()` 之后再次检查 `!sending.get() || handle.transportBroken.get() || handle.emitterClosed.get() || handle.framesCompleted.get()`，任一为真即抛 `IOException("SSE_SEND_TIMEOUT")`，绝不进入 `eventSender.send(...)`；同一用例在放行慢查库后断言 `sendCalls == 1` 且帧序列仍为 `["accepted"]`，证明超时后的快照不会变成迟到帧。
- **传输终止的字段顺序**：`markTransportBrokenAndStop()` 先 `handle.context.requestStop(reason)`，**之后**才 `handle.transportBroken.set(true)` 并 `signalDispatch()`。若顺序反过来，从 `AsyncDispatchGate.awaitDispatched()` 醒来的工作线程可能先观察到「传输已坏」而运行态仍是 `RUNNING`，把一次正常的传输中止误收敛成 `FAILED/NONE`。该顺序是代码级约束，由分派门闩中止用例与发送超时路径间接覆盖，目前没有针对这两个字段写入顺序的专项断言。
- **按次发送超时**：`writeFrame` 把实际 `sendWithTimeout` 放进虚拟线程 `FutureTask`，工作线程 `send.get(2 × sendTimeoutMillis)` 等待；`sendWithTimeout` 内先 `sendLock.tryLock(sendTimeoutMillis)`，再挂一个 `sendTimeoutMillis` 的看门狗中断发送线程。即使 `Socket` 忽略中断，作答工作线程也会按时退出并归还线程池槽位。超时统一 `SEND_FAILURE` + `SSE_SEND_TIMEOUT`。
- **错误帧固定映射**：`SSE_TIMEOUT → STREAM_TIMEOUT`、`USER_REQUEST → STREAM_CANCELLED`、其余 `STREAM_PROCESSING_FAILED`；`CLIENT_DISCONNECTED` 与 `SEND_FAILURE` 不再尝试写错误帧（连接已不可用）。下游异常原文只进入日志边界，不进入帧；真实 HTTP 用例以 `SECRET_DB_DETAIL` 验证帧内不含内部细节。
- **清理幂等**：`finishStream` 以 `context.cleanupOnce(...)` 为唯一入口，取消心跳/截止、从 `activeStreams` 移除、按需 `finishEmitter`，最后 `signalTermination()` / `publishTermination()` 并回报 `StreamRunOutcome`。`cleanupCount` 在 HTTP 场景 6 的 8 条流上恒为 `1`，`double_cleanups=0`。
- **容器关闭竞态**：`finishEmitter` 与 `markTransportBrokenAndStop` 都会捕获 `IllegalStateException` 并忽略。原因是 Tomcat 在客户端突发 RST 时可能已先触发 `AsyncListener.onError` 并回收 `AsyncContext`，此时再 `complete()` / `completeWithError()` 会抛 `IllegalStateException`；这不是业务失败，重复抛出只会污染收尾路径。关闭 emitter 的动作放在独立虚拟线程，避免等待 Spring 内部写锁时占住看门狗或会话工作线程。
- **取消联动**：`cancelSession(sessionId, reason)` 遍历 `activeStreams` 对该会话的全部在途流 `requestStop(reason)`；控制器 `/cancel` 先调用它（`USER_REQUEST`），再持久化会话取消状态，保证「先阻止迟到写，再改状态」。
- **关闭**：`close()` 在 `lifecycleLock` 内置 `closed`，对所有在途流 `markTransportBrokenAndStop(..., CLIENT_DISCONNECTED, "SSE_TRANSPORT_CLOSED")` 并 `watchdogScheduler.shutdown()`；关闭后新 `stream(...)` 抛 `IllegalStateException`。

### 3.4 反脏写栅栏（`ConversationRunGuard` + 存储/门面）

- **线程级绑定**：`ConversationRunGuard.bind(context)` 把当前运行的 `AgentRunContext` 放进 `ThreadLocal`，返回的 `AutoCloseable` 在退出时恢复外层运行或移除绑定——线程池会复用线程，不能留下上一轮的上下文。
- **判定口径**：`isCurrentRunStopped()` 为真当且仅当当前线程已中断，或上下文 `isStopRequested()`，或 `state().isTerminal()`；`requireActiveRun()` 抛 `CancellationException("会话运行已停止，拒绝写入")`。
- **匿名路径显式事务**：`JdbcConversationStore.updateActive(...)` 在 `guardWrite`（非 `CANCELLED` 的成功写入）且连接仍为自动提交时执行 `setAutoCommit(false)`，把「取连接 → 等待 `UPDATE ... RETURNING` 行锁 → 提交」放进显式事务。`executeQuery()` 返回后、`connection.commit()` 之前再次调用 `ConversationRunGuard.requireActiveRun()`：若等待 PG 行锁期间收到取消或超时，就抛 `CancellationException` 并由 `rollbackQuietly` 回滚本次未提交变更，避免提交脏写。非守卫写入与 `CANCELLED` 取消保持原自动提交语义，避免取消本身被回滚。
- **回滚失败不得隐式提交**：`updateActive` 用 `transactionEnded` 记录事务是否**确定**结束。`rollbackQuietly(...)` 返回 `boolean`（回滚成功或连接本就自动提交时为 `true`，回滚抛 `SQLException` 时为 `false` 并把异常挂到主异常）。`finally` 只在 `guardWrite && previousAutoCommit && transactionEnded` 时恢复 `connection.setAutoCommit(true)`；若回滚失败却切回自动提交，JDBC 驱动会隐式提交仍未结束的事务，等于把刚拒绝的脏写又写回去。mock JDBC 用例 `ConversationStoreContractTest#jdbcUpdateActiveDoesNotRestoreAutoCommitWhenRollbackFails` 断言 `commit()` 与 `setAutoCommit(true)` 均未发生。
- **JDBC 跨线程（受控路径）**：JDBC 执行线程不会继承会话线程的 `ThreadLocal`，所以 `JdbcConversationStore.ownedUpdate(...)` 用 `ConversationRunGuard.captureCheck()` 在提交前把运行引用带到事务线程，并在 `Mutation.SAVE/CLEAR` 执行 SQL 前 `checkRun.run()`；`result.next()` 成功后、返回 `UPDATED` 前再 `checkRun.run()` 一次，作为覆盖「已在 PG 行锁上等待、解锁后才发现运行已停止」窗口的纵深防御。`Mutation.CANCEL` 刻意跳过该检查：取消本身必须在已请求停止后仍能落库，否则会话会卡在 `ACTIVE`。
- **精确失败码不被改写**：`ownedUpdate` 的 `catch (ConversationStoreFailure aborted)` 只在 `mutation != Mutation.CANCEL && aborted.code() == ConversationStoreFailure.Code.STORE_UNAVAILABLE` 时重跑 `checkRun.run()`；`WRITE_UNCONFIRMED` 等精确语义必须原样上抛，不能被误翻译成「运行已停止」。
- **取消结果语义**：`ownedUpdate` 的 `Mutation.CANCEL` 成功时返回 `StoreResult.Outcome.CANCELLED`，而不是匿名路径此前复用的 `UPDATED`；`cancel(...)` 的匿名 SQL 也显式返回 `CANCELLED`。真实 PG16 契约用例 `shouldCancelIdempotentlyWithoutRefreshingExpiry`（显式断言 `firstCancel.outcome() == CANCELLED`）与 `shouldRejectLatePendingWriteAfterCancellationByItsOldRevision` 锁定该语义。
- **内存实现**：`InMemoryConversationStore.updateActive(...)` 在每次 CAS 替换前重查 `ConversationRunGuard.requireActiveRun()`，避免读到旧快照后提交迟到作答。
- **门面与流处理器**：`LocalPreviewConversationFacade.sendMessage` 在下游调用前后各查一次运行态；下游忽略中断并返回时，第二次检查会阻止把这轮作答计入遥测。`ConversationStreamProcessor` 在 `accepted/reply/complete` 每个写出点前检查运行态，确保「作答已返回但已被停止」不会继续发成功帧。
- **作用域**：`SseConversationStreamer.runStream` 用 `try (var ignored = ConversationRunGuard.bind(context))` 包住整轮处理；`finally` 里先 `Thread.interrupted()` 清中断位，再决定是否补发错误帧、`finishUnlessStopped(...)` 或 `finish(CANCELLED)`，最后 `finishStream`。

### 3.5 验证落点

- [`SseConversationLifecycleHttpTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/web/streaming/SseConversationLifecycleHttpTest.java)：在 `127.0.0.1:0` 启动真实嵌入式 Tomcat，用真实 `HttpClient` 与裸 `Socket`（`SO_LINGER=0`）驱动生产控制器、流适配器、会话域服务与回答链路，6 个场景固定顺序并在 `@AfterAll` 打印真实测量的 `P2_SSE_METRIC`。场景 5A 使用真正的单线程有界 `ThreadPoolExecutor`（`ArrayBlockingQueue(1)` + `AbortPolicy()`），并在不可中断发送虚拟线程仍阻塞时提交后续 `"slot-reused"` 任务，直接证明工作槽位已归还。
- [`SseConversationStreamerLifecycleTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/web/streaming/SseConversationStreamerLifecycleTest.java)：同 JVM 直连 `EventSender`，覆盖「心跳先于结构化超时且无迟到 reply」「用户取消阻止迟到 `savePending` 与遥测」「慢消费者不阻塞发送仍释放工作线程」「断连不再尝试下一帧」「业务异常安全载荷」「执行器拒绝后清理且关闭后拒绝新流」「`complete` 后并发取消不得补发第二个终止 `error` 帧」「`asyncDispatchInterceptor` 在 `afterConcurrentHandlingStarted` 前阻塞首帧、未分派即 `afterCompletion` 时干净中止」「错误帧查库吞掉中断仍在发送超时内释放并复用工作槽（放行慢查库后 `sendCalls == 1`、帧序列仍为 `["accepted"]`）」共 9 例。
- [`ZhkuLocalPreviewStreamingConfigurationTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/web/streaming/ZhkuLocalPreviewStreamingConfigurationTest.java)：关闭开关不注册流 bean、全开时单例、`heartbeat-interval-millis=80` / `send-timeout-millis=150` 正确绑定且缺省保留默认值，并验证 `zhkuLocalPreviewStreamingMvcConfigurer` 注册异步分派拦截器。
- [`ConversationStoreContractTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/conversation/ConversationStoreContractTest.java)：mock JDBC 用例 `jdbcUpdateActiveDoesNotRestoreAutoCommitWhenRollbackFails` 锁定「回滚失败后不得恢复自动提交」。
- [`JdbcConversationStoreContractTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/conversation/JdbcConversationStoreContractTest.java) / [`OwnedJdbcConversationStoreContractTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/conversation/OwnedJdbcConversationStoreContractTest.java)：在真实 PG16 上用 `pg_stat_activity` 观察行锁等待，分别锁定匿名 `updateActive` 的 post-`UPDATE` 未提交事务回滚、受控 `ownedUpdate` 的 pre-`UPDATE` `captureCheck()` 拒绝，以及 `Mutation.CANCEL` 的豁免语义。

**门禁与 PG16 实测**：7 类定向套件 `48/48`（`ZhkuLocalPreviewConversationControllerTest` 11、`ZhkuLocalPreviewStreamingConfigurationTest` 3、`SseConversationLifecycleHttpTest` 6、`SseConversationStreamerLifecycleTest` 9、`ConversationStreamProcessorTest` 2、`LocalPreviewTelemetryWiringTest` 5、`ConversationStoreContractTest` 12），Maven 总耗时 `27.239 s`；clean 后默认离线门禁 agent-runtime `5` suites / `42` tests + knowledge `229` suites / `1,776` tests = `1,818`，0 失败/错误/跳过；核心回归 `348` tests / `21` criteria；Python 单元测试 `162/162`（`55.425s`）；真实一次性 PG16 `--preset core` `4/4` 类 `25/25`（`19,216 / 19,730 / 25,503 / 19,994 ms`），`JdbcConversationStoreContractTest` `1/1` 类 `13/13`（`zhkuagent_rulecheck_e2e`，`19,695ms`），`OwnedJdbcConversationStoreContractTest` `1/1` 类 `10/10`（`zhkuagent_run_archive_e2e`，Surefire 类耗时 `4.558 s`、Maven 总耗时 `21.658 s`，日志含 `ARCHIVE_E2E_PG16_CONTAINER_CREATED` / `ARCHIVE_E2E_PG16_READY` / `CONTAINER_REMOVED_CONFIRMED` / `ARCHIVE_E2E_PG16_CLEANUP_CONFIRMED`）。

### 3.6 HTTP 套件为何用 `InMemoryConversationStore` 包装器

`SseConversationLifecycleHttpTest` 用 `RecordingConversationStore` 包装 `InMemoryConversationStore`，只观察「谁在何时尝试写、是否被运行守卫拒绝、是否在已停止运行里真正落库」。这样传输/取消/脏写边界与数据库可用性解耦；`JdbcConversationStore`（含 `ConversationRunGuard` 与 `Mutation.CANCEL → Outcome.CANCELLED`）由真实 PG16 上的 `JdbcConversationStoreContractTest` `13/13` 与 `OwnedJdbcConversationStoreContractTest` `10/10` 分别锁定。**尚未验证**的是「PG16 存储 + 完整 `SseConversationStreamer` 同时跑在一条真实 HTTP 流里」。

**PG16 覆盖必须按下列分工引用，不能夸大**：

- 匿名契约 `JdbcConversationStoreContractTest`（`13/13`）的 `shouldRollbackAnonymousPendingWriteWhenRunStopsWhileWaitingOnRowLock` 让 **`UPDATE` 语句本身** 在 PG 行锁上等待（`pg_stat_activity` 可见 `Lock`），停止后 `executeQuery()` 返回、`commit()` 前的 `requireActiveRun()` 抛异常并回滚未提交变更——这是 post-`UPDATE` 回滚的直接证据。
- 受控契约 `OwnedJdbcConversationStoreContractTest`（`10/10`）的 `shouldBlockOwnedPendingWriteWhenRunStoppedWhileAllowingOwnedCancel` 在 `ownedState(... FOR UPDATE)` 的锁等待后，由 **`UPDATE` 之前** 的 `checkRun.run()` 拒绝写入，并验证停止后 `Mutation.CANCEL → Outcome.CANCELLED`。该用例**没有直接触发** `result.next()` 之后的第二次 `checkRun.run()`，那一条是纵深防御；不要把受控用例说成验证了 post-`UPDATE` 回滚。

### 3.7 基准口径与残余边界（必须按此引用）

**测试身份**：`base_commit=7700b7f61179c1e943eabfa7ca3806b7664be365`；`tracked_knowledge_diff_sha256=c10a7b899d4cbe018e7ee6b29de10e073433c1a2531c43b8da1415f18342b9b1`；未跟踪源文件哈希见 `metrics.json` 的 `untracked_source_file_sha256`（`ConversationRunGuard.java`、`SseConversationStreamerLifecycleTest.java`、`SseConversationLifecycleHttpTest.java`）。

**基线口径必须拆成两层，不能混写**：

1. **结构性前后对照（`7700b7f6` vs P2 候选）**：`7700b7f6` 没有心跳、没有按次发送超时、没有 `AgentRunContext` / `ConversationRunGuard` 反脏写栅栏、没有 `/cancel → 在途流` 联动、没有 `framesCompleted` 单终止帧不变量、没有异步分派屏障与 `aborting` 中止顺序、没有看门狗内延迟快照、没有回滚失败保护；匿名 `JdbcConversationStore.cancel` 返回通用 `UPDATED` 而非 `CANCELLED`。这是能力有/无的对照，不是同一实现上的开关消融。
2. **P2 候选的活体探测（同一实现内的故障注入）**：HTTP 场景 2–6 用忽略中断的下游/发送器制造断连、取消、超时、慢消费者与 8 路混合突发，结果是 `dirty_db_writes=0`、`dirty_telemetry_writes=0`、`leaked_active_streams=0`、`double_cleanups=0`；同 JVM 生命周期 9/9 与控制器/存储契约同时通过。由于 `7700b7f6` 版本的 `SseConversationStreamer` 缺少本次新增的生命周期观测钩子、心跳/发送超时构造器、异步分派屏障与 `ConversationRunGuard`，无法在旧提交上直接回放同一组探针，故不把它冒充为 measured baseline 消融。

**逐场景测量方法（不可省略）**：

- **结构化实测行（原始日志 `target/p2-targeted-7class.log`）**：`P2_SSE_METRIC first_event_latency_ms=28 heartbeats_observed=4 disconnect_release_ms=387 cancel_release_ms=6 timeout_release_ms=1218 slow_consumer_release_ms=162 dirty_db_writes=0 dirty_telemetry_writes=0 leaked_active_streams=0 double_cleanups=0 burst_total=8 burst_converged=8`。

- **场景 1（正常流）**：首轮澄清路径不调用 `ElectiveRetakeEvidenceFinder`，因此在 `beforeSavePending` 注入 `320ms` 延迟，强制心跳出现在作答窗口内；实测 `first_event_latency_ms=28`、`heartbeats_observed=4`，终态 `SUCCEEDED`、`cleanupCount=1`。
- **场景 2（突发断连）**：下游吞掉中断，`Socket` 以 `SO_LINGER=0` 直接 RST；心跳是唯一探测通道，`find` 静默 300ms 判定心跳循环已随 `STOP_REQUESTED` 退出，`disconnect_release_ms=387`；迟到 `savePending` 被守卫拒绝（`savePendingRejectedByGuard=1`），`dirty_writes=0`。客户端突发 RST 时 Tomcat 的 `AsyncListener.onError` 可能先回收 `AsyncContext`，这也是 `markTransportBrokenAndStop` / `sendWithTimeout` / `finishEmitter` 捕获并忽略 `IllegalStateException` 的真实容器竞态来源。
- **场景 3（显式取消）**：下游配合中断并快速返回，`/cancel` 后 `cancel_release_ms=6` 内收到 `STREAM_CANCELLED` / `USER_REQUEST` 结构化错误帧；迟到 `savePending` 被守卫或状态机拒绝，`dirty_db_writes=0`、`dirty_telemetry_writes=0`。
- **场景 4（超时）**：下游忽略中断 `1200ms`，应用截止 `250ms`，Servlet 兜底 `250 + 1000 = 1250ms`；`timeout_release_ms=1218` 同时反映 `1200ms` 不可中断桩完成与截止后 `STREAM_TIMEOUT` / `SSE_TIMEOUT` 错误帧；`ConversationRunGuard` 拒绝迟到 DB 写，`dirty_db_writes=0`。
- **场景 5A（慢消费者）**：包级 `EventSender` 钩子永久阻塞且忽略中断，`sendTimeoutMillis=150` 在 `slow_consumer_release_ms=162` 内释放有界工作槽（`activeStreamCount=0`）；本轮使用真正的 1 线程有界 `ThreadPoolExecutor`（`ArrayBlockingQueue(1)` + `AbortPolicy()`，不是 `Thread.ofVirtual()`），并在那条不可中断的发送虚拟线程仍阻塞于 `blocked` 时提交后续 `"slot-reused"` 任务且要求 2s 内完成，直接证明工作槽已归还并可复用。但 `outcome` 的等待不覆盖那条发送虚拟线程——它要等传输关闭或测试释放 `blocked` 闩锁才退出，因此这里不写「线程泄漏为 0」，只声明工作槽已归还。**场景 5B** 用真实 HTTP 验证业务异常只暴露 `STREAM_PROCESSING_FAILED` / `NONE`，帧内不含 `SECRET_DB_DETAIL`。
- **场景 6（8 路混合突发）**：`workerThreads=2`，按 `normal → cancel → disconnect → timeout` 分批推进，让 Tomcat 响应头（`accepted`）先提交，避免两条慢流同时占满两个工作槽；`burst_total=8`、`burst_converged=8`、`outcomeCount=8`、`double_cleanups=0`，只有 2 条正常流记遥测。

**残余边界**：未调用真实公网模型（`DASHSCOPE_API_KEY`），未做真实 WAN/浏览器取消与真实多实例 PG16 联合运行，未把 `JdbcConversationStore` 与完整 `SseConversationStreamer` 放进同一条 HTTP 流；这些项一律 `PENDING_ONLINE_EVAL`，不得由本包的毫秒数推断线上 SLA。

## 4. Rejected Rationale

- **否决方案 A（只用 `SseEmitter` 原生超时）**：原生超时只能在截止点关闭连接，无法解决「慢消费者阻塞工作线程」这一首要故障。`SseEmitter.send` 的阻塞发生在 `timeout` 到期之前，2 个工作线程被占满时后续请求连 `accepted` 都发不出；同时它不提供心跳、不联动 `/cancel`、不阻止迟到写。保留它等于保留四个缺陷，只换来零代码。
- **否决方案 B（整体重写为 WebFlux）**：响应式模型确实能自然处理背压，但代价是重写控制器、门面与阻塞 JDBC 访问，或引入线程池桥接把阻塞重新藏回去；还要替换既有的 Spring MVC 测试夹具与错误映射。对一个默认关闭的本机预览链路而言，迁移面、调试成本与回退风险都远高于收益，且没有在线数据证明必须付这笔架构成本。
- **否决「只把 `worker-threads` 调大」**：线程数只能推迟耗尽，不能阻止阻塞发送；慢消费者仍会逐个吃满槽位，且更大线程池会放大内存与 PG 连接竞争。场景 6 刻意用 `workerThreads=2` 证明正确性来自「按次发送超时 + 分阶段受理」，不是来自堆线程。
- **否决「只靠数据库 revision/状态机拦迟到写」**：revision 能拦住旧版本覆盖，但拦不住「同一 revision 的首次迟到 `savePending`」以及遥测旁路；而且它把业务正确性押在每次写入都恰好带对 revision 上。`ConversationRunGuard` 在写入入口直接以运行态拒绝，才是与传输终止一致的第一道防线。
- **不把 HTTP 套件的 `InMemoryConversationStore` 包装器冒充 PG16 集成**：该套件故意隔离传输/取消/脏写边界；PG16 的 `UPDATE ... RETURNING`、匿名 `UPDATE` 行锁等待回滚与 `Mutation.CANCEL` 语义由独立契约类 `JdbcConversationStoreContractTest` `13/13` 和 `OwnedJdbcConversationStoreContractTest` `10/10` 证明。把两者混写会制造「已在真实数据库上跑过完整 SSE」的假象。
- **不把受控契约的说成 post-`UPDATE` 回滚**：`OwnedJdbcConversationStoreContractTest` 的停止是在 `UPDATE` 之前由 `captureCheck()` 发现的，`result.next()` 后的第二次检查只是纵深防御；post-`UPDATE` 未提交事务回滚由匿名 `JdbcConversationStoreContractTest` 的 `pg_stat_activity` 用例直接证明。
- **不把场景 4 的 `timeout_release_ms=1218` 冒充纯超时开销**：它同时包含下游 `1200ms` 不可中断桩完成与截止后错误帧发送，不能减去 1200 后当作框架额外延迟，也不能作为线上超时 SLA。

## 5. Revisit Trigger

- 当真实 WAN/浏览器取消与网关空闲超时数据表明 `heartbeat-interval-millis=10000` 仍会被中间代理先断开，或心跳本身造成可观的移动端流量时，重新评估默认间隔与「仅在无业务帧时心跳」的策略。
- 当 `send-timeout-millis=5000` 在真实慢网络上误杀正常大帧（错误帧/长引用卡）时，按帧类型拆分发送预算，或改为可配置的按流预算，但必须先给出同 harness 的误杀率与恢复时间对照。
- 当工作线程长期满载、队列拒绝率不可忽略时，评估有界池扩容、按会话隔离配额，或把阻塞 JDBC 访问移出流工作线程；在此之前不得直接调大 `worker-threads` 掩盖问题。
- 当需要多实例部署时，`activeStreams` 与 `cancelSession` 只在单 JVM 内有效；跨实例取消必须与 ADR-015 的持久化取消意图/租约机制重新对齐，不能假设 `/cancel` 能触达另一实例的内存集合。
- 当真实 PG16 + 完整 `SseConversationStreamer` 的同链路 HTTP 压测可用时，补齐「数据库连接耗尽 + 慢消费者 + 取消」的三重叠加场景，并把 `dirty_db_writes` 的观测从包装器提升到真实存储。
- 当 SSE 契约需要新增事件类型或改变错误码时，先单独评审 `ConversationStreamEvent` 的只追加边界与前端消费方，不能由本 ADR 的传输实现私自扩展。

## 6. Evidence Links

- [实证报告](../evidence/sse-lifecycle-and-anti-dirty-write/report.md) · [指标 JSON](../evidence/sse-lifecycle-and-anti-dirty-write/metrics.json) · [用例对照](../evidence/sse-lifecycle-and-anti-dirty-write/cases.json)
- 一键复现（不涉及任何密钥；PG16 使用一次性临时库，避开共享演示库）：

```bash
# 1. P2 定向 7 类套件（实测 48/48，含真实嵌入式 Tomcat HTTP/Socket 6 场景）
mvn -B -pl knowledge \
  -Dtest=ZhkuLocalPreviewConversationControllerTest,ZhkuLocalPreviewStreamingConfigurationTest,SseConversationLifecycleHttpTest,SseConversationStreamerLifecycleTest,ConversationStreamProcessorTest,LocalPreviewTelemetryWiringTest,ConversationStoreContractTest test

# 2. ADR-017 默认离线门禁与核心回归（clean 后实测 42 + 1,776 = 1,818）
mvn -B -pl knowledge -am clean test
PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/verify_offline_gate.py \
  --agent-runtime-reports agent-runtime/target/surefire-reports \
  --knowledge-reports knowledge/target/surefire-reports \
  --min-agent-runtime 42 --min-knowledge 1700 --summary target/offline-gate-summary.json
PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/verify_core_regression.py \
  --reports knowledge/target/surefire-reports --summary target/core-regression-summary.json

# 3. 真实 PG16 一次性临时库（core 实测 4/4 类 25/25；匿名会话存储契约 1/1 类 13/13）
PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/run_tempdb_suite.py \
  --preset core --skip-compile --summary target/tempdb-adr023-core-summary.json
PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/run_tempdb_suite.py \
  --classes JdbcConversationStoreContractTest --skip-compile \
  --summary target/tempdb-adr023-conversation-summary.json

# 4. 受控契约必须使用 POSTGRES_DB=zhkuagent_run_archive_e2e：
#    ArchiveTestDatabase.dataSource() 会校验库名，不能复用 run_tempdb_suite.py 的 zhkuagent_rulecheck_e2e。
#    起一个一次性 tmpfs PG16 容器，跑完 1/1 类 10/10 后核对并 docker rm -f 该容器。
POSTGRES_DB=zhkuagent_run_archive_e2e mvn -B -pl knowledge -Ptest-tempdb \
  -Dtest=OwnedJdbcConversationStoreContractTest test
docker rm -f <该一次性容器ID>
```

本 ADR 不新增迁移：`V30` 不存在，`V1`–`V29` 与 `schemaVersion=3` 均保持。回退时关闭 `zhku.streaming.enabled` 即恢复「不注册任何流式后台线程」；`ConversationStreamEvent` 新增字段为只追加，旧 JSON 消费方不受影响。
