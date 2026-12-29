package com.zhku.knowledge.ruleagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhku.agent.agent.runtime.AgentRunContext;
import com.zhku.knowledge.retrieval.structured.CrossReferenceLookupPort;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.TimedRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalPort;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalRequest;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Owner;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskStatus;
import com.zhku.knowledge.ruleagent.RuleAgentRunner.Input;
import com.zhku.knowledge.ruleagent.RuleAgentRunner.Outcome;
import com.zhku.knowledge.ruleagent.RuleChatClient.ChatRequest;
import com.zhku.knowledge.ruleagent.RuleChatClient.ChatResponse;
import com.zhku.knowledge.ruleagent.RuleChatClient.TokenUsage;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CrossReferenceFollowTest {

    private static final String DOC_FAMILY = "zhku_student_handbook_2025";
    private static final String VERSION_2025 = "2025.9.2";
    private static final String ROOT_XUEJI = "仲恺农业工程学院学分制学籍管理规定";
    private static final String HIER_SOURCE = ROOT_XUEJI + " > 第二章 学习年限 > 第七条";
    private static final String HIER_TARGET = ROOT_XUEJI + " > 第十章 学业预警、延长学习年限与退学 > 第四十一条";
    private static final String SOURCE_TEXT = "第七条 在基本学习年限内，学生可根据实际情况申请延长学习年限。申请办法参见本规定第四十一条。";
    private static final String TARGET_TEXT = "第四十一条 申请延长学习年限的学生累计未获应修学分须在二十九学分以内，并于第一学期第一周申请。";
    private static final String FOLLOW_REF_1 = "{\"action\":\"follow\",\"ref\":\"ref-1\"}";

    private static final String ROOT_KAOHE = "仲恺农业工程学院本科课程考核管理规定（修订）";
    private static final String HIER_KAOHE_42 = ROOT_KAOHE + " > 第九章 学生考核管理及成绩查询 > 第四十二条";
    private static final String HIER_KAOHE_47 = ROOT_KAOHE + " > 第十章 重修管理 > 第四十七条";
    private static final String KAOHE_42_TEXT = "第四十二条 学生缺课达到三分之一学时的取消课程考核资格。被取消考核资格的学生，可按本《规定》第四十七条申请重修。";
    private static final String KAOHE_47_TEXT = "第四十七条 重修应于课程开设学期第二周内登录教务管理系统申请，不再开设时可指定相近课程。";

    private final List<RuleRetrievalRequest> searches = new ArrayList<>();
    private final List<ChatRequest> plans = new ArrayList<>();
    private final List<ChatRequest> generations = new ArrayList<>();
    private final Queue<String> decisions = new ArrayDeque<>();
    private final AtomicInteger resolveCalls = new AtomicInteger();
    private final AtomicInteger fetchCalls = new AtomicInteger();

    private RuleAgentProviderCallBudget calls = RuleAgentProviderCallBudget.unlimited();
    private RuleAgentTokenBudget tokens = RuleAgentTokenBudget.unlimited();
    private HybridOnlinePipelineConfig config = HybridOnlinePipelineConfig.defaults();

    private List<RulePassage> primaryPassages = List.of(
            passage(DOC_FAMILY, VERSION_2025, "第七条", HIER_SOURCE, SOURCE_TEXT, "ALL"));
    private Function<CrossReferenceLookupPort.ClauseLookupRequest, List<CrossReferenceLookupPort.ClauseTarget>> resolver =
            req -> List.of(targetOf(targetPassage()));
    private Function<CrossReferenceLookupPort.ClauseFetchRequest, List<RulePassage>> fetcher =
            req -> List.of(targetPassage());
    private Set<String> knownRoots = Set.of(ROOT_XUEJI, ROOT_KAOHE);

    private final RuleRetrievalPort retrieval = request -> {
        searches.add(request);
        calls.acquire("embedding");
        calls.acquire("rerank");
        return new TimedRetrievalResult(new RuleRetrievalResult(
                primaryPassages, List.of(), true, true, true, false, null), 1, 1);
    };

    private final CrossReferenceLookupPort lookup = new CrossReferenceLookupPort() {
        @Override
        public List<ClauseTarget> resolveTargets(ClauseLookupRequest request) {
            resolveCalls.incrementAndGet();
            return resolver.apply(request);
        }

        @Override
        public List<RulePassage> fetchClause(ClauseFetchRequest request) {
            fetchCalls.incrementAndGet();
            return fetcher.apply(request);
        }

        @Override
        public Set<String> listKnownRegulationRoots(String docFamilyId) {
            return knownRoots;
        }
    };

    private final RuleChatClient chat = new RuleChatClient() {
        @Override
        public String model() {
            return "test-model";
        }

        @Override
        public ChatResponse complete(ChatRequest request) {
            calls.acquire("chat");
            if (request.systemPrompt().contains("补查调度器")) {
                plans.add(request);
                return new ChatResponse(decisions.remove(), model(), new TokenUsage(12, 3, 15), 4, "stop");
            }
            generations.add(request);
            String p = request.userPrompt();
            if (p.contains("在基本学习年限内") && p.contains("累计未获应修学分")) {
                String srcSpan = findSpanId(p, "在基本学习年限内");
                String tgtSpan = findSpanId(p, "累计未获应修学分");
                return new ChatResponse("""
                        {"decision":"ANSWER","claims":[
                          {"conclusion_type":"PROCESS_GUIDE","applicability_condition":"","statement":"第七条 在基本学习年限内，学生可根据实际情况申请延长学习年限。","spanIds":["%s"]},
                          {"conclusion_type":"PROCESS_GUIDE","applicability_condition":"","statement":"%s","spanIds":["%s"]}
                        ],"unaddressed_gaps":[]}
                        """.formatted(srcSpan, TARGET_TEXT, tgtSpan),
                        model(), new TokenUsage(50, 10, 60), 10, "stop");
            }
            if (p.contains("在基本学习年限内")) {
                String srcSpan = findSpanId(p, "在基本学习年限内");
                return new ChatResponse("""
                        {"decision":"ANSWER","claims":[
                          {"conclusion_type":"PROCESS_GUIDE","applicability_condition":"","statement":"第七条 在基本学习年限内，学生可根据实际情况申请延长学习年限。","spanIds":["%s"]}
                        ],"unaddressed_gaps":[]}
                        """.formatted(srcSpan),
                        model(), new TokenUsage(40, 8, 48), 9, "stop");
            }
            if (p.contains("取消课程考核资格") && p.contains("第二周内登录教务管理系统")) {
                String srcSpan = findSpanId(p, "取消课程考核资格");
                String tgtSpan = findSpanId(p, "第二周内登录教务管理系统");
                return new ChatResponse("""
                        {"decision":"ANSWER","claims":[
                          {"conclusion_type":"PROCESS_GUIDE","applicability_condition":"","statement":"第四十二条 学生缺课达到三分之一学时的取消课程考核资格。","spanIds":["%s"]},
                          {"conclusion_type":"PROCESS_GUIDE","applicability_condition":"","statement":"%s","spanIds":["%s"]}
                        ],"unaddressed_gaps":[]}
                        """.formatted(srcSpan, KAOHE_47_TEXT, tgtSpan),
                        model(), new TokenUsage(50, 10, 60), 10, "stop");
            }
            if (p.contains("取消课程考核资格")) {
                String srcSpan = findSpanId(p, "取消课程考核资格");
                return new ChatResponse("""
                        {"decision":"ANSWER","claims":[
                          {"conclusion_type":"PROCESS_GUIDE","applicability_condition":"","statement":"第四十二条 学生缺课达到三分之一学时的取消课程考核资格。","spanIds":["%s"]}
                        ],"unaddressed_gaps":[]}
                        """.formatted(srcSpan),
                        model(), new TokenUsage(40, 8, 48), 9, "stop");
            }
            if (p.contains("学生考试规则")) {
                String span = findSpanId(p, "学生考试规则");
                return new ChatResponse("""
                        {"decision":"ANSWER","claims":[
                          {"conclusion_type":"PROCESS_GUIDE","applicability_condition":"","statement":"第二十六条 如有违纪作弊行为的，按照《仲恺农业工程学院学生考试规则》进行处理。","spanIds":["%s"]}
                        ],"unaddressed_gaps":[]}
                        """.formatted(span),
                        model(), new TokenUsage(40, 8, 48), 9, "stop");
            }
            String span = findSpanId(p, "第三十条");
            return new ChatResponse("""
                    {"decision":"ANSWER","claims":[
                      {"conclusion_type":"PROCESS_GUIDE","applicability_condition":"","statement":"第三十条 参照第三章以及第1、2条执行。","spanIds":["%s"]}
                    ],"unaddressed_gaps":[]}
                    """.formatted(span),
                    model(), new TokenUsage(40, 8, 48), 9, "stop");
        }
    };

    private static String findSpanId(String prompt, String fragment) {
        int pos = prompt.indexOf(fragment);
        assertThat(pos).as(fragment).isGreaterThanOrEqualTo(0);
        int marker = prompt.lastIndexOf("[P", pos);
        int close = prompt.indexOf(']', marker);
        return prompt.substring(marker + 1, close);
    }

    private RulePassage targetPassage() {
        return passage(DOC_FAMILY, VERSION_2025, "第四十一条", HIER_TARGET, TARGET_TEXT, "ALL");
    }

    private static CrossReferenceLookupPort.ClauseTarget targetOf(RulePassage p) {
        return new CrossReferenceLookupPort.ClauseTarget(
                p.chunkId(), p.sourceTitle(), p.docFamilyId(), p.docVersion(), p.clauseNo(), p.hierarchyPath());
    }

    private static RulePassage passage(
            String family, String version, String clauseNo, String hierarchy, String text, String cohort
    ) {
        var chunk = UUID.randomUUID();
        return new RulePassage(chunk, chunk, UUID.randomUUID(), "测试手册", family, version,
                List.of(cohort), clauseNo, hierarchy, "第10页", 10, text, text, "a".repeat(64),
                0.03, 0.90, 1, 1);
    }

    private Input input(String question, String skill, String cohort) {
        var stored = new LinkedHashMap<String, String>();
        new TaskOptions(cohort, null, skill).freeze(question, stored);
        return new Input(new Owner(UUID.randomUUID(), UUID.randomUUID()), UUID.randomUUID(), 2,
                question, RuleAgentTaskStore.splitQuestions(question), stored);
    }

    private Outcome run(String question, String skill, String... actions) {
        decisions.clear();
        decisions.addAll(List.of(actions));
        var pipeline = new HybridOnlineRuleAgentPipeline(
                retrieval, chat, config, "embed", "rerank", calls, tokens, lookup);
        return pipeline.run(AgentRunContext.create(question), input(question, skill, "2025"));
    }

    @Test
    void legalCrossRefFollowFetchesTargetClauseAndCitesBothWithoutExtraRetrievalCalls() throws Exception {
        // 即使主检索已满 8 条且引用源位于第 8 席（P8），翻页后仍同时保留首条、引用源和目标条款。
        List<RulePassage> fullWindow = new ArrayList<>();
        for (int i = 1; i <= 7; i++) {
            fullWindow.add(passage(DOC_FAMILY, VERSION_2025, "第" + (10 + i) + "条",
                    "其他规定 > 第" + (10 + i) + "条", "第" + (10 + i) + "条 无交叉引用的普通规则文本。", "ALL"));
        }
        RulePassage sourceAtTail = passage(DOC_FAMILY, VERSION_2025, "第七条", HIER_SOURCE, SOURCE_TEXT, "ALL");
        fullWindow.add(sourceAtTail);
        primaryPassages = List.copyOf(fullWindow);

        var out = run("本科生申请延长学习年限条件是什么？", "auto", FOLLOW_REF_1);

        assertThat(out.snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);
        assertThat(resolveCalls.get()).isEqualTo(1);
        assertThat(fetchCalls.get()).isEqualTo(1);
        assertThat(searches).hasSize(1);
        assertThat(plans).hasSize(1);
        assertThat(plans.getFirst().userPrompt()).contains("available_refs", "ref-1", "第四十一条");
        assertThat(generations).hasSize(1);
        assertThat(generations.getFirst().userPrompt())
                .contains("在基本学习年限内", "参见本规定第四十一条", TARGET_TEXT);
        assertThat(out.snapshot().result().evidence()).extracting(RuleAgentContract.Evidence::quote)
                .anySatisfy(q -> assertThat(q).contains("在基本学习年限内"))
                .anySatisfy(q -> assertThat(q).contains(TARGET_TEXT));
        assertThat(out.auditDetail()).containsEntry("skill_loop_stop", "LIMIT")
                .containsEntry("skill_plan_attempts", 1);
        assertThat(new ObjectMapper().writeValueAsString(out.auditDetail()))
                .contains("\"tool\":\"cross-ref-follow\"")
                .contains("\"status\":\"ADDED\"")
                .contains("\"sourceClause\":\"第七条\"")
                .contains("\"targetClause\":\"第四十一条\"")
                .doesNotContain(TARGET_TEXT);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"action\":\"follow\",\"ref\":\"ref-99\"}",
            "{\"action\":\"follow\",\"ref\":\"第四十一条\"}",
            "{\"action\":\"follow\",\"ref\":\"ref-1; DROP TABLE knowledge_chunk\"}",
            "{\"action\":\"follow\",\"ref\":\"ref-1\",\"clauseNo\":\"第四十一条\"}",
            "{\"action\":\"follow\",\"clauseNo\":\"第四十一条\"}",
            "{\"action\":\"follow\",\"ref\":1}"
    })
    void illegalOrMalformedRefNeverFetchesTargetClause(String badAction) {
        var out = run("本科生延长学习年限条件是什么？", "auto", badAction);

        assertThat(out.snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);
        assertThat(fetchCalls.get()).isZero();
        assertThat(searches).hasSize(1);
        assertThat(generations).hasSize(1);
        assertThat(out.auditDetail().get("skill_loop_stop")).isIn("REF_NOT_ALLOWED", "INVALID_DECISION");
    }

    @Test
    void duplicateFollowIsBlockedWithRefDuplicate() {
        RulePassage source = passage(DOC_FAMILY, VERSION_2025, "第四十二条", HIER_KAOHE_42, KAOHE_42_TEXT, "2025");
        RulePassage target = passage(DOC_FAMILY, VERSION_2025, "第四十七条", HIER_KAOHE_47, KAOHE_47_TEXT, "2025");
        primaryPassages = List.of(source);
        resolver = req -> List.of(targetOf(target));
        fetcher = req -> List.of(target);

        var out = run("旷考取消资格后如何重修，会影响毕业吗？", "auto", FOLLOW_REF_1, FOLLOW_REF_1);

        assertThat(out.snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);
        assertThat(fetchCalls.get()).isEqualTo(1);
        assertThat(plans).hasSize(2);
        assertThat(out.auditDetail()).containsEntry("skill_loop_stop", "REF_DUPLICATE");
    }

    @Test
    void crossVersionReferenceIsRejectedBothAtResolutionAndExecution() {
        // A：元数据定位阶段仅存在不同版本条款 -> 确定性拦截且零规划、零拉取。
        RulePassage olderTarget = passage(DOC_FAMILY, "2024.9.1", "第四十一条", HIER_TARGET, TARGET_TEXT, "ALL");
        resolver = req -> List.of(targetOf(olderTarget));

        var resolvedCross = run("延长学习年限如何申请？", "auto");
        assertThat(resolvedCross.snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);
        assertThat(resolvedCross.auditDetail()).containsEntry("skill_loop_stop", "REF_CROSS_VERSION");
        assertThat(plans).isEmpty();
        assertThat(fetchCalls.get()).isZero();
        assertThat(resolvedCross.auditDetail().get("skill_checks").toString()).contains("REF_CROSS_VERSION");

        // B：定位返回同版，但 fetchClause 返回跨版正文 -> 纵深防御拦截并禁止混入生成上下文。
        plans.clear();
        generations.clear();
        resolveCalls.set(0);
        fetchCalls.set(0);
        RulePassage rightMeta = targetPassage();
        resolver = req -> List.of(targetOf(rightMeta));
        fetcher = req -> List.of(olderTarget);

        var fetchCross = run("延长学习年限如何申请？", "auto", FOLLOW_REF_1);
        assertThat(fetchCross.snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);
        assertThat(fetchCross.auditDetail()).containsEntry("skill_loop_stop", "REF_CROSS_VERSION");
        assertThat(fetchCalls.get()).isEqualTo(1);
        assertThat(generations).hasSize(1);
        assertThat(generations.getFirst().userPrompt()).doesNotContain(TARGET_TEXT);
    }

    @Test
    void externalAndAmbiguousReferencesAreRecordedWithoutFetchingOrPlanning() {
        // A：库外规章引用
        primaryPassages = List.of(passage(DOC_FAMILY, VERSION_2025, "第二十六条",
                ROOT_KAOHE + " > 第二十六条",
                "第二十六条 如有违纪作弊行为的，按照《仲恺农业工程学院学生考试规则》进行处理。", "ALL"));
        var ext = run("考试违纪按考试规则怎么处理？", "auto");
        assertThat(ext.auditDetail()).containsEntry("skill_loop_stop", "UNRESOLVED_EXTERNAL");
        assertThat(resolveCalls.get()).isZero();
        assertThat(fetchCalls.get()).isZero();
        assertThat(plans).isEmpty();
        assertThat(ext.auditDetail().get("skill_checks").toString())
                .contains("UNRESOLVED_EXTERNAL", "《仲恺农业工程学院学生考试规则》");

        // B：章节/多项/同文档路径不唯一
        plans.clear();
        resolveCalls.set(0);
        primaryPassages = List.of(passage(DOC_FAMILY, VERSION_2025, "第三十条",
                ROOT_XUEJI + " > 第三十条",
                "第三十条 参照第三章以及第1、2条执行。", "ALL"));
        var ambigText = run("第三十条具体怎么执行？", "auto");
        assertThat(ambigText.auditDetail()).containsEntry("skill_loop_stop", "AMBIGUOUS");
        assertThat(fetchCalls.get()).isZero();
        assertThat(plans).isEmpty();

        // C：同一条款号在同文档命中两条不同路径
        plans.clear();
        resolveCalls.set(0);
        primaryPassages = List.of(passage(DOC_FAMILY, VERSION_2025, "第七条", HIER_SOURCE, SOURCE_TEXT, "ALL"));
        resolver = req -> List.of(
                new CrossReferenceLookupPort.ClauseTarget(UUID.randomUUID(), "手册", DOC_FAMILY, VERSION_2025, "第四十一条",
                        ROOT_XUEJI + " > 第一篇 > 第四十一条"),
                new CrossReferenceLookupPort.ClauseTarget(UUID.randomUUID(), "手册", DOC_FAMILY, VERSION_2025, "第四十一条",
                        ROOT_XUEJI + " > 第二篇 > 第四十一条"));
        var ambigTarget = run("延长学习年限怎么申请？", "auto");
        assertThat(ambigTarget.auditDetail()).containsEntry("skill_loop_stop", "AMBIGUOUS");
        assertThat(fetchCalls.get()).isZero();
        assertThat(plans).isEmpty();
    }

    @Test
    void independentSourcesKeepTheirOwnRevisionsWithoutFollowingAcrossVersions() {
        config = config.withCrossRefFollow(false);
        var first = primaryPassages.getFirst();
        var second = passage("other-family", "other-v1", "第四十一条", HIER_TARGET, TARGET_TEXT, "ALL");
        primaryPassages = List.of(first, second);

        var result = run("延长学习年限条件是什么？", "auto").snapshot().result();

        assertThat(result.evidence()).extracting(RuleAgentContract.Evidence::sourceId,
                RuleAgentContract.Evidence::revision).containsExactlyInAnyOrder(
                tuple(first.sourceId(), first.docVersion()), tuple(second.sourceId(), second.docVersion()));
        assertThat(result.referenceRevision()).isEqualTo("MIXED");
        assertThat(fetchCalls.get()).isZero();
    }

    @Test
    void alreadyCoveredTargetClauseIsPrunedDeterministically() {
        primaryPassages = List.of(
                passage(DOC_FAMILY, VERSION_2025, "第七条", HIER_SOURCE, SOURCE_TEXT, "ALL"),
                targetPassage());

        var out = run("延长学习年限条件是什么？", "auto");

        assertThat(out.snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);
        assertThat(resolveCalls.get()).isZero();
        assertThat(fetchCalls.get()).isZero();
        assertThat(plans).isEmpty();
        assertThat(out.auditDetail()).containsEntry("skill_loop_stop", "EVIDENCE_SUFFICIENT");
    }

    @Test
    void budgetReservesStopCrossRefFollowEarly() {
        calls = RuleAgentProviderCallBudget.bounded(3);
        var callReserved = run("延长学习年限怎么申请？", "auto", FOLLOW_REF_1);
        assertThat(callReserved.snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);
        assertThat(callReserved.auditDetail()).containsEntry("skill_loop_stop", "CALL_RESERVE");
        assertThat(fetchCalls.get()).isZero();
        assertThat(plans).isEmpty();

        calls = RuleAgentProviderCallBudget.unlimited();
        tokens = RuleAgentTokenBudget.bounded(config.maxTotalPromptTokens());
        var tokenReserved = run("延长学习年限怎么申请？", "auto", FOLLOW_REF_1);
        assertThat(tokenReserved.snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);
        assertThat(tokenReserved.auditDetail()).containsEntry("skill_loop_stop", "TOKEN_RESERVE");
        assertThat(fetchCalls.get()).isZero();
        assertThat(plans).isEmpty();

        tokens = RuleAgentTokenBudget.unlimited();
        String question = "延长学习年限怎么申请？";
        var ctx = AgentRunContext.create(question);
        var pipeline = new HybridOnlineRuleAgentPipeline(
                retrieval, chat, config, "embed", "rerank", calls, tokens, lookup);
        try (var ignored = new RuleAgentRunDeadline(ctx, Duration.ofSeconds(25)).start()) {
            var deadlineReserved = pipeline.run(ctx, input(question, "auto", "2025"));
            assertThat(deadlineReserved.auditDetail()).containsEntry("skill_loop_stop", "DEADLINE_RESERVE");
        }
        assertThat(fetchCalls.get()).isZero();
        assertThat(plans).isEmpty();
    }

    @Test
    void toggleOffRegressionMatchesBaselineBehaviorExactly() {
        config = config.withCrossRefFollow(false);

        // 非技能题在开关关闭时完全不触发规划循环。
        var nonSkillOff = run("延长学习年限条件是什么？", "auto");
        assertThat(nonSkillOff.snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);
        assertThat(resolveCalls.get()).isZero();
        assertThat(fetchCalls.get()).isZero();
        assertThat(plans).isEmpty();
        assertThat(nonSkillOff.auditDetail()).doesNotContainKeys("skill_checks", "skill_loop_stop");

        // 技能题（如 exam-retake）开启规划时，提示词中不出现 available_refs，且拒绝 {"action":"follow"}。
        plans.clear();
        searches.clear();
        RulePassage source = passage(DOC_FAMILY, VERSION_2025, "第四十二条", HIER_KAOHE_42, KAOHE_42_TEXT, "2025");
        primaryPassages = List.of(source);
        var skillOff = run("旷考取消资格后怎么重修，会影响毕业吗？", "auto", FOLLOW_REF_1);
        assertThat(skillOff.snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);
        assertThat(resolveCalls.get()).isZero();
        assertThat(fetchCalls.get()).isZero();
        assertThat(plans).hasSize(1);
        assertThat(plans.getFirst().userPrompt()).doesNotContain("available_refs");
        assertThat(skillOff.auditDetail()).containsEntry("skill_loop_stop", "INVALID_DECISION");
    }

    @Test
    void extractorMatchesAllEightPositiveAndFourNegativeReferencePatterns() {
        List<String> expectedSelfClauses = List.of(
                "第四十一条", "第三十四条", "第四十七条", "第五条",
                "第八条", "第四条", "第五条", "第十一条");
        List<String> samples = List.of(
                "第七条 申请办法参见本规定第四十一条。",
                "第三十五条 属于第三十四条情形者，由教学单位通知办理休学。",
                "第四十二条 被取消考核资格的学生，可按本《规定》第四十七条申请重修。",
                "第六条 学位论文出现第五条第三款作假情形的，按情节轻重处理。",
                "（四）所在学院审核是否存在本办法第八条所规定的不予转专业情形。",
                "第五条 符合第四条（一）（二）（三）（六）的条件，可以评定为优秀毕业生。",
                "第七条 提供能够证明上述第五条所列情形的相关证明材料。",
                "第十二条 如发现用户存在第十一条规定的行为，学校有权暂停接入。");

        for (int i = 0; i < samples.size(); i++) {
            String expectedClause = expectedSelfClauses.get(i);
            String ownClause = samples.get(i).startsWith("（") ? "第十条" : samples.get(i).split("\\s+")[0];
            var matches = CrossReferenceCatalog.extractRawMatches(samples.get(i), ownClause);
            assertThat(matches).as(samples.get(i)).anySatisfy(m -> {
                assertThat(m.kind() == CrossReferenceCatalog.MatchKind.SELF_CLAUSE
                        || (m.kind() == CrossReferenceCatalog.MatchKind.BOOK_AND_CLAUSE
                        && "规定".equals(m.bookTitle()))).isTrue();
                assertThat(m.clauseNo()).isEqualTo(expectedClause);
            });
        }

        // 负例：库外《规章》、章节引用、跨项连续引用，以及废止声明
        assertThat(CrossReferenceCatalog.extractRawMatches(
                "第二十六条 考试办公室按照《仲恺农业工程学院学生考试规则》进行处理。", "第二十六条"))
                .singleElement()
                .satisfies(m -> {
                    assertThat(m.kind()).isEqualTo(CrossReferenceCatalog.MatchKind.BOOK_ONLY);
                    assertThat(m.bookTitle()).isEqualTo("仲恺农业工程学院学生考试规则");
                });
        assertThat(CrossReferenceCatalog.extractRawMatches(
                "第十四条 应按照《仲恺农业工程学院调、停、补课管理规定》办理手续。", "第十四条"))
                .singleElement()
                .satisfies(m -> {
                    assertThat(m.kind()).isEqualTo(CrossReferenceCatalog.MatchKind.BOOK_ONLY);
                    assertThat(m.bookTitle()).isEqualTo("仲恺农业工程学院调、停、补课管理规定");
                });
        var negChapterAndMulti = CrossReferenceCatalog.extractRawMatches(
                "第三十条 参照第三章以及按第1、2条执行。", "第三十条");
        assertThat(negChapterAndMulti).extracting(CrossReferenceCatalog.RawMatch::kind)
                .containsExactly(
                        CrossReferenceCatalog.MatchKind.CHAPTER_REF,
                        CrossReferenceCatalog.MatchKind.MULTI_ITEM_CLAUSE);
        assertThat(CrossReferenceCatalog.extractRawMatches(
                "第三十九条 本办法自公布之日起施行，原《仲恺农业工程学院学籍管理规定》同时废止。", "第三十九条"))
                .isEmpty();
    }
}
