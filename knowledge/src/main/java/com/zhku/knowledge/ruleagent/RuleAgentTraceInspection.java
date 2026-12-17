package com.zhku.knowledge.ruleagent;

import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.RecallHit;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.RecallInspection;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.TimedRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalRequest;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.retrieval.structured.RuleVersionConflictDetector;
import com.zhku.knowledge.ruleagent.DeterministicCitationVerifier.VerificationResult;
import com.zhku.knowledge.ruleagent.RuleAgentRunner.Outcome;
import com.zhku.knowledge.ruleagent.RuleAgentTraceInspectCli.Settings;
import com.zhku.knowledge.ruleagent.RuleChatClient.ChatRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** 按单次请求收集诊断数据，正文与完整 Prompt 不进入线上审计载荷。 */
final class RuleAgentTraceInspection {

    private static final Pattern TICKS = Pattern.compile("`+");
    private final boolean retrievalOnly;
    private RuleRetrievalRequest request;
    private Map<String, String> conditions;
    private RecallInspection recall;
    private TimedRetrievalResult retrieval;
    private List<RulePassage> effectivePassages = List.of();
    private List<RuleRetrievalResult.VersionConflict> effectiveConflicts = List.of();
    private Prompt preview;
    private final List<Prompt> submitted = new ArrayList<>();
    private final List<Verification> verifications = new ArrayList<>();

    RuleAgentTraceInspection(boolean retrievalOnly) {
        this.retrievalOnly = retrievalOnly;
    }

    void request(RuleRetrievalRequest value, Map<String, String> mergedConditions) {
        request = value;
        conditions = mergedConditions;
    }

    void recalled(RecallInspection value) {
        recall = value;
    }

    void retrieved(TimedRetrievalResult value) {
        retrieval = value;
    }

    RuleRetrievalResult retrievalResult() {
        return retrieval.result();
    }

    void effectiveRetrieval(RuleRetrievalResult result) {
        effectivePassages = result.passages();
        effectiveConflicts = result.versionConflicts();
    }

    List<RulePassage> effectivePassages() {
        return effectivePassages;
    }

    Map<String, String> conditions() {
        return conditions;
    }

    boolean retrievalOnly() {
        return retrievalOnly;
    }

    boolean needsPromptPreview() {
        return retrieval != null && preview == null && submitted.isEmpty();
    }

    void preview(String system, String user) {
        preview(system, user, null, null);
    }

    void preview(String system, String user, Long estimatedTokens, Boolean overBudget) {
        preview = new Prompt(system, user, estimatedTokens, overBudget);
    }

    void submitted(ChatRequest value) {
        submitted.add(new Prompt(value.systemPrompt(), value.userPrompt(), null, null));
    }

    void verified(int round, VerificationResult result) {
        verifications.add(new Verification(round, result));
    }

