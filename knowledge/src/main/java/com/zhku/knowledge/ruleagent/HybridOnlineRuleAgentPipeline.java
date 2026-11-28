package com.zhku.knowledge.ruleagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhku.agent.agent.runtime.AgentRunContext;
import com.zhku.agent.agent.runtime.AgentRunState;
import com.zhku.knowledge.retrieval.structured.AcademicLexicalTokenizer;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.TimedRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalPort;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalRequest;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.VersionConflict;
import com.zhku.knowledge.ruleagent.DeterministicCitationVerifier.DecisionKind;
import com.zhku.knowledge.ruleagent.DeterministicCitationVerifier.ParsedClarification;
import com.zhku.knowledge.ruleagent.DeterministicCitationVerifier.VerificationResult;
import com.zhku.knowledge.ruleagent.DeterministicCitationVerifier.VerifiedCitation;
import com.zhku.knowledge.ruleagent.DeterministicCitationVerifier.VerifiedClaim;
import com.zhku.knowledge.ruleagent.RuleAgentContract.AnswerSource;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Claim;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Clarification;
import com.zhku.knowledge.ruleagent.RuleAgentContract.ConditionSource;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Coverage;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Evidence;
import com.zhku.knowledge.ruleagent.RuleAgentContract.EvidenceRelation;
import com.zhku.knowledge.ruleagent.RuleAgentContract.EvidenceRole;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Execution;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Issue;
import com.zhku.knowledge.ruleagent.RuleAgentContract.IssueKind;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Mode;
import com.zhku.knowledge.ruleagent.RuleAgentContract.ReasonCode;
import com.zhku.knowledge.ruleagent.RuleAgentContract.ReplayCoverage;
import com.zhku.knowledge.ruleagent.RuleAgentContract.ResultEnvelope;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Subquestion;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskSnapshot;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskStatus;
import com.zhku.knowledge.ruleagent.RuleAgentRunner.Event;
import com.zhku.knowledge.ruleagent.RuleAgentRunner.Outcome;
import com.zhku.knowledge.ruleagent.RuleAgentRunner.SupplementaryAudit;
import com.zhku.knowledge.ruleagent.RuleChatClient.ChatClientException;
import com.zhku.knowledge.ruleagent.RuleChatClient.ChatRequest;
import com.zhku.knowledge.ruleagent.RuleChatClient.ChatResponse;
import com.zhku.knowledge.ruleagent.RuleChatClient.ErrorKind;
import com.zhku.knowledge.ruleagent.RuleChatClient.TokenUsage;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * PR 3 在线规则查证端到端执行管线：混合检索 + 强制 RE_RETRIEVE + 3-State 门控 + 双层防幻觉校验 + Fail-Safe 降级。
 *
 * <p>严格遵守 {@code schemaVersion=3} 闭环契约与短事务隔离纪律：
 * <ul>
 *   <li>外调百炼模型与重排均在 {@link RuleAgentTaskStore} 无事务执行层运行，绝不阻塞数据库连接池；</li>
 *   <li>澄清恢复轮（{@code isReRetrieveTurn}）强制拼入已确认条件与年级硬过滤，严禁直接复用旧检索结果；</li>
 *   <li>大模型输出必须通过 {@link DeterministicCitationVerifier} 确定性逐字/白名单/跨年级校验；
 *       最多 1 次有界重写仍失败或上游超时异常时，立即走 Fail-Safe 拦截，仅展示原文而不输出未核实结论。</li>
 * </ul>
 */
public final class HybridOnlineRuleAgentPipeline {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SYSTEM_PROMPT = """
            你是仲恺农业工程学院本科教务与学生管理规章查证助手。你只能依据本轮提供的权威检索原文片段（P1..Pn）严格作答，绝不允许凭记忆补充任何数字、条款号、办理部门或未在原文出现的前提条件。

            请严格输出一个合法 JSON 对象，格式如下：
            {
              "decision": "ANSWER | ABSTAIN | NEED_CLARIFICATION",
              "claims": [
                {
                  "statement": "准确简洁的中文规则结论，完整保留适用前提、数字阈值与'但……除外/有下列情形之一的除外'例外，不得夹带未引片段的条款号或异年级规定。",
                  "citations": [
                    {
                      "passage_id": "P1",
                      "clause_no": "第二十二条",
                      "quote": "从该片段正文逐字复制的连续原句或关键子句（不少于8个汉字，禁止改写、删字或拼凑）"
                    }
                  ]
                }
              ],
              "unaddressed_gaps": ["若问题中有未被提供片段覆盖的方面请列出，否则为空数组[]"],
              "abstain_reason": "仅当 decision=ABSTAIN 时简述缺口原因",
              "clarification": {
                "condition_id": "courseType | cohort | educationLevel | assessmentStatus",
                "question": "给学生的清晰追问句",
                "allowed_values": ["候选值1", "候选值2"]
              }
            }

            严格三态判定准则：
            1. ABSTAIN：当提供片段无法真正支撑用户核心诉求（如校外租房备案、跨省医保报销、研究生规则、个人实时成绩/学籍状态查询，或明显超出本科生手册覆盖范围）时，必须输出 decision="ABSTAIN" 与 claims=[]，严禁牵强套用无关条款或编造规则。
            2. NEED_CLARIFICATION：当提供片段明确针对不同未声明条件给出相反结论且用户尚未声明时，输出 decision="NEED_CLARIFICATION" 发起必要澄清；不得追问已确认条件。
            3. ANSWER：每条结论都必须至少绑定 1 条逐字引用的 citation（quote 必须可直接在对应片段中逐字匹配），涉及多条规章共同约束或包含'但……除外'时须分别列出并完整引用，绝不遗漏但书例外。严禁在 claims 中输出 citations 为空（[]）的条目；若复合问题中有部分子问未被所给片段覆盖，请勿写入 claims，而是简明写入 unaddressed_gaps。每条 statement 保持精炼直白（1–2 句完整保留数字阈值、前提与但书）；quote 必须从对应片段正文逐字复制完整连续原文（不少于 8 字，严禁删字、改字、跨项拼接或使用省略号）。
            """;

    private final RuleRetrievalPort retriever;
    private final RuleChatClient chatClient;
    private final HybridOnlinePipelineConfig config;
    private final String embeddingModelName;
    private final String rerankModelName;

    public HybridOnlineRuleAgentPipeline(
            RuleRetrievalPort retriever,
            RuleChatClient chatClient,
            HybridOnlinePipelineConfig config,
            String embeddingModelName,
            String rerankModelName
    ) {
        this.retriever = Objects.requireNonNull(retriever, "retriever 不能为空");
        this.chatClient = Objects.requireNonNull(chatClient, "chatClient 不能为空");
        this.config = Objects.requireNonNull(config, "config 不能为空");
        this.embeddingModelName = Objects.requireNonNull(embeddingModelName, "embeddingModelName 不能为空");
        this.rerankModelName = Objects.requireNonNull(rerankModelName, "rerankModelName 不能为空");
    }

