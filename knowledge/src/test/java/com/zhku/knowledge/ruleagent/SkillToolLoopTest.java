package com.zhku.knowledge.ruleagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhku.agent.agent.runtime.AgentRunContext;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.TimedRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalPort;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalRequest;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Owner;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskStatus;
import com.zhku.knowledge.ruleagent.RuleAgentRunner.Input;
import com.zhku.knowledge.ruleagent.RuleAgentRunner.Outcome;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

class SkillToolLoopTest {
    private static final String QUESTION = "公选课挂科了，会影响毕业吗？";
    private static final String CREDITS = "{\"action\":\"search\",\"tool\":\"graduation-credits\"}";
    private static final String RETAKE = "{\"action\":\"search\",\"tool\":\"retake-rules\"}";
    private static final String FINISH = "{\"action\":\"finish\"}";
    private static final String BASE = "公共选修课重修申请应当在规定时间内提交。";
    private static final String EXTRA = "毕业要求修满培养方案规定的学分。";
    private final RulePassage original = passage("初查", BASE, "ALL");
    private final RulePassage additional = passage("毕业", EXTRA, "ALL");
    private final List<RuleRetrievalRequest> searches = new ArrayList<>();
    private final List<RuleChatClient.ChatRequest> plans = new ArrayList<>();
    private final List<RuleChatClient.ChatRequest> generations = new ArrayList<>();
    private final Queue<String> decisions = new ArrayDeque<>();
    private Function<RuleRetrievalRequest, List<RulePassage>> tool = request -> List.of(additional);
    private RuleAgentProviderCallBudget calls = RuleAgentProviderCallBudget.unlimited();
    private RuleAgentTokenBudget tokens = RuleAgentTokenBudget.unlimited();
    private HybridOnlinePipelineConfig config = HybridOnlinePipelineConfig.defaults();
    private RuntimeException plannerFailure;
    private boolean invalidAnswer;

    private final RuleRetrievalPort retrieval = request -> {
        searches.add(request);
        calls.acquire("embedding");
        calls.acquire("rerank");
        var hits = searches.size() == 1 ? List.of(original) : tool.apply(request);
        return new TimedRetrievalResult(new RuleRetrievalResult(hits, List.of(), true, true, true, false, null), 1, 1);
    };
    private final RuleChatClient chat = new RuleChatClient() {
        public String model() { return "test-model"; }
        public ChatResponse complete(ChatRequest request) {
            calls.acquire("chat");
            if (request.systemPrompt().contains("补查调度器")) {
                plans.add(request);
                if (plannerFailure != null) throw plannerFailure;
                return new ChatResponse(decisions.remove(), model(), new TokenUsage(11, 2, 13), 4, "stop");
            }
            generations.add(request);
            boolean both = request.userPrompt().contains(EXTRA);
            String answer = """
                    {"decision":"ANSWER","claims":[{"statement":"%s","spanIds":["%s"]}],"unaddressed_gaps":[]}
                    """.formatted(both ? EXTRA : BASE, invalidAnswer ? "P8-S1" : both ? "P2-S1" : "P1-S1");
            return new ChatResponse(answer, model(), new TokenUsage(40, 8, 48), 10, "stop");
        }
    };

    private static RulePassage passage(String family, String text, String cohort) {
        var chunk = UUID.randomUUID();
        return new RulePassage(chunk, chunk, UUID.randomUUID(), "测试手册", family, cohort + ".9.1",
                List.of(cohort), "第二条", "教学", "第2页", 2, text, text, "a".repeat(64), 0.03, 0.95, 1, 1);
    }

    private Input input(String question, String skill, String cohort) {
        var stored = new LinkedHashMap<String, String>();
        new TaskOptions(cohort, null, skill).freeze(question, stored);
        return new Input(new Owner(UUID.randomUUID(), UUID.randomUUID()), UUID.randomUUID(), 2,
                question, RuleAgentTaskStore.splitQuestions(question), stored);
    }

    private HybridOnlineRuleAgentPipeline pipeline() {
        return new HybridOnlineRuleAgentPipeline(retrieval, chat, config, "embed", "rerank", calls, tokens);
    }

    private Outcome run(String... actions) {
        decisions.addAll(List.of(actions));
        return pipeline().run(AgentRunContext.create(QUESTION), input(QUESTION, "auto", null));
    }