    String render(Settings settings, Optional<Outcome> outcome) {
        StringBuilder report = new StringBuilder("# 在线 RAG 单问诊断\n\n");
        renderConfiguration(report, settings);
        heading(report, "2. 双路粗排");
        if (recall == null) {
            line(report, "本次未取得粗排明细。");
        } else {
            renderHits(report, "向量路", "cosine_distance（越低越近）", recall.vectorHits(),
                    retrieval == null ? null : retrievalResult().vectorAvailable());
            renderHits(report, "词法路", "lexical_score（越高越好）", recall.lexicalHits(),
                    retrieval == null ? null : retrievalResult().lexicalAvailable());
        }

        heading(report, "3. RRF 与父条款回溯");
        if (recall == null || recall.fusedParents().isEmpty()) {
            line(report, "无可展示的父条款。");
        } else {
            int rank = 0;
            for (RulePassage passage : recall.fusedParents()) {
                line(report, "### " + ++rank + ". " + passage.sourceTitle() + " " + shown(passage.clauseNo()));
                line(report, "parent_id=" + passage.chunkId() + " | matched_chunk_id=" + passage.matchedChunkId()
                        + " | rrf_score=" + passage.rrfScore() + " | vector_rank=" + shown(passage.vectorRank())
                        + " | lexical_rank=" + shown(passage.lexicalRank()));
                line(report, "doc_family=" + passage.docFamilyId() + " | doc_version=" + passage.docVersion()
                        + " | cohorts=" + passage.applicableCohorts() + " | locator=" + passage.sourceLocator());
                block(report, passage.content());
            }
        }

        renderRerank(report, settings.pipeline(), outcome);
        heading(report, "5. 完整 System / User Prompt");
        if (submitted.isEmpty()) {
            line(report, "实际生成调用数=0");
            if (preview != null) {
                renderPrompt(report, "诊断预览（未提交生成客户端）", preview);
            } else {
                line(report, "管线未到达可构建 Prompt 的阶段。");
            }
        } else {
            for (int index = 0; index < submitted.size(); index++) {
                String stage = index == 0 ? "首次生成" : "核验重写 " + index;
                renderPrompt(report, "实际提交生成客户端 · " + stage, submitted.get(index));
            }
        }
        renderOutcome(report, outcome);
        return report.toString();
    }

    private void renderConfiguration(StringBuilder report, Settings settings) {
        heading(report, "1. 生效配置");
        line(report, "模式=" + (retrievalOnly ? "retrieval-only" : "full") + " | profile=" + settings.profileId());
        line(report, "每路 Top " + settings.pipeline().candidateLimit() + " → 最终 Top " + settings.pipeline().topK()
                + " | RRF k=" + PgHybridRuleRetriever.DEFAULT_RRF_K);
        line(report, "embedding=" + settings.embedding().model() + " | dimensions=" + settings.embedding().dimensions());
        line(report, "rerank_enabled=" + settings.rerank().enabled() + " | rerank_primary=" + settings.rerank().model()
                + " | rerank_fallback=" + shown(settings.rerank().fallbackModel())
                + " | rerank_top_n=" + settings.rerank().topN());
        line(report, "chat=" + settings.chat().model() + " | temperature=" + settings.chat().temperature()
                + " | max_tokens=" + settings.chat().maxTokens() + " | max_rewrites=" + settings.pipeline().maxRewriteAttempts()
                + " | max_chat_transport_retries=" + settings.chat().maxRetries());
        line(report, "catalogue=" + settings.pipeline().catalogueVersion()
                + " | default_revision=" + settings.pipeline().defaultReferenceRevision());
        if (request != null) {
            line(report, "trace_id=" + request.traceId() + " | cohort_filter=" + shown(request.cohort())
                    + " | declared_conditions=" + conditions);
            line(report, "实际检索查询");
            block(report, request.query());
        }
    }

    private static void renderHits(StringBuilder report, String route, String metric, List<RecallHit> hits, Boolean available) {
        line(report, "### " + route + " · " + metric + " · available=" + shown(available) + " · hits=" + hits.size());
        int rank = 0;
        for (RecallHit hit : hits) {
            line(report, ++rank + ". chunk_id=" + hit.chunkId() + " | score=" + shown(hit.score()));
            block(report, hit.snippet() == null ? "该子块在父子回溯读取时已不可用。" : excerpt(hit.snippet()));
        }
    }