    public Outcome run(AgentRunContext context, RuleAgentRunner.Input input) {
        Objects.requireNonNull(context, "context 不能为空");
        Objects.requireNonNull(input, "input 不能为空");
        if (context.state() != AgentRunState.CREATED && context.state() != AgentRunState.STOP_REQUESTED) {
            throw new IllegalArgumentException("运行上下文不能复用");
        }
        if (!context.start() && !context.isStopRequested()) {
            throw new IllegalStateException("运行未启动");
        }

        String traceId = RuleAgentTraceContext.currentOrGenerate();
        List<Event> runnerEvents = new ArrayList<>();
        List<SupplementaryAudit> preAudits = new ArrayList<>();
        Map<String, Object> auditDetail = new LinkedHashMap<>();

        long retrievalMs = 0L;
        long rerankMs = 0L;
        long llmMs = 0L;
        long verifyMs = 0L;
        int modelAttempts = 0;
        boolean providerResponseReceived = false;
        TokenUsage totalChatUsage = TokenUsage.ZERO;
        boolean reRetrieved = input.version() >= 3 && !input.userConditions().isEmpty();
        int verifierAttempts = 0;
        boolean verifierPassed = false;
        boolean failSafeTriggered = false;
        String failSafeCode = null;
        RuleRetrievalResult retrievalResult = null;

        try {
            if (context.isStopRequested()) {
                return terminateWithStopOrFailure(context, input, ReasonCode.CANCELLED, true,
                        modelAttempts, 0, false, List.of(), null, auditDetail, preAudits, runnerEvents);
            }

            // Stage A: 合并首问提取槽位与用户澄清恢复条件（用户澄清优先级严格高于首问推测）
            HybridSlotGapAnalyzer.SlotExtraction extracted = HybridSlotGapAnalyzer.extract(input.question());
            Map<String, String> mergedConditions = new LinkedHashMap<>(extracted.declaredConditions());
            if (input.userConditions() != null) {
                mergedConditions.putAll(input.userConditions());
            }
            String declaredCohort = normalizeCohortValue(mergedConditions.get(HybridSlotGapAnalyzer.AcademicSlot.COHORT.conditionId()));
            if (declaredCohort != null) {
                mergedConditions.put(HybridSlotGapAnalyzer.AcademicSlot.COHORT.conditionId(), declaredCohort);
            }

            // 澄清恢复轮强制重写查询语句 + 注入年级硬过滤 + 执行全新检索与重排（绝不复用上轮结果）
            String effectiveQuery = buildEffectiveQuery(input.question(), mergedConditions, reRetrieved);
            RuleRetrievalRequest retrievalRequest = new RuleRetrievalRequest(
                    effectiveQuery,
                    declaredCohort,
                    null,
                    config.candidateLimit(),
                    config.topK(),
                    traceId
            );

            TimedRetrievalResult timedRetrieval = retriever.retrieveWithTelemetry(retrievalRequest);
            retrievalResult = timedRetrieval.result();
            retrievalMs = timedRetrieval.retrievalMs();
            rerankMs = timedRetrieval.rerankMs();

            auditDetail.put("retrieval_ms", retrievalMs);
            auditDetail.put("rerank_ms", rerankMs);
            auditDetail.put("re_retrieved", reRetrieved);
            auditDetail.put("rerank_applied", retrievalResult.rerankApplied());
            auditDetail.put("rerank_degraded", retrievalResult.rerankDegraded());
            if (retrievalResult.rerankFallbackReason() != null) {
                auditDetail.put("rerank_fallback_reason", retrievalResult.rerankFallbackReason());
            }
            auditDetail.put("declared_conditions", mergedConditions);

            List<RulePassage> passages = retrievalResult.passages();
            Double top1RerankScore = passages.isEmpty() ? null : passages.getFirst().rerankScore();
            if (top1RerankScore != null) {
                auditDetail.put("top1_rerank_score", top1RerankScore);
            }

            if (reRetrieved) {
                Map<String, Object> reDetail = new LinkedHashMap<>();
                reDetail.put("effectiveQuery", effectiveQuery);
                reDetail.put("cohortFilter", declaredCohort == null ? "" : declaredCohort);
                reDetail.put("conditions", mergedConditions);
                reDetail.put("retrievedCount", passages.size());
                if (!passages.isEmpty()) {
                    reDetail.put("top1Clause", safeString(passages.getFirst().clauseNo()));
                    reDetail.put("top1DocVersion", passages.getFirst().docVersion());
                }
                if (top1RerankScore != null) {
                    reDetail.put("top1RerankScore", top1RerankScore);
                }
                preAudits.add(new SupplementaryAudit(
                        "RE_RETRIEVE", "RUNNING", "RUNNING", retrievalMs + rerankMs, null, reDetail));
            }

            if (context.isStopRequested()) {
                return terminateWithStopOrFailure(context, input, ReasonCode.CANCELLED, true,
                        modelAttempts, 1, false, List.of(), null, auditDetail, preAudits, runnerEvents);
            }

            // Stage B: 跨版本/适用年级冲突前置硬拦截（0 模型调用直接转入 WAITING_USER 追问年级）
            if (declaredCohort == null && retrievalResult.hasVersionConflict()) {
                Optional<Outcome> conflictWaiting = tryBuildConflictWaitingOutcome(
                        context, input, retrievalResult, auditDetail, preAudits, runnerEvents);
                if (conflictWaiting.isPresent()) {
                    return conflictWaiting.get();
                }
            }

            // Stage C1: 极低置信度或全空/双路全降级快速拒答（0 模型调用直接进入 DATA_GAP 拒答态）
            if (passages.isEmpty() || retrievalResult.fullyDegraded()) {
                ReasonCode gapCode = retrievalResult.fullyDegraded()
                        ? ReasonCode.RETRIEVAL_UNAVAILABLE
                        : ReasonCode.RETRIEVAL_NO_MATCH;
                String msg = retrievalResult.fullyDegraded()
                        ? "规则检索通道当前不可用，为保证结论准确性，本次不输出无据推测。"
                        : "未在已审核生效的学生手册与校规原文中检索到与该问题直接对应的规定。";
                if (retrievalResult.fullyDegraded()) {
                    return terminateWithStopOrFailure(context, input, gapCode, false,
                            0, 1, false, List.of(), buildTokenUsageJson(totalChatUsage), auditDetail, preAudits, runnerEvents);
                }
                return completeAbstain(context, input, gapCode, msg, 0, 1, false,
                        totalChatUsage, retrievalMs, rerankMs, llmMs, verifyMs,
                        verifierAttempts, verifierPassed, failSafeTriggered, failSafeCode,
                        auditDetail, preAudits, runnerEvents);
            }

            if (retrievalResult.rerankApplied()
                    && top1RerankScore != null
                    && top1RerankScore < config.abstainRerankThreshold()) {
                String msg = "已审核校规库中未见与您所问情境高相关匹配的明确条款，当前资料暂不足以支撑肯定或否定结论。";
                return completeAbstain(context, input, ReasonCode.RETRIEVAL_NO_MATCH, msg, 0, 1, false,
                        totalChatUsage, retrievalMs, rerankMs, llmMs, verifyMs,
                        verifierAttempts, verifierPassed, failSafeTriggered, failSafeCode,
                        auditDetail, preAudits, runnerEvents);
            }

            // Stage C2: 混合条件缺口检测（标准槽位词典 + 检索证据分叉触发，未缺关键分叉时直接跳过不误追问）
            int approxClarifications = Math.max(0, (int) ((input.version() - 2) / 2));
            Optional<HybridSlotGapAnalyzer.SlotClarificationPrompt> slotGap = HybridSlotGapAnalyzer.analyze(
                    input.question(),
                    mergedConditions,
                    extracted.comparativeSlots(),
                    retrievalResult,
                    approxClarifications,
                    RuleAgentContract.DEFAULT_BUDGET.maxClarificationTurns()
            );
            if (slotGap.isPresent()) {
                return completeSlotClarification(context, input, slotGap.get(),
                        auditDetail, preAudits, runnerEvents);
            }

            // Stage C3: 受控生成（temperature=0）+ 第一层确定性核验 + 最多 1 次结构化重写 + Fail-Safe 兜底
            Map<String, RulePassage> labeledPassages = labelPassages(passages, config.topK());
            String userPromptAttempt1 = buildUserPrompt(input.question(), mergedConditions, labeledPassages);

            String currentPrompt = userPromptAttempt1;
            int totalChatRounds = 1 + config.maxRewriteAttempts();
            VerificationResult lastVerification = null;

            for (int round = 1; round <= totalChatRounds; round++) {
                if (context.isStopRequested()) {
                    return terminateWithStopOrFailure(context, input, ReasonCode.CANCELLED, true,
                            modelAttempts, 1, providerResponseReceived, passages,
                            buildTokenUsageJson(totalChatUsage), auditDetail, preAudits, runnerEvents);
                }

                modelAttempts++;
                context.advanceStep();
                ChatResponse chatResponse;
                try {
                    chatResponse = chatClient.complete(new ChatRequest(SYSTEM_PROMPT, currentPrompt, traceId));
                    providerResponseReceived = true;
                    llmMs += chatResponse.latencyMs();
                    totalChatUsage = totalChatUsage.plus(chatResponse.usage());
                } catch (ChatClientException chatErr) {
                    failSafeTriggered = true;
                    ReasonCode mappedReason = mapChatErrorToReasonCode(chatErr.errorKind());
                    failSafeCode = "CHAT_" + chatErr.errorKind().name();
                    preAudits.add(new SupplementaryAudit(
                            "FAIL_SAFE_DEGRADED", "RUNNING", "FAILED", llmMs,
                            buildTokenUsageJson(totalChatUsage),
                            Map.of("failSafeCode", failSafeCode,
                                    "errorKind", chatErr.errorKind().name(),
                                    "attempt", round)));
                    return completeFailSafe(
                            context, input, mappedReason, failSafeCode,
                            "在线规则查证模型调用受限（" + chatErr.errorKind().name() + "），已启动安全降级，仅附检索原文供核对。",
                            passages, modelAttempts, providerResponseReceived, totalChatUsage,
                            retrievalMs, rerankMs, llmMs, verifyMs,
                            verifierAttempts, false, auditDetail, preAudits, runnerEvents);
                }

                verifierAttempts++;
                VerificationResult verified = DeterministicCitationVerifier.verify(
                        chatResponse.content(), labeledPassages, declaredCohort);
                verifyMs += verified.verifyMs();
                lastVerification = verified;

                if (verified.passed()) {
                    DecisionKind decision = verified.parsedOutput().decision();
                    if (decision == DecisionKind.NEED_CLARIFICATION) {
                        ParsedClarification clar = verified.parsedOutput().clarification();
                        boolean alreadyKnown = clar != null && (mergedConditions.containsKey(clar.conditionId())
                                || extracted.comparativeSlots().contains(clar.conditionId()));
                        if (!alreadyKnown && approxClarifications < RuleAgentContract.DEFAULT_BUDGET.maxClarificationTurns()) {
                            verifierPassed = true;
                            return completeModelClarification(
                                    context, input, clar, passages,
                                    modelAttempts, providerResponseReceived, totalChatUsage,
                                    retrievalMs, rerankMs, llmMs, verifyMs, verifierAttempts,
                                    auditDetail, preAudits, runnerEvents);
                        }
                        // 若模型重复追问已知条件或超过澄清上限，视为核验违规触发结构化重写一次。
                        verified = new VerificationResult(
                                false,
                                verified.parsedOutput(),
                                List.of(),
                                List.of(new DeterministicCitationVerifier.Violation(
                                        DeterministicCitationVerifier.ViolationCode.INVALID_CLARIFICATION,
                                        "条件已声明或已无追问额度，请直接基于现有碎片输出 ANSWER 或 ABSTAIN")),
                                verified.verifyMs());
                        lastVerification = verified;
                    } else if (decision == DecisionKind.ABSTAIN) {
                        verifierPassed = true;
                        String reasonText = verified.parsedOutput().abstainReason();
                        if (reasonText == null || reasonText.isBlank()) {
                            reasonText = "已核查现有学生手册检索片段，暂无条款直接规定您所问情境的具体处理办法。";
                        }
                        return completeAbstain(context, input, ReasonCode.UNSUPPORTED_DEMAND, reasonText,
                                modelAttempts, 2, providerResponseReceived, totalChatUsage,
                                retrievalMs, rerankMs, llmMs, verifyMs,
                                verifierAttempts, verifierPassed, failSafeTriggered, failSafeCode,
                                auditDetail, preAudits, runnerEvents);
                    } else {
                        verifierPassed = true;
                        return completeVerifiedAnswer(
                                context, input, mergedConditions,
                                verified.verifiedClaims(), verified.parsedOutput().unaddressedGaps(),
                                passages, modelAttempts, providerResponseReceived, totalChatUsage,
                                retrievalMs, rerankMs, llmMs, verifyMs, verifierAttempts,
                                auditDetail, preAudits, runnerEvents);
                    }
                }

                // 第一层核验未通过：若有重写额度则追加结构化重试审计，并携带具体错误反馈重试 1 次。
                List<String> violationCodes = verified.violations().stream()
                        .map(v -> v.code().name())
                        .distinct()
                        .toList();
                if (round < totalChatRounds) {
                    preAudits.add(new SupplementaryAudit(
                            "VERIFICATION_RETRY", "RUNNING", "RUNNING", verified.verifyMs(),
                            buildTokenUsageJson(totalChatUsage),
                            Map.of("attempt", round, "violations", violationCodes)));
                    currentPrompt = userPromptAttempt1 + "\n\n" + verified.toFeedbackMessage();
                }
            }

            // 重写后仍未通过第一层确定性校验：执行 Fail-Safe 安全降级，绝不放行未证实自然语言结论。
            failSafeTriggered = true;
            List<String> finalViolationCodes = lastVerification == null ? List.of("UNKNOWN")
                    : lastVerification.violations().stream().map(v -> v.code().name()).distinct().toList();
            failSafeCode = "VERIFIER_REJECTED:" + String.join(",", finalViolationCodes);
            preAudits.add(new SupplementaryAudit(
                    "FAIL_SAFE_DEGRADED", "RUNNING", "FAILED", verifyMs,
                    buildTokenUsageJson(totalChatUsage),
                    Map.of("failSafeCode", failSafeCode,
                            "violations", finalViolationCodes,
                            "verifierAttempts", verifierAttempts)));
            return completeFailSafe(
                    context, input, ReasonCode.INVALID_MODEL_RESPONSE, failSafeCode,
                    "自动生成的规则摘要未能通过原文忠实度与适用范围核验，已拦截潜在幻觉输出，请直接查阅下方关联校规原文。",
                    passages, modelAttempts, providerResponseReceived, totalChatUsage,
                    retrievalMs, rerankMs, llmMs, verifyMs,
                    verifierAttempts, false, auditDetail, preAudits, runnerEvents);
        } catch (RuntimeException unexpected) {
            return completeFailSafe(
                    context, input, ReasonCode.TASK_EXECUTION_UNAVAILABLE,
                    "UNEXPECTED_" + unexpected.getClass().getSimpleName(),
                    "查证执行发生非预期异常，已安全收口，不输出未证实结论。",
                    retrievalResult == null ? List.of() : retrievalResult.passages(),
                    modelAttempts, providerResponseReceived, totalChatUsage,
                    retrievalMs, rerankMs, llmMs, verifyMs,
                    verifierAttempts, false, auditDetail, preAudits, runnerEvents);
        }
    }

