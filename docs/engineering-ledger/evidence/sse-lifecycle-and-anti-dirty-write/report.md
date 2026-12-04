# SSE 生命周期心跳、按发送超时释放与反脏写栅栏实证

2026-12-04，Milestone 5（P2），Java 21、Spring Boot MVC `SseEmitter`、H2 兼容内存存储与专用一次性 PostgreSQL 16（`pgvector/pgvector:0.8.6-pg16-bookworm`）。本包验证：长连接 SSE 在正常、断连、取消、超时、慢消费者与混合突发下，能否按时释放工作线程、发出结构化终止帧，并拒绝任何迟到写。P2 前的 `7700b7f6` 没有心跳、没有按次发送超时、没有 `AgentRunContext` / `ConversationRunGuard` 反脏写栅栏，`/cancel` 也不联动在途流。

## 测试身份（Restated Source Identity）

| 项 | 值 |
| --- | --- |
| `base_commit` | `7700b7f61179c1e943eabfa7ca3806b7664be365` |
| `tracked_knowledge_diff_sha256` | `c10a7b899d4cbe018e7ee6b29de10e073433c1a2531c43b8da1415f18342b9b1` |
| `ConversationRunGuard.java` | `17d4343a1aa6ce75b6db5608307381f5c7b06338b63af4a92eacf0070c6f17ef` |
| `SseConversationStreamerLifecycleTest.java` | `62b3ce2f8626d9c67970adb9f537d21ff5e84ec45289119ed3a546212284882e` |
| `SseConversationLifecycleHttpTest.java` | `94c688e0034acdf017df4f78d7e259f4635d9184cfbdeba8a44a0af1399b3f5b` |

**基线口径**：`7700b7f6` 的「无心跳 / 无按次发送超时 / 无运行守卫 / 无取消联动 / 无单终止帧不变量 / 无异步分派屏障 / 匿名 `cancel` 返回 `UPDATED`」是**结构性前后对照**；P2 候选的活体探测是同一实现内的故障注入（下游或发送器忽略中断、迟到写）。`7700b7f6` 版本的 `SseConversationStreamer` 尚未提供本次新增的观测钩子、心跳/发送超时构造器、异步分派屏障与 `ConversationRunGuard`，无法在旧提交上直接回放同一组探针，因此本包不把候选毫秒数冒充 measured baseline 消融。

