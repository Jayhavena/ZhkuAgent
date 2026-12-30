package com.zhku.knowledge.ruleagent;

import static com.zhku.knowledge.ruleagent.RuleAgentEvalBatchCli.JSON;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zhku.agent.agent.runtime.AgentRunContext;
import com.zhku.knowledge.retrieval.structured.CrossReferenceLookupPort;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.RecallInspection;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.TimedRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalRequest;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Evidence;
import com.zhku.knowledge.ruleagent.RuleAgentContract.EvidenceRole;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskStatus;
import com.zhku.knowledge.ruleagent.RuleAgentRunner.Outcome;
import com.zhku.knowledge.ruleagent.RuleAgentTraceInspectCli.Settings;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** 只投影可复核的答案、引文与阶段指标。原始快照含会话和原文访问令牌，禁止整对象序列化。 */
record EvalBatchCase(Settings settings, EvalCorpus corpus,
                     BiFunction<RuleRetrievalRequest, Consumer<RecallInspection>, TimedRetrievalResult> retriever,
                     RuleChatClient chat, Predicate<Evidence> revalidate, RuleAgentProviderCallBudget budget,
                     RuleAgentTokenBudget tokens, CrossReferenceLookupPort crossRefLookup) {

    EvalBatchCase(Settings settings, EvalCorpus corpus,
                  BiFunction<RuleRetrievalRequest, Consumer<RecallInspection>, TimedRetrievalResult> retriever,
                  RuleChatClient chat, Predicate<Evidence> revalidate, RuleAgentProviderCallBudget budget,
                  RuleAgentTokenBudget tokens) {
        this(settings, corpus, retriever, chat, revalidate, budget, tokens, CrossReferenceLookupPort.NOOP);
    }

    ObjectNode evaluate(JsonNode item, AgentRunContext context) {
        String question = item.get("question").asText();
        var trace = new RuleAgentTraceInspection(false);
        var retrieved = new CopyOnWriteArrayList<RulePassage>();
        var reranked = new CopyOnWriteArrayList<RulePassage>();
        var scenario = EvalScenario.parse(item);
        var pipeline = new HybridOnlineRuleAgentPipeline(request -> {
            var response = retriever.apply(request, recall -> retrieved.addAll(recall.fusedParents()));
            reranked.addAll(response.result().passages());
            return response;
        }, chat, scenario.pipeline(settings.pipeline()), settings.embedding().model(), settings.rerank().model(),
                budget, tokens, crossRefLookup);
        // 金标、预期结论和参考答案都不得传给模型。
        var input = scenario.input(question);
        var outcome = pipeline.inspect(context, input, trace).orElseThrow();
        var row = project(outcome);
        var audit = outcome.auditDetail();
        scenario.project(row, input, trace.conditions(), audit);
        var events = row.withArray("trace");
        var recalledKeys = keys(retrieved);
        var rankedKeys = keys(reranked);
        var contextKeys = contextKeys(trace.effectivePassages(), audit);
        row.set("retrieved", JSON.valueToTree(recalledKeys));
        row.set("reranked", JSON.valueToTree(rankedKeys));
        row.set("contextKeys", JSON.valueToTree(contextKeys));
        if (!scenario.variant().isEmpty()) {
            // 分批召回的原始顺序不能代表补查后实际保留的前八条。
            row.set("effectiveTop8", JSON.valueToTree(keys(trace.effectivePassages().stream().limit(8).toList())));
        }
        stage(events, "condition", "已识别条件 " + (trace.conditions() == null ? 0 : trace.conditions().size()) + " 项",
                null, List.of());
        stage(events, "retrieval", "混合召回与父条款回溯", audit.get("retrieval_ms"), recalledKeys);
        stage(events, "rerank", Boolean.TRUE.equals(audit.get("rerank_applied")) ? "已重排"
                : Boolean.TRUE.equals(audit.get("rerank_degraded")) ? "重排降级至融合排序" : "未重排",
                audit.get("rerank_ms"), rankedKeys);
        stage(events, "context", "实际提交生成的证据", null, contextKeys);
        stage(events, "generation", "模型尝试 " + outcome.snapshot().execution().modelAttemptCount()
                        + " 次，含规划 " + row.path("planAttempts").asInt() + " 次",
                audit.get("llm_ms"), List.of());
        stage(events, "verification", "核验 " + audit.getOrDefault("verifier_attempts", 0) + " 次",
                audit.get("verify_ms"), List.of());
        stage(events, "outcome", String.valueOf(audit.getOrDefault("fail_safe_code",
                audit.getOrDefault("intercept_stage", outcome.snapshot().taskStatus().name()))), null, List.of());
        return row;
    }

    private List<String> keys(List<RulePassage> passages) {
        return passages.stream().flatMap(p -> corpus.keys(p.chunkId()).stream()).distinct().toList();
    }

    private List<String> contextKeys(List<RulePassage> passages, Map<String, Object> audit) {
        // 只纳入已提交轮次，排除只读诊断预览、预算淘汰与未外发的重写尝试。
        List<RulePassage> submitted = new ArrayList<>();
        if (audit.get("prompt_budget_rounds") instanceof List<?> rounds) {
            for (Object round : rounds) {
                if (round instanceof Map<?, ?> r && Boolean.TRUE.equals(r.get("submitted"))
                        && r.get("evidence_prompt_order") instanceof List<?> labels) {
                    for (Object label : labels) {
                        int index = Integer.parseInt(label.toString().substring(1)) - 1;
                        submitted.add(passages.get(index));
                    }
                }
            }
        }
        return keys(submitted);
    }

    private static void stage(ArrayNode events, String stage, String detail, Object ms, List<String> keys) {
        var event = events.addObject().put("stage", stage).put("detail", detail);
        if (ms instanceof Number value) event.put("ms", value.longValue());
        if (!keys.isEmpty()) event.set("keys", JSON.valueToTree(keys));
    }

    ObjectNode project(Outcome outcome) {
        var snapshot = outcome.snapshot();
        var result = snapshot.result();
        boolean failed = snapshot.taskStatus() == TaskStatus.FAILED || snapshot.taskStatus() == TaskStatus.STOPPED;
        var row = empty();
        row.put("status", failed ? "ERROR" : "DONE");
        row.put("outcome", failed ? "" : snapshot.taskStatus() == TaskStatus.WAITING_USER
                ? "ASK_CLARIFICATION" : switch (result.coverage()) {
                    case COMPLETE -> "ANSWER";
                    case PARTIAL -> "PARTIAL_ANSWER_AND_ABSTAIN";
                    case NONE -> "SAFE_REFUSE_OR_CONFLICT";
                });
        var errors = row.withArray("errors");
        List<String> answer = new ArrayList<>();
        for (var item : result.items()) {
            for (var claim : item.claims()) {
                answer.add(claim.text());
                var links = result.evidenceRelations().stream()
                        .filter(r -> r.role() == EvidenceRole.CLAIM && item.id().equals(r.subquestionId())
                                && claim.id().equals(r.targetId()))
                        .map(RuleAgentContract.EvidenceRelation::evidenceId).distinct().toList();
                row.withArray("claims").addObject().put("text", claim.text()).set("citationIds", JSON.valueToTree(links));
            }
            for (var issue : item.issues()) {
                answer.add(issue.message());
                answer.add(issue.nextStep());
                if (failed) errors.add(issue.reasonCode().name());
            }
            for (var ask : item.clarification()) answer.add(ask.question());
        }
        row.put("answer", String.join("\n", answer));
        for (var proof : result.evidence()) {
            boolean visible = revalidate.test(proof);
            boolean valid = visible && corpus.valid(proof);
            var citation = row.withArray("citations").addObject()
                    .put("id", proof.id()).put("key", corpus.citationKey(proof))
                    .put("quote", visible ? proof.quote() : "").put("valid", valid)
                    .put("revision", valid ? proof.revision() : "")
                    .put("locator", visible ? corpus.locator(proof.chunkId()) : "");
            if (!valid) {
                citation.put("invalidReason", visible ? "CITATION_MISMATCH" : "EVIDENCE_CHANGED");
                errors.add("INVALID_CITATION");
            }
        }
        if (outcome.tokenUsageJson() != null) {
            try {
                var usage = JSON.readTree(outcome.tokenUsageJson());
                if ("turn_summary".equals(usage.path("scope").asText())
                        && usage.path("grand_total_tokens").isIntegralNumber()) {
                    row.withObject("/metrics").put("tokens", usage.get("grand_total_tokens").asLong());
                }
            } catch (IOException malformed) {
                throw new IllegalStateException("USAGE_INVALID");
            }
        }
        return row;
    }

    static ObjectNode error(String code) {
        var row = empty();
        row.withArray("errors").add(code);
        return row;
    }

    private static ObjectNode empty() {
        ObjectNode row = JSON.createObjectNode().put("status", "ERROR").put("answer", "").put("outcome", "");
        row.putObject("metrics").putNull("tokens");
        for (String key : List.of("claims", "citations", "trace", "retrieved", "reranked", "contextKeys", "errors"))
            row.putArray(key);
        return row;
    }
}