    private Optional<Outcome> tryBuildConflictWaitingOutcome(
            AgentRunContext context,
            RuleAgentRunner.Input input,
            RuleRetrievalResult retrievalResult,
            Map<String, Object> auditDetail,
            List<SupplementaryAudit> preAudits,
            List<Event> runnerEvents
    ) {
        VersionConflict conflict = retrievalResult.versionConflicts().getFirst();
        if (conflict.candidateCohorts().size() < 2) {
            return Optional.empty();
        }
        List<String> allowedCohorts = conflict.candidateCohorts().stream().limit(32).toList();

        // 从检索结果中选择至少 2 条不同版本的同族片段用于绑定 CONFLICT 证据（合同要求 >= 2）。
        Map<String, RulePassage> onePerCohortKey = new LinkedHashMap<>();
        for (RulePassage p : retrievalResult.passages()) {
            if (p.docFamilyId().equals(conflict.docFamilyId())) {
                onePerCohortKey.putIfAbsent(p.docVersion() + "|" + p.applicableCohorts(), p);
            }
        }
        if (onePerCohortKey.size() < 2) {
            return Optional.empty();
        }
        List<RulePassage> selected = onePerCohortKey.values().stream().limit(4).toList();
        String envelopeRevision = resolveEnvelopeRevision(selected);

        List<Evidence> evidences = new ArrayList<>(selected.size());
        List<EvidenceRelation> relations = new ArrayList<>();
        String subqId = input.questions().getFirst().id();
        for (int i = 0; i < selected.size(); i++) {
            RulePassage p = selected.get(i);
            String excerpt = safeExcerpt(p.content(), 800);
            String eId = "e" + (i + 1);
            evidences.add(new Evidence(
                    eId, p.sourceId(), p.chunkId(), envelopeRevision, p.contentChecksum(),
                    0L, excerpt.length(), excerpt, UUID.randomUUID()));
            relations.add(new EvidenceRelation(eId, subqId, EvidenceRole.CONFLICT, "conflict-cohort"));
        }

        Issue conflictIssue = new Issue(
                "conflict-cohort",
                IssueKind.CONFLICT,
                ReasonCode.UNRESOLVED_CONFLICT,
                "检测到文档族 " + conflict.docFamilyId() + " 在不同年级版本（"
                        + String.join(" / ", conflict.conflictingVersions()) + "）间存在不同规则，需先确定入学年级。",
                "请先确认您的入学年级，再基于对应年级规则重新查证。");
        Issue clarifyIssue = new Issue(
                "clarify-cohort",
                IssueKind.CLARIFICATION,
                ReasonCode.MISSING_CONDITION,
                "尚未声明适用入学年级，存在跨年级规则冲突，无法直接合并结论。",
                "请补充入学年级（如：" + String.join(" / ", allowedCohorts) + "）。");
        Clarification clarification = new Clarification(
                "cohort",
                "检测到不同入学年级的规定存在差异（涉及版本：" + String.join("、", conflict.conflictingVersions())
                        + "），请问您是哪一年级入学的本科生？",
                allowedCohorts);

        List<Subquestion> subquestions = buildSingleFocusSubquestions(
                input.questions(),
                new Subquestion(subqId, Coverage.NONE, List.of(), List.of(conflictIssue, clarifyIssue), List.of(clarification)),
                IssueKind.SCOPE_LIMIT,
                ReasonCode.CURRENT_APPLICABILITY_UNKNOWN);

        ResultEnvelope envelope = new ResultEnvelope(
                input.version(),
                context.runId(),
                config.catalogueVersion(),
                envelopeRevision,
                Coverage.NONE,
                subquestions,
                evidences,
                relations);

        UUID continuationToken = UUID.randomUUID();
        finalizeContext(context, AgentRunState.INCOMPLETE);
        TaskSnapshot snapshot = new TaskSnapshot(
                RuleAgentContract.SCHEMA_VERSION,
                input.taskId(),
                UUID.randomUUID(),
                context.runId(),
                input.version(),
                TaskStatus.WAITING_USER,
                context.state(),
                true,
                envelope,
                continuationToken,
                new Execution(Mode.ONLINE, 0, 1, false, AnswerSource.VERIFIED_RULE_ONLY, ReplayCoverage.NOT_APPLICABLE));

        auditDetail.put("intercept_stage", "PRE_LLM_VERSION_CONFLICT");
        auditDetail.put("conflict_family", conflict.docFamilyId());
        auditDetail.put("llm_ms", 0L);
        auditDetail.put("verify_ms", 0L);
        auditDetail.put("verifier_attempts", 0);
        auditDetail.put("verifier_passed", false);
        auditDetail.put("fail_safe_triggered", false);
        return Optional.of(new Outcome(snapshot, runnerEvents, null, auditDetail, preAudits));
    }