    @Test
    void sameQuestionWithAndWithoutLoopShowsEvidenceAndCallCost() throws Exception {
        var disabled = new SkillToolLoopTest();
        disabled.config = config.withSkillLoop(false);
        var before = disabled.run();
        assertThat(before.snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);
        assertThat(disabled.plans).isEmpty();
        assertThat(disabled.generations.getFirst().userPrompt()).doesNotContain(EXTRA);
        assertThat(disabled.calls.snapshot().consumed()).isEqualTo(3);

        var after = run(CREDITS, FINISH);
        assertThat(after.snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);
        assertThat(after.snapshot().execution().modelAttemptCount()).isEqualTo(3);
        assertThat(after.snapshot().execution().toolStepCount()).isEqualTo(3);
        assertThat(after.snapshot().result().evidence()).extracting(RuleAgentContract.Evidence::chunkId)
                .contains(additional.chunkId());
        var mapper = new ObjectMapper();
        var steps = mapper.valueToTree(after.auditDetail()).path("run_steps");
        assertThat(steps.findValuesAsText("stage")).containsExactly(
                "CONTEXT", "RETRIEVE", "PLAN", "TOOL", "PLAN", "GENERATE", "VERIFY");
        steps.forEach(step -> {
            assertThat(step.size()).isEqualTo(2);
            assertThat(step.path("ms").asLong(-1)).isNotNegative();
        });
        assertThat(mapper.valueToTree(before.auditDetail()).path("run_steps").findValuesAsText("stage"))
                .containsExactly("CONTEXT", "RETRIEVE", "GENERATE", "VERIFY");
        assertThat(plans).hasSize(2);
        assertThat(plans.getFirst().userPrompt()).contains("retake-rules", "graduation-credits", BASE)
                .doesNotContain("elective-credits", EXTRA);
        assertThat(plans.getLast().userPrompt()).contains(EXTRA, "ADDED");
        assertThat(generations).hasSize(1);
        assertThat(generations.getFirst().userPrompt()).contains(BASE, EXTRA).doesNotContain("ADDED", CREDITS);
        assertThat(searches.getLast().query()).startsWith("毕业要求").doesNotContain(QUESTION);
        assertThat(searches.getLast().traceId()).isEqualTo(searches.getFirst().traceId());
        assertThat(after.auditDetail()).containsEntry("skill_loop_stop", "FINISH").containsEntry("verifier_attempts", 1);
        assertThat(new ObjectMapper().writeValueAsString(after.auditDetail())).doesNotContain(BASE, EXTRA, CREDITS);
        var ledger = RuleAgentJson.readTreeStrict(after.tokenUsageJson());
        assertThat(ledger.path("chat_total_tokens").asInt()).isEqualTo(74);
        assertThat(ledger.path("calls").findValuesAsText("stage"))
                .containsExactly("rerank", "skill_plan_1", "supplementary_rerank_1", "skill_plan_2", "chat_attempt_1");
        assertThat(calls.snapshot().consumed()).isEqualTo(7);
        System.out.printf("LOOP_AB off_searches=%d on_searches=%d off_calls=%d on_calls=%d off_plans=%d on_plans=%d%n",
                disabled.searches.size(), searches.size(), disabled.calls.snapshot().consumed(),
                calls.snapshot().consumed(), disabled.plans.size(), plans.size());
    }

    @Test
    void twoDistinctActionsShareContextAndStopWithoutAnotherPlannerRound() {
        tool = request -> request.query().startsWith("毕业") ? List.of(additional) : List.of(original);
        decisions.addAll(List.of(RETAKE, CREDITS));
        var out = pipeline().run(AgentRunContext.create(QUESTION), input(QUESTION, "auto", "2024"));
        assertThat(out.snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);
        assertThat(out.snapshot().execution().toolStepCount()).isEqualTo(4);
        assertThat(plans).hasSize(2);
        assertThat(plans.getLast().userPrompt()).contains("NO_NEW_EVIDENCE");
        assertThat(searches).hasSize(3).allSatisfy(request -> {
            assertThat(request.query()).contains("2024级");
            assertThat(request.cohort()).isEqualTo("2024");
        });
        assertThat(out.auditDetail()).containsEntry("skill_loop_stop", "LIMIT");
    }

    @ParameterizedTest
    @ValueSource(strings = {"not json", "null", "{}", "{\"action\":\"search\",\"tool\":\"elective-credits\"}",
            "{\"action\":\"search\",\"tool\":\"graduation-credits\",\"query\":\"arbitrary\"}",
            "{\"action\":\"search\",\"tool\":\"fake\",\"tool\":\"graduation-credits\"}",
            "{\"action\":\"search\",\"tool\":\"graduation-credits\"} {}", "{\"action\":\"ANSWER\"}"})
    void malformedOrUnauthorizedActionNeverExecutes(String raw) {
        var out = run(raw);
        assertThat(out.snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);
        assertThat(out.auditDetail().get("skill_loop_stop")).isIn("INVALID_DECISION", "NOT_ALLOWED");
        assertThat(searches).hasSize(1);
        assertThat(generations).hasSize(1);
    }