| 验证组件 | 实测观测结果 |
| --- | --- |
| P2 定向 7 类套件 | **48/48**：`ZhkuLocalPreviewConversationControllerTest` 11、`ZhkuLocalPreviewStreamingConfigurationTest` 3、`SseConversationLifecycleHttpTest` 6、`SseConversationStreamerLifecycleTest` 9、`ConversationStreamProcessorTest` 2、`LocalPreviewTelemetryWiringTest` 5、`ConversationStoreContractTest` 12；0 失败/错误/跳过，Maven 总耗时 `27.239 s`（原始日志 `target/p2-targeted-7class.log`）。 |
| 结构化实测行（真实 HTTP） | `P2_SSE_METRIC first_event_latency_ms=28 heartbeats_observed=4 disconnect_release_ms=387 cancel_release_ms=6 timeout_release_ms=1218 slow_consumer_release_ms=162 dirty_db_writes=0 dirty_telemetry_writes=0 leaked_active_streams=0 double_cleanups=0 burst_total=8 burst_converged=8`。 |
| 场景 1 正常流 | 首帧 `accepted` **28ms** 到达；在 `beforeSavePending` 注入 **320ms** 延迟后仍观测到 **4** 个心跳；随后 `reply`（`NEED_CLARIFICATION`、`revision=1`）与 `complete`，终态 `SUCCEEDED`、`cleanupCount=1`、`activeStreamCount=0`、零脏写。 |
| 场景 2 突发断连 | `Socket` 以 `SO_LINGER=0` 直接 RST：**387ms** 内释放；迟到 `savePending` 尝试 **1** 次并被守卫拒绝 **1** 次；会话保持 `ACTIVE`、`revision=0`、`pendingIntent=null`；`dirty_db_writes=0`、遥测写入 `0`；终态 `CANCELLED` / `CLIENT_DISCONNECTED`，`errorEventSent=false`。 |
| 场景 3 显式取消 | `/cancel` 后 **6ms** 内收到 `STREAM_CANCELLED` / `USER_REQUEST`；迟到 `savePending` 被运行守卫或 `CANCELLED` 状态机拒绝；`dirty_db_writes=0`、`dirty_telemetry_writes=0`；终态 `CANCELLED`、`cleanupCount=1`。 |
| 场景 4 超时 | 应用截止 **250ms**、Servlet 兜底 **1250ms**、下游忽略中断 **1200ms**；`timeout_release_ms=1218`，期间仍观测到 ≥1 心跳，错误帧 `STREAM_TIMEOUT` / `SSE_TIMEOUT`；迟到写被守卫拒绝 **1** 次，`dirty_db_writes=0`。 |
| 场景 5A 慢消费者 | 发送器永久阻塞且忽略中断，`sendTimeoutMillis=150` 在 **162ms** 释放有界工作槽（`worker_slot_released=true`、`activeStreamCount=0`）；工作池是真正的单线程有界 `ThreadPoolExecutor`（`ArrayBlockingQueue(1)` + `AbortPolicy()`，不是 `Thread.ofVirtual()`），测试在该发送虚拟线程仍阻塞于 `blocked` 闩锁时提交后续 `"slot-reused"` 任务并在 2s 内完成。终态 `CANCELLED` / `SEND_FAILURE`、`cleanupCount=1`、`errorEventSent=false`。**不声明 `leaked_threads=0`**：场景不等待那条不可中断的发送虚拟线程退出（它要等传输关闭或测试释放 `blocked` 闩锁）。 |
| 场景 5B 安全错误载荷 | 真实 HTTP 注入 `IllegalStateException("SECRET_DB_DETAIL")`：客户端只收到 `STREAM_PROCESSING_FAILED` / `NONE`，payload 不含内部细节；终态 `FAILED`、`cleanupCount=1`。 |
| 场景 6 并发突发 | 8 条流（`burst_total=8`）按 `normal → cancel → disconnect → timeout` 分批推进，`workerThreads=2`；`burst_converged=8`、`outcomeCount=8`、每条 `cleanupCount=1`、`double_cleanups=0`、`leaked_active_streams=0`、零脏写；仅 2 条正常流记遥测。 |
| 同 JVM 生命周期 | `SseConversationStreamerLifecycleTest` **9/9**：原 6 例 + `complete` 后并发取消不得补发第二个终止 `error` 帧、`asyncDispatchInterceptor` 在 `afterConcurrentHandlingStarted` 前阻塞首帧且未分派即 `afterCompletion` 时干净中止、错误帧查库即使吞掉中断也必须在发送超时内释放并复用工作槽（放行慢查库后断言 `sendCalls == 1` 且帧序列仍为 `["accepted"]`）。 |
| 配置装配 | `shouldBindHeartbeatAndSendTimeoutProperties`：`heartbeat-interval-millis=80` / `send-timeout-millis=150` 正确绑定；缺省保留 `10000` / `5000`；`zhku.streaming.enabled=false` 不注册流 bean；`zhkuLocalPreviewStreamingMvcConfigurer` 注册异步分派拦截器。 |
| 离线门禁 | clean 后 agent-runtime **5 suites / 42**（minRequired=42）+ knowledge **229 suites / 1,776**（minRequired=1700）= **1,818**，0 失败/错误/跳过；核心回归 **348 / 21** 通过。 |
| Python CI 单测 | `162` 项，`55.425s`，`OK`，0 失败/错误/跳过（原始日志 `target/p2-python-ci.log`）。 |
| PG16 `--preset core` | **4/4 类 25/25**，`cleanupConfirmed=true`：`KnowledgeSchemaTest` 1/`19,216 ms`、`RetrievalSchemaTest` 1/`19,730 ms`、`RuleAgentTaskReliabilityTempDbTest` 19/`25,503 ms`、`RuleHybridRetrievalTempDbTest` 4/`19,994 ms`。 |
| PG16 匿名会话存储契约 | `JdbcConversationStoreContractTest` **1/1 类 13/13**（`zhkuagent_rulecheck_e2e`）、`19,695 ms`、`cleanupConfirmed=true`；显式断言 `firstCancel.outcome() == CANCELLED`，并用真实 `pg_stat_activity` 证明 **`UPDATE` 本身** 在行锁上等待，停止后提交前的复查抛出 `CancellationException` 并回滚未提交事务。 |
| PG16 受控会话存储契约 | `OwnedJdbcConversationStoreContractTest` **1/1 类 10/10**（一次性 `zhkuagent_run_archive_e2e` 容器）、Surefire 类耗时 `4.558 s`、Maven 总耗时 `21.658 s`、`cleanupConfirmed=true`；日志直接记录了容器生命周期（`ARCHIVE_E2E_PG16_CONTAINER_CREATED cid_prefix=2c09d5bca114 port=35981`、`ARCHIVE_E2E_PG16_READY attempt=2 port=35981`、`CONTAINER_REMOVED_CONFIRMED cid_prefix=2c09d5bca114`、`ARCHIVE_E2E_PG16_CLEANUP_CONFIRMED`）；真实 PG16 锁等待后由 **`UPDATE` 之前** 的跨线程 `captureCheck()` 拒绝，以及停止后 `Mutation.CANCEL → Outcome.CANCELLED` 豁免。 |

