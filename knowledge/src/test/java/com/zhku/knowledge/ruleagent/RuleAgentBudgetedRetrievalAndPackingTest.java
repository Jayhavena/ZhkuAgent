package com.zhku.knowledge.ruleagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhku.agent.agent.runtime.AgentRunContext;
import com.zhku.knowledge.retrieval.RetrieverUnavailableException;
import com.zhku.knowledge.retrieval.structured.AcademicLexicalTokenizer;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.CandidateScore;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.RetrievalTelemetry;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.TimedRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalPort;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalRequest;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Claim;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Evidence;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Owner;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskSnapshot;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskStatus;
import com.zhku.knowledge.ruleagent.RuleAgentRunner.Input;
import com.zhku.knowledge.ruleagent.RuleAgentRunner.Outcome;
import com.zhku.knowledge.ruleagent.RuleChatClient.ChatRequest;
import com.zhku.knowledge.ruleagent.RuleChatClient.ChatResponse;
import com.zhku.knowledge.ruleagent.RuleChatClient.TokenUsage;
import com.zhku.knowledge.ruleagent.web.RuleAgentOnlineHttpConfiguration;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * P1-B（预算内跨章节补检索 + Token 有界生成前证据打包）的 Baseline-First 对照与合同测试。
 *
 * <p>本测试刻意不按 case id 硬编码检索结果：检索端口对真实条文正文做确定性的词法/条款元数据打分，
 * 让“宽泛复合问题 Top-8 被干扰条款挤占、聚焦子问补检索把遗漏条款拉回”成为可复现的检索现象，
 * 而不是直接断言某个桩列表。生成侧使用确定性本地时延/Token 记账，不代表真实在线大模型时延。</p>
 */