    @Test
    void identicalToolIsNeverRetried() {
        var out = run(CREDITS, CREDITS);
        assertThat(searches).hasSize(2);
        assertThat(out.auditDetail()).containsEntry("skill_loop_stop", "DUPLICATE");
        assertThat(out.snapshot().execution().modelAttemptCount()).isEqualTo(3);
    }

    @Test
    void optionalToolFailureDoesNotReplacePrimaryEvidence() {
        tool = request -> { throw new IllegalStateException("sensitive reason"); };
        var out = run(CREDITS);
        assertThat(out.snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);
        assertThat(out.auditDetail()).containsEntry("skill_loop_stop", "UNAVAILABLE");
        assertThat(out.auditDetail().toString()).doesNotContain("sensitive reason");
        assertThat(generations.getFirst().userPrompt()).contains(BASE).doesNotContain(EXTRA);
    }

    @Test
    void plannerTimeoutFallsBackButCancellationStopsAllCalls() {
        plannerFailure = new RuleChatClient.ChatClientException(RuleChatClient.ErrorKind.TIMEOUT, "slow");
        var out = run();
        assertThat(out.auditDetail()).containsEntry("skill_loop_stop", "PLAN_TIMEOUT").containsEntry("timeout_rejected", true);
        assertThat(out.snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);
        assertThat(out.snapshot().execution().modelAttemptCount()).isEqualTo(2);
        var stopped = new SkillToolLoopTest();
        stopped.plannerFailure = new CancellationException();
        var cancelled = stopped.run();
        assertThat(cancelled.snapshot().taskStatus()).isIn(TaskStatus.STOPPED, TaskStatus.FAILED);
        assertThat(stopped.generations).isEmpty();
        assertThat(stopped.searches).hasSize(1);
    }

    @Test
    void newVersionConflictBlocksGenerationAndPreservesPlannerAccounting() {
        tool = request -> List.of(passage("毕业学分", "毕业要求修满160学分。", "2024"),
                passage("毕业学分", "毕业要求修满170学分。", "2025"));
        var out = run(CREDITS);
        assertThat(out.snapshot().taskStatus()).isEqualTo(TaskStatus.WAITING_USER);
        assertThat(out.snapshot().execution().modelAttemptCount()).isOne();
        assertThat(out.snapshot().execution().providerResponseReceived()).isTrue();
        assertThat(out.snapshot().execution().toolStepCount()).isEqualTo(2);
        assertThat(out.auditDetail()).containsEntry("skill_loop_stop", "CONFLICT");
        assertThat(generations).isEmpty();
    }

    @Test
    void plannerDoesNotSpendTheAnswerOrRewriteAttempt() {
        calls = RuleAgentProviderCallBudget.bounded(3);
        var out = run();
        assertThat(out.auditDetail()).containsEntry("skill_loop_stop", "CALL_RESERVE");
        assertThat(out.snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);
        assertThat(calls.snapshot().rejected()).isZero();
        var limited = new SkillToolLoopTest();
        limited.tokens = RuleAgentTokenBudget.bounded(config.maxTotalPromptTokens());
        assertThat(limited.run().auditDetail()).containsEntry("skill_loop_stop", "TOKEN_RESERVE");
        assertThat(limited.plans).isEmpty();
        var bad = new SkillToolLoopTest();
        bad.invalidAnswer = true;
        var failed = bad.run(CREDITS, FINISH);
        assertThat(failed.snapshot().taskStatus()).isEqualTo(TaskStatus.FAILED);
        assertThat(failed.snapshot().execution().modelAttemptCount()).isEqualTo(4);
        assertThat(bad.generations).hasSize(2);
    }

    @Test
    void overBudgetAnswerOrImmediateFinishMakesNoSupplementaryRequest() {
        config = config.withPromptTokenBudget(850, 100);
        var unavailable = run();
        assertThat(unavailable.snapshot().taskStatus()).isEqualTo(TaskStatus.FAILED);
        assertThat(plans).isEmpty();
        assertThat(generations).isEmpty();

        var ready = new SkillToolLoopTest();
        var out = ready.run(FINISH);
        assertThat(out.auditDetail()).containsEntry("skill_loop_stop", "FINISH");
        assertThat(ready.plans).hasSize(1);
        assertThat(ready.searches).hasSize(1);
        assertThat(ready.generations).hasSize(1);
    }

