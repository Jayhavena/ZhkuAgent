package com.zhku.knowledge.ruleagent;

import java.util.Map;
import java.util.concurrent.Callable;
import org.slf4j.MDC;

/** 显式传递虚拟线程所需的轮次约束。trace_id 已包含在 MDC 快照中。 */
public final class RuleAgentExecutionContext {
    private final RuleAgentStopScope group = RuleAgentStopScope.child();
    private final RuleAgentRunDeadline.Snapshot deadline = RuleAgentRunDeadline.snapshot();
    private final RuleAgentProviderCallBudget.SupplementaryScope budget =
            RuleAgentProviderCallBudget.snapshotSupplementaryScope();
    private final Map<String, String> mdc = MDC.getCopyOfContextMap();

    private RuleAgentExecutionContext() {
    }

    public static RuleAgentExecutionContext capture() {
        return new RuleAgentExecutionContext();
    }

    public void start(String name, Runnable task) {
        group.start(name, task);
    }

    public static void finish(java.util.List<RuleAgentExecutionContext> batch) {
        for (var child : batch) child.stop();
        long until = RuleAgentRunDeadline.stageDrainUntil();
        for (var child : batch) child.group.drain(until, "stage");
    }

    public void stop() {
        group.stop();
    }

    public <T> Callable<T> wrap(Callable<T> task) {
        return () -> {
            try (var ignoredDeadline = deadline.bind();
                 var worker = group.bind();
                 var ignoredBudget = RuleAgentProviderCallBudget.bindSupplementaryScope(budget);
                 var ignoredTrace = RuleAgentTraceContext.bindSnapshot(mdc)) {
                RuleAgentRunDeadline.checkActive();
                return task.call();
            }
        };
    }
}