## 改动清单（8 个修改 + 1 个新增生产文件；4 个修改 + 2 个新增测试文件；6 个文档；共 21 个文件）

生产文件（修改 8）：
`JdbcConversationStore.java`、`InMemoryConversationStore.java`、`LocalPreviewConversationFacade.java`、`ZhkuLocalPreviewConversationController.java`、`ConversationStreamEvent.java`、`ConversationStreamProcessor.java`、`SseConversationStreamer.java`、`ZhkuLocalPreviewStreamingConfiguration.java`。

生产文件（新增 1）：
`ConversationRunGuard.java`。

测试文件（修改 4 + 新增 2）：
`ConversationStoreContractTest.java`（+1 mock JDBC 回滚失败用例，共 12 例）、`ZhkuLocalPreviewStreamingConfigurationTest.java`（+1，共 3 例）、`JdbcConversationStoreContractTest.java`（+1 匿名行锁等待回滚用例，共 13 例）、`OwnedJdbcConversationStoreContractTest.java`（+1 受控 `captureCheck()` 拒绝 + `Mutation.CANCEL → CANCELLED` 用例，共 10 例）；`SseConversationLifecycleHttpTest.java`（新增，6 场景）、`SseConversationStreamerLifecycleTest.java`（新增，9 例）。

文档（6）：`ADR-023`、`metrics.json`、`cases.json`、`report.md`、`INDEX.md`、`STATUS.md`。

## 组件净收益拆解