    @Test
    void shortDeadlineAndDiagnosticsSkipThePlanner() {
        var input = input(QUESTION, "auto", null);
        var ctx = AgentRunContext.create(QUESTION);
        try (var ignored = new RuleAgentRunDeadline(ctx, Duration.ofSeconds(25)).start()) {
            assertThat(pipeline().run(ctx, input).auditDetail()).containsEntry("skill_loop_stop", "DEADLINE_RESERVE");
        }
        assertThat(plans).isEmpty();
        assertThat(generations).hasSize(1);
        assertThat(pipeline().inspect(AgentRunContext.create(QUESTION), input, new RuleAgentTraceInspection(true))).isEmpty();
        assertThat(plans).isEmpty();
        assertThat(generations).hasSize(1);
    }

    @Test
    void operatorSwitchAndSkillSelectionAreIndependent() {
        var env = new MockEnvironment().withProperty(HybridOnlinePipelineConfig.SKILL_LOOP_ENABLED_PROPERTY, "false");
        assertThat(RuleAgentOnlineSupport.resolvePipelineConfig(env).withSupplementaryRetrieval(true, 2)
                .withPromptTokenBudget(12000, 1500).skillLoopEnabled()).isFalse();
        pipeline().run(AgentRunContext.create(QUESTION), input(QUESTION, "off", null));
        pipeline().run(AgentRunContext.create(QUESTION), input("这门课能重修吗？", "auto", null));
        assertThat(plans).isEmpty();
        assertThat(searches).hasSize(2);
    }

    @Test
    void graduationToolKeepsCohortButStripsCourseTypeAndAssessmentStatus() {
        String absentQuestion = "必修课旷考没拿到学分，对毕业有什么影响？";
        decisions.addAll(List.of(CREDITS, FINISH));
        var out = pipeline().run(AgentRunContext.create(absentQuestion), input(absentQuestion, "auto", "2025"));
        assertThat(out.snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);
        assertThat(searches).hasSize(2);
        assertThat(searches.getLast().query())
                .startsWith("毕业要求")
                .contains("2025级")
                .doesNotContain("旷考", "必修课");
    }

    @Test
    void satisfiedGraduationPremiseSkipsLoopWhileRealGraduationQuestionStaysEligible() {
        String satisfied = "我已经修满毕业规定学分了，还有一门没过的专业选修课能不申请重修直接放弃学分且成绩档案还会保留原记录吗？";
        assertThat(SkillToolLoop.eligible(config, satisfied, 1)).isFalse();
        assertThat(SkillToolLoop.eligible(config, "我已经修满毕业学分了，但必修课挂科会影响毕业吗？", 1)).isTrue();

        var out = pipeline().run(AgentRunContext.create(satisfied), input(satisfied, "auto", "2025"));
        assertThat(out.snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);
        assertThat(plans).isEmpty();
        assertThat(searches).hasSize(1);
    }

    @Test
    void alreadyCoveredCandidateToolsStopImmediatelyWithEvidenceSufficient() {
        String retakeClause = "第十六条 缺考或补考不及格者只能重修，不能再参加补考。";
        String gradClause = "第五十二条 学生修完人才培养方案规定的全部课程，但没有达到毕业要求，按结业处理。";
        var retakePassage = passage("学籍", retakeClause, "2025");
        var gradPassage = passage("毕业", gradClause, "2025");
        String q = "必修课旷考没过对毕业有什么影响？";
        List<RuleRetrievalRequest> localSearches = new ArrayList<>();
        RuleRetrievalPort localRetrieval = request -> {
            localSearches.add(request);
            calls.acquire("embedding");
            calls.acquire("rerank");
            return new TimedRetrievalResult(new RuleRetrievalResult(
                    List.of(retakePassage, gradPassage), List.of(), true, true, true, false, null), 1, 1);
        };
        RuleChatClient localChat = new RuleChatClient() {
            public String model() { return "test-model"; }
            public ChatResponse complete(ChatRequest request) {
                calls.acquire("chat");
                if (request.systemPrompt().contains("补查调度器")) {
                    plans.add(request);
                    return new ChatResponse(FINISH, model(), new TokenUsage(10, 2, 12), 4, "stop");
                }
                generations.add(request);
                String answer = """
                        {"decision":"ANSWER","claims":[{"statement":"%s","spanIds":["P1-S1"]},{"statement":"%s","spanIds":["P2-S1"]}],"unaddressed_gaps":[]}
                        """.formatted(retakeClause, gradClause);
                return new ChatResponse(answer, model(), new TokenUsage(40, 8, 48), 10, "stop");
            }
        };
        var out = new HybridOnlineRuleAgentPipeline(localRetrieval, localChat, config, "embed", "rerank", calls, tokens)
                .run(AgentRunContext.create(q), input(q, "auto", "2025"));
        assertThat(out.snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);
        assertThat(out.auditDetail()).containsEntry("skill_loop_stop", "EVIDENCE_SUFFICIENT");
        assertThat(plans).isEmpty();
        assertThat(localSearches).hasSize(1);
    }