class RuleAgentBudgetedRetrievalAndPackingTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UUID SOURCE_ID = UUID.fromString("5b4c3a21-2025-4921-9a10-zhku00000001".replace("zhku", "0000"));
    private static final String DOC_FAMILY = "zhku_student_handbook_2025";
    private static final String DOC_VERSION = "2025.9.2";
    private static final String SOURCE_TITLE = "仲恺农业工程学院学生手册（2025年9月版）";
    private static final String HARNESS_MODEL = "deterministic-local-harness";
    private static final String EMBEDDING_MODEL = "text-embedding-v4";
    private static final String RERANK_MODEL = "qwen3-rerank";
    private static final String OMITTED_MARKER = "（……已省略非关键子项……）";

    private static final String X05 = "本科生申请国家奖学金和国家励志奖学金分别要求综合测评排名专业年级前多少、是否允许有不及格科目？如果获奖后违纪受处分怎么办？";
    private static final String X07 = "本科生因急病无法参加期末考试，最晚应在考前多久提交缓考申请？如果未按规定办缓考直接缺考，成绩怎么记、之后还能补考吗？";
    private static final String X08 = "本科课程重修要在开课学期第几周申请？重修上课时间和其他课冲突怎么办？重修或补考及格后的课程绩点怎么折算？";
    private static final String X10 = "本科生普通休学、创业休学每次最长可以休几年、累计不能超过几年？休学和应征入伍保留学籍在是否计入最长学习年限上有什么区别？";
    private static final String X12 = "本科生转专业后不适应还能退回原专业吗？如果转专业申请学期无故旷考或者报到前受了警告处分，转专业资格会怎么样？";

    private static final String L01 = "本科生课程考核与重修管理实施细则对试卷命题、印制和保密管理有哪些具体要求？";
    private static final String L02 = "本科生课程考核与重修管理实施细则对成绩评定、平时成绩和成绩复查有哪些规定？";
    private static final String L03 = "本科生课程考核与重修管理实施细则对重修教学组织、考务安排和成绩记载有哪些要求？";

    private static final String S01 = "本科生学生证遗失后如何补办？";
    private static final String S02 = "本科生图书馆借阅图书超期会怎么处理？";

    private static final HybridOnlinePipelineConfig BASELINE_CONFIG = HybridOnlinePipelineConfig.defaults()
            .withSupplementaryRetrieval(false, 0)
            .withEvidencePacking(false, 3600);
    private static final HybridOnlinePipelineConfig CANDIDATE_CONFIG = HybridOnlinePipelineConfig.defaults()
            .withSupplementaryRetrieval(true, 2)
            .withEvidencePacking(true, 2200);

    private final List<CorpusClause> clauses = handbookCorpus();
    private final Map<String, CorpusClause> byKey = clauses.stream()
            .collect(java.util.stream.Collectors.toMap(CorpusClause::key, c -> c, (a, b) -> a, LinkedHashMap::new));
    private final List<RulePassage> corpus = clauses.stream().map(this::toPassage).toList();
    private final Map<UUID, RulePassage> byChunk = corpus.stream()
            .collect(java.util.stream.Collectors.toMap(RulePassage::chunkId, p -> p, (a, b) -> a, LinkedHashMap::new));

    private final List<CaseFixture> fixtures = List.of(
            new CaseFixture("X05", X05, Set.of("scholarship-6", "scholarship-7", "scholarship-24"), true, false),
            new CaseFixture("X07", X07, Set.of("exam-45", "status-16"), true, false),
            new CaseFixture("X08", X08, Set.of("retake-47", "retake-21"), true, false),
            new CaseFixture("X10", X10, Set.of("status-36", "status-6"), true, false),
            new CaseFixture("X12", X12, Set.of("major-14", "major-17"), true, false),
            new CaseFixture("L01", L01, Set.of("long-1"), false, false),
            new CaseFixture("L02", L02, Set.of("long-2"), false, false),
            new CaseFixture("L03", L03, Set.of("long-3"), false, false),
            new CaseFixture("S01", S01, Set.of("control-1"), false, true),
            new CaseFixture("S02", S02, Set.of("control-2"), false, true)
    );

    // ------------------------------------------------------------------
    // Test 1: Baseline vs Candidate benchmark
    // ------------------------------------------------------------------

    @Test
    void baselineVsCandidateCrossChapterAndPackingBenchmark() throws Exception {
        List<RunResult> baselineRuns = new ArrayList<>();
        List<RunResult> candidateRuns = new ArrayList<>();
        long maxTopK = 0L;
        long baselineEvidenceVerified = 0L;
        long baselineEvidenceTotal = 0L;
        long candidateEvidenceVerified = 0L;
        long candidateEvidenceTotal = 0L;
        long fixtureProvisoChecksPassed = 0L;
        long fixtureProvisoChecksTotal = 0L;
        long packerPreservedProvisoSpanTotal = 0L;

        for (CaseFixture fixture : fixtures) {
            RunResult baseline = runCase(fixture, BASELINE_CONFIG, new CorpusRetriever(corpus, null, 0, q -> false, null));
            RunResult candidate = runCase(fixture, CANDIDATE_CONFIG, new CorpusRetriever(corpus, null, 0, q -> false, null));
            baselineRuns.add(baseline);
            candidateRuns.add(candidate);

            int baselineTopK = baseline.topK().size();
            int candidateTopK = candidate.topK().size();
            maxTopK = Math.max(maxTopK, Math.max(baselineTopK, candidateTopK));
            assertThat(baselineTopK).isLessThanOrEqualTo(8);
            assertThat(candidateTopK).isLessThanOrEqualTo(8);

            boolean baselineAllHit = containsAllTargets(baseline, fixture);
            boolean candidateAllHit = containsAllTargets(candidate, fixture);
            int baselineUncovered = uncovered(baseline, "uncovered_subquestions_after");
            int candidateUncovered = uncovered(candidate, "uncovered_subquestions_after");
            int supQueries = intAudit(candidate.outcome(), "supplementary_queries_count");
            int supAdded = intAudit(candidate.outcome(), "supplementary_added_passages");
            int dropped = intAudit(candidate.outcome(), "dropped_span_count");
            int preserved = intAudit(candidate.outcome(), "preserved_proviso_span_count");
            packerPreservedProvisoSpanTotal += preserved;

            // Finding #4/#6：只反查真实管线用打包后 spans 产出的已发布 Evidence 的 UTF-16 坐标，
            // 不再把完整未打包索引交给核验器制造“全部通过”的假象。
            long[] baselineEvidence = verifyPublishedEvidenceOffsets(baseline);
            long[] candidateEvidence = verifyPublishedEvidenceOffsets(candidate);
            baselineEvidenceVerified += baselineEvidence[0];
            baselineEvidenceTotal += baselineEvidence[1];
            candidateEvidenceVerified += candidateEvidence[0];
            candidateEvidenceTotal += candidateEvidence[1];

            // Finding #4.3：独立检查夹具里的但书原文是否带自己的 [P?-S?] 标签逐字留在 Candidate Prompt。
            ProvisoCheck provisoCheck = verifyFixtureProvisosInPrompt(fixture, candidate);
            fixtureProvisoChecksPassed += provisoCheck.passed();
            fixtureProvisoChecksTotal += provisoCheck.total();
            assertThat(provisoCheck.failures())
                    .as("%s ground-truth provisos must stay verbatim under their own span tags: %s",
                            fixture.id(), provisoCheck.failures())
                    .isEmpty();

            System.out.println("P1B_CASE id=" + fixture.id()
                    + " baseline_all_hit=" + baselineAllHit
                    + " candidate_all_hit=" + candidateAllHit
                    + " baseline_uncovered=" + baselineUncovered
                    + " candidate_uncovered=" + candidateUncovered
                    + " baseline_prompt_chars=" + baseline.promptChars()
                    + " candidate_prompt_chars=" + candidate.promptChars()
                    + " baseline_prompt_tokens=" + baseline.promptTokens()
                    + " candidate_prompt_tokens=" + candidate.promptTokens()
                    + " sup_queries=" + supQueries
                    + " sup_added=" + supAdded
                    + " dropped_spans=" + dropped
                    + " preserved_provisos=" + preserved
                    + " baseline_evidence_offsets=" + baselineEvidence[0] + "/" + baselineEvidence[1]
                    + " candidate_evidence_offsets=" + candidateEvidence[0] + "/" + candidateEvidence[1]
                    + " fixture_provisos=" + provisoCheck.passed() + "/" + provisoCheck.total());

            assertThat(baseline.taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            assertThat(candidate.taskStatus()).isEqualTo(TaskStatus.RESOLVED);

            if (fixture.crossChapter()) {
                // Baseline 的宽泛 Top-8 必须被干扰条款挤占；Candidate 必须把遗漏条款补回。
                assertThat(baselineAllHit).isFalse();
                assertThat(candidateAllHit).isTrue();
                assertThat(baselineUncovered).isGreaterThan(0);
                assertThat(candidateUncovered).isZero();
                if ("X05".equals(fixture.id()) || "X07".equals(fixture.id())) {
                    assertThat(baselineAllHit).as("%s must flip false -> true", fixture.id()).isFalse();
                    assertThat(candidateAllHit).as("%s must flip false -> true", fixture.id()).isTrue();
                }
            } else {
                assertThat(candidateAllHit).isTrue();
                assertThat(candidateUncovered).isZero();
            }

            if (fixture.id().startsWith("L")) {
                assertThat(candidate.promptChars()).isLessThan(baseline.promptChars());
                assertThat(candidate.promptTokens()).isLessThan(baseline.promptTokens());
                assertThat(dropped).isGreaterThan(0);
                assertThat(intAudit(candidate.outcome(), "packing_applied")).isEqualTo(1);
                assertThat(intAudit(candidate.outcome(), "packed_evidence_chars"))
                        .isLessThan(intAudit(candidate.outcome(), "raw_evidence_chars"));
            }

            if (fixture.control()) {
                assertThat(supQueries).isZero();
                assertThat(dropped).isZero();
                assertThat(claimTexts(baseline)).isEqualTo(claimTexts(candidate));
            }

            assertThat(intAudit(candidate.outcome(), "raw_evidence_chars")).isGreaterThanOrEqualTo(0);
        }

        long baselineCrossHits = 0L;
        long candidateCrossHits = 0L;
        int baselineUncoveredTotal = 0;
        int candidateUncoveredTotal = 0;
        int subquestionTotal = 0;
        long baselinePromptChars = 0L;
        long candidatePromptChars = 0L;
        long baselinePromptTokens = 0L;
        long candidatePromptTokens = 0L;
        long baselineGrandTokens = 0L;
        long candidateGrandTokens = 0L;

        for (int i = 0; i < fixtures.size(); i++) {
            CaseFixture fixture = fixtures.get(i);
            RunResult baseline = baselineRuns.get(i);
            RunResult candidate = candidateRuns.get(i);
            if (fixture.crossChapter()) {
                subquestionTotal += intAudit(baseline.outcome(), "subquestion_count");
                baselineCrossHits += containsAllTargets(baseline, fixture) ? 1 : 0;
                candidateCrossHits += containsAllTargets(candidate, fixture) ? 1 : 0;
            } else {
                subquestionTotal += intAudit(baseline.outcome(), "subquestion_count");
            }
            baselineUncoveredTotal += uncovered(baseline, "uncovered_subquestions_after");
            candidateUncoveredTotal += uncovered(candidate, "uncovered_subquestions_after");
            baselinePromptChars += baseline.promptChars();
            candidatePromptChars += candidate.promptChars();
            baselinePromptTokens += baseline.promptTokens();
            candidatePromptTokens += candidate.promptTokens();
            baselineGrandTokens += baseline.grandTokens();
            candidateGrandTokens += candidate.grandTokens();
        }

        double baselineCrossAllHit = baselineCrossHits / 5.0;
        double candidateCrossAllHit = candidateCrossHits / 5.0;
        double baselineCoverage = (subquestionTotal - baselineUncoveredTotal) / (double) subquestionTotal;
        double candidateCoverage = (subquestionTotal - candidateUncoveredTotal) / (double) subquestionTotal;
        long baselineP95 = percentile95(baselineRuns.stream().map(RunResult::simulatedLatencyMs).toList());
        long candidateP95 = percentile95(candidateRuns.stream().map(RunResult::simulatedLatencyMs).toList());
        double provisoRate = fixtureProvisoChecksTotal == 0L ? 1.0
                : fixtureProvisoChecksPassed / (double) fixtureProvisoChecksTotal;

        assertThat(candidateCrossAllHit).isGreaterThan(baselineCrossAllHit);
        assertThat(candidateCrossAllHit).isEqualTo(1.0);
        assertThat(candidateCoverage).isGreaterThan(baselineCoverage);
        assertThat(candidateUncoveredTotal).isZero();
        assertThat(candidatePromptTokens).isLessThan(baselinePromptTokens);
        assertThat(candidateP95).isLessThan(baselineP95);
        assertThat(provisoRate).isEqualTo(1.0);
        assertThat(maxTopK).isLessThanOrEqualTo(8L);
        assertThat(baselineEvidenceTotal).isPositive().isEqualTo(baselineEvidenceVerified);
        assertThat(candidateEvidenceTotal).isPositive().isEqualTo(candidateEvidenceVerified);
        assertThat(fixtureProvisoChecksTotal).isPositive().isEqualTo(fixtureProvisoChecksPassed);

        long singleQuestionExtraCalls = candidateRuns.stream()
                .filter(r -> fixtureById(r.caseId()).control())
                .mapToLong(r -> intAudit(r.outcome(), "supplementary_queries_count")).sum();
        long singleQuestionRegression = 0L;
        for (int i = 0; i < fixtures.size(); i++) {
            if (fixtures.get(i).control()) {
                if (!claimTexts(baselineRuns.get(i)).equals(claimTexts(candidateRuns.get(i)))) {
                    singleQuestionRegression++;
                }
            }
        }
        assertThat(singleQuestionExtraCalls).isZero();
        assertThat(singleQuestionRegression).isZero();

        System.out.println("P1B_COMPARISON_METRIC sample_size=10 cross_chapter_cases=5"
                + " baseline_all_hit_at_8=" + format(baselineCrossAllHit)
                + " candidate_all_hit_at_8=" + format(candidateCrossAllHit)
                + " baseline_subq_coverage=" + format(baselineCoverage)
                + " planner_subq_coverage=" + format(candidateCoverage)
                + " baseline_total_prompt_chars=" + baselinePromptChars
                + " candidate_total_prompt_chars=" + candidatePromptChars
                + " baseline_total_prompt_tokens=" + baselinePromptTokens
                + " candidate_total_prompt_tokens=" + candidatePromptTokens
                + " baseline_total_grand_tokens=" + baselineGrandTokens
                + " candidate_total_grand_tokens=" + candidateGrandTokens
                + " baseline_sim_gen_p95_ms=" + baselineP95
                + " candidate_sim_gen_p95_ms=" + candidateP95
                + " proviso_preservation_rate=" + format(provisoRate)
                + " verified_published_evidence_offsets=" + candidateEvidenceVerified + "/" + candidateEvidenceTotal
                + " baseline_verified_published_evidence_offsets="
                + baselineEvidenceVerified + "/" + baselineEvidenceTotal
                + " fixture_proviso_checks=" + fixtureProvisoChecksPassed + "/" + fixtureProvisoChecksTotal
                + " packer_preserved_proviso_spans=" + packerPreservedProvisoSpanTotal
                + " single_question_extra_calls=" + singleQuestionExtraCalls
                + " single_question_regression=" + singleQuestionRegression
                + " max_top_k_observed=" + maxTopK);
    }

    // ------------------------------------------------------------------
    // Test 2: call budget / deadline guards / hard Top-8 cap
    // ------------------------------------------------------------------

    @Test
    void supplementaryRetrievalRespectsCallBudgetAndDeadlineGuards() {
        // A. 额度 3：主检索真实消耗 embedding + rerank 后只剩 1 次，低于 3 次生成预留；
        //    补检索必须跳过，而真正会 acquire("chat") 的生成桩仍能拿走最后一次预留并 RESOLVED。
        RuleAgentProviderCallBudget budgetA = RuleAgentProviderCallBudget.bounded(3);
        RuleRetrievalPort primaryPort = new CorpusRetriever(corpus, null, 0, q -> false, null);
        RuleRetrievalPort budgetRetriever = request -> {
            // 主检索真实消耗向量 + 重排两次外发；补检索被跳过时不会进入这里。
            budgetA.acquire("embedding");
            budgetA.acquire("rerank");
            return primaryPort.retrieveWithTelemetry(request);
        };
        BudgetConsumingChatClient budgetChat = new BudgetConsumingChatClient(budgetA, List.of());
        RunOutcome budgetRun = runOutcome(X05, CANDIDATE_CONFIG, budgetRetriever, budgetChat, budgetA);
        assertThat(budgetRun.outcome().snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);
        assertThat(boolAudit(budgetRun.outcome(), "supplementary_retrieval_triggered")).isFalse();
        assertThat(intAudit(budgetRun.outcome(), "supplementary_queries_count")).isZero();
        assertThat(budgetRun.outcome().auditDetail().get("supplementary_skipped_reason"))
                .isEqualTo("INSUFFICIENT_CALL_BUDGET");
        assertThat(budgetA.snapshot().rejected()).isZero();
        assertThat(budgetA.snapshot().consumed()).isEqualTo(3);
        assertThat(budgetA.snapshot().remaining()).isZero();
        assertThat(budgetChat.callCount()).isEqualTo(1);
        assertThat(budgetRun.outcome().snapshot().execution().modelAttemptCount()).isEqualTo(1);

        // B. 额度 5：主检索 2 次后余 3 次；补检索作用域 (minRemainingAfterAcquire=1,maxCallsInScope=2)
        //    内模拟 embedding 重试 + rerank 共 3 次外发，第 3 次必须被拒绝，为 chat 保留 1 次。
        RuleAgentProviderCallBudget budgetB = RuleAgentProviderCallBudget.bounded(5);
        AtomicInteger callsB = new AtomicInteger();
        AtomicBoolean thirdRejectedInsideScope = new AtomicBoolean(false);
        RuleRetrievalPort retryRetriever = request -> {
            int call = callsB.getAndIncrement();
            budgetB.acquire("embedding");
            budgetB.acquire("rerank");
            if (call > 0) {
                try {
                    budgetB.acquire("embedding_retry");
                } catch (RuleAgentProviderCallBudget.ExhaustedException expected) {
                    thirdRejectedInsideScope.set(true);
                    throw expected;
                }
            }
            return primaryPort.retrieveWithTelemetry(request);
        };
        BudgetConsumingChatClient retryChat = new BudgetConsumingChatClient(budgetB, List.of());
        RunOutcome retryRun = runOutcome(X05, CANDIDATE_CONFIG, retryRetriever, retryChat, budgetB);
        assertThat(thirdRejectedInsideScope.get())
                .as("third supplementary provider call must be rejected to keep one call for chat")
                .isTrue();
        assertThat(retryRun.outcome().snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);
        assertThat(boolAudit(retryRun.outcome(), "supplementary_degraded")).isTrue();
        assertThat(intAudit(retryRun.outcome(), "supplementary_queries_count")).isEqualTo(1);
        assertThat(budgetB.snapshot().consumed()).isEqualTo(5);
        assertThat(budgetB.snapshot().remaining()).isZero();
        assertThat(budgetB.snapshot().rejected()).isEqualTo(1);
        assertThat(retryChat.callCount()).isEqualTo(1);

        // C. 距整轮截止不足补检索预留时，不得为可选检索挤占生成预算。
        CaseFixture x07 = fixtureById("X07");
        RuleChatClient deadlineChat = new DeterministicHarnessChatClient(List.of());
        var pipeline = new HybridOnlineRuleAgentPipeline(
                new CorpusRetriever(corpus, null, 0, q -> false, null),
                deadlineChat, CANDIDATE_CONFIG, EMBEDDING_MODEL, RERANK_MODEL);
        String question = x07.question();
        Input input = new Input(new Owner(UUID.randomUUID(), UUID.randomUUID()), UUID.randomUUID(), 1, question,
                List.of(new RuleAgentRunner.Question("q1", question)), Map.of());
        AgentRunContext context = AgentRunContext.create(question);
        Outcome deadlineOutcome;
        var deadline = new RuleAgentRunDeadline(context, Duration.ofMillis(3_000));
        try (var ignored = deadline.start()) {
            deadlineOutcome = pipeline.run(context, input);
        }
        assertThat(deadlineOutcome.snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);
        assertThat(boolAudit(deadlineOutcome, "supplementary_retrieval_triggered")).isFalse();
        assertThat(intAudit(deadlineOutcome, "supplementary_queries_count")).isZero();
        assertThat(deadlineOutcome.auditDetail().get("supplementary_skipped_reason"))
                .isEqualTo("INSUFFICIENT_DEADLINE_BUDGET");

        // D. 外层 16s 预算 > 15s 预留时才进入补检索，但子窗口最多 1s：
        //    20s 的 embedding 超时会被 limit() 压到 <=1.5s，且子窗口超时/耗尽只降级可选检索，不杀死整轮。
        CaseFixture x05 = fixtureById("X05");
        for (RuntimeException supplementaryFailure : List.of(
                new RuleAgentRunDeadline.SubBudgetExceededException("补充检索子时间窗口已耗尽"),
                new RetrieverUnavailableException("supplementary embedding timeout",
                        new HttpTimeoutException("embedding request timed out")))) {
            RuleAgentProviderCallBudget budgetD = RuleAgentProviderCallBudget.unlimited();
            AtomicInteger callsD = new AtomicInteger();
            AtomicReference<Duration> cappedTimeout = new AtomicReference<>();
            BudgetConsumingChatClient chatD = new BudgetConsumingChatClient(budgetD, List.of());
            AgentRunContext contextD = AgentRunContext.create(x05.question());
            RuleRetrievalPort probeRetriever = request -> {
                if (callsD.getAndIncrement() > 0) {
                    // 进入补检索作用域后，调用方配置的 20s 超时必须被外层预留压短。
                    Duration capped = RuleAgentRunDeadline.limit(Duration.ofSeconds(20));
                    cappedTimeout.set(capped);
                    assertThat(capped).isLessThanOrEqualTo(Duration.ofMillis(1_500));
                    assertThat(contextD.isStopRequested()).isFalse();
                    throw supplementaryFailure;
                }
                return primaryPort.retrieveWithTelemetry(request);
            };
            var guardedPipeline = new HybridOnlineRuleAgentPipeline(
                    probeRetriever, chatD, CANDIDATE_CONFIG, EMBEDDING_MODEL, RERANK_MODEL, budgetD);
            Input guardedInput = new Input(new Owner(UUID.randomUUID(), UUID.randomUUID()), UUID.randomUUID(), 1,
                    x05.question(), List.of(new RuleAgentRunner.Question("q1", x05.question())), Map.of());
            Outcome guardedOutcome;
            var outerDeadline = new RuleAgentRunDeadline(contextD, Duration.ofMillis(16_000));
            try (var ignored = outerDeadline.start()) {
                guardedOutcome = guardedPipeline.run(contextD, guardedInput);
            }
            assertThat(cappedTimeout.get())
                    .as("configured 20s embedding timeout must be capped inside the supplementary sub-window")
                    .isNotNull();
            assertThat(cappedTimeout.get()).isLessThanOrEqualTo(Duration.ofMillis(1_500));
            assertThat(contextD.isStopRequested())
                    .as("optional supplementary timeout must not stop the outer run")
                    .isFalse();
            assertThat(guardedOutcome.snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            assertThat(boolAudit(guardedOutcome, "supplementary_degraded")).isTrue();
            assertThat(boolAudit(guardedOutcome, "timeout_rejected")).isTrue();
            assertThat(chatD.callCount()).isEqualTo(1);
        }

        // E. 24 个互不重复候选（主 8 + 两个子问各 8）合并后仍严格封顶 8，主检索第 1 名保持第一。
        String twoGapQuestion = "本科生国家奖学金综合测评排名要求是什么？国家励志奖学金不及格科目限制是什么？";
        RulePassage primary1 = customPassage("t2c-p1", "第101条", "测试主检索第1条 课程管理一般规定。");
        List<RulePassage> primary = new ArrayList<>();
        primary.add(primary1);
        for (int i = 2; i <= 8; i++) {
            primary.add(customPassage("t2c-p" + i, "第10" + i + "条", "测试主检索第" + i + "条 课程管理一般规定。"));
        }
        RulePassage gapA = customPassage("t2c-a1", "第201条", "国家奖学金综合测评排名须位于专业年级前10%，且无不及格科目。");
        RulePassage gapB = customPassage("t2c-b1", "第301条", "国家励志奖学金申请须无不及格科目，并完成家庭经济困难认定。");
        List<RulePassage> batchA = new ArrayList<>();
        batchA.add(gapA);
        for (int i = 2; i <= 8; i++) {
            batchA.add(customPassage("t2c-a" + i, "第20" + i + "条", "补检索甲批次干扰条款" + i + "。"));
        }
        List<RulePassage> batchB = new ArrayList<>();
        batchB.add(gapB);
        for (int i = 2; i <= 8; i++) {
            batchB.add(customPassage("t2c-b" + i, "第30" + i + "条", "补检索乙批次干扰条款" + i + "。"));
        }
        Map<String, List<RulePassage>> overrides = new LinkedHashMap<>();
        overrides.put(twoGapQuestion, primary);
        overrides.put("国家奖学金综合测评排名要求是什么", batchA);
        overrides.put("国家励志奖学金不及格科目限制是什么", batchB);
        RunOutcome capRun = runOutcome(twoGapQuestion, CANDIDATE_CONFIG,
                new CorpusRetriever(List.of(), null, 0, q -> false, overrides));
        assertThat(capRun.outcome().snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);
        List<Map<String, Object>> topK = capRun.topK();
        assertThat(topK).hasSize(8);
        assertThat(topK.getFirst().get("chunkId")).isEqualTo(primary1.chunkId().toString());
        List<String> topChunkIds = topK.stream().map(row -> String.valueOf(row.get("chunkId"))).toList();
        assertThat(topChunkIds).contains(gapA.chunkId().toString(), gapB.chunkId().toString());
        assertThat(intAudit(capRun.outcome(), "supplementary_queries_count")).isEqualTo(2);
    }

    // ------------------------------------------------------------------
    // Test 2b: supplementary version conflict at ranks 7-8 must clarify
    // ------------------------------------------------------------------

    @Test
    void supplementaryVersionConflictAtRanksSevenAndEightTriggersClarification() {
        // Finding #2：补检索新增的异版本同条款即使只落在合并 Top-8 的第 7、8 席，
        // 也不能被生成阶段绕过；必须回到年级澄清，且绝不外发 chat。
        String sq1 = "本科生国家奖学金综合测评排名要求是什么";
        String sq2 = "本科生国家奖学金违纪受处分如何处理";
        String question = sq1 + "？" + sq2 + "？";
        List<RulePassage> primary = new ArrayList<>();
        primary.add(customPassage("t2b-p1", "第一百条", sq1 + "。"));
        for (int i = 2; i <= 6; i++) {
            primary.add(customPassage("t2b-p" + i, "第10" + i + "条", "本科教学管理一般规定第" + i + "条。"));
        }
        RulePassage oldVersion = versionedPassage("t2b-2021", "第三十条", "2021.9",
                List.of("2021", "2022"),
                "第三十条 本科生国家奖学金违纪受到纪律处分的，取消其当学年评奖资格。");
        RulePassage newVersion = versionedPassage("t2b-2025", "第三十条", "2025.9",
                List.of("2024", "2025"),
                "第三十条 本科生国家奖学金违纪受到纪律处分的，取消其当学年评奖资格并予以通报。");
        Map<String, List<RulePassage>> overrides = new LinkedHashMap<>();
        overrides.put(question, primary);
        overrides.put(sq2, List.of(oldVersion, newVersion));
        RuleAgentProviderCallBudget budget = RuleAgentProviderCallBudget.unlimited();
        BudgetConsumingChatClient chat = new BudgetConsumingChatClient(budget, List.of());
        RunOutcome run = runOutcome(question, CANDIDATE_CONFIG,
                new CorpusRetriever(List.of(), null, 0, q -> false, overrides), chat, budget);

        assertThat(run.outcome().snapshot().taskStatus()).isEqualTo(TaskStatus.WAITING_USER);
        assertThat(chat.callCount()).as("cohort conflict must be resolved before any chat call").isZero();
        List<Map<String, Object>> topK = run.topK();
        assertThat(topK).hasSize(8);
        assertThat(topK.get(6).get("chunkId")).isEqualTo(oldVersion.chunkId().toString());
        assertThat(topK.get(7).get("chunkId")).isEqualTo(newVersion.chunkId().toString());
        assertThat(intAudit(run.outcome(), "supplementary_added_passages")).isEqualTo(2);
        assertThat(run.outcome().snapshot().result().items().getFirst().clarification()).isNotEmpty();
        assertThat(run.outcome().snapshot().result().items().getFirst().clarification().getFirst().conditionId())
                .isEqualTo("cohort");
    }


    // ------------------------------------------------------------------
    // Test 3: evidence packing contract
    // ------------------------------------------------------------------

    @Test
    void evidencePackingPreservesApplicabilityAndTrailingProvisosWithoutBreakingSpanOffsets() {
        String s1 = "本规定适用于全日制普通本科生课程考核与重修管理。";
        String proviso = "但毕业班学生因不可抗力无法按期返校的除外，有下列情形之一的除外：";
        // Finding #3：三项都不含独立但书关键词，只能靠冒号引导语作为同一例外集群保留。
        String exceptionOne = "（一）经教务处核准因公派出交流期间的课程考核另行安排；";
        String exceptionTwo = "（二）应征入伍保留学籍期间的修读计划顺延至复学学期执行；";
        String exceptionThree = "（三）代表学校参加省级以上学科竞赛与考试时间重叠的按缓考流程办理。";
        StringBuilder content = new StringBuilder(s1);
        for (int i = 0; i < 12; i++) {
            content.append("（").append(ordinal(i + 1)).append("）")
                    .append("课程考核与重修管理第").append(i + 1)
                    .append("项应当由开课学院按照培养方案组织实施，任课教师须在开课前明确考核方式、成绩构成、作业要求和答疑安排，")
                    .append("学院教学负责人应当对考核方案进行审核并留存备查，相关材料按照学校教学档案管理规定归档保存，")
                    .append("上述环节应当形成书面记录并由开课学院教学秘书按学期整理归档，相关责任人员应当签字确认以确保过程可追溯、材料完整，")
                    .append("并作为课程考核质量评价、教学检查和持续改进的重要依据，接受教务处和学校教学督导的定期检查。");
        }
        content.append(proviso).append('\n')
                .append(exceptionOne).append('\n')
                .append(exceptionTwo).append('\n')
                .append(exceptionThree);
        String p1Content = content.toString();
        assertThat(p1Content.length()).isGreaterThan(2_400);

        RulePassage p1 = customPassageWithFamily("pack-p1", "第二十条",
                "第五章 课程考核与成绩管理 > 课程考核与重修管理实施细则", p1Content);
        RulePassage unrelated = customPassage("pack-unrelated", "第二条", "本规定适用于本科教学管理。");
        CorpusRetriever retriever = new CorpusRetriever(List.of(), null, 0, q -> false,
                Map.of("本科生课程考核与重修管理有哪些规定？", List.of(p1, unrelated)));
        String question = "本科生课程考核与重修管理有哪些规定？";

        // 用真实 spans 反查引用 ID，避免把 S14/S15 等位置写死后与实际切片漂移。
        var labeled = Map.of("P1", p1);
        var spans = PassageSpanIndexer.index(labeled);
        List<String> citationIds = new ArrayList<>();
        citationIds.add("P1-S1");
        for (String required : List.of(proviso, exceptionOne, exceptionTwo, exceptionThree)) {
            for (var entry : spans.entrySet()) {
                if (spans.get(entry.getKey()).text(p1.content()).contains(required)
                        && !citationIds.contains(entry.getKey())) {
                    citationIds.add(entry.getKey());
                }
            }
        }

        RunOutcome run = runOutcome(question, HybridOnlinePipelineConfig.defaults()
                .withSupplementaryRetrieval(false, 0)
                .withEvidencePacking(true, 800), retriever, citationIds);
        assertThat(run.outcome().snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);
        assertThat(boolAudit(run.outcome(), "packing_applied")).isTrue();
        assertThat(intAudit(run.outcome(), "dropped_span_count")).isGreaterThan(0);
        assertThat(intAudit(run.outcome(), "packed_evidence_chars"))
                .isLessThan(intAudit(run.outcome(), "raw_evidence_chars"));
        assertThat(intAudit(run.outcome(), "preserved_proviso_span_count")).isGreaterThanOrEqualTo(4);
        assertThat(run.prompt()).contains(s1, proviso, exceptionOne, exceptionTwo, exceptionThree);
        assertThat(run.prompt()).contains(OMITTED_MARKER);
        assertThat(run.prompt().lines().filter(line -> line.contains(OMITTED_MARKER))
                .allMatch(line -> !line.contains("[P1-S"))).isTrue();

        String spanJson = citationIds.stream().map(id -> "\"" + id + "\"")
                .collect(java.util.stream.Collectors.joining(","));
        String citationJson = "{\"decision\":\"ANSWER\",\"claims\":[{\"conclusion_type\":\"PROCESS_GUIDE\","
                + "\"applicability_condition\":\"\",\"statement\":\"依据已核验的规章原文，相关事项按条款规定执行。\","
                + "\"spanIds\":[" + spanJson + "]}],\"unaddressed_gaps\":[]}";
        var verified = DeterministicCitationVerifier.verifyWithSpans(
                citationJson, labeled, spans, null, true, question, Map.of());
        assertThat(verified.passed())
                .as("opening + proviso stem + all three exception items must pass real verifier: %s",
                        verified.violations())
                .isTrue();

        List<Evidence> evidence = run.outcome().snapshot().result().evidence();
        assertThat(evidence).isNotEmpty();
        Evidence s1Evidence = evidence.stream().filter(e -> e.quote().contains(s1)).findFirst().orElseThrow();
        Evidence exceptionCluster = evidence.stream()
                .filter(e -> e.quote().contains(proviso)
                        && e.quote().contains(exceptionOne)
                        && e.quote().contains(exceptionTwo)
                        && e.quote().contains(exceptionThree))
                .findFirst().orElseThrow();
        assertThat(s1Evidence.id()).isNotEqualTo(exceptionCluster.id());
        assertThat(s1Evidence.quote()).doesNotContain(proviso, exceptionOne, exceptionTwo, exceptionThree);
        for (Evidence ev : evidence) {
            RulePassage source = byChunkOrCustom(p1, unrelated, ev.chunkId());
            assertThat(source.content().substring((int) ev.startInclusive(), (int) ev.endExclusive()))
                    .as("evidence %s offsets must be exact", ev.id())
                    .isEqualTo(ev.quote());
        }
    }

    // ------------------------------------------------------------------
    // Test 4: supplementary failure degrades gracefully
    // ------------------------------------------------------------------

    @Test
    void supplementaryRetrievalDegradesGracefullyWithoutAbortingPrimaryAnswer() {
        CaseFixture x05 = fixtureById("X05");
        CorpusRetriever failing = new CorpusRetriever(corpus, null, 0,
                q -> !X05.equals(q), null);
        RunResult run = runCase(x05, CANDIDATE_CONFIG, failing);
        assertThat(run.taskStatus()).isEqualTo(TaskStatus.RESOLVED);
        assertThat(boolAudit(run.outcome(), "supplementary_degraded")).isTrue();
        assertThat(intAudit(run.outcome(), "supplementary_queries_count")).isEqualTo(1);
        assertThat(intAudit(run.outcome(), "supplementary_added_passages")).isZero();
        assertThat(String.valueOf(run.outcome().auditDetail().get("degradation_reason")))
                .contains("SUPPLEMENTARY_")
                .contains("RetrieverUnavailableException");
        assertThat(run.outcome().snapshot().result().items().getFirst().claims()).isNotEmpty();
        assertThat(containsAllTargets(run, fixtureById("X05"))).isFalse();
    }

    // ------------------------------------------------------------------
    // Test 5: Spring property wiring
    // ------------------------------------------------------------------

    @Test
    void onlineHttpConfigurationResolvesP1BProperties() {
        CorpusRetriever retriever = new CorpusRetriever(corpus, null, 0, q -> false, null);
        new ApplicationContextRunner()
                .withUserConfiguration(RuleAgentOnlineHttpConfiguration.class)
                .withBean(RuleRetrievalPort.class, () -> retriever)
                .withBean(RuleChatClient.class, () -> new DeterministicHarnessChatClient(List.of()))
                .withPropertyValues(
                        "zhku.rule-agent-http.enabled=true",
                        "zhku.rule-agent-http.online-enabled=true",
                        "zhku.rule-agent.quota.daily-provider-calls=20",
                        "zhku.rule-agent.quota.actor-daily-tasks=20",
                        "zhku.rule-agent.quota.actor-window-tasks=10",
                        "zhku.rule-agent.online.supplementary-retrieval-enabled=false",
                        "zhku.rule-agent.online.max-supplementary-queries=1",
                        "zhku.rule-agent.online.evidence-packing-enabled=false",
                        "zhku.rule-agent.online.max-packed-evidence-chars=1800")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    HybridOnlineRuleAgentFactory factory = context.getBean(HybridOnlineRuleAgentFactory.class);
                    Outcome outcome = runFactory(factory, L01);
                    assertThat(boolAudit(outcome, "supplementary_retrieval_enabled")).isFalse();
                    assertThat(boolAudit(outcome, "evidence_packing_enabled")).isFalse();
                    assertThat(intAudit(outcome, "supplementary_queries_count")).isZero();
                    assertThat(boolAudit(outcome, "packing_applied")).isFalse();
                    assertThat(outcome.snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);
                });

        new ApplicationContextRunner()
                .withUserConfiguration(RuleAgentOnlineHttpConfiguration.class)
                .withBean(RuleRetrievalPort.class, () -> retriever)
                .withBean(RuleChatClient.class, () -> new DeterministicHarnessChatClient(List.of()))
                .withPropertyValues(
                        "zhku.rule-agent-http.enabled=true",
                        "zhku.rule-agent-http.online-enabled=true",
                        "zhku.rule-agent.quota.daily-provider-calls=20",
                        "zhku.rule-agent.quota.actor-daily-tasks=20",
                        "zhku.rule-agent.quota.actor-window-tasks=10")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    HybridOnlineRuleAgentFactory factory = context.getBean(HybridOnlineRuleAgentFactory.class);
                    Outcome outcome = runFactory(factory, L01);
                    assertThat(boolAudit(outcome, "supplementary_retrieval_enabled")).isTrue();
                    assertThat(boolAudit(outcome, "evidence_packing_enabled")).isTrue();
                });
    }

    // ------------------------------------------------------------------
    // Runtime helpers
    // ------------------------------------------------------------------

    private RunResult runCase(CaseFixture fixture, HybridOnlinePipelineConfig config, RuleRetrievalPort retriever) {
        RunOutcome run = runOutcome(fixture.question(), config, retriever);
        return new RunResult(fixture.id(), run.outcome(), run.prompt(), run.promptTokens(),
                run.simulatedLatencyMs(), run.topK(), run.grandTokens());
    }

    private RunOutcome runOutcome(String question, HybridOnlinePipelineConfig config, RuleRetrievalPort retriever) {
        return runOutcome(question, config, retriever, List.of());
    }

    private RunOutcome runOutcome(String question, HybridOnlinePipelineConfig config, RuleRetrievalPort retriever,
                                  List<String> preferredSpans) {
        return runOutcome(question, config, retriever, preferredSpans, RuleAgentProviderCallBudget.unlimited());
    }

    private RunOutcome runOutcome(String question, HybridOnlinePipelineConfig config, RuleRetrievalPort retriever,
                                  List<String> preferredSpans, RuleAgentProviderCallBudget callBudget) {
        return runOutcome(question, config, retriever,
                new DeterministicHarnessChatClient(preferredSpans), callBudget);
    }

    private RunOutcome runOutcome(String question, HybridOnlinePipelineConfig config, RuleRetrievalPort retriever,
                                  RuleChatClient chat, RuleAgentProviderCallBudget callBudget) {
        var pipeline = new HybridOnlineRuleAgentPipeline(retriever, chat, config, EMBEDDING_MODEL, RERANK_MODEL,
                callBudget);
        Input input = new Input(new Owner(UUID.randomUUID(), UUID.randomUUID()), UUID.randomUUID(), 1, question,
                List.of(new RuleAgentRunner.Question("q1", question)), Map.of());
        Outcome outcome = pipeline.run(AgentRunContext.create(question), input);
        long grandTokens = grandTokens(outcome);
        String prompt = chat instanceof DeterministicHarnessChatClient harness ? harness.lastPrompt() : "";
        int promptTokens = chat instanceof DeterministicHarnessChatClient harness ? harness.lastPromptTokens() : 0;
        long latency = chat instanceof DeterministicHarnessChatClient harness ? harness.lastLatencyMs() : 0L;
        return new RunOutcome(outcome, prompt, promptTokens, latency, topK(outcome), grandTokens);
    }

    private Outcome runFactory(HybridOnlineRuleAgentFactory factory, String question) {
        Input input = new Input(new Owner(UUID.randomUUID(), UUID.randomUUID()), UUID.randomUUID(), 1, question,
                List.of(new RuleAgentRunner.Question("q1", question)), Map.of());
        return factory.open(input.owner(), input.taskId()).run(AgentRunContext.create(question), input);
    }

    private static List<Map<String, Object>> topK(Outcome outcome) {
        Object raw = outcome.auditDetail().get("top_k_candidates");
        if (raw instanceof List<?> list) {
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    map.forEach((k, v) -> row.put(String.valueOf(k), v));
                    rows.add(row);
                }
            }
            return rows;
        }
        return List.of();
    }

    private static int intAudit(Outcome outcome, String key) {
        Object value = outcome.auditDetail().get(key);
        if (value instanceof Boolean b) {
            return b ? 1 : 0;
        }
        return value instanceof Number number ? number.intValue() : 0;
    }

    private static boolean boolAudit(Outcome outcome, String key) {
        Object value = outcome.auditDetail().get(key);
        return value instanceof Boolean b && b;
    }

    private static int uncovered(RunResult run, String key) {
        Object value = run.outcome().auditDetail().get(key);
        return value instanceof List<?> list ? list.size() : 0;
    }

    private static long grandTokens(Outcome outcome) {
        try {
            if (outcome.tokenUsageJson() == null) {
                return 0L;
            }
            JsonNode node = JSON.readTree(outcome.tokenUsageJson());
            return node.path("grand_total_tokens").asLong(0L);
        } catch (Exception ex) {
            return 0L;
        }
    }

    private boolean containsAllTargets(RunResult run, CaseFixture fixture) {
        Set<String> observed = new LinkedHashSet<>();
        for (Map<String, Object> row : run.topK()) {
            RulePassage p = byChunk.get(UUID.fromString(String.valueOf(row.get("chunkId"))));
            if (p != null) {
                String key = keyOf(p);
                if (key != null) {
                    observed.add(key);
                }
            }
        }
        return observed.containsAll(fixture.targetKeys());
    }

    private String keyOf(RulePassage passage) {
        for (CorpusClause clause : clauses) {
            if (clause.clauseNo().equals(passage.clauseNo()) && clause.content().equals(passage.content())) {
                return clause.key();
            }
        }
        return null;
    }

    private CaseFixture fixtureById(String id) {
        return fixtures.stream().filter(f -> f.id().equals(id)).findFirst().orElseThrow();
    }

    private static List<String> claimTexts(RunResult run) {
        TaskSnapshot snapshot = run.outcome().snapshot();
        if (snapshot.result() == null || snapshot.result().items().isEmpty()) {
            return List.of();
        }
        return snapshot.result().items().getFirst().claims().stream().map(Claim::text).toList();
    }

    private long[] verifyPublishedEvidenceOffsets(RunResult run) {
        TaskSnapshot snapshot = run.outcome().snapshot();
        assertThat(snapshot.taskStatus())
                .as("%s must resolve before published evidence checks", run.caseId())
                .isEqualTo(TaskStatus.RESOLVED);
        List<Evidence> evidences = snapshot.result().evidence();
        assertThat(evidences)
                .as("%s must publish verifier-backed evidence", run.caseId())
                .isNotEmpty();
        long verified = 0L;
        for (Evidence evidence : evidences) {
            RulePassage original = byChunk.get(evidence.chunkId());
            assertThat(original)
                    .as("%s evidence %s chunk must exist in the fixture corpus", run.caseId(), evidence.id())
                    .isNotNull();
            String expected = original.content().substring(
                    (int) evidence.startInclusive(), (int) evidence.endExclusive());
            assertThat(expected)
                    .as("%s evidence %s must keep exact UTF-16 offsets", run.caseId(), evidence.id())
                    .isEqualTo(evidence.quote());
            verified++;
        }
        return new long[] {verified, evidences.size()};
    }

    /**
     * 独立核对夹具里的但书原文：必须出现在 Candidate Prompt 中带自身 [P?-S?] 标签的切片里，
     * 且该切片文本是原文的逐字 UTF-16 子串。这里不复用核验器，避免“用被测对象证明被测对象”。
     */
    private ProvisoCheck verifyFixtureProvisosInPrompt(CaseFixture fixture, RunResult run) {
        Map<String, RulePassage> labeled = labelTopK(run);
        long passed = 0L;
        long total = 0L;
        List<String> failures = new ArrayList<>();
        for (var entry : labeled.entrySet()) {
            String label = entry.getKey();
            RulePassage passage = entry.getValue();
            String key = keyOf(passage);
            CorpusClause clause = key == null ? null : byKey.get(key);
            if (clause == null) {
                continue;
            }
            Map<String, PassageSpanIndexer.Span> indexed = PassageSpanIndexer.index(label, passage.content());
            for (String proviso : clause.provisos()) {
                total++;
                boolean preserved = false;
                for (var spanEntry : indexed.entrySet()) {
                    PassageSpanIndexer.Span span = spanEntry.getValue();
                    String spanText = span.text(passage.content());
                    if (!spanText.contains(proviso)) {
                        continue;
                    }
                    String originalSlice = passage.content().substring(span.start(), span.end());
                    String tagged = "[" + spanEntry.getKey() + "] " + spanText.stripTrailing();
                    if (originalSlice.equals(spanText)
                            && run.prompt() != null
                            && run.prompt().contains(tagged)
                            && run.prompt().contains(proviso)) {
                        preserved = true;
                        break;
                    }
                }
                if (preserved) {
                    passed++;
                } else {
                    failures.add(fixture.id() + ":" + key + ":" + proviso);
                }
            }
        }
        return new ProvisoCheck(passed, total, List.copyOf(failures));
    }

    private Map<String, RulePassage> labelTopK(RunResult run) {
        Map<String, RulePassage> labeled = new LinkedHashMap<>();
        int limit = Math.min(run.topK().size(), 8);
        for (int i = 0; i < limit; i++) {
            Object chunk = run.topK().get(i).get("chunkId");
            RulePassage p = byChunk.get(UUID.fromString(String.valueOf(chunk)));
            if (p != null) {
                labeled.put("P" + (i + 1), p);
            }
        }
        return labeled;
    }

    private RulePassage byChunkOrCustom(RulePassage p1, RulePassage unrelated, UUID chunkId) {
        if (p1.chunkId().equals(chunkId)) {
            return p1;
        }
        if (unrelated.chunkId().equals(chunkId)) {
            return unrelated;
        }
        return byChunk.get(chunkId);
    }

    private static long percentile95(List<Long> values) {
        if (values.isEmpty()) {
            return 0L;
        }
        List<Long> sorted = values.stream().sorted().toList();
        int index = (int) Math.ceil(0.95 * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(index, sorted.size() - 1)));
    }

    private static String format(double value) {
        return String.format(Locale.ROOT, "%.4f", value);
    }

    // ------------------------------------------------------------------
    // Deterministic retrieval port
    // ------------------------------------------------------------------

    private static final class CorpusRetriever implements RuleRetrievalPort {
        private final List<RulePassage> corpus;
        private final RuleAgentProviderCallBudget budget;
        private final int acquirePerCall;
        private final java.util.function.Predicate<String> failPredicate;
        private final Map<String, List<RulePassage>> overrides;

        CorpusRetriever(List<RulePassage> corpus, RuleAgentProviderCallBudget budget, int acquirePerCall,
                        java.util.function.Predicate<String> failPredicate,
                        Map<String, List<RulePassage>> overrides) {
            this.corpus = corpus;
            this.budget = budget;
            this.acquirePerCall = acquirePerCall;
            this.failPredicate = failPredicate;
            this.overrides = overrides == null ? Map.of() : overrides;
        }

        @Override
        public TimedRetrievalResult retrieveWithTelemetry(RuleRetrievalRequest request) {
            if (budget != null) {
                for (int i = 0; i < acquirePerCall; i++) {
                    budget.acquire("deterministic-retrieval");
                }
            }
            if (failPredicate != null && failPredicate.test(request.query())) {
                throw new RetrieverUnavailableException("supplementary shard unavailable: " + request.query());
            }
            List<RulePassage> hits = overrideFor(request.query());
            if (hits == null) {
                hits = rank(request.query(), request.topK());
            }
            List<RulePassage> limited = new ArrayList<>();
            int order = 0;
            for (RulePassage passage : hits.stream().limit(request.topK()).toList()) {
                limited.add(passage.rerankScore() != null ? passage
                        : passage.withRerankScore(Math.max(0.80, 0.97 - 0.01 * order)));
                order++;
            }
            Map<UUID, CandidateScore> scores = new LinkedHashMap<>();
            for (RulePassage p : limited) {
                scores.put(p.chunkId(), new CandidateScore(0.08 + 0.02 * (p.content().length() % 7), 5.0));
            }
            RetrievalTelemetry telemetry = new RetrievalTelemetry(
                    24L + request.query().length() / 6L, 9L, 7L, 4L, 2L,
                    18, 12, limited.size(), EMBEDDING_MODEL,
                    Math.max(1, request.query().length() / 3), Math.max(1, request.query().length() / 3),
                    RERANK_MODEL, 120, 0, 120, scores);
            long retrievalMs = 10L + request.query().length() / 8L;
            long rerankMs = 30L + limited.size() * 3L;
            return new TimedRetrievalResult(new RuleRetrievalResult(
                    limited, List.of(), true, true, true, false, null), retrievalMs, rerankMs, telemetry);
        }

        private List<RulePassage> overrideFor(String query) {
            // 先精确匹配主查询，再对补检索子问做包含匹配，避免主查询覆盖所有子问批次。
            for (var entry : overrides.entrySet()) {
                if (entry.getKey().equals(query)) {
                    return entry.getValue();
                }
            }
            for (var entry : overrides.entrySet()) {
                if (query.contains(entry.getKey())) {
                    return entry.getValue();
                }
            }
            return null;
        }

        private List<RulePassage> rank(String query, int topK) {
            List<Scored> scored = new ArrayList<>();
            for (RulePassage passage : corpus) {
                double lexical = queryCoverage(query, passage);
                scored.add(new Scored(passage, lexical));
            }
            scored.sort(Comparator.comparingDouble(Scored::score).reversed()
                    .thenComparingInt(s -> s.passage().content().length())
                    .thenComparing(s -> s.passage().chunkId()));
            int limit = Math.min(topK, scored.size());
            if (limit == 0) {
                return List.of();
            }
            double max = scored.getFirst().score();
            List<RulePassage> result = new ArrayList<>(limit);
            for (int i = 0; i < limit; i++) {
                Scored item = scored.get(i);
                double ratio = max <= 0.0 ? 0.0 : item.score() / max;
                double rerank = Math.min(0.98, 0.80 + 0.18 * ratio);
                result.add(item.passage().withRerankScore(rerank));
            }
            return result;
        }

        private static double queryCoverage(String query, RulePassage passage) {
            Set<String> queryTerms = new LinkedHashSet<>(AcademicLexicalTokenizer.extractQueryTerms(query));
            if (queryTerms.isEmpty()) {
                return 0.0;
            }
            String body = AcademicLexicalTokenizer.normalizeText(passage.content()).toLowerCase(Locale.ROOT);
            String meta = AcademicLexicalTokenizer.normalizeText(passage.sourceTitle() + " "
                    + passage.hierarchyPath() + " "
                    + (passage.clauseNo() == null ? "" : passage.clauseNo())).toLowerCase(Locale.ROOT);
            double matched = 0.0;
            double total = 0.0;
            for (String term : queryTerms) {
                double weight = term.length() >= 3 ? term.length() : 2.0;
                total += weight;
                int bodyTf = occurrences(body, term);
                if (bodyTf > 0) {
                    // 词频饱和：真实 BM25 不会把重复出现的核心术语完全去重。
                    matched += weight * (1.0 + Math.log(bodyTf));
                } else {
                    int metaTf = occurrences(meta, term);
                    if (metaTf > 0) {
                        // 章节导航词（如“实施细则/课程考核”）是真实检索中的结构化信号，
                        // 只按正文共现打分会让长条款被短干扰条款压过。
                        matched += weight * 1.5 * (1.0 + Math.log(metaTf));
                    }
                }
            }
            double coverage = total == 0.0 ? 0.0 : matched / total;
            double lengthFactor = 1.0 / Math.sqrt(1.0 + passage.content().length() / 2200.0);
            return coverage * lengthFactor;
        }

        private static int occurrences(String text, String term) {
            if (term.isEmpty()) {
                return 0;
            }
            int count = 0;
            int from = 0;
            int at;
            while ((at = text.indexOf(term, from)) >= 0) {
                count++;
                from = at + term.length();
            }
            return count;
        }

        private record Scored(RulePassage passage, double score) { }
    }

    // ------------------------------------------------------------------
    // Deterministic generation harness
    // ------------------------------------------------------------------

    private static final class DeterministicHarnessChatClient implements RuleChatClient {
        private static final Pattern SPAN_LINE = Pattern.compile("\\[(P\\d+-S\\d+)] ([^\\n]*)");
        private static final Pattern PROVISO_SPAN = Pattern.compile(
                "但|除外|除非|例外|不适用|不予|不得|禁止|有下列情形之一|特殊情况");
        private final List<String> preferredSpans;
        private final AtomicReference<String> prompt = new AtomicReference<>("");
        private final AtomicReference<TokenUsage> usage = new AtomicReference<>(TokenUsage.ZERO);
        private final AtomicReference<Long> latency = new AtomicReference<>(0L);

        DeterministicHarnessChatClient(List<String> preferredSpans) {
            this.preferredSpans = List.copyOf(preferredSpans);
        }

        @Override
        public ChatResponse complete(ChatRequest request) {
            prompt.set(request.userPrompt());
            int promptTokens = Math.max(100, (int) Math.round(request.userPrompt().length() / 1.5));
            // 确定性本地时延模型：仅用于同环境 Baseline/Candidate 相对比较，不代表真实在线 LLM 时延。
            long latencyMs = 150L + request.userPrompt().length() / 4L;
            usage.set(new TokenUsage(promptTokens, 120, promptTokens + 120));
            latency.set(latencyMs);
            List<VisibleSpan> visible = visibleSpans(request.userPrompt());
            List<String> spans = preferredSpans.stream()
                    .filter(id -> visible.stream().anyMatch(span -> span.id().equals(id)))
                    .toList();
            if (spans.isEmpty()) {
                // 模型只能引用它真正看到的句段：优先但书，再补各条款开头与其余可见内容，最多 8 条。
                spans = selectVisibleEvidenceSpans(visible);
            }
            String spanJson = spans.stream().map(id -> "\"" + id + "\"")
                    .collect(java.util.stream.Collectors.joining(","));
            String statement = spans.isEmpty()
                    ? "依据已核验的规章原文，相关事项按条款规定执行。"
                    : "依据 " + String.join("、", spans) + " 等已核验原文句段，相关事项按条款规定执行。";
            String content = "{\"decision\":\"ANSWER\",\"claims\":[{\"conclusion_type\":\"PROCESS_GUIDE\","
                    + "\"applicability_condition\":\"\",\"statement\":\"" + statement + "\","
                    + "\"spanIds\":[" + spanJson + "]}],\"unaddressed_gaps\":[]}";
            return new ChatResponse(content, HARNESS_MODEL, usage.get(), latencyMs, "stop");
        }

        @Override
        public String model() {
            return HARNESS_MODEL;
        }

        String lastPrompt() {
            return prompt.get();
        }

        int lastPromptTokens() {
            return usage.get().promptTokens();
        }

        long lastLatencyMs() {
            return latency.get();
        }

        private static List<VisibleSpan> visibleSpans(String prompt) {
            Matcher matcher = SPAN_LINE.matcher(prompt);
            List<VisibleSpan> spans = new ArrayList<>();
            while (matcher.find()) {
                spans.add(new VisibleSpan(matcher.group(1), matcher.group(2)));
            }
            return spans;
        }

        private static List<String> selectVisibleEvidenceSpans(List<VisibleSpan> visible) {
            if (visible.isEmpty()) {
                return List.of();
            }
            LinkedHashSet<String> selected = new LinkedHashSet<>();
            for (VisibleSpan span : visible) {
                if (PROVISO_SPAN.matcher(span.text()).find()) {
                    selected.add(span.id());
                    if (selected.size() >= 8) {
                        return List.copyOf(selected);
                    }
                }
            }
            for (VisibleSpan span : visible) {
                if (span.id().endsWith("-S1")) {
                    selected.add(span.id());
                    if (selected.size() >= 8) {
                        return List.copyOf(selected);
                    }
                }
            }
            for (VisibleSpan span : visible) {
                selected.add(span.id());
                if (selected.size() >= 8) {
                    return List.copyOf(selected);
                }
            }
            return List.copyOf(selected);
        }

        private record VisibleSpan(String id, String text) { }
    }

    /** 真实消耗 chat 额度的生成桩：证明预算跳过逻辑没有偷偷替 chat 预扣或放行。 */
    private static final class BudgetConsumingChatClient implements RuleChatClient {
        private final RuleAgentProviderCallBudget budget;
        private final DeterministicHarnessChatClient delegate;
        private final AtomicInteger calls = new AtomicInteger();

        BudgetConsumingChatClient(RuleAgentProviderCallBudget budget, List<String> preferredSpans) {
            this.budget = budget;
            this.delegate = new DeterministicHarnessChatClient(preferredSpans);
        }

        @Override
        public ChatResponse complete(ChatRequest request) {
            budget.acquire("chat");
            calls.incrementAndGet();
            return delegate.complete(request);
        }

        @Override
        public String model() {
            return delegate.model();
        }

        int callCount() {
            return calls.get();
        }
    }

    // ------------------------------------------------------------------
    // Corpus
    // ------------------------------------------------------------------

    private static List<CorpusClause> handbookCorpus() {
        List<CorpusClause> list = new ArrayList<>();

        // 国家奖助学金实施办法：3 个目标条款 + 6 个评选/发放/名额干扰条款。
        list.add(clause("scholarship-6", "第六条", "第三章 奖助学金管理 > 国家奖助学金实施办法",
                "第六条 本科生申请国家奖学金，须同时满足综合测评排名位于本专业年级前10%、上一学年所有课程无不及格科目、学年德育考核合格等条件；综合测评排名以学院奖助学金评审小组审核公示结果为准。但入学不满一学年或者休学期间的学生除外。",
                "但入学不满一学年或者休学期间的学生除外。"));
        list.add(clause("scholarship-7", "第七条", "第三章 奖助学金管理 > 国家奖助学金实施办法",
                "第七条 本科生申请国家励志奖学金，须经家庭经济困难认定，且综合测评排名位于本专业年级前30%、上一学年无不及格科目；同一学年内国家奖学金与国家励志奖学金不得兼得。但家庭经济困难认定未通过的学生除外。",
                "但家庭经济困难认定未通过的学生除外。"));
        list.add(clause("scholarship-24", "第二十四条", "第三章 奖助学金管理 > 国家奖助学金实施办法",
                "第二十四条 获奖学生违纪受到处分的，取消其获奖资格，收回已发放资金。学校学生工作处应当将处理决定送达学生本人，并抄送财务处、教务处备案，相关材料归入学生诚信档案。但处分经依法撤销的除外。",
                "但处分经依法撤销的除外。"));
        list.add(clause("scholarship-8", "第八条", "第三章 奖助学金管理 > 国家奖助学金实施办法",
                "第八条 国家奖学金和国家励志奖学金评选按照个人申请、班级民主评议、学院评审、学校公示的程序进行；学院应结合综合测评排名、专业年级分布、上一学年不及格科目和家庭经济状况提出获奖学生推荐名单，公示时间不少于5个工作日。"));
        list.add(clause("scholarship-9", "第九条", "第三章 奖助学金管理 > 国家奖助学金实施办法",
                "第九条 学校根据各学院在校生人数、家庭经济困难学生比例、综合测评排名情况和上一年度评审质量分配国家奖学金、国家励志奖学金名额；名额分配应当兼顾专业年级结构和不及格科目比例，方案经学校学生资助工作领导小组审定后下达。"));
        list.add(clause("scholarship-10", "第十条", "第三章 奖助学金管理 > 国家奖助学金实施办法",
                "第十条 国家奖学金、国家励志奖学金资金按学年一次性发放至获奖学生本人银行卡，任何单位和个人不得截留、挤占、挪用；发放名单应当与综合测评排名、专业年级公示名单和不及格科目审核结果保持一致。"));
        list.add(clause("scholarship-11", "第十一条", "第三章 奖助学金管理 > 国家奖助学金实施办法",
                "第十一条 申请国家奖学金、国家励志奖学金须提交申请表、上一学年成绩单、综合测评排名证明、专业年级排名证明和家庭经济困难认定材料；获奖学生材料不齐的，学院应一次性告知补正。"));
        list.add(clause("scholarship-12", "第十二条", "第三章 奖助学金管理 > 国家奖助学金实施办法",
                "第十二条 学院应成立奖助学金评审小组，对申请材料、综合测评排名、专业年级分布和不及格科目情况进行复核，并将获奖学生评审结果在本学院范围内公示；学生对评审结果有异议的，可在公示期内向学生工作处提出书面申诉。"));
        list.add(clause("scholarship-13", "第十三条", "第三章 奖助学金管理 > 国家奖助学金实施办法",
                "第十三条 同一学年内国家奖学金与国家励志奖学金不可兼得；获得国家奖学金的学生可以同时获得国家助学金，但不再重复发放校内同类奖学金。获奖学生的综合测评排名、专业年级和不及格科目情况仍须按评审要求公示。"));

        // 课程考核管理规定：第四十五条与第十六条跨章节；7 个考试干扰条款（其中仅有补考、无缺考）。
        list.add(clause("exam-45", "第四十五条", "第四章 课程考核 > 本科课程考核管理规定",
                "第四十五条 本科生因急病无法参加期末考试的，最迟应当在考前一周提交缓考申请，并附二级甲等以上医院诊断证明；未按规定办理缓考手续直接缺考的，该课程考核成绩按0分记，并按缺考处理。但突发急症当场无法提交材料的，应当在考试结束后24小时内补办。",
                "但突发急症当场无法提交材料的，应当在考试结束后24小时内补办。"));
        list.add(clause("status-16", "第十六条", "第二章 学籍管理 > 学分制学籍管理规定",
                "第十六条 学生无故缺考的，该课程成绩以零分计，不得参加补考，只能重修；任课教师应当在成绩册中注明缺考原因，学院应当将处理结果告知学生本人并做好教育帮扶。学校应当建立缺考学生教育帮扶台账，由辅导员、班主任和任课教师共同做好学业指导，并将相关情况纳入学风建设年度报告。但经批准后参加补考的，成绩按实际得分记载。",
                "但经批准后参加补考的，成绩按实际得分记载。"));
        list.add(clause("exam-41", "第四十一条", "第四章 课程考核 > 本科课程考核管理规定",
                "第四十一条 期末考试周由教务处统一编排，因急病申请缓考的学生名单由学院汇总，课程成绩按正常考试记载，需要重修的按重修规定办理；考生应当提前15分钟凭学生证进入考场，按座位号就座。"));
        list.add(clause("exam-42", "第四十二条", "第四章 课程考核 > 本科课程考核管理规定",
                "第四十二条 考生进入考场后应当关闭通讯工具并交由监考人员集中保管；考试期间考试违纪的，按照学校考试违纪处分规定处理，课程成绩记零分并记入学籍档案，不得携带与考试内容相关的资料。"));
        list.add(clause("exam-43", "第四十三条", "第四章 课程考核 > 本科课程考核管理规定",
                "第四十三条 监考人员应当在考试开始前宣读考场规则，核对缓考和补考学生名单，清点试卷份数；发现考生未按规定参加补考的，应当当场制止并如实填写考场记录，课程成绩按实际考核情况记载。"));
        list.add(clause("exam-44", "第四十四条", "第四章 课程考核 > 本科课程考核管理规定",
                "第四十四条 本科生因急病无法参加期末考试的，可以申请缓考或者补考；期末考试试卷命题应当以课程教学大纲为依据，获准缓考或者参加补考的学生应当使用同等难度的试卷，课程成绩按评分标准评定。"));
        list.add(clause("exam-46", "第四十六条", "第四章 课程考核 > 本科课程考核管理规定",
                "第四十六条 学生对课程成绩有异议的，可以在成绩公布后5个工作日内向开课学院提出书面复查申请；复查范围限于漏评、错登、错统，补考和重修课程的成绩复查参照本条规定办理。"));
        list.add(clause("exam-48", "第四十八条", "第四章 课程考核 > 本科课程考核管理规定",
                "第四十八条 补考一般安排在下一学期开学初进行，具体时间由教务处统一公布；参加补考的学生应当按通知要求办理报名手续，补考成绩按实际得分记载，补考后仍需重修的按重修规定办理。"));
        list.add(clause("exam-49", "第四十九条", "第四章 课程考核 > 本科课程考核管理规定",
                "第四十九条 缓考一般安排在下一学期开学初组织；获准缓考的学生应当按通知参加考试，缓考成绩按正常考试记载，缓考后需要补考或者重修的，可以按规定提出申请并按学校有关规定办理。"));

        // 重修管理：第四十七条与第二十一条跨章节；7 个重修流程干扰条款。
        list.add(clause("retake-47", "第四十七条", "第五章 重修与成绩管理 > 本科课程重修管理规定",
                "第四十七条 本科生课程重修应当在课程开设学期第二周内通过教务管理系统提交申请，逾期不再受理；重修课程的上课时间与其他课程冲突的，可以申请免听或者参加单独辅导，但应当按要求完成课程考核。但毕业班学生因课程冲突无法跟班重修的，可以申请在毕业学期一次性补修。",
                "但毕业班学生因课程冲突无法跟班重修的，可以申请在毕业学期一次性补修。"));
        list.add(clause("retake-21", "第二十一条", "第五章 重修与成绩管理 > 本科课程重修管理规定",
                "第二十一条 重修或者补考成绩及格后，课程绩点按照实际考核成绩记入平均学分绩点；重修成绩标注“重修”字样，补考成绩标注“补考”字样，并在成绩档案中保留原考核记录。平均学分绩点的具体计算方法由教务处按照学校学籍管理规定统一执行。教务处在每学期末统一发布课程绩点结果，学院负责向学生做好解释说明。但原课程成绩已经合格的，不得重复修读。",
                "但原课程成绩已经合格的，不得重复修读。"));
        list.add(clause("retake-61", "第六十一条", "第五章 重修与成绩管理 > 本科课程重修管理规定",
                "第六十一条 本科生必修课考核不合格的，应当参加课程重修；专业选修课考核不合格的，可以重修或者改选其他课程。重修或者补考申请应当在开课学期第二周内提出，重修范围以人才培养方案、课程考核结果和上课时间安排为准。"));
        list.add(clause("retake-62", "第六十二条", "第五章 重修与成绩管理 > 本科课程重修管理规定",
                "第六十二条 重修、补考选课与正常选课同步进行，学生应当在开课学期规定时间内登录教务管理系统完成选课；逾期未选课的，视为放弃当学期重修机会，上课时间冲突的可以申请调整教学班。"));
        list.add(clause("retake-63", "第六十三条", "第五章 重修与成绩管理 > 本科课程重修管理规定",
                "第六十三条 重修、补考人数达到开班要求的，由开课学院单独编班授课；人数不足的，可以采取跟班听课、单独辅导或者线上学习等方式组织教学，上课时间与其他课程冲突的应当提前报备，开课学期、申请时间和课程成绩按教学安排执行。"));
        list.add(clause("retake-64", "第六十四条", "第五章 重修与成绩管理 > 本科课程重修管理规定",
                "第六十四条 重修、补考课程考核由开课学院统一组织，补考要求与正常课程保持一致；重修、补考考试时间不得与正常课程考试时间冲突，考核成绩按实际得分记载并纳入课程成绩档案，开课学期和申请时间按教务管理系统公布执行。"));
        list.add(clause("retake-65", "第六十五条", "第五章 重修与成绩管理 > 本科课程重修管理规定",
                "第六十五条 重修课程成绩按实际考核得分记载并折算相应的课程绩点，在成绩档案中标注“重修”字样；重修前的原课程成绩继续保留备查，不作为毕业学分审核依据，开课学期和课程绩点折算结果由学院负责解释。"));
        list.add(clause("retake-66", "第六十六条", "第五章 重修与成绩管理 > 本科课程重修管理规定",
                "第六十六条 学生因上课时间与其他课程冲突无法参加重修、补考课堂教学的，可以申请免听；免听学生应当完成课程作业、实验和考核，免听申请由开课学院审批并报教务处备案，开课学期和课程成绩按学校规定记载。"));
        list.add(clause("retake-67", "第六十七条", "第五章 重修与成绩管理 > 本科课程重修管理规定",
                "第六十七条 结业学生在最长学习年限内可以申请返校重修或者补考不合格课程；重修、补考合格并达到毕业要求的，可以申请换发毕业证书，开课学期、申请时间、课程成绩、折算办法和学分按学校规定记载。"));

        // 学籍管理：第三十六条与第六条跨章节；7 个休学/复学干扰条款（均不含“入伍”）。
        list.add(clause("status-36", "第三十六条", "第二章 学籍管理 > 学分制学籍管理规定",
                "第三十六条 本科生普通休学每次最长不得超过2年，创业休学每次最长不得超过3年；休学累计不得超过4年。本科生普通休学、创业休学每次最长可以休几年、累计不能超过几年，按本条规定的年限执行。休学期间学校保留学籍，但休学时间不计入在校学习时间。但因病休学期满未办理复学的除外。",
                "但因病休学期满未办理复学的除外。"));
        list.add(clause("status-6", "第六条", "第二章 学籍管理 > 学分制学籍管理规定",
                "第六条 本科生应征入伍保留学籍的，其服役期间不计入最长学习年限；休学时间则计入最长学习年限。休学与入伍的学籍处理规则不同，学生应当按照规定办理相关手续。学校有关部门应当建立工作台账，及时做好政策告知和手续衔接，确保学生权益不受影响。但退役后未按期办理复学的除外。",
                "但退役后未按期办理复学的除外。"));
        list.add(clause("status-31", "第三十一条", "第二章 学籍管理 > 学分制学籍管理规定",
                "第三十一条 本科生普通休学、创业休学应当由本人提出书面申请，经所在学院审核同意后报教务处审批；休学申请应当说明休学原因、预计复学时间和累计休学年限，并附相关证明材料，学籍异动学生按有关规定办理，本科生普通休学、创业休学每次最长可以休几年、累计不能超过几年，学籍处理和最长学习年限按学校规定执行。"));
        list.add(clause("status-32", "第三十二条", "第二章 学籍管理 > 学分制学籍管理规定",
                "第三十二条 学生休学期满需要复学的，应当在学期开学前两周内提交复学申请，并附相关证明材料；经学校复查合格后办理复学手续，学籍保留和最长学习年限按学校规定衔接计算，累计休学年限一并核定，学籍异动学生按有关规定办理，本科生普通休学、创业休学每次最长可以休几年、累计不能超过几年，学籍处理和最长学习年限按学校规定执行。"));
        list.add(clause("status-33", "第三十三条", "第二章 学籍管理 > 学分制学籍管理规定",
                "第三十三条 休学学生应当办理离校手续，学校保留其学籍；普通休学、创业休学期间学生不享受在校学习学生待遇，也不得参加课程考核，累计休学年限计入最长学习年限，学籍异动学生按有关规定办理，本科生普通休学、创业休学每次最长可以休几年、累计不能超过几年，学籍处理和最长学习年限按学校规定执行。"));
        list.add(clause("status-34", "第三十四条", "第二章 学籍管理 > 学分制学籍管理规定",
                "第三十四条 学生普通休学、创业休学期间因病或者其它原因需要延长休学时间的，应当在休学期满前提出延长申请，延长时间计入休学累计年限和最长学习年限，学籍保留学生按有关规定办理，本科生普通休学、创业休学每次最长可以休几年、累计不能超过几年，学籍处理和最长学习年限按学校规定执行。"));
        list.add(clause("status-35", "第三十五条", "第二章 学籍管理 > 学分制学籍管理规定",
                "第三十五条 学生有下列情形之一，应当办理退学手续：学业成绩未达到学校要求，或者在学校规定的最长学习年限内未完成学业，或者普通休学、创业休学累计超过学校规定年限的；学籍异动学生按有关规定办理，本科生普通休学、创业休学每次最长可以休几年、累计不能超过几年，学籍处理和最长学习年限按学校规定执行。"));
        list.add(clause("status-37", "第三十七条", "第二章 学籍管理 > 学分制学籍管理规定",
                "第三十七条 退役士兵学生休学、复学后，可以按照学校有关规定申请学分认定和课程免修；学籍保留、复学手续和最长学习年限的衔接由教务处和武装部共同确定，累计休学年限按学校规定计算，本科生普通休学、创业休学每次最长可以休几年、累计不能超过几年，学籍处理和最长学习年限按学校规定执行。"));
        list.add(clause("status-38", "第三十八条", "第二章 学籍管理 > 学分制学籍管理规定",
                "第三十八条 学籍异动学生学籍保留期间应当遵守国家法律法规和学校规章制度；学籍保留期满未按规定办理复学手续的，按自动退学处理，累计学籍保留时间和最长学习年限按学校规定衔接计算，本科生普通休学、创业休学每次最长可以休几年、累计不能超过几年，学籍处理和最长学习年限按学校规定执行。"));

        // 转专业：第十四条与第十七条跨章节；7 个流程干扰条款。
        list.add(clause("major-14", "第十四条", "第六章 转专业管理 > 本科生转专业管理办法",
                "第十四条 本科生转专业后不适应新专业学习的，可以在转入学期开学后两周内申请退回原专业；退回原专业应当经转出学院、转入学院同意并报教务处审批。申请学期、报到和资格要求按学校规定执行，退回原专业手续由转入学院办理。但原专业已经停招或者培养方案发生重大调整的除外。",
                "但原专业已经停招或者培养方案发生重大调整的除外。"));
        list.add(clause("major-17", "第十七条", "第六章 转专业管理 > 本科生转专业管理办法",
                "第十七条 转专业学生无故旷考或者受到纪律处分的，取消其申请资格；已经办理手续的，退回原专业学习。学院应当将处理结果书面告知学生本人，并做好教育引导和后续学业安排。但处分经依法撤销或者旷考经批准的除外。",
                "但处分经依法撤销或者旷考经批准的除外。"));
        list.add(clause("major-11", "第十一条", "第六章 转专业管理 > 本科生转专业管理办法",
                "第十一条 本科生转专业应当在一年级或者二年级春季学期提出申请，每人限报一个专业；转专业申请须经转出学院同意、转入学院考核并公示，申请学期不得同时申请其他专业，受到处分的按学校规定处理，退回原专业和资格审核按学校规定办理。"));
        list.add(clause("major-12", "第十二条", "第六章 转专业管理 > 本科生转专业管理办法",
                "第十二条 各学院应当根据专业办学条件、师资力量和就业情况确定转专业接收名额；接收名额、考核办法、申请资格、申请学期和录取规则应当提前向学生公布，无故旷考的按学校规定处理，退回原专业和报到要求同步公布。"));
        list.add(clause("major-13", "第十三条", "第六章 转专业管理 > 本科生转专业管理办法",
                "第十三条 转专业考核一般包括笔试和面试，重点考察学生的学习能力、专业兴趣和综合素质；考核成绩相同的，按学业成绩、申请学期表现和资格审核结果排序，无故旷考的按学校规定处理，退回原专业和报到要求按学校规定执行。"));
        list.add(clause("major-15", "第十五条", "第六章 转专业管理 > 本科生转专业管理办法",
                "第十五条 转专业学生应当按转入专业培养方案补修相应课程；原专业已修课程经认定后可以替代转入专业课程，不适应新专业学习的可以申请学业指导，申请学期无故旷考的按学校规定处理，退回原专业按学校规定办理。"));
        list.add(clause("major-16", "第十六条", "第六章 转专业管理 > 本科生转专业管理办法",
                "第十六条 转专业学生的学籍、成绩和档案应当及时转入转入学院管理；学生应当在规定期限内到新专业报到注册，申请学期逾期未报到或者无故旷考的按放弃转专业资格处理，退回原专业手续同步办理。"));
        list.add(clause("major-18", "第十八条", "第六章 转专业管理 > 本科生转专业管理办法",
                "第十八条 转专业工作应当坚持公平、公正、公开原则，严格按程序组织实施；对转专业申请、考核、申请学期和资格结果有异议的，可以在公示期内向教务处提出申诉，无故旷考的按学校规定处理，涉及退回原专业的按学校规定办理。"));
        list.add(clause("major-19", "第十九条", "第六章 转专业管理 > 本科生转专业管理办法",
                "第十九条 学生在校期间只能转专业一次；转专业后应当按照转入专业学费标准缴纳学费，并完成培养方案规定的全部课程，申请学期、报到和资格要求按学校规定执行，无故旷考的按学校规定处理，转专业资格和退回原专业要求按学校规定执行。"));

        // 3 个长条款压测夹具：共享“课程考核与重修管理实施细则”导航路径，各有 12 个冗长子项与尾部但书。
        list.add(longClause("long-1", "第十条", "试卷命题、印制与保密管理",
                List.of(
                        "课程考核试卷命题应当以课程教学大纲为依据，覆盖课程主要知识点，合理确定基础题、综合题和提高题的比例，并对试题难度、分值和作答时间作出说明。",
                        "命题教师应当同时编制参考答案和评分标准，评分标准应当明确各题分值、采分点和扣分规则，经教研室集体讨论后由命题教师签字确认。",
                        "试卷应当经过教研室主任和开课学院教学负责人审核，审核内容包括试题内容、难度结构、分值和格式，审核意见应当形成书面记录并随试卷归档。",
                        "同一课程多个教学班应当使用同一套试卷或者同等难度的平行试卷，平行试卷应当经过学院审核备案，并在考试结束后与正考试卷一并归档。",
                        "试卷印制应当由开课学院指定专人负责，印制场所应当具备保密条件，印制设备应当专用，无关人员不得进入印制场所。",
                        "试卷印制完成后应当当场清点份数并装袋密封，密封袋上应当注明课程名称、考试班级、试卷份数和印制日期，并由经办人签字确认。",
                        "试卷运送应当由两名以上工作人员共同完成，运送途中应当保持试卷密封完整，不得擅自启封或者交由无关人员保管。",
                        "试卷保管应当存放于学院保密柜或者教务处保密室，实行双人双锁管理，并建立领用登记台账，详细记录领用人、领用时间和用途。",
                        "考试前试卷启封应当在考场内当众进行，监考人员应当核对试卷科目、份数和印刷质量，发现异常应当立即报告考务办公室。",
                        "考试结束后监考人员应当清点试卷份数并当场密封，及时交回开课学院或者教务处指定地点，交接双方应当在交接单上签字。",
                        "评阅后的试卷应当按照课程和学期分类归档，保存期限不少于四年，归档清册由开课学院留存，教务处定期组织抽查。",
                        "试卷保密工作实行责任制，命题、审核、印制、运送、保管和归档各环节应当明确责任人并签字确认，形成可追溯的闭环记录。"),
                "但试卷在命题、印制、运送或者保管过程中发生泄密、丢失或者损毁的，应当按照学校保密管理规定追究相关人员责任，有下列情形之一的除外",
                "经学校保密委员会认定属于不可抗力或者非人为因素造成，且未影响考试正常进行的"));
        list.add(longClause("long-2", "第十一条", "成绩评定、平时成绩与成绩复查",
                List.of(
                        "课程成绩评定应当坚持过程性评价与终结性评价相结合，平时成绩和期末考试成绩应当按课程教学大纲规定的比例计入总评成绩。",
                        "平时成绩应当由考勤、课堂表现、作业、实验、课程论文或者阶段性测验等构成，各项分值比例应当在开课时向学生公布并保持稳定。",
                        "任课教师应当及时批改作业和实验报告，记录学生平时成绩，并在课程结束前向学生公布平时成绩构成和初步结果。",
                        "期末考试成绩评定应当严格依照参考答案和评分标准进行，评卷教师应当在指定场所集中评卷，不得将试卷带离评卷场所。",
                        "同一课程多个教学班应当实行统一命题、统一评分标准或者集体评卷，确保不同教学班之间的成绩评定尺度相对一致。",
                        "成绩录入应当由任课教师在规定时间内通过教务管理系统完成，录入后应当认真核对课程名称、学生名单、成绩数值和成绩构成。",
                        "成绩公布后学生可以在规定期限内查询本人成绩，任课教师和开课学院应当做好成绩解释和答疑工作，及时回应学生合理诉求。",
                        "学生对课程成绩有异议的，可以在成绩公布后规定期限内向开课学院提出书面复查申请，说明复查理由并附相关证明材料。",
                        "成绩复查范围限于漏评、错登、错统和分数合计错误，不重新评阅答卷；复查结论应当由开课学院书面告知学生本人。",
                        "复查发现成绩确有错误的，应当由任课教师提出书面更正申请，经教研室主任和开课学院教学负责人审核后报教务处审批。",
                        "成绩更正应当留存原始记录、审批材料和更正说明，任何单位和个人不得擅自更改学生成绩或者删除成绩修改痕迹。",
                        "课程成绩档案应当按学期分类归档，纸质材料和电子数据同步保存，保存期限按照学校教学档案管理规定执行并接受抽查。"),
                "但成绩复查发现评卷教师存在漏评、错登或者分数合计错误的，应当按程序更正并书面告知学生，有下列情形之一的除外",
                "因学生本人未在规定期限内提出复查申请，或者复查申请材料不足以说明具体异议事项的"));
        list.add(longClause("long-3", "第十二条", "重修教学组织、考务安排与成绩记载",
                List.of(
                        "重修教学组织应当坚持分类指导、应修尽修的原则，开课学院应当根据重修学生人数、课程性质和教学资源制定具体组织方案。",
                        "重修申请应当由学生在规定时间内通过教务管理系统提交，开课学院应当及时审核学生资格，并将审核结果通知学生本人。",
                        "重修人数达到开班要求的，开课学院应当单独编班组织教学；人数不足的，可以采取跟班听课、单独辅导或者线上学习等方式。",
                        "重修课程应当执行与正常课程相同的教学大纲和考核标准，任课教师应当制定专门的教学安排，保证重修教学质量。",
                        "重修课堂教学应当保证必要的学时和教学环节，任课教师应当认真组织课堂讲授、作业批改、答疑辅导和阶段性测验。",
                        "重修学生因课程冲突无法参加课堂教学的，可以按规定申请免听；免听学生应当完成课程作业、实验和课程考核。",
                        "重修课程考核由开课学院统一组织，考核方式应当与课程教学大纲保持一致，考试时间应当避免与正常课程考试冲突。",
                        "重修考试考务安排应当纳入学校统一考务管理，考场、监考人员和试卷管理按照正常课程考试的规定执行并留存记录。",
                        "重修成绩应当按实际考核得分记载，并在成绩档案中标注“重修”字样；原课程成绩继续保留备查，不作为毕业学分审核依据。",
                        "重修课程成绩合格后，学生可以按规定获得相应学分；成绩不合格的，可以在最长学习年限内继续申请重修。",
                        "开课学院应当对重修教学组织、课堂运行、考核安排和成绩记载开展质量监控，及时发现并纠正教学组织中的问题。",
                        "重修教学档案应当包括组织方案、学生名单、教学安排、考核材料和成绩记录，按学期整理归档并接受教务处检查。"),
                "但重修教学组织或者考务安排因不可抗力需要调整的，开课学院应当提出书面方案报教务处批准，有下列情形之一的除外",
                "调整方案未影响课程考核标准、学生成绩记载和教学档案完整性的"));

        // 两个单问控制夹具：短条款、无补检索、无打包丢弃。
        list.add(clause("control-1", "第二十五条", "第七章 学生事务 > 学生证管理办法",
                "第二十五条 本科生学生证遗失或者损坏的，可以通过学校一站式服务平台提交补办申请，上传本人近期免冠照片并缴纳工本费；补办学生证一般自受理之日起5个工作日内发放。"));
        list.add(clause("control-2", "第八条", "第八章 校园服务 > 图书馆借阅管理办法",
                "第八条 读者借阅图书馆图书应当按期归还，借期一般为30天；逾期未还的，按每册每天0.10元计收逾期占用费，逾期超过60天的，暂停其借阅权限直至归还图书并结清费用。"));

        return List.copyOf(list);
    }

    private static CorpusClause longClause(String key, String clauseNo, String theme,
                                           List<String> items, String proviso, String exception) {
        StringBuilder content = new StringBuilder();
        content.append(clauseNo).append(" 为规范本科课程考核").append(theme)
                .append("，依据《仲恺农业工程学院本科课程考核与重修管理实施细则》，作如下规定。");
        for (int i = 0; i < items.size(); i++) {
            content.append("（").append(ordinal(i + 1)).append("）").append(items.get(i))
                    .append("上述工作应当形成书面记录，由开课学院教学秘书按学期整理归档，并接受教务处和学校教学督导的检查，相关责任人员应当签字确认。");
        }
        content.append(proviso).append("：\n（十三）").append(exception).append("。");
        return clause(key, clauseNo, "第五章 课程考核与成绩管理 > 课程考核与重修管理实施细则", content.toString(), proviso, exception);
    }

    private static CorpusClause clause(String key, String clauseNo, String hierarchy, String content, String... provisos) {
        return new CorpusClause(key, clauseNo, hierarchy, content, List.of(provisos));
    }

    private RulePassage toPassage(CorpusClause clause) {
        return passage(clause.key(), clause.clauseNo(), clause.hierarchyPath(), clause.content());
    }

    private RulePassage customPassage(String key, String clauseNo, String content) {
        return passage(key, clauseNo, "第九章 测试夹具", content);
    }

    private RulePassage customPassageWithFamily(String key, String clauseNo, String hierarchy, String content) {
        return passage(key, clauseNo, hierarchy, content);
    }

    private static RulePassage passage(String key, String clauseNo, String hierarchy, String content) {
        return versionedPassage(key, clauseNo, DOC_VERSION, List.of("ALL"), hierarchy, content);
    }

    private static RulePassage versionedPassage(String key, String clauseNo, String docVersion,
                                                List<String> cohorts, String content) {
        return versionedPassage(key, clauseNo, docVersion, cohorts, "第九章 测试夹具", content);
    }

    private static RulePassage versionedPassage(String key, String clauseNo, String docVersion,
                                                List<String> cohorts, String hierarchy, String content) {
        UUID chunkId = UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8));
        return new RulePassage(
                chunkId, chunkId, SOURCE_ID, SOURCE_TITLE, DOC_FAMILY, docVersion,
                cohorts, clauseNo, hierarchy, "第1页", 1,
                content, content, sha256(content), 0.032, null, 1, 1);
    }

    private static String sha256(String content) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String ordinal(int index) {
        String[] values = {"一", "二", "三", "四", "五", "六", "七", "八", "九", "十", "十一", "十二"};
        return values[index - 1];
    }

    // ------------------------------------------------------------------
    // Records
    // ------------------------------------------------------------------

    private record CorpusClause(String key, String clauseNo, String hierarchyPath, String content,
                                List<String> provisos) { }

    private record CaseFixture(String id, String question, Set<String> targetKeys,
                               boolean crossChapter, boolean control) { }

    private record ProvisoCheck(long passed, long total, List<String> failures) { }

    private record RunResult(String caseId, Outcome outcome, String prompt, int promptTokens,
                             long simulatedLatencyMs, List<Map<String, Object>> topK,
                             long grandTokens) {

        TaskStatus taskStatus() {
            return outcome.snapshot().taskStatus();
        }

        int promptChars() {
            return prompt == null ? 0 : prompt.length();
        }
    }

    private record RunOutcome(Outcome outcome, String prompt, int promptTokens,
                              long simulatedLatencyMs, List<Map<String, Object>> topK,
                              long grandTokens) { }
}