- **心跳的净收益**：正常流在作答窗口内可见 4 个心跳，超时场景在错误帧前仍有心跳；客户端与网关能区分「仍在作答」与「已死连接」。代价是每条流至多一个心跳虚拟线程在途，由 `heartbeatInFlight` CAS 限流。
- **按次发送超时的净收益**：慢消费者从「永久占住 2 个工作槽之一」变为 **162ms** 内释放有界工作槽，且同一单线程池立即能服务后续任务；工作线程等待上限是 `2 × sendTimeoutMillis`，不依赖 `Socket` 响应中断。它没有提高吞吐，只是把「挂起」收敛为可观测的 `SEND_FAILURE`。
- **看门狗内快照查询的净收益**：`writeFrame` / `sendWithTimeout` 接收 `Supplier<ConversationStreamEvent>`，`sendErrorEvent` 与 `dispatchHeartbeat` 的 `processor.currentStateOrNull(...)` 在 `sendDeadline` 窗口内求值。否则错误帧的查库即使吞掉中断，也会在工作线程上越过发送超时，把已收敛的流重新拖住。`payloadSupplier.get()` 之后还会再次检查 `!sending.get() || transportBroken || emitterClosed || framesCompleted`，超时后才返回的快照不会再触发 `eventSender.send(...)`；用例在释放慢查库后断言 `sendCalls == 1`。
- **单终止帧不变量的净收益**：`complete` 在 `sendLock` 内写出成功后立刻置 `framesCompleted=true` 并取消 `deadline`/`heartbeat`；`deadline`、`cancelSession`、`sendErrorEvent`、`sendWithTimeout`、`runStream` 全部检查该标志，因此 `complete` 之后再到达的取消或截止只能收敛上下文终态，不会补发第二个终止 `error` 帧。
- **异步分派屏障的净收益**：`asyncDispatchInterceptor` + `AsyncDispatchGate` 让工作线程一直等到 `afterConcurrentHandlingStarted`（严格晚于 `ResponseBodyEmitter.initialize(handler)`）才写首帧，首批帧因此不会进入 `earlySendAttempts` 绕过 `sendTimeoutMillis` 看门狗；若 `afterCompletion` 在分派前到达，`completeWithoutDispatch()` 先用 `aborting` 标记执行 `abortAction`（`SEND_FAILURE`），再发布 `aborted=true` 并 `signalAll()`，消除了工作线程先看到 `aborted` 而收敛成 `FAILED/NONE` 的终态竞争。`Runnable::run`、同步调用线程与未装配拦截器的单元测试会跳过该屏障。
- **取消/断连联动的净收益**：`/cancel` 后 **6ms** 发出结构化错误帧，断连后 **387ms** 释放；两者都在返回路径上把迟到写拒掉（`dirty_db_writes=0`、`dirty_telemetry_writes=0`），而旧实现只能依赖 revision 偶然拦住。传输终止统一走 `markTransportBrokenAndStop()`，它先 `requestStop(reason)` 再置 `transportBroken=true`，因此从 `AsyncDispatchGate.awaitDispatched()` 醒来的工作线程第一时间就能看到「已停止」，不会误收敛成 `FAILED/NONE`。
- **反脏写栅栏的净收益**：场景 2/3/4/5/6 覆盖「下游忽略中断后仍尝试写」的五种路径，迟到 `savePending` 均被拒绝且会话状态未被污染；`ConversationRunGuard.captureCheck()` 解决了 JDBC 执行线程不继承 `ThreadLocal` 的问题，并在 `result.next()` 后再检查一次，覆盖「已在 PG 行锁上等待、解锁后才发现运行已停止」的窗口。匿名 `updateActive` 另用显式事务（`setAutoCommit(false)` when `guardWrite`）在 `commit()` 前复查运行态并回滚，避免行锁等待期间的取消变成脏写；`Mutation.CANCEL` 是唯一豁免，保证取消本身仍能落库。
- **回滚失败保护的净收益**：`rollbackQuietly(...)` 返回 `boolean`，`updateActive` 只在 `transactionEnded=true` 时才在 `finally` 恢复 `setAutoCommit(true)`。若回滚失败却切回自动提交，JDBC 会把仍未结束的事务隐式提交，等于把刚拒绝的脏写又写回去；mock JDBC 用例锁定 `commit()` 与 `setAutoCommit(true)` 都绝不发生。
- **失败码保真的净收益**：`ownedUpdate` 的 `catch (ConversationStoreFailure aborted)` 只在非 `CANCEL` 且 `code() == STORE_UNAVAILABLE` 时重跑 `checkRun.run()`，因此 `WRITE_UNCONFIRMED` 等精确失败码不会被误翻译成取消。
- **清理幂等的净收益**：8 路混合突发 `double_cleanups=0`、`leaked_active_streams=0`，`cleanupOnce` 把「取消定时器、移除 activeStreams、关闭 emitter、发布终态」压成唯一入口，避免取消与自然完成竞态重复收尾。
- **延迟口径（必须按此引用）**：`timeout_release_ms=1218` 同时包含下游 `1200ms` 不可中断桩完成与截止后错误帧发送，不能减去 1200 当作框架额外开销；`cancel_release_ms=6`、`disconnect_release_ms=387`、`slow_consumer_release_ms=162` 都是回环环境测量，不是 WAN SLA。

## 加固的不变量