    private Outcome completeSlotClarification(
            AgentRunContext context,
            RuleAgentRunner.Input input,
            HybridSlotGapAnalyzer.SlotClarificationPrompt prompt,
            Map<String, Object> auditDetail,
            List<SupplementaryAudit> preAudits,
            List<Event> runnerEvents
    ) {
        List<RulePassage> support = prompt.supportingPassages().stream().limit(3).toList();
        String envelopeRevision = resolveEnvelopeRevision(support);
        String subqId = input.questions().getFirst().id();
        List<Evidence> evidences = new ArrayList<>();
        List<EvidenceRelation> relations = new ArrayList<>();
        for (int i = 0; i < support.size(); i++) {
            RulePassage p = support.get(i);
            String excerpt = safeExcerpt(p.content(), 800);
            String eId = "e" + (i + 1);
            evidences.add(new Evidence(
                    eId, p.sourceId(), p.chunkId(), envelopeRevision, p.contentChecksum(),
                    0L, excerpt.length(), excerpt, UUID.randomUUID()));
            relations.add(new EvidenceRelation(eId, subqId, EvidenceRole.CLARIFICATION, prompt.conditionId()));
        }

        Issue clarifyIssue = new Issue(
                "clarify-" + prompt.conditionId(),
                IssueKind.CLARIFICATION,
                ReasonCode.MISSING_CONDITION,
                "待确认必要适用条件（" + prompt.conditionId() + "）后才能给出准确结论。",
                "请回复对应适用条件选项。");
        Clarification clarification = new Clarification(
                prompt.conditionId(),
                prompt.question(),
                prompt.allowedValues());

        List<Subquestion> subquestions = buildSingleFocusSubquestions(
                input.questions(),
                new Subquestion(subqId, Coverage.NONE, List.of(), List.of(clarifyIssue), List.of(clarification)),
                IssueKind.SCOPE_LIMIT,
                ReasonCode.CURRENT_APPLICABILITY_UNKNOWN);

        ResultEnvelope envelope = new ResultEnvelope(
                input.version(),
                context.runId(),
                config.catalogueVersion(),
                envelopeRevision,
                Coverage.NONE,
                subquestions,
                evidences,
                relations);

        UUID continuationToken = UUID.randomUUID();
        finalizeContext(context, AgentRunState.INCOMPLETE);
        TaskSnapshot snapshot = new TaskSnapshot(
                RuleAgentContract.SCHEMA_VERSION,
                input.taskId(),
                UUID.randomUUID(),
                context.runId(),
                input.version(),
                TaskStatus.WAITING_USER,
                context.state(),
                true,
                envelope,
                continuationToken,
                new Execution(Mode.ONLINE, 0, 1, false,
                        evidences.isEmpty() ? AnswerSource.NONE : AnswerSource.VERIFIED_RULE_ONLY,
                        ReplayCoverage.NOT_APPLICABLE));

        auditDetail.put("intercept_stage", prompt.rationaleTag());
        auditDetail.put("llm_ms", 0L);
        auditDetail.put("verify_ms", 0L);
        auditDetail.put("verifier_attempts", 0);
        auditDetail.put("verifier_passed", false);
        auditDetail.put("fail_safe_triggered", false);
        return new Outcome(snapshot, runnerEvents, null, auditDetail, preAudits);
    }

