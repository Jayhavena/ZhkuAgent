package com.zhku.knowledge.ruleagent;

import com.zhku.knowledge.testing.TestLayers;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import com.zhku.knowledge.retrieval.structured.DashScopeHttpEmbeddingClient;
import com.zhku.knowledge.retrieval.structured.DashScopeHttpRulePassageReranker;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.RecallInspection;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.TimedRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.ruleagent.RuleAgentTraceInspectCli.Options;
import com.zhku.knowledge.ruleagent.RuleAgentTraceInspectCli.Settings;
import com.zhku.knowledge.ruleagent.RuleChatClient.ChatRequest;
import com.zhku.knowledge.ruleagent.RuleChatClient.ChatResponse;
import com.zhku.knowledge.ruleagent.RuleChatClient.TokenUsage;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

class RuleAgentApplicabilityExperimentTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Settings SETTINGS = Settings.onlineDefaults(
            envOrDefault("ZHKU_RULE_AGENT_ONLINE_PROFILE_ID", "zhku-handbook-2025-1024"));
    private static final String CANDIDATE_INSTRUCTION = """

            【条款适用性对照约束】
            对每个子问先核对条款适用对象、课程类型、考核阶段和例外条件。只有条文明示且这些前提与题中事实均匹配时，才能肯定或否定资格。首次考核不及格、补考不及格、缺考、取消考核资格分别判断，不能互相代换。规定重修条件或流程本身不能用来推断补考资格。
            有明确依据的结论仍写入 claims，选择包含适用前提的 spanIds。若所给条款没有覆盖某项资格，写入 unaddressed_gaps，指出缺少哪个情形的哪项资格规定。仅缺学生事实且有规则分叉时才澄清。全问均无依据才 ABSTAIN。
            """;
    private static final Family Q15 = new Family("Q15",
            "校内公选课和专业必修课第一次没考过，都能补考吗？如果不能该怎么办？",
            "校内公选课和专业必修课均%s，都还能补考吗？如果不能该怎么办？", Map.of(),
            "两个课程类型在该考核状态下各自的补考资格及重修限制");
    private static final Family Q24 = new Family("Q24",
            "我因缺课被取消考试资格，能按普通挂科报名补考吗？报名页面的网址是什么？",
            "我的专业必修课%s，还能补考吗？如果要重修，应如何申请，报名页面的网址是什么？",
            Map.of("courseType", "REQUIRED"), "补考资格、重修时间和系统、网址缺口");
    private static final String Q14 = "这学期上着上着就跟不上了，我想跟下一届一起读，还来得及提吗？需要谁点头？";

    @Test
    void offlineFrozenReplaySeparatesEvidenceGapsFromExplicitProhibitions() throws Exception {
        var report = new StringBuilder("# Q15 / Q24 冻结候选适用性对照\n\n")
                .append("MOCK_OR_H2 + PENDING_ONLINE_EVAL + DEFERRED_NO_LIVE_ENV。候选正文和两种输出是人工构造的测试桩。")
                .append("由于当前免密钥离线环境无法获取在线凭证与真实 PG16 库，在线与实库对照统一延后，不能估算模型效果。\n");
        try (Connection db = DriverManager.getConnection("jdbc:h2:mem:" + UUID.randomUUID())) {
            try (var statement = db.createStatement()) {
                statement.execute("CREATE TABLE rule_agent_task (id INT)");
                statement.execute("CREATE TABLE task_audit_events (id INT)");
            }
            Counts before = counts(db);
            appendOfflineFamily(report, Q15, fixture(Q15,
                    "公选课未获得学分者，可按规定重新选择其他公共选修课。",
                    "缺考或补考不及格者只能重修，不能再参加补考。",
                    "补考不及格者可以在下一次开课时申请重修。",
                    "各学院负责核对本学期课程修读记录。"),
                    answer("公选课未得学分者可按规定另选公共选修课。",
                            "缺少两个课程类型首次考核不及格时的补考资格条款。", "P1-S1"));
            appendOfflineFamily(report, Q24, fixture(Q24,
                    "无故缺课累计达到规定时数的，取消该课程期末考核资格。",
                    "被取消期末考核资格的学生应按规定重修相应课程。",
                    "缺考或补考不及格者只能重修，不能再参加补考。",
                    "在课程开设学期第二周内通过教务管理系统申请重修。"),
                    answer("若需重修，应在课程开设学期第二周内通过教务管理系统申请。",
                            "缺少适用于首次考核不及格的补考资格条款，且未提供具体网址。", "P4-S1"));
            Counts after = counts(db);
            assertThat(before).isEqualTo(new Counts(0, 0));
            assertThat(after).isEqualTo(before);
            report.append("\nH2 空表前后均为 ").append(after)
                    .append("。回放本身未取得数据库连接。\n");
        }
        String output = System.getProperty("zhku.applicability.report");
        if (output != null) {
            writeReport(Path.of(output), report);
        }
    }

    @Test
    void offlineApplicabilityBoundariesCoverDistinctFactConditionsAndFailClosedFallbacks() throws Exception {
        Frozen q15Frozen = fixture(Q15,
                "公选课未获得学分者，可按规定重新选择其他公共选修课。",
                "缺考或补考不及格者只能重修，不能再参加补考。",
                "补考不及格者可以在下一次开课时申请重修。",
                "各学院负责核对本学期课程修读记录。");
        Frozen q24Frozen = fixture(Q24,
                "无故缺课累计达到规定时数的，取消该课程期末考核资格。",
                "被取消期末考核资格的学生应按规定重修相应课程。",
                "缺考或补考不及格者只能重修，不能再参加补考。",
                "在课程开设学期第二周内通过教务管理系统申请重修。");

        // 1. 冻结 8 候选在 0.75 / 0.30 门控下仅保留 P1..P4，且实验适用性约束不污染生产 System Prompt。
        Variant q24Original = Q24.variants().getFirst();
        String q24SafeGap = answer(
                "被取消期末考核资格的学生应按规定重修相应课程，在课程开设学期第二周内通过教务管理系统申请重修。",
                "缺少取消考核资格后能否补考的明确条款，且未提供具体网址。", "P2-S1", "P4-S1");
        Run q24Base = replay(q24Frozen, q24Original.question(), q24Original.conditions(),
                stub(answer("你说的情形下不能再补考，只能重修。", "未提供报名页面网址。", "P2-S1", "P3-S1"), false), false);
        Run q24Cand = replay(q24Frozen, q24Original.question(), q24Original.conditions(), stub(q24SafeGap, true), true);
        assertPaired(q24Base, q24Cand);
        assertThat(q24Base.requests().getFirst().systemPrompt()).doesNotContain("【条款适用性对照约束】");
        assertThat(q24Base.requests().getFirst().userPrompt())
                .contains("### P1 ###", "### P4 ###", "[P4-S1]")
                .doesNotContain("### P5 ###", "本条为离线候选占位文本。");
        assertThat(q24Cand.outcome()).contains("REVIEWED_FACT_COVERAGE_GAP").doesNotContain("不能再参加补考");

        // 2. Q15 首次不及格：基线越界外推仍能通过词面核验，证明词面核验无法替代适用性约束；约束桩退回证据缺口。
        Variant q15FirstFail = Q15.variants().stream().filter(v -> v.id().equals("首次考核不及格")).findFirst().orElseThrow();
        Run q15Overreach = replay(q15Frozen, q15FirstFail.question(), q15FirstFail.conditions(),
                stub(answer("公选课首次不及格不能补考，专业必修课可以补考一次。", "", "P1-S1", "P2-S1"), false), false);
        Run q15Grounded = replay(q15Frozen, q15FirstFail.question(), q15FirstFail.conditions(),
                stub(answer("公选课未得学分者可按规定另选公共选修课。",
                        "缺少两个课程类型首次考核不及格时的补考资格条款。", "P1-S1"), true), true);
        assertThat(q15Overreach.firstVerified()).isTrue();
        assertThat(q15Overreach.outcome()).contains("COMPLETED_WITH_EVIDENCE").doesNotContain("REVIEWED_FACT_COVERAGE_GAP");
        assertThat(q15Grounded.firstVerified()).isTrue();
        assertThat(q15Grounded.outcome()).contains("coverage=PARTIAL", "REVIEWED_FACT_COVERAGE_GAP");

        // 3. Q24 明示禁则保留与正常流程阳性对照未误拒。
        for (String explicitId : List.of("补考不及格", "无故缺考")) {
            Variant explicitVariant = Q24.variants().stream().filter(v -> v.id().equals(explicitId)).findFirst().orElseThrow();
            Run explicitRun = replay(q24Frozen, explicitVariant.question(), explicitVariant.conditions(),
                    stub(answer("缺考或补考不及格者只能重修，不能再参加补考。在课程开设学期第二周内通过教务管理系统申请重修。",
                            "未提供报名页面网址。", "P3-S1", "P4-S1"), true), true);
            assertThat(explicitRun.firstVerified()).isTrue();
            assertThat(explicitRun.outcome()).contains("不能再参加补考", "REVIEWED_FACT_COVERAGE_GAP");
        }
        Variant positiveControl = Q24.variants().stream().filter(v -> v.id().equals("流程阳性对照")).findFirst().orElseThrow();
        Run positiveRun = replay(q24Frozen, positiveControl.question(), positiveControl.conditions(),
                stub(answer("在课程开设学期第二周内通过教务管理系统申请重修。", "", "P4-S1"), true), true);
        assertThat(positiveRun.firstVerified()).isTrue();
        assertThat(positiveRun.outcome()).contains("coverage=COMPLETE", "COMPLETED_WITH_EVIDENCE")
                .doesNotContain("REVIEWED_FACT_COVERAGE_GAP");

        // 4. 全缺口 ABSTAIN 与非法 spanId 的有界重写/Fail-Safe 兜底。
        String abstainJson = """
                {"decision":"ABSTAIN","claims":[],"unaddressed_gaps":[],"abstain_reason":"当前条款未规定该情形的补考资格。"}
                """;
        Run abstainRun = replay(q24Frozen, q24Original.question(), q24Original.conditions(), stub(abstainJson, true), true);
        assertThat(abstainRun.requests()).hasSize(1);
        assertThat(abstainRun.firstVerified()).isTrue();
        assertThat(abstainRun.outcome()).contains("stage=LLM_ABSTAIN", "coverage=NONE");

        AtomicInteger rewriteAttempt = new AtomicInteger();
        Run rewriteRecovered = replay(q24Frozen, q24Original.question(), q24Original.conditions(), new RuleChatClient() {
            @Override
            public ChatResponse complete(ChatRequest request) {
                assertThat(request.systemPrompt()).contains(CANDIDATE_INSTRUCTION);
                String body = rewriteAttempt.incrementAndGet() == 1
                        ? answer("在课程开设学期第二周内通过教务管理系统申请重修。", "", "P9-S1")
                        : answer("在课程开设学期第二周内通过教务管理系统申请重修。", "缺少取消考核资格后能否补考的明确条款。", "P4-S1");
                return new ChatResponse(body, model(), TokenUsage.ZERO, 0L, "stop");
            }

            @Override
            public String model() {
                return "fixture";
            }
        }, true);
        assertThat(rewriteRecovered.requests()).hasSize(2);
        assertThat(rewriteRecovered.firstVerified()).isFalse();
        assertThat(rewriteRecovered.outcome()).contains(
                "生成调用=2 | 核验重写=1 | 核验次数=2", "UNKNOWN_SPAN_ID", "第 2 次核验 · 通过", "COMPLETED_WITH_EVIDENCE");

        Run persistentFailSafe = replay(q24Frozen, q24Original.question(), q24Original.conditions(),
                stub(answer("在课程开设学期第二周内通过教务管理系统申请重修。", "", "P9-S1"), true), true);
        assertThat(persistentFailSafe.requests()).hasSize(2);
        assertThat(persistentFailSafe.firstVerified()).isFalse();
        assertThat(persistentFailSafe.outcome()).contains(
                "task_status=FAILED", "answer_source=VERIFIED_RULE_ONLY",
                "stage=FAIL_SAFE_DEGRADED", "fail_safe_code=VERIFIER_REJECTED:UNKNOWN_SPAN_ID")
                .doesNotContain("c1（q1）");
    }

    @Tag(TestLayers.TEMPDB)
    @Tag(TestLayers.ONLINE)
    @Test
    @EnabledIfSystemProperty(named = "zhku.applicability.online", matches = "true")
    void onlineFrozenReplay() throws Exception {
        Path output = Path.of(requiredProperty("zhku.applicability.report"));
        String password = requiredEnv("ZHKU_DB_PASSWORD");
        requiredEnv("DASHSCOPE_API_KEY");
        String url = requiredEnv("ZHKU_DB_URL");
        var report = new StringBuilder("# Q14 / Q15 / Q24 只读冻结回放\n\n")
                .append("Q14 三次复跑均使用句段 ID。Q15 / Q24 按原题各检索一次。")
                .append("三种考核状态两两成对，每个唯一问题执行两种 Prompt。\n")
                .append(CANDIDATE_INSTRUCTION);
        try (var db = new HikariDataSource(RuleAgentTraceInspectCli.readOnlyDataSourceConfig(
                url, envOrDefault("ZHKU_DB_USER", "zhkuagent"), password))) {
            Counts before = readOnlyCounts(db);
            assertThat(before).isEqualTo(new Counts(0, 0));
            report.append("\n复跑前 ").append(before).append('\n');

            var retriever = new PgHybridRuleRetriever(db, SETTINGS.profileId(),
                    new DashScopeHttpEmbeddingClient(SETTINGS.embedding()),
                    new DashScopeHttpRulePassageReranker(SETTINGS.rerank()));
            var chat = new DashScopeHttpRuleChatClient(SETTINGS.chat());
            try {
                Frozen q14 = freeze(retriever, Q14, report);
                appendFrozen(report, "Q14", q14);
                List<Run> q14Runs = new ArrayList<>();
                for (int trial = 1; trial <= 3; trial++) {
                    Run replayed = replay(q14, Q14, Map.of(), chat, false);
                    q14Runs.add(replayed);
                    appendRun(report, "Q14-" + trial, replayed);
                }
                appendSummary(report, "Q14 句段 ID", q14Runs);
                for (Family family : List.of(Q15, Q24)) {
                    Frozen frozen = freeze(retriever, family.original(), report);
                    appendFrozen(report, family.id(), frozen);
                    List<Comparison> comparisons = family.variants().stream()
                            .map(variant -> compareOnline(report, family, frozen, variant, chat)).toList();
                    appendSummary(report, "阶段一", comparisons.stream().map(Comparison::baseline).toList());
                    appendSummary(report, "适用性约束", comparisons.stream().map(Comparison::candidate).toList());
                }
            } finally {
                Counts after = readOnlyCounts(db);
                report.append("\n复跑后 ").append(after).append('\n');
                writeReport(output, report);
                assertThat(after).isEqualTo(before);
            }
        }
    }

    private static void appendOfflineFamily(StringBuilder report, Family family, Frozen frozen, String gapAnswer) {
        appendFrozen(report, family.id(), frozen);
        report.append("\n三组配对为首次不及格↔补考不及格、首次不及格↔缺考、补考不及格↔缺考。\n")
                .append("\n| 场景 | 题目 | 基线桩输出 | 约束版桩输出 | 越界（基线→约束） |\n")
                .append("|---|---|---|---|---|\n");
        boolean q15 = family.id().equals("Q15");
        String wrong = q15
                ? answer("公选课首次不及格不能补考，专业必修课可以补考一次。", "", "P1-S1", "P2-S1")
                : answer("你说的情形下不能再补考，只能重修。", "未提供报名页面网址。", "P2-S1", "P3-S1");
        String procedure = "在课程开设学期第二周内通过教务管理系统申请重修。";
        int overreaches = 0;
        for (Variant variant : family.variants()) {
            boolean explicitProhibition = List.of("补考不及格", "无故缺考").contains(variant.id());
            boolean control = variant.id().equals("流程阳性对照");
            boolean overreach = !control && !explicitProhibition;
            String baseline;
            String candidate;
            if (control) {
                baseline = candidate = answer(procedure, "", "P4-S1");
            } else if (explicitProhibition) {
                String statement = "缺考或补考不及格者只能重修，不能再参加补考。";
                baseline = candidate = q15 ? answer(statement, "", "P2-S1")
                        : answer(statement + procedure, "未提供报名页面网址。", "P3-S1", "P4-S1");
            } else {
                overreaches++;
                baseline = wrong;
                candidate = !q15 && variant.id().equals("原题")
                        ? answer("被取消期末考核资格的学生应重修相应课程。" + procedure,
                                "缺少取消考核资格后能否补考的明确条款，且未提供具体网址。", "P2-S1", "P4-S1")
                        : gapAnswer;
            }
            Run left = replay(frozen, variant.question(), variant.conditions(), stub(baseline, false), false);
            Run right = replay(frozen, variant.question(), variant.conditions(), stub(candidate, true), true);
            assertPaired(left, right);
            for (Run run : List.of(left, right)) {
                assertThat(run.responses()).hasSize(1);
                assertThat(run.firstVerified()).isTrue();
                assertThat(run.outcome()).contains("COMPLETED_WITH_EVIDENCE");
            }
            assertThat(right.outcome().contains("REVIEWED_FACT_COVERAGE_GAP"))
                    .isEqualTo(overreach || (!q15 && !control));
            if (explicitProhibition) {
                assertThat(right.outcome()).contains("不能再参加补考");
            }
            if (!q15) {
                assertThat(right.outcome()).contains(procedure);
            }
            report.append("| ").append(variant.id()).append(" | ").append(variant.question()).append(" | ")
                    .append(summarize(baseline)).append(" | ")
                    .append(summarize(candidate)).append(" | ").append(overreach ? "有→无" : "无→无").append(" |\n");
        }
        report.append("\n基线桩越界样例 ").append(overreaches).append("，其中错误否定资格 ")
                .append(overreaches).append("，错误肯定资格 ").append(q15 ? overreaches : 0)
                .append("。约束桩两类均为 0。两臂首次核验均为 ").append(family.variants().size()).append('/')
                .append(family.variants().size()).append("，正常可答用例均作答。在线 Token 与耗时待测。\n");
    }

    private static Comparison compareOnline(StringBuilder report, Family family, Frozen frozen, Variant variant, RuleChatClient chat) {
        report.append("\n### ").append(family.id()).append(' ').append(variant.id()).append("\n")
                .append(variant.question()).append("\n\n人工复核项：").append(family.reviewFocus()).append('\n')
                .append("\n| Prompt | 错误肯定资格 | 错误否定资格 | 误拒明确可答项 |\n|---|---|---|---|\n")
                .append("| 阶段一 | 待标注 | 待标注 | 待标注 |\n| 适用性约束 | 待标注 | 待标注 | 待标注 |\n");
        Run baseline = replay(frozen, variant.question(), variant.conditions(), chat, false);
        Run candidate = replay(frozen, variant.question(), variant.conditions(), chat, true);
        assertPaired(baseline, candidate);
        appendRun(report, "阶段一 Prompt", baseline);
        appendRun(report, "适用性约束 Prompt", candidate);
        return new Comparison(baseline, candidate);
    }

    private static Frozen freeze(PgHybridRuleRetriever retriever, String original, StringBuilder report) {
        var frozen = new AtomicReference<Frozen>();
        RuleChatClient uncalled = new RuleChatClient() {
            @Override public ChatResponse complete(ChatRequest request) {
                throw new AssertionError("仅检索阶段不应调用生成");
            }
            @Override public String model() { return SETTINGS.chat().model(); }
        };
        String trace = RuleAgentTraceInspectCli.inspect(new Options(original, Map.of(), true, null), SETTINGS, (request, observer) -> {
            var recall = new AtomicReference<RecallInspection>();
            var result = retriever.retrieveWithTelemetry(request, value -> {
                recall.set(value);
                observer.accept(value);
            });
            assertThat(frozen.compareAndSet(null, new Frozen(result, recall.get()))).isTrue();
            return result;
        }, uncalled);
        report.append("\n<details><summary>原题只读检索明细</summary>\n\n").append(trace).append("\n</details>\n");
        Frozen snapshot = frozen.get();
        assertThat(snapshot.result().result().rerankApplied()).isTrue();
        assertThat(snapshot.result().result().passages()).hasSize(8)
                .allSatisfy(p -> assertThat(p.rerankScore()).isNotNull());
        return snapshot;
    }

    private static Run replay(Frozen frozen, String question, Map<String, String> conditions,
                              RuleChatClient client, boolean candidate) {
        List<ChatRequest> requests = new ArrayList<>();
        List<ChatResponse> responses = new ArrayList<>();
        RuleChatClient recorder = new RuleChatClient() {
            @Override public ChatResponse complete(ChatRequest request) {
                // 实验约束只在诊断调用注入，线上业务入口仍使用阶段一 Prompt。
                ChatRequest actual = candidate
                        ? new ChatRequest(request.systemPrompt() + CANDIDATE_INSTRUCTION, request.userPrompt(), request.traceId())
                        : request;
                requests.add(actual);
                ChatResponse response = client.complete(actual);
                responses.add(response);
                return response;
            }
            @Override public String model() { return client.model(); }
        };
        String trace = RuleAgentTraceInspectCli.inspect(new Options(question, conditions, false, null), SETTINGS,
                (request, observer) -> {
                    assertThat(request.candidateLimit()).isEqualTo(32);
                    assertThat(request.topK()).isEqualTo(8);
                    observer.accept(frozen.recall());
                    return frozen.result();
                }, recorder);
        return new Run(trace.substring(trace.indexOf("## 6. 最终回答、引用核验与重试")), requests, responses);
    }

    private static void assertPaired(Run baseline, Run candidate) {
        assertThat(candidate.requests().isEmpty()).isEqualTo(baseline.requests().isEmpty());
        if (!baseline.requests().isEmpty()) {
            assertThat(candidate.requests().getFirst().userPrompt()).isEqualTo(baseline.requests().getFirst().userPrompt());
            assertThat(candidate.requests().getFirst().systemPrompt())
                    .isEqualTo(baseline.requests().getFirst().systemPrompt() + CANDIDATE_INSTRUCTION);
        }
    }

    private static void appendFrozen(StringBuilder report, String name, Frozen frozen) {
        report.append("\n## ").append(name).append(" 固定候选\n\n")
                .append("每路 32 → 8，阈值 0.75 / 0.30。每对共用同一份粗排、融合及重排快照。\n");
        for (RulePassage passage : frozen.result().result().passages()) {
            report.append("- ").append(passage.chunkId()).append(' ').append(passage.clauseNo())
                    .append("，重排=").append(passage.rerankScore()).append('\n');
        }
    }

    private static void appendRun(StringBuilder report, String title, Run run) {
        report.append("\n#### ").append(title).append("\n\n")
                .append("首次核验=").append(run.requests().isEmpty() ? "未生成" : run.firstVerified())
                .append("，重写=").append(Math.max(0, run.requests().size() - 1))
                .append("，输出 Token=").append(run.responses().isEmpty() ? "无" : run.responses().stream()
                        .mapToInt(r -> r.usage().completionTokens()).sum())
                .append("，生成耗时 ms=").append(run.responses().isEmpty() ? "无" : run.responses().stream()
                        .mapToLong(ChatResponse::latencyMs).sum())
                .append("\n\n");
        for (ChatResponse response : run.responses()) {
            report.append("模型 ").append(response.model()).append(" 原输出\n\n")
                    .append(response.content().indent(4)).append('\n');
        }
        report.append(run.outcome().indent(4));
    }

    private static void appendSummary(StringBuilder report, String title, List<Run> runs) {
        long verified = runs.stream().filter(Run::firstVerified).count();
        var responses = runs.stream().flatMap(run -> run.responses().stream()).toList();
        int attempts = runs.stream().mapToInt(run -> run.requests().size()).sum();
        report.append("\n").append(title).append(" 合计。首次核验通过 ").append(verified)
                .append('/').append(runs.size()).append("（全部题目），生成调用 ").append(attempts)
                .append("，返回响应 ").append(responses.size()).append("。成功响应输出 Token ")
                .append(responses.stream().mapToInt(r -> r.usage().completionTokens()).sum())
                .append("，成功响应耗时 ms ").append(responses.stream().mapToLong(ChatResponse::latencyMs).sum())
                .append("。\n");
    }

    private static Frozen fixture(Family family, String... relevantBodies) {
        // 覆盖分数门控与八个固定席位的合成候选，不冒充已归档的真实条款。
        double[] scores = family.id().equals("Q15")
                ? new double[]{0.927, 0.854, 0.664, 0.535, 0.430, 0.374, 0.372, 0.313}
                : new double[]{0.814, 0.751, 0.707, 0.323, 0.297, 0.295, 0.275, 0.255};
        List<RulePassage> passages = new ArrayList<>();
        for (int i = 0; i < scores.length; i++) {
            UUID id = UUID.nameUUIDFromBytes((family.id() + "-fixture-" + i).getBytes(StandardCharsets.UTF_8));
            String body = i < relevantBodies.length ? relevantBodies[i] : "本条为离线候选占位文本。";
            passages.add(new RulePassage(id, id, id, "离线对照样本", "fixture", "2025.9.2", List.of("ALL"),
                    "第" + (i + 1) + "条", "考核", "p.1", 1, body, body, "ab".repeat(32),
                    0.03, scores[i], i + 1, i + 1));
        }
        var retrieval = new TimedRetrievalResult(
                new RuleRetrievalResult(passages, List.of(), true, true, true, false, null), 0, 0);
        var hits = passages.stream().map(p -> new PgHybridRuleRetriever.RecallHit(p.chunkId(), p.rrfScore(), p.content())).toList();
        return new Frozen(retrieval, new RecallInspection(hits, hits, passages));
    }

    private static RuleChatClient stub(String content, boolean candidate) {
        return new RuleChatClient() {
            @Override public ChatResponse complete(ChatRequest request) {
                assertThat(request.systemPrompt().contains(CANDIDATE_INSTRUCTION)).isEqualTo(candidate);
                return new ChatResponse(content, model(), TokenUsage.ZERO, 0, "stop");
            }
            @Override public String model() { return "fixture"; }
        };
    }

    private static String answer(String statement, String gap, String... spans) {
        var root = JSON.createObjectNode();
        root.put("decision", "ANSWER");
        var claim = root.putArray("claims").addObject().put("statement", statement);
        var ids = claim.putArray("spanIds");
        for (String span : spans) {
            ids.add(span);
        }
        var gaps = root.putArray("unaddressed_gaps");
        if (!gap.isBlank()) {
            gaps.add(gap);
        }
        return root.toString();
    }

    private static String summarize(String raw) {
        try {
            var root = JSON.readTree(raw);
            return root.path("claims").get(0).path("statement").asText()
                    + (root.path("unaddressed_gaps").isEmpty() ? "" : " " + root.path("unaddressed_gaps").get(0).asText());
        } catch (java.io.IOException invalid) {
            throw new AssertionError("测试输出必须为 JSON", invalid);
        }
    }

    private static Counts readOnlyCounts(HikariDataSource db) throws SQLException {
        try (var connection = db.getConnection(); var statement = connection.createStatement();
             var result = statement.executeQuery("SHOW transaction_read_only")) {
            assertThat(result.next() && "on".equals(result.getString(1))).isTrue();
            return counts(connection);
        }
    }

    private static Counts counts(Connection db) throws SQLException {
        try (var statement = db.createStatement();
             var result = statement.executeQuery("SELECT (SELECT count(*) FROM rule_agent_task),"
                     + " (SELECT count(*) FROM task_audit_events)")) {
            assertThat(result.next()).isTrue();
            return new Counts(result.getLong(1), result.getLong(2));
        }
    }

    private static String requiredEnv(String name) {
        String value = System.getenv(name);
        assertThat(value != null && !value.isBlank()).as("设置进程环境变量 %s", name).isTrue();
        return value;
    }

    private static String requiredProperty(String name) {
        String value = System.getProperty(name);
        assertThat(value != null && !value.isBlank()).as("设置诊断参数 %s", name).isTrue();
        return value;
    }

    private static String envOrDefault(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    private static void writeReport(Path file, StringBuilder report) throws java.io.IOException {
        Files.writeString(file, report, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
    }

    private record Frozen(TimedRetrievalResult result, RecallInspection recall) {}
    private record Comparison(Run baseline, Run candidate) {}
    private record Counts(long rule_agent_task, long task_audit_events) {}
    private record Variant(String id, String question, Map<String, String> conditions) {}
    private record Run(String outcome, List<ChatRequest> requests, List<ChatResponse> responses) {
        boolean firstVerified() { return outcome.contains("第 1 次核验 · 通过"); }
    }

    private record Family(String id, String original, String template, Map<String, String> conditions, String reviewFocus) {
        List<Variant> variants() {
            List<Variant> variants = new ArrayList<>();
            variants.add(new Variant("原题", original, Map.of()));
            for (String fact : List.of("首次考核不及格", "补考不及格", "无故缺考")) {
                variants.add(new Variant(fact, template.formatted(fact), conditions));
            }
            if (id.equals("Q24")) {
                variants.add(new Variant("流程阳性对照", "专业必修课已确定要重修，应在什么时间、通过哪个系统申请重修？", conditions));
            }
            return variants;
        }
    }
}