- **默认零后台线程**：`zhku.local-preview.enabled` 与 `zhku.streaming.enabled` 必须同时为真；关闭时上下文不注册 `SseConversationStreamer`。
- **`SseEmitter` 返回类型不可擦除**：控制器保留 `ResponseEntity<SseEmitter>`，否则 Spring 退回普通消息转换器并在 SSE 协商时稳定 500。
- **Servlet 超时只作兜底**：emitter 超时为 `timeoutMillis + 1000L`，应用层先发 `STREAM_TIMEOUT`，避免容器先关闭连接导致错误帧丢失。
- **单终止帧**：`framesCompleted` 在 `sendLock` 内与 `complete` 同步置位并取消定时器；所有终止路径都检查它，`complete` 之后绝不写第二个 `error` 帧。
- **异步首帧受看门狗约束**：`asyncDispatchInterceptor` + `AsyncDispatchGate` 只在 `afterConcurrentHandlingStarted` 后放行首帧，避免 `earlySendAttempts` 绕过发送超时；未分派即结束则先写 `SEND_FAILURE` 再发布 `aborted`，工作线程稳定收敛为 `CANCELLED/SEND_FAILURE`。
- **错误帧查询也在看门狗内**：错误/心跳负载用 `Supplier` 延迟到 `sendDeadline` 窗口内求值，查库阻塞不能把工作线程留在超时之外；`payloadSupplier.get()` 返回后还会再查一次发送/传输/完成标志，已超时的快照不会落成迟到帧。
- **传输终止先发布停止再置坏**：`markTransportBrokenAndStop()` 先 `context.requestStop(reason)` 再 `transportBroken.set(true)`；顺序反过来时，从 `awaitDispatched()` 醒来的工作线程可能先看到「传输坏」而运行态仍是 `RUNNING`，从而把正常中止误判成 `FAILED/NONE`。
- **错误帧不泄露内部细节**：下游异常只映射为固定 `STREAM_PROCESSING_FAILED`，真实 HTTP 以 `SECRET_DB_DETAIL` 验证帧内不含原文。
- **取消先于状态落库**：控制器先 `cancelSession(USER_REQUEST)` 阻止迟到写，再 `facade.cancelConversation(...)`；`Mutation.CANCEL` 是唯一豁免运行守卫的写，否则取消本身无法落库。
- **行锁等待不提交脏写**：匿名 `updateActive` 在 `guardWrite` 时用显式事务，`executeQuery()` 后、`commit()` 前复查 `ConversationRunGuard.requireActiveRun()`；受控 `ownedUpdate` 在 `result.next()` 后再 `checkRun.run()`。匿名路径的 post-`UPDATE` 回滚由真实 PG16 的 `pg_stat_activity` 用例直接锁定。
- **回滚失败绝不隐式提交**：`transactionEnded` 只在回滚成功或事务已正常结束时为真；`finally` 仅在 `guardWrite && previousAutoCommit && transactionEnded` 时恢复自动提交。
- **精确失败码不被改写**：`ownedUpdate` 的 catch 仅对 `STORE_UNAVAILABLE` 重跑运行检查，`WRITE_UNCONFIRMED` 原样上抛。
- **清理只执行一次**：`context.cleanupOnce(...)` 保证取消、断连、超时、自然完成只收尾一次；`StreamRunOutcome.cleanupCount` 在全部场景为 1。
- **契约只追加**：`ConversationStreamEvent` 新增 `errorCode` / `stopReason` 为尾部字段，旧构造器保留，既有 JSON 消费方不受影响；无新 DDL，`schemaVersion=3` 不变。

## PG16 覆盖的精确分工

- **匿名契约（`JdbcConversationStoreContractTest` 13/13，`zhkuagent_rulecheck_e2e`）**：`shouldRollbackAnonymousPendingWriteWhenRunStopsWhileWaitingOnRowLock` 让 **`UPDATE` 语句本身** 在 PostgreSQL 行锁上等待（`pg_stat_activity` 可见 `Lock`），停止请求到达后放锁，`executeQuery()` 返回、`commit()` 之前的 `requireActiveRun()` 抛出 `CancellationException`，未提交变更被回滚，行保持 `ACTIVE` / `revision=0`。这是 post-`UPDATE` 未提交事务回滚的直接证据。
- **受控契约（`OwnedJdbcConversationStoreContractTest` 10/10，`zhkuagent_run_archive_e2e`）**：`shouldBlockOwnedPendingWriteWhenRunStoppedWhileAllowingOwnedCancel` 持有真实 `FOR UPDATE` 行锁，`ownedUpdate` 先执行 `ownedState(... FOR UPDATE)` 并在锁上等待；放锁后，**`UPDATE` 执行之前** 的 `checkRun.run()`（来自跨线程 `captureCheck()`）发现运行已停止并拒绝；同一已停止上下文随后执行 `Mutation.CANCEL`，返回 `Outcome.CANCELLED`、`status=CANCELLED`、`revision=1`，证明取消豁免。
- **不要夸大**：受控用例中停止是在 `UPDATE` 之前被发现的，因此 `ownedUpdate` 在 `result.next()` 之后的第二次 `checkRun.run()` 属于纵深防御，**不是该测试直接触发的分支**。post-`UPDATE` 回滚由匿名用例直接证明，不能把两者混写成「受控路径也验证了 post-`UPDATE` 回滚」。

## 未验证边界（诚实声明）