    @Test
    void partiallyCoveredPrimaryEvidencePrunesCoveredToolAndAvoidsTrailingPlanCall() {
        String retakeClause = "第十六条 缺考或补考不及格者只能重修，不能再参加补考。";
        String gradClause = "第五十二条 学生修完人才培养方案规定的全部课程，但没有达到毕业要求，按结业处理。";
        var retakePassage = passage("学籍", retakeClause, "2025");
        var gradPassage = passage("毕业", gradClause, "2025");
        String q = "必修课旷考没拿到学分，对毕业有什么后果？";
        List<RuleRetrievalRequest> localSearches = new ArrayList<>();
        RuleRetrievalPort localRetrieval = request -> {
            localSearches.add(request);
            calls.acquire("embedding");
            calls.acquire("rerank");
            var hits = localSearches.size() == 1 ? List.of(retakePassage) : List.of(gradPassage);
            return new TimedRetrievalResult(new RuleRetrievalResult(hits, List.of(), true, true, true, false, null), 1, 1);
        };
        RuleChatClient localChat = new RuleChatClient() {
            public String model() { return "test-model"; }
            public ChatResponse complete(ChatRequest request) {
                calls.acquire("chat");
                if (request.systemPrompt().contains("补查调度器")) {
                    plans.add(request);
                    return new ChatResponse(CREDITS, model(), new TokenUsage(11, 2, 13), 4, "stop");
                }
                generations.add(request);
                String answer = """
                        {"decision":"ANSWER","claims":[{"statement":"%s","spanIds":["P1-S1"]},{"statement":"%s","spanIds":["P2-S1"]}],"unaddressed_gaps":[]}
                        """.formatted(retakeClause, gradClause);
                return new ChatResponse(answer, model(), new TokenUsage(40, 8, 48), 10, "stop");
            }
        };
        var out = new HybridOnlineRuleAgentPipeline(localRetrieval, localChat, config, "embed", "rerank", calls, tokens)
                .run(AgentRunContext.create(q), input(q, "auto", "2025"));
        assertThat(out.snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);
        assertThat(plans).hasSize(1);
        assertThat(plans.getFirst().userPrompt()).contains("graduation-credits").doesNotContain("retake-rules");
        assertThat(localSearches).hasSize(2);
        assertThat(out.auditDetail()).containsEntry("skill_loop_stop", "EVIDENCE_SUFFICIENT");
    }

    @Test
    void plannerPromptRetainsHeaderAndPassagesBeyondOld160CharCutoff() {
        String longClause = "第二条 " + "规定细节。".repeat(45) + "结尾关键但书：需在开课第二周前往教务处核验学分。";
        var longPassage = passage("初查", longClause, "ALL");
        List<RuleRetrievalRequest> localSearches = new ArrayList<>();
        RuleRetrievalPort localRetrieval = request -> {
            localSearches.add(request);
            calls.acquire("embedding");
            calls.acquire("rerank");
            return new TimedRetrievalResult(new RuleRetrievalResult(
                    List.of(longPassage), List.of(), true, true, true, false, null), 1, 1);
        };
        RuleChatClient localChat = new RuleChatClient() {
            public String model() { return "test-model"; }
            public ChatResponse complete(ChatRequest request) {
                calls.acquire("chat");
                if (request.systemPrompt().contains("补查调度器")) {
                    plans.add(request);
                    return new ChatResponse(FINISH, model(), new TokenUsage(10, 2, 12), 4, "stop");
                }
                generations.add(request);
                String answer = """
                        {"decision":"ANSWER","claims":[{"statement":"%s","spanIds":["P1-S1"]}],"unaddressed_gaps":[]}
                        """.formatted(longClause);
                return new ChatResponse(answer, model(), new TokenUsage(40, 8, 48), 10, "stop");
            }
        };
        var out = new HybridOnlineRuleAgentPipeline(localRetrieval, localChat, config, "embed", "rerank", calls, tokens)
                .run(AgentRunContext.create(QUESTION), input(QUESTION, "auto", null));
        assertThat(out.snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);
        assertThat(plans).hasSize(1);
        assertThat(plans.getFirst().userPrompt())
                .contains("[测试手册 / 教学 / 第二条]")
                .contains("结尾关键但书：需在开课第二周前往教务处核验学分。");
    }
}
