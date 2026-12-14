package com.zhku.knowledge.ruleagent;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** 单轮串行步骤，耗时表示实际进入过的操作，成功与否以校验和工具审计为准。 */
final class RuleRunTrace {
    enum Stage { CONTEXT, RETRIEVE, PLAN, TOOL, GENERATE, REWRITE, VERIFY }
    record Step(Stage stage, long ms) {}

    private final List<Step> steps = new ArrayList<>();

    Scope start(Stage stage) {
        long start = System.nanoTime();
        return () -> steps.add(new Step(stage, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)));
    }

    List<Step> snapshot() {
        return List.copyOf(steps);
    }

    interface Scope extends AutoCloseable {
        @Override void close();
    }
}