    private void renderRerank(StringBuilder report, HybridOnlinePipelineConfig config, Optional<Outcome> outcome) {
        heading(report, "4. 重排分数、拒答与冲突判定");
        double threshold = config.abstainRerankThreshold();
        double conflictFloor = RuleVersionConflictDetector.DetectionPolicy.DEFAULT.minRerankAbsoluteScore();
        line(report, String.format(Locale.ROOT,
                "Top1 快速拒答线 < %.2f（独立双条款灰区 top1>=%.2f 且 distinct_top2>=%.2f） | 版本冲突重排绝对分下限 %.2f（RRF 回退用相对分）",
                threshold, config.abstainGrayZoneMinTop1(), config.abstainGrayZoneMinTop2(), conflictFloor));
        line(report, "min_passage_rerank_score=" + config.minPassageRerankScore()
                + " | 通过门控后保留候选数=" + effectivePassages.size());
        if (retrieval == null) {
            line(report, "本次未取得重排或门控输入。");
            return;
        }
        var result = retrievalResult();
        line(report, "embedding_actual=" + shown(retrieval.telemetry().embeddingModel())
                + " | rerank_actual=" + shown(retrieval.telemetry().rerankModel())
                + " | applied=" + result.rerankApplied() + " | degraded=" + result.rerankDegraded()
                + " | fallback_reason=" + shown(result.rerankFallbackReason()));
        Set<UUID> retained = effectivePassages.stream().map(RulePassage::chunkId).collect(Collectors.toSet());
        int rank = 0;
        for (RulePassage p : result.passages()) {
            line(report, ++rank + ". parent_id=" + p.chunkId() + " | clause=" + shown(p.clauseNo())
                    + " | rerank_score=" + shown(p.rerankScore()) + " | rrf_score=" + p.rrfScore()
                    + " | retained=" + retained.contains(p.chunkId()));
        }
        if (recall != null) {
            Set<UUID> returned = result.passages().stream().map(RulePassage::chunkId).collect(Collectors.toSet());
            recall.fusedParents().stream().filter(p -> !returned.contains(p.chunkId())).forEach(p ->
                    line(report, "- parent_id=" + p.chunkId() + " | 未进入最终排序，未取得可报告重排分"));
        }
        Double top1 = result.passages().isEmpty() ? null : result.passages().getFirst().rerankScore();
        var lowGate = HybridOnlineRuleAgentPipeline.evaluateLowRerankGate(
                result.passages(), result.rerankApplied(), config);
        String lowScore = result.rerankApplied() && top1 != null ? String.valueOf(lowGate.fastAbstain()) : "不适用";
        line(report, "top1_rerank_score=" + shown(top1) + " | 低分拒答条件满足=" + lowScore
                + " | corroborating_rerank_score=" + shown(lowGate.corroboratingScore())
                + " | gray_zone_admitted=" + lowGate.grayZoneAdmitted());
        line(report, "version_conflict=" + !effectiveConflicts.isEmpty()
                + (request.cohort() == null ? "" : "（已按年级过滤，跳过跨年级检测）"));
        effectiveConflicts.forEach(conflict -> line(report, "- doc_family=" + conflict.docFamilyId()
                + " | versions=" + conflict.conflictingVersions() + " | cohorts=" + conflict.candidateCohorts()));
        line(report, "管线阶段=" + outcome.map(o -> shown(o.auditDetail().get("intercept_stage")))
                .orElse("通过生成前门控，已在 Prompt 边界停止"));
    }

    private static void renderPrompt(StringBuilder report, String title, Prompt prompt) {
        line(report, "### " + title);
        if (prompt.estimatedTokens() != null && prompt.overBudget() != null) {
            line(report, "prompt_budget_estimated_tokens=" + prompt.estimatedTokens()
                    + " | prompt_budget_over_limit=" + prompt.overBudget());
        }
        line(report, "System Prompt");
        block(report, prompt.system());
        line(report, "User Prompt");
        block(report, prompt.user());
    }