    private Outcome completeModelClarification(
            AgentRunContext context,
            RuleAgentRunner.Input input,
            ParsedClarification modelClar,
            List<RulePassage> passages,
            int modelAttempts,
            boolean providerResponseReceived,
            TokenUsage usage,
            long retrievalMs,
            long rerankMs,
            long llmMs,
            long verifyMs,
            int verifierAttempts,
            Map<String, Object> auditDetail,
            List<SupplementaryAudit> preAudits,
            List<Event> runnerEvents
    ) {
        String conditionId = sanitizeIdentifier(modelClar.conditionId(), "condition");
        List<String> allowed = modelClar.allowedValues().stream().distinct().limit(32).toList();
        List<RulePassage> support = passages.stream().limit(2).toList();
        String envelopeRevision = resolveEnvelopeRevision(support);
        String subqId = input.questions().getFirst().id();
        List<Evidence> evidences = new ArrayList<>();
        List<EvidenceRelation> relations = new ArrayList<>();
        for (int i = 0; i < support.size(); i++) {
            RulePassage p = support.get(i);
            String excerpt = safeExcerpt(p.content(), 800);
            String eId = "e" + (i + 1);
            evidences.add(new Evidence(
                    eId, p.sourceId(), p.chunkId(), envelopeRevision, p.contentChecksum(),
                    0L, excerpt.length(), excerpt, UUID.randomUUID()));
            relations.add(new EvidenceRelation(eId, subqId, EvidenceRole.CLARIFICATION, conditionId));
        }

        Issue issue = new Issue(
                "clarify-" + conditionId,
                IssueKind.CLARIFICATION,
                ReasonCode.MISSING_CONDITION,
                "需要您补充前提条件以区分适用条文。",
                "请补充该条件后继续查证。");
        Clarification clarification = new Clarification(conditionId, modelClar.question(), allowed);

        List<Subquestion> subquestions = buildSingleFocusSubquestions(
                input.questions(),
                new Subquestion(subqId, Coverage.NONE, List.of(), List.of(issue), List.of(clarification)),
                IssueKind.SCOPE_LIMIT,
                ReasonCode.CURRENT_APPLICABILITY_UNKNOWN);

        ResultEnvelope envelope = new ResultEnvelope(
                input.version(),
                context.runId(),
                config.catalogueVersion(),
                envelopeRevision,
                Coverage.NONE,
                subquestions,
                evidences,
                relations);

        UUID continuationToken = UUID.randomUUID();
        finalizeContext(context, AgentRunState.INCOMPLETE);
        TaskSnapshot snapshot = new TaskSnapshot(
                RuleAgentContract.SCHEMA_VERSION,
                input.taskId(),
                UUID.randomUUID(),
                context.runId(),
                input.version(),
                TaskStatus.WAITING_USER,
                context.state(),
                true,
                envelope,
                continuationToken,
                new Execution(Mode.ONLINE, Math.min(modelAttempts, RuleAgentContract.DEFAULT_BUDGET.maxModelAttemptsPerRun()),
                        2, providerResponseReceived,
                        providerResponseReceived ? AnswerSource.LIVE_AGENT : AnswerSource.VERIFIED_RULE_ONLY,
                        ReplayCoverage.NOT_APPLICABLE));

        populateTimingsAndFlags(auditDetail, retrievalMs, rerankMs, llmMs, verifyMs,
                verifierAttempts, true, false, null);
        return new Outcome(snapshot, runnerEvents, buildTokenUsageJson(usage), auditDetail, preAudits);
    }

    private Outcome completeAbstain(
            AgentRunContext context,
            RuleAgentRunner.Input input,
            ReasonCode reasonCode,
            String message,
            int modelAttempts,
            int toolSteps,
            boolean providerResponseReceived,
            TokenUsage usage,
            long retrievalMs,
            long rerankMs,
            long llmMs,
            long verifyMs,
            int verifierAttempts,
            boolean verifierPassed,
            boolean failSafeTriggered,
            String failSafeCode,
            Map<String, Object> auditDetail,
            List<SupplementaryAudit> preAudits,
            List<Event> runnerEvents
    ) {
        Issue abstainIssue = new Issue(
                "abstain-gap",
                reasonCode.kind,
                reasonCode,
                safeNonBlank(message, "现有已审核规章未覆盖该诉求，暂不作猜测性回答。"),
                "请补充更明确的校规关键词或向所在学院教务员、学校教务处确认最新通知。");
        List<Subquestion> items = input.questions().stream()
                .map(q -> new Subquestion(q.id(), Coverage.NONE, List.of(), List.of(abstainIssue), List.of()))
                .toList();
        ResultEnvelope envelope = new ResultEnvelope(
                input.version(),
                context.runId(),
                config.catalogueVersion(),
                config.defaultReferenceRevision(),
                Coverage.NONE,
                items,
                List.of(),
                List.of());

        finalizeContext(context, AgentRunState.INCOMPLETE);
        TaskSnapshot snapshot = new TaskSnapshot(
                RuleAgentContract.SCHEMA_VERSION,
                input.taskId(),
                UUID.randomUUID(),
                context.runId(),
                input.version(),
                TaskStatus.RESOLVED,
                context.state(),
                true,
                envelope,
                null,
                new Execution(Mode.ONLINE, Math.min(modelAttempts, RuleAgentContract.DEFAULT_BUDGET.maxModelAttemptsPerRun()),
                        toolSteps, providerResponseReceived, AnswerSource.NONE, ReplayCoverage.NOT_APPLICABLE));

        populateTimingsAndFlags(auditDetail, retrievalMs, rerankMs, llmMs, verifyMs,
                verifierAttempts, verifierPassed, failSafeTriggered, failSafeCode);
        return new Outcome(snapshot, runnerEvents, buildTokenUsageJson(usage), auditDetail, preAudits);
    }