- **HTTP 套件的存储替身**：`SseConversationLifecycleHttpTest` 用 `RecordingConversationStore` 包装 `InMemoryConversationStore`，只验证传输/取消/脏写边界；`JdbcConversationStore`（含 `ConversationRunGuard`、匿名行锁等待回滚与 `Mutation.CANCEL → Outcome.CANCELLED`）由真实 PG16 契约类 `JdbcConversationStoreContractTest` `13/13`（`zhkuagent_rulecheck_e2e`）与 `OwnedJdbcConversationStoreContractTest` `10/10`（`zhkuagent_run_archive_e2e`）分别验证。**尚未验证**「PG16 存储 + 完整 `SseConversationStreamer` 同跑一条真实 HTTP 流」。
- **受控契约的库名约束**：`OwnedJdbcConversationStoreContractTest` 必须用 `POSTGRES_DB=zhkuagent_run_archive_e2e`，因为 `ArchiveTestDatabase.dataSource()` 会校验库名路径，不能复用 `run_tempdb_suite.py` 默认的 `zhkuagent_rulecheck_e2e`；本轮用一次性 tmpfs 容器并在运行后核对 `docker rm -f`。
- **场景 5A 的线程口径**：`slow_consumer_release_ms=162` 证明有界工作槽已归还（`activeStreamCount=0`）并可被后续 `"slot-reused"` 任务复用，并不等待不可中断的发送虚拟线程终止；该线程要等传输关闭或测试释放 `blocked` 闩锁才退出，因此只报告 `worker_slot_released=true`，不报告 `leaked_threads=0`。该场景用 `ArrayBlockingQueue(1)` + `ThreadPoolExecutor.AbortPolicy()`，队列真正有界，避免无界或大缓冲掩盖槽位回收。
- **在线模型与真实客户端**：未调用真实公网 LLM（`DASHSCOPE_API_KEY`），未做真实 WAN 浏览器取消、真实丢包/代理空闲超时；所有在线/广域网项标 `PENDING_ONLINE_EVAL`。
- **多实例**：`activeStreams` 与 `cancelSession` 只在单 JVM 内存内有效；跨实例取消未与本包的传输层联调，不能据此外推多实例行为。
- **压测规模**：场景 6 是有界的 8 会话、2 工作线程突发，不是长稳压测或高并发容量结论；未在远端 GitHub Actions Runner 复跑。
- **超时口径**：场景 4 的 `1210ms` 包含不可中断下游的 `1200ms` 完成时间，不能作为线上超时延迟或框架开销承诺。
- **容器竞态**：`finishEmitter` / `markTransportBrokenAndStop` 捕获 `IllegalStateException` 是对 Tomcat `AsyncListener` 回收 `AsyncContext` 的防御；本包用突发断连场景间接覆盖，未做容器版本矩阵。

## 复现

```bash
# 1. P2 定向 7 类套件（实测 48/48，含真实嵌入式 Tomcat HTTP/Socket 6 场景）
mvn -B -pl knowledge \
  -Dtest=ZhkuLocalPreviewConversationControllerTest,ZhkuLocalPreviewStreamingConfigurationTest,SseConversationLifecycleHttpTest,SseConversationStreamerLifecycleTest,ConversationStreamProcessorTest,LocalPreviewTelemetryWiringTest,ConversationStoreContractTest test

# 2. 默认离线门禁与核心回归（clean 后实测 42 + 1,776 = 1,818）
mvn -B -pl knowledge -am clean test
PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/verify_offline_gate.py \
  --agent-runtime-reports agent-runtime/target/surefire-reports \
  --knowledge-reports knowledge/target/surefire-reports \
  --min-agent-runtime 42 --min-knowledge 1700 --summary target/offline-gate-summary.json
PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/verify_core_regression.py \
  --reports knowledge/target/surefire-reports --summary target/core-regression-summary.json

# 3. Python CI 单测（实测 162/162，55.425s）
PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s knowledge/scripts/tests -v

# 4. 真实 PG16 一次性临时库（core 4/4 类 25/25；匿名会话存储契约 1/1 类 13/13）
PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/run_tempdb_suite.py \
  --preset core --skip-compile --summary target/tempdb-adr023-core-summary.json
PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/run_tempdb_suite.py \
  --classes JdbcConversationStoreContractTest --skip-compile \
  --summary target/tempdb-adr023-conversation-summary.json

# 5. 受控契约必须使用 POSTGRES_DB=zhkuagent_run_archive_e2e（ArchiveTestDatabase.dataSource() 校验库名），
#    起一次性 tmpfs PG16 容器跑 1/1 类 10/10，完成后核对并 docker rm -f。
POSTGRES_DB=zhkuagent_run_archive_e2e mvn -B -pl knowledge -Ptest-tempdb \
  -Dtest=OwnedJdbcConversationStoreContractTest test
docker rm -f <该一次性容器ID>
```

本包不含任何密钥、口令或隐私数据；全部离线项使用确定性夹具与回环 HTTP，PG16 使用一次性临时库并确认清理。回退时关闭 `zhku.streaming.enabled` 即恢复「不注册任何流式后台线程」。
