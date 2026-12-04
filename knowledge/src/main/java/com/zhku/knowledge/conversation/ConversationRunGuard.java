package com.zhku.knowledge.conversation;

import com.zhku.agent.agent.runtime.AgentRunContext;

import java.util.Objects;
import java.util.concurrent.CancellationException;

/** 将会话写入边界关联到当前执行线程上的异步运行。 */
public final class ConversationRunGuard {

    private static final ThreadLocal<AgentRunContext> CURRENT = new ThreadLocal<>();

    private ConversationRunGuard() {
    }

    public static AutoCloseable bind(AgentRunContext context) {
        AgentRunContext previous = CURRENT.get();
        CURRENT.set(Objects.requireNonNull(context));
        // 线程会被池复用，退出作用域时必须恢复外层运行或移除绑定。
        return () -> {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        };
    }

    public static boolean isCurrentRunStopped() {
        return isStopped(CURRENT.get());
    }

    private static boolean isStopped(AgentRunContext context) {
        return Thread.currentThread().isInterrupted()
                || (context != null && (context.isStopRequested() || context.state().isTerminal()));
    }

    static Runnable captureCheck() {
        // JDBC 执行线程不会继承会话线程的 ThreadLocal，只为本次更新传递运行引用。
        AgentRunContext context = CURRENT.get();
        return () -> requireActiveRun(context);
    }

    public static void requireActiveRun() {
        requireActiveRun(CURRENT.get());
    }

    private static void requireActiveRun(AgentRunContext context) {
        if (isStopped(context)) {
            throw new CancellationException("会话运行已停止，拒绝写入");
        }
    }
}