    private Outcome completeVerifiedAnswer(
            AgentRunContext context,
            RuleAgentRunner.Input input,
            Map<String, String> mergedConditions,
            List<VerifiedClaim> verifiedClaims,
            List<String> unaddressedGaps,
            List<RulePassage> allPassages,
            int modelAttempts,
            boolean providerResponseReceived,
            TokenUsage usage,
            long retrievalMs,
            long rerankMs,
            long llmMs,
            long verifyMs,
            int verifierAttempts,
            Map<String, Object> auditDetail,
            List<SupplementaryAudit> preAudits,
            List<Event> runnerEvents
    ) {
        Map<String, String> whenMap = sanitizeWhenMap(mergedConditions);
        List<RulePassage> citedPassages = verifiedClaims.stream()
                .flatMap(vc -> vc.citations().stream())
                .map(VerifiedCitation::passage)
                .toList();
        String envelopeRevision = resolveEnvelopeRevision(citedPassages.isEmpty() ? allPassages : citedPassages);

        String subqId = input.questions().getFirst().id();
        List<Claim> claims = new ArrayList<>();
        Map<String, Evidence> evidenceByKey = new LinkedHashMap<>();
        List<EvidenceRelation> relations = new ArrayList<>();
        int totalEvidenceBytes = 0;

        for (int i = 0; i < verifiedClaims.size() && claims.size() < 16; i++) {
            VerifiedClaim vc = verifiedClaims.get(i);
            String claimId = "c" + (i + 1);
            VerifiedCitation primary = vc.citations().getFirst();
            List<String> linkedIds = new ArrayList<>();

            for (VerifiedCitation cite : vc.citations()) {
                RulePassage p = cite.passage();
                String spanKey = p.chunkId() + ":" + cite.startInclusive() + ":" + cite.endExclusive();
                Evidence existing = evidenceByKey.get(spanKey);
                if (existing != null) {
                    if (!linkedIds.contains(existing.id())) {
                        linkedIds.add(existing.id());
                        relations.add(new EvidenceRelation(existing.id(), subqId, EvidenceRole.CLAIM, claimId));
                    }
                    continue;
                }
                if (evidenceByKey.size() >= RuleAgentContract.DEFAULT_BUDGET.maxEvidenceFragments()) {
                    continue;
                }
                int quoteBytes = cite.verbatimQuote().getBytes(StandardCharsets.UTF_8).length;
                if (totalEvidenceBytes + quoteBytes > RuleAgentContract.DEFAULT_BUDGET.maxEvidenceBytes()) {
                    continue;
                }
                String eId = "e" + (evidenceByKey.size() + 1);
                Evidence created = new Evidence(
                        eId, p.sourceId(), p.chunkId(), envelopeRevision, p.contentChecksum(),
                        cite.startInclusive(), cite.endExclusive(), cite.verbatimQuote(), UUID.randomUUID());
                evidenceByKey.put(spanKey, created);
                totalEvidenceBytes += quoteBytes;
                linkedIds.add(eId);
                relations.add(new EvidenceRelation(eId, subqId, EvidenceRole.CLAIM, claimId));
            }

            // 合同强制每条 Claim 至少绑定一条 Evidence；受配额限制未绑定时舍弃多余 Claim，保持合同严密。
            if (!linkedIds.isEmpty()) {
                String factId = buildAsciiFactId(primary.passage(), i + 1);
                claims.add(new Claim(claimId, factId, vc.statement(), whenMap, ConditionSource.USER_DECLARED));
            }
        }

        if (claims.isEmpty()) {
            return completeFailSafe(
                    context, input, ReasonCode.INVALID_MODEL_RESPONSE, "EVIDENCE_BUDGET_EMPTY_CLAIMS",
                    "证据片段超出单轮配额上限无法完成结构化绑定，已降级展示相关校规原文。",
                    allPassages, modelAttempts, providerResponseReceived, usage,
                    retrievalMs, rerankMs, llmMs, verifyMs,
                    verifierAttempts, false, auditDetail, preAudits, runnerEvents);
        }

        List<Issue> issues = new ArrayList<>();
        if (unaddressedGaps != null && !unaddressedGaps.isEmpty()) {
            String gapText = String.join("；", unaddressedGaps);
            issues.add(new Issue(
                    "gap-unaddressed",
                    IssueKind.DATA_GAP,
                    ReasonCode.REVIEWED_FACT_COVERAGE_GAP,
                    safeNonBlank(gapText, "存在未被现有条款完全覆盖的次要条件缺口。"),
                    "如有进一步疑问，请补充条件或向教务处确认。"));
        }

        Coverage q1Coverage = issues.isEmpty() ? Coverage.COMPLETE : Coverage.PARTIAL;
        List<Subquestion> subquestions = buildSingleFocusSubquestions(
                input.questions(),
                new Subquestion(subqId, q1Coverage, claims, issues, List.of()),
                IssueKind.DATA_GAP,
                ReasonCode.REVIEWED_FACT_COVERAGE_GAP);
        Coverage overallCoverage = subquestions.stream().allMatch(q -> q.coverage() == Coverage.COMPLETE)
                ? Coverage.COMPLETE
                : Coverage.PARTIAL;

        ResultEnvelope envelope = new ResultEnvelope(
                input.version(),
                context.runId(),
                config.catalogueVersion(),
                envelopeRevision,
                overallCoverage,
                subquestions,
                List.copyOf(evidenceByKey.values()),
                relations);

        AgentRunState finalState = overallCoverage == Coverage.COMPLETE
                ? AgentRunState.SUCCEEDED
                : AgentRunState.INCOMPLETE;
        finalizeContext(context, finalState);
        TaskSnapshot snapshot = new TaskSnapshot(
                RuleAgentContract.SCHEMA_VERSION,
                input.taskId(),
                UUID.randomUUID(),
                context.runId(),
                input.version(),
                TaskStatus.RESOLVED,
                context.state(),
                true,
                envelope,
                null,
                new Execution(Mode.ONLINE, Math.min(modelAttempts, RuleAgentContract.DEFAULT_BUDGET.maxModelAttemptsPerRun()),
                        2, providerResponseReceived, AnswerSource.LIVE_AGENT, ReplayCoverage.NOT_APPLICABLE));

        populateTimingsAndFlags(auditDetail, retrievalMs, rerankMs, llmMs, verifyMs,
                verifierAttempts, true, false, null);
        return new Outcome(snapshot, runnerEvents, buildTokenUsageJson(usage), auditDetail, preAudits);
    }

