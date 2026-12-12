package com.zhku.knowledge.ruleagent;

import static com.zhku.knowledge.ruleagent.RuleAgentEvalBatchCli.JSON;
import static com.zhku.knowledge.ruleagent.RuleAgentEvalBatchCli.writeAtomic;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zhku.agent.agent.runtime.AgentRunContext;
import com.zhku.agent.agent.runtime.AgentStopReason;
import com.zhku.knowledge.ruleagent.RuleAgentEvalBatchCli.Options;
import com.zhku.knowledge.retrieval.structured.DiskEmbeddingCacheClient;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;

/** 各题共享同一调用计数器和单调时钟。终止后只允许在新目录发起剩余题目。 */
final class EvalBatchRun {
    private EvalBatchRun() {}

    static int run(Options options, List<JsonNode> cases, RuleAgentProviderCallBudget budget,
                   BiFunction<JsonNode, AgentRunContext, ObjectNode> evaluate) throws IOException {
        return run(options, cases, budget, null, evaluate);
    }

    static int run(Options options, List<JsonNode> cases, RuleAgentProviderCallBudget budget,
                   DiskEmbeddingCacheClient cache,
                   BiFunction<JsonNode, AgentRunContext, ObjectNode> evaluate) throws IOException {
        Path results = Files.createFile(options.out().resolve("results.jsonl"));
        Path stop = options.out().resolve("STOP");
        long started = System.nanoTime();
        long duration = TimeUnit.SECONDS.toNanos(options.seconds());
        StringBuilder lines = new StringBuilder();
        String reason = "COMPLETED";
        int completed = 0;
        int errors = 0;
        int consecutiveErrors = 0;
        try (var watcher = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().daemon().name("eval-stop").factory())) {
            for (var item : cases) {
                long elapsed = System.nanoTime() - started;
                long charged = options.tokens().snapshot().consumed();
                int spent = budget.snapshot().consumed();
                if (Files.exists(stop)) reason = "STOPPED";
                else if (elapsed >= duration) reason = "TIME_LIMIT";
                else if (spent >= options.maxCalls()) reason = "CALL_LIMIT";
                else if (elapsed >= duration / 5 * 4 || spent * 5 >= options.maxCalls() * 4) reason = "SOFT_LIMIT";
                if (!"COMPLETED".equals(reason)) break;

                var context = AgentRunContext.create(item.get("question").asText());
                var deadline = new RuleAgentRunDeadline(context,
                        Duration.ofNanos(Math.min(duration - elapsed, RuleAgentRunDeadline.DEFAULT.toNanos())));
                long before = System.nanoTime();
                ObjectNode row;
                try (var ignored = deadline.start()) {
                    var check = watcher.scheduleWithFixedDelay(() -> {
                        if (Files.exists(stop) && context.requestStop(AgentStopReason.USER_REQUEST))
                            deadline.interruptWorker();
                    }, 0, 100, TimeUnit.MILLISECONDS);
                    try {
                        row = evaluate.apply(item, context);
                    } finally {
                        check.cancel(false);
                    }
                } catch (CancellationException stopped) {
                    row = EvalBatchCase.error(Files.exists(stop) ? "STOPPED" : "TIME_LIMIT");
                } catch (RuntimeException failure) {
                    row = EvalBatchCase.error(RuleAgentTokenBudget.isExhaustion(failure) ? "TOKEN_LIMIT"
                            : RuleAgentProviderCallBudget.isExhaustion(failure)
                            ? "CALL_LIMIT" : "EXECUTION_ERROR");
                } finally {
                    if (deadline.interruptedWorker()) Thread.interrupted();
                }

                var stats = budget.snapshot();
                var usage = options.tokens().snapshot();
                row.put("caseId", item.path("caseId").asText());
                row.withObject("/metrics").put("calls", stats.consumed() - spent)
                        .put("chargedTokens", usage.consumed() - charged)
                        .put("latencyMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - before));
                lines.append(JSON.writeValueAsString(row)).append('\n');
                // 评测集规模较小，按题原子发布前缀，取消或断电不让轮询端读到半行 JSON。
                writeAtomic(results, lines.toString());
                completed++;
                // 质量错误必须保留给逐题比较，只有基础设施连续失败或达到最小样本量才熔断。
                if ("ERROR".equals(row.path("status").asText())) {
                    errors++;
                    consecutiveErrors++;
                } else {
                    consecutiveErrors = 0;
                }
                if (Files.exists(stop)) reason = "STOPPED";
                else if (System.nanoTime() - started >= duration) reason = "TIME_LIMIT";
                else if (usage.rejected() > 0 || usage.remaining() == 0 && completed < cases.size())
                    reason = "TOKEN_LIMIT";
                else if (stats.remaining() == 0 && (stats.rejected() > 0 || completed < cases.size()))
                    reason = "CALL_LIMIT";
                else if (consecutiveErrors >= 3 || (completed >= 5 && errors * 10 > completed))
                    reason = "CIRCUIT_OPEN";
                if (!"COMPLETED".equals(reason)) break;
            }
        }
        var cacheStats = cache == null ? null : cache.stats();
        var embeddingCache = Map.of("enabled", cache != null, "hits", cache == null ? 0 : cacheStats.cacheHits(),
                "misses", cache == null ? 0 : cacheStats.cacheMisses());
        writeAtomic(options.out().resolve("summary.json"), JSON.writeValueAsString(Map.of(
                "reason", reason, "completed", completed, "calls", budget.snapshot().consumed(),
                "tokenBudget", options.tokens().toAuditMap(), "embeddingCache", embeddingCache)));
        return "COMPLETED".equals(reason) ? 0 : 1;
    }
}