    private void renderOutcome(StringBuilder report, Optional<Outcome> outcome) {
        heading(report, "6. 最终回答、引用核验与重试");
        line(report, "生成调用=" + submitted.size() + " | 核验重写=" + Math.max(0, submitted.size() - 1)
                + " | 核验次数=" + verifications.size());
        if (!submitted.isEmpty()) {
            line(report, "生成客户端的 HTTP 传输重试复用同一 Prompt，以上计数按管线调用。");
        }
        if (verifications.isEmpty()) {
            line(report, "未执行生成结果的引用核验。");
        }
        for (Verification verification : verifications) {
            VerificationResult result = verification.result();
            line(report, "### 第 " + verification.round() + " 次核验 · " + (result.passed() ? "通过" : "拒绝")
                    + " | decision=" + (result.parsedOutput() == null ? "未解析" : result.parsedOutput().decision()));
            result.violations().forEach(v -> line(report, "- " + v.code() + " " + v.detail()));
            result.verifiedClaims().forEach(claim -> claim.citations().forEach(citation -> {
                line(report, "- " + citation.passageLabel() + " | parent_id=" + citation.passage().chunkId()
                        + " | span=[" + citation.startInclusive() + ", " + citation.endExclusive() + ")");
                block(report, citation.verbatimQuote());
            }));
        }
        if (outcome.isEmpty()) {
            line(report, "仅检索模式已构建 Prompt，本次未生成最终回答。");
            return;
        }
        Outcome completed = outcome.get();
        var snapshot = completed.snapshot();
        line(report, "task_status=" + snapshot.taskStatus() + " | run_state=" + snapshot.runState()
                + " | answer_source=" + snapshot.execution().answerSource()
                + " | provider_response_received=" + snapshot.execution().providerResponseReceived());
        line(report, "ttftMs=" + shown(completed.auditDetail().get("ttft_ms")) + "（非流式生成首次完整响应）");
        line(report, "stage=" + shown(completed.auditDetail().get("intercept_stage"))
                + " | fail_safe_code=" + shown(completed.auditDetail().get("fail_safe_code")));
        var envelope = snapshot.result();
        if (envelope != null) {
            line(report, "coverage=" + envelope.coverage() + " | reference_revision=" + envelope.referenceRevision());
            envelope.items().forEach(item -> {
                item.claims().forEach(claim -> line(report, "- " + claim.id() + "（" + item.id() + "） " + claim.text()));
                item.issues().forEach(issue -> line(report, "- " + issue.reasonCode() + " " + issue.message()
                        + " 后续：" + issue.nextStep()));
                item.clarification().forEach(q -> line(report, "- 追问 " + q.question() + " 可选值=" + q.allowedValues()));
            });
            envelope.evidence().forEach(evidence -> {
                line(report, "- 引用 " + evidence.id() + " | source_id=" + evidence.sourceId() + " | parent_id="
                        + evidence.chunkId() + " | span=[" + evidence.startInclusive() + ", " + evidence.endExclusive()
                        + ") | checksum=" + evidence.checksum());
                block(report, evidence.quote());
            });
            envelope.evidenceRelations().forEach(relation -> line(report, "- " + relation.targetId() + " → "
                    + relation.evidenceId() + " (" + relation.role() + ")"));
        }
    }

    private static String excerpt(String content) {
        // 只有粗排摘录限制长度；按码点切分，保留完整汉字及补充平面字符。
        int maxCodePoints = 200;
        if (content.codePointCount(0, content.length()) <= maxCodePoints) {
            return content;
        }
        return content.substring(0, content.offsetByCodePoints(0, maxCodePoints)) + "…";
    }

    private static void heading(StringBuilder report, String title) {
        report.append("\n## ").append(title).append("\n\n");
    }

    private static void line(StringBuilder report, String text) {
        report.append(text).append('\n');
    }

    private static void block(StringBuilder report, String value) {
        // 规章和问题中可能包含代码围栏，按实际原文选择更长围栏以保留完整字面内容。
        int longest = TICKS.matcher(value).results().mapToInt(match -> match.end() - match.start()).max().orElse(0);
        String fence = "`".repeat(Math.max(3, longest + 1));
        report.append('\n').append(fence).append('\n').append(value);
        if (!value.endsWith("\n")) {
            report.append('\n');
        }
        report.append(fence).append("\n\n");
    }

    private static String shown(Object value) {
        return value == null ? "—" : value.toString();
    }

    private record Prompt(String system, String user, Long estimatedTokens, Boolean overBudget) {
    }

    private record Verification(int round, VerificationResult result) {
    }
}