    private Outcome completeFailSafe(
            AgentRunContext context,
            RuleAgentRunner.Input input,
            ReasonCode reasonCode,
            String failSafeCode,
            String message,
            List<RulePassage> passages,
            int modelAttempts,
            boolean providerResponseReceived,
            TokenUsage usage,
            long retrievalMs,
            long rerankMs,
            long llmMs,
            long verifyMs,
            int verifierAttempts,
            boolean verifierPassed,
            Map<String, Object> auditDetail,
            List<SupplementaryAudit> preAudits,
            List<Event> runnerEvents
    ) {
        List<RulePassage> rawClauses = passages == null ? List.of() : passages.stream().limit(3).toList();
        String envelopeRevision = resolveEnvelopeRevision(rawClauses);
        String subqId = input.questions().getFirst().id();
        List<Evidence> evidences = new ArrayList<>();
        List<EvidenceRelation> relations = new ArrayList<>();
        int totalBytes = 0;

        for (int i = 0; i < rawClauses.size(); i++) {
            RulePassage p = rawClauses.get(i);
            String excerpt = safeExcerpt(p.content(), 800);
            int bytes = excerpt.getBytes(StandardCharsets.UTF_8).length;
            if (totalBytes + bytes > RuleAgentContract.DEFAULT_BUDGET.maxEvidenceBytes()) {
                break;
            }
            String eId = "e" + (i + 1);
            evidences.add(new Evidence(
                    eId, p.sourceId(), p.chunkId(), envelopeRevision, p.contentChecksum(),
                    0L, excerpt.length(), excerpt, UUID.randomUUID()));
            totalBytes += bytes;
            relations.add(new EvidenceRelation(eId, subqId, EvidenceRole.SCOPE, "fail-safe"));
        }

        ReasonCode safeReason = reasonCode.kind == IssueKind.PROCESSING_FAILURE
                ? reasonCode
                : ReasonCode.TASK_EXECUTION_UNAVAILABLE;
        Issue failIssue = new Issue(
                "fail-safe",
                IssueKind.PROCESSING_FAILURE,
                safeReason,
                safeNonBlank(message, "查证结果未能通过原文核验，已安全拦截，仅展示相关校规原文供核对。"),
                "请仔细核对下方关联校规原文，或联系教务处人工确认。");
        List<Subquestion> items = buildSingleFocusSubquestions(
                input.questions(),
                new Subquestion(subqId, Coverage.NONE, List.of(), List.of(failIssue), List.of()),
                IssueKind.PROCESSING_FAILURE,
                safeReason);

        ResultEnvelope envelope = new ResultEnvelope(
                input.version(),
                context.runId(),
                config.catalogueVersion(),
                envelopeRevision,
                Coverage.NONE,
                items,
                evidences,
                relations);

        finalizeContext(context, AgentRunState.FAILED);
        int boundedAttempts = Math.min(Math.max(modelAttempts, providerResponseReceived ? 1 : 0),
                RuleAgentContract.DEFAULT_BUDGET.maxModelAttemptsPerRun());
        TaskSnapshot snapshot = new TaskSnapshot(
                RuleAgentContract.SCHEMA_VERSION,
                input.taskId(),
                UUID.randomUUID(),
                context.runId(),
                input.version(),
                TaskStatus.FAILED,
                context.state(),
                true,
                envelope,
                null,
                new Execution(Mode.ONLINE, boundedAttempts, passages == null || passages.isEmpty() ? 0 : 1,
                        providerResponseReceived,
                        evidences.isEmpty() ? AnswerSource.NONE : AnswerSource.VERIFIED_RULE_ONLY,
                        ReplayCoverage.NOT_APPLICABLE));

        populateTimingsAndFlags(auditDetail, retrievalMs, rerankMs, llmMs, verifyMs,
                verifierAttempts, verifierPassed, true, failSafeCode);
        return new Outcome(snapshot, runnerEvents, buildTokenUsageJson(usage), auditDetail, preAudits);
    }

    private Outcome terminateWithStopOrFailure(
            AgentRunContext context,
            RuleAgentRunner.Input input,
            ReasonCode reasonCode,
            boolean stopped,
            int modelAttempts,
            int toolSteps,
            boolean providerResponseReceived,
            List<RulePassage> passages,
            String tokenUsageJson,
            Map<String, Object> auditDetail,
            List<SupplementaryAudit> preAudits,
            List<Event> runnerEvents
    ) {
        if (!stopped && reasonCode.kind != IssueKind.PROCESSING_FAILURE) {
            reasonCode = ReasonCode.TASK_EXECUTION_UNAVAILABLE;
        }
        Issue issue = new Issue(
                stopped ? "stopped" : "failure",
                reasonCode.kind,
                reasonCode,
                stopped ? "本轮查证已停止，不输出未完成结论。" : "查证执行不可用，未作结论。",
                "请查询任务状态后决定是否重新发起查证。");
        List<Subquestion> items = input.questions().stream()
                .map(q -> new Subquestion(q.id(), Coverage.NONE, List.of(), List.of(issue), List.of()))
                .toList();
        ResultEnvelope envelope = new ResultEnvelope(
                input.version(),
                context.runId(),
                config.catalogueVersion(),
                config.defaultReferenceRevision(),
                Coverage.NONE,
                items,
                List.of(),
                List.of());
        AgentRunState state = stopped ? AgentRunState.CANCELLED : AgentRunState.FAILED;
        finalizeContext(context, state);
        TaskSnapshot snapshot = new TaskSnapshot(
                RuleAgentContract.SCHEMA_VERSION,
                input.taskId(),
                UUID.randomUUID(),
                context.runId(),
                input.version(),
                stopped ? TaskStatus.STOPPED : TaskStatus.FAILED,
                context.state(),
                true,
                envelope,
                null,
                new Execution(Mode.ONLINE,
                        Math.min(modelAttempts, RuleAgentContract.DEFAULT_BUDGET.maxModelAttemptsPerRun()),
                        toolSteps, providerResponseReceived, AnswerSource.NONE, ReplayCoverage.NOT_APPLICABLE));
        return new Outcome(snapshot, runnerEvents, tokenUsageJson, auditDetail, preAudits);
    }

    private static void finalizeContext(AgentRunContext context, AgentRunState state) {
        if (!context.finish(state) && context.isStopRequested()) {
            context.finish(AgentRunState.CANCELLED);
        }
        context.cleanupOnce(() -> { });
        context.signalTermination();
        context.publishTermination();
    }

    private static List<Subquestion> buildSingleFocusSubquestions(
            List<RuleAgentRunner.Question> questions,
            Subquestion firstSubquestion,
            IssueKind extraKind,
            ReasonCode extraReason
    ) {
        if (questions.size() <= 1) {
            return List.of(firstSubquestion);
        }
        List<Subquestion> items = new ArrayList<>(questions.size());
        items.add(firstSubquestion);
        for (int i = 1; i < questions.size(); i++) {
            String qId = questions.get(i).id();
            items.add(new Subquestion(
                    qId,
                    Coverage.NONE,
                    List.of(),
                    List.of(new Issue("subq-follow-" + i, extraKind, extraReason,
                            "请结合主问结论或单独拆问复核此分支问题。", "若需独立依据，请单独发起查证。")),
                    List.of()));
        }
        return items;
    }

    private static String buildEffectiveQuery(
            String rawQuestion, Map<String, String> mergedConditions, boolean reRetrieved) {
        if (!reRetrieved || mergedConditions.isEmpty()) {
            return rawQuestion;
        }
        String suffix = HybridSlotGapAnalyzer.toChineseConditionDescription(mergedConditions);
        if (suffix.isBlank()) {
            return rawQuestion;
        }
        return rawQuestion + "（已补充条件：" + suffix + "）";
    }

    private static Map<String, RulePassage> labelPassages(List<RulePassage> passages, int maxPassages) {
        Map<String, RulePassage> map = new LinkedHashMap<>();
        int limit = Math.min(passages.size(), Math.max(1, Math.min(8, maxPassages)));
        for (int i = 0; i < limit; i++) {
            map.put("P" + (i + 1), passages.get(i));
        }
        return map;
    }

    private static String buildUserPrompt(
            String question,
            Map<String, String> conditions,
            Map<String, RulePassage> labeledPassages
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("【用户问题】\n").append(question).append("\n\n");
        if (conditions != null && !conditions.isEmpty()) {
            sb.append("【已确认适用条件】\n");
            conditions.forEach((k, v) -> sb.append("- ").append(k).append(" = ").append(v).append('\n'));
            String condDesc = HybridSlotGapAnalyzer.toChineseConditionDescription(conditions);
            if (!condDesc.isBlank()) {
                sb.append("条件含义：").append(condDesc).append('\n');
            }
            String cohort = conditions.get(HybridSlotGapAnalyzer.AcademicSlot.COHORT.conditionId());
            if (cohort != null && !cohort.isBlank()) {
                sb.append("重要约束：学生明确适用 ").append(cohort)
                        .append(" 级，只能依据适用年级含 ALL 或 ").append(cohort)
                        .append(" 的片段作答，严禁引用或混入其他年级的数值要求。\n");
            }
            sb.append('\n');
        }
        sb.append("【检索得到的权威规章原文片段】\n");
        labeledPassages.forEach((label, p) -> {
            sb.append("### ").append(label).append(" ###\n");
            sb.append("doc_family=").append(p.docFamilyId())
                    .append(" | doc_version=").append(p.docVersion())
                    .append(" | applicable_cohorts=").append(p.applicableCohorts())
                    .append(" | clause_no=").append(safeString(p.clauseNo()))
                    .append(" | hierarchy=").append(safeString(p.hierarchyPath()));
            if (p.rerankScore() != null) {
                sb.append(" | rerank_score=").append(String.format(java.util.Locale.ROOT, "%.4f", p.rerankScore()));
            }
            sb.append("\n正文原文：\n").append(p.content()).append("\n\n");
        });
        return sb.toString();
    }

    private void populateTimingsAndFlags(
            Map<String, Object> detail,
            long retrievalMs,
            long rerankMs,
            long llmMs,
            long verifyMs,
            int verifierAttempts,
            boolean verifierPassed,
            boolean failSafeTriggered,
            String failSafeCode
    ) {
        detail.put("retrieval_ms", retrievalMs);
        detail.put("rerank_ms", rerankMs);
        detail.put("llm_ms", llmMs);
        detail.put("verify_ms", verifyMs);
        detail.put("verifier_attempts", verifierAttempts);
        detail.put("verifier_passed", verifierPassed);
        detail.put("fail_safe_triggered", failSafeTriggered);
        if (failSafeCode != null) {
            detail.put("fail_safe_code", failSafeCode);
        }
    }

    private String buildTokenUsageJson(TokenUsage usage) {
        try {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("prompt_tokens", usage.promptTokens());
            map.put("completion_tokens", usage.completionTokens());
            map.put("total_tokens", usage.totalTokens());
            map.put("chat_model", chatClient.model());
            map.put("embedding_model", embeddingModelName);
            map.put("rerank_model", rerankModelName);
            return JSON.writeValueAsString(map);
        } catch (Exception ex) {
            return null;
        }
    }

    private String resolveEnvelopeRevision(List<RulePassage> passages) {
        if (passages == null || passages.isEmpty()) {
            return config.defaultReferenceRevision();
        }
        Set<String> distinct = new LinkedHashSet<>();
        for (RulePassage p : passages) {
            if (p.docVersion() != null && !p.docVersion().isBlank()) {
                distinct.add(p.docVersion());
            }
        }
        return distinct.size() == 1 ? distinct.iterator().next() : config.defaultReferenceRevision();
    }

    private static Map<String, String> sanitizeWhenMap(Map<String, String> mergedConditions) {
        if (mergedConditions == null || mergedConditions.isEmpty()) {
            return Map.of();
        }
        Map<String, String> cleaned = new LinkedHashMap<>();
        mergedConditions.forEach((k, v) -> {
            if (cleaned.size() < 16
                    && k != null && k.matches(RuleAgentContract.IDENTIFIER_PATTERN)
                    && v != null && !v.isBlank()
                    && !HybridSlotGapAnalyzer.MULTI_VALUE_MARKER.equals(v)) {
                cleaned.put(k, v.length() <= 128 ? v.strip() : v.strip().substring(0, 128));
            }
        });
        return Map.copyOf(cleaned);
    }

    private static String buildAsciiFactId(RulePassage p, int seq) {
        String family = sanitizeIdentifier(p.docFamilyId(), "rule");
        String chunkPrefix = p.chunkId().toString().substring(0, 8);
        String raw = family + "/" + chunkPrefix + "-" + seq;
        return raw.length() <= 128 ? raw : raw.substring(0, 128);
    }

    private static String sanitizeIdentifier(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String cleaned = raw.strip().replaceAll("[^A-Za-z0-9_./:-]", "_");
        if (cleaned.isEmpty() || !Character.isLetterOrDigit(cleaned.charAt(0))) {
            cleaned = "id_" + cleaned;
        }
        return cleaned.length() <= 128 ? cleaned : cleaned.substring(0, 128);
    }

    private static ReasonCode mapChatErrorToReasonCode(ErrorKind kind) {
        return switch (kind) {
            case TIMEOUT -> ReasonCode.MODEL_TIMEOUT;
            case RATE_LIMITED -> ReasonCode.MODEL_RATE_LIMIT;
            case MISSING_API_KEY, AUTH_FAILURE -> ReasonCode.MODEL_AUTH_FAILURE;
            case CONNECTION_FAILURE -> ReasonCode.MODEL_CONNECTION_FAILURE;
            case UPSTREAM_ERROR -> ReasonCode.MODEL_UNAVAILABLE;
            case INVALID_RESPONSE -> ReasonCode.INVALID_MODEL_RESPONSE;
            case INTERRUPTED -> ReasonCode.CANCELLED;
        };
    }

    private static String normalizeCohortValue(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.strip();
        if (s.endsWith("级") && s.length() == 5) {
            s = s.substring(0, 4);
        }
        return s.isEmpty() ? null : s;
    }

    private static String safeExcerpt(String content, int maxChars) {
        if (content == null || content.isEmpty()) {
            return "<empty>";
        }
        // 直接从原文索引 0 切片而不先 strip()，确保 startInclusive=0..excerpt.length() 严格逐字对齐原分片。
        if (content.length() <= maxChars) {
            return content;
        }
        // 确保截断不劈开 UTF-16 代理对，符合 RuleAgentContract.text 校验要求。
        int end = maxChars;
        if (Character.isHighSurrogate(content.charAt(end - 1))) {
            end--;
        }
        return content.substring(0, Math.max(1, end));
    }

    private static String safeNonBlank(String value, String fallback) {
        return (value == null || value.isBlank()) ? fallback : value.strip();
    }

    private static String safeString(String value) {
        return value == null ? "" : value;
    }
}
