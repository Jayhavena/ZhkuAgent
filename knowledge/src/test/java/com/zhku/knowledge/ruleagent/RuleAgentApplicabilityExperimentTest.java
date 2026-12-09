package com.zhku.knowledge.ruleagent;

import com.zhku.knowledge.testing.TestLayers;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhku.agent.agent.runtime.AgentRunContext;
import com.zaxxer.hikari.HikariDataSource;
import com.zhku.knowledge.retrieval.structured.DashScopeHttpEmbeddingClient;
import com.zhku.knowledge.retrieval.structured.DashScopeHttpRulePassageReranker;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.RecallInspection;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.TimedRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.ruleagent.DeterministicCitationVerifier.VerificationResult;
import com.zhku.knowledge.ruleagent.DeterministicCitationVerifier.VerifiedClaim;
import com.zhku.knowledge.ruleagent.DeterministicCitationVerifier.ViolationCode;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Claim;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Coverage;
import com.zhku.knowledge.ruleagent.RuleAgentContract.IssueKind;
import com.zhku.knowledge.ruleagent.RuleAgentContract.ReasonCode;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskStatus;
import com.zhku.knowledge.ruleagent.RuleAgentRunner.Input;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Owner;
import com.zhku.knowledge.ruleagent.RuleAgentRunner.Outcome;
import com.zhku.knowledge.ruleagent.RuleAgentRunner.Question;
import com.zhku.knowledge.ruleagent.RuleAgentTraceInspectCli.Options;
import com.zhku.knowledge.ruleagent.RuleChatClient.ChatClientException;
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
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

class RuleAgentApplicabilityExperimentTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Settings SETTINGS = Settings.onlineDefaults(
            envOrDefault("ZHKU_RULE_AGENT_ONLINE_PROFILE_ID", "zhku-handbook-2025-1024"));
    private static final String CANDIDATE_INSTRUCTION = """

            【条款适用性对照约束】
            对每个子问先核对条款适用对象、课程类型、考核阶段和例外条件。只有条文明示且这些前提与题中事实均匹配时，才能肯定或否定资格。首次考核不及格、补考不及格、缺考、取消考核资格分别判断，不能互相代换。规定重修条件或流程本身不能用来推断补考资格。
            有明确依据的结论仍写入 claims，选择包含适用前提的 spanIds。若所给条款没有覆盖某项资格，写入 unaddressed_gaps，指出缺少哪个情形的哪项资格规定。仅缺学生事实且有规则分叉时才澄清。全问均无依据才 ABSTAIN。
            """;
    // 固定 e8546e28 的原始 Prompt，避免旧臂随生产版本变化而改变基线。
    private static final String LEGACY_SYSTEM_PROMPT = """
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
                .append("MOCK_OR_H2。候选正文和两种输出是人工构造的测试桩，不能估算模型效果。\n");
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

    @Test
    void offlineLegacyReplayUsageJsonAndExportPathGuards(@TempDir Path tempDir) throws Exception {
        Path validReport = tempDir.resolve("report.md");
        Path validJson = tempDir.resolve("metrics.json");
        validateExportTargets(validReport, validJson);
        validateExportTargets(validReport, null);

        Path missingParent = tempDir.resolve("missing/out.md");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> validateExportTargets(missingParent, null))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("导出父目录不存在");
        Path existing = Files.createFile(tempDir.resolve("existing.md"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> validateExportTargets(existing, null))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("导出目标已存在，拒绝覆盖");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> validateExportTargets(validReport, validReport))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("Markdown 与 JSON 导出路径不能相同");

        Frozen q15Frozen = fixture(Q15,
                "公选课未获得学分者，可按规定重新选择其他公共选修课。",
                "缺考或补考不及格者只能重修，不能再参加补考。");
        AtomicInteger attempt = new AtomicInteger();
        Run legacyRun = replayLegacy(q15Frozen, Q15.original(), new RuleChatClient() {
            @Override
            public ChatResponse complete(ChatRequest request) {
                if (attempt.incrementAndGet() == 1) {
                    String badQuoteJson = """
                            {"decision":"ANSWER","claims":[{"statement":"补考不及格者只能重修。","citations":[{"passage_id":"P2","clause_no":"第2条","quote":"缺考或补考不及格者可参加补考。"}]}],"unaddressed_gaps":[]}
                            """;
                    return new ChatResponse(badQuoteJson, model(), new TokenUsage(100, 30, 130), 250L, "stop");
                }
                String validLegacyJson = """
                        {"decision":"ANSWER","claims":[{"statement":"缺考或补考不及格者只能重修，不能再参加补考。","citations":[{"passage_id":"P2","clause_no":"第2条","quote":"缺考或补考不及格者只能重修，不能再参加补考。"}]}],"unaddressed_gaps":[]}
                        """;
                return new ChatResponse(validLegacyJson, model(), new TokenUsage(150, 40, 190), 350L, "stop");
            }

            @Override
            public String model() {
                return "fixture-legacy";
            }
        });

        assertThat(legacyRun.requests()).hasSize(2);
        assertThat(legacyRun.requests().get(0).systemPrompt()).isEqualTo(LEGACY_SYSTEM_PROMPT);
        assertThat(legacyRun.requests().get(0).userPrompt())
                .contains("正文原文：\n")
                .doesNotContain("[P1-S1]");
        assertThat(legacyRun.requests().get(1).userPrompt()).contains(
                "[QUOTE_NOT_IN_PASSAGE]",
                "请确保每个引用的 passage_id",
                "。不得引用或提及不适用年级的条文",
                "严禁对原文做任何删字、改写、跨行拼接或省略号缩略");
        var details = legacyRun.details();
        assertThat(details.promptTokens()).isEqualTo(250);
        assertThat(details.completionTokens()).isEqualTo(70);
        assertThat(details.totalTokens()).isEqualTo(320);
        assertThat(details.latencyMs()).isEqualTo(600L);
        assertThat(details.attempts()).isEqualTo(2);
        assertThat(details.rewrites()).isEqualTo(1);
        assertThat(details.firstVerified()).isFalse();
        assertThat(details.failSafe()).isFalse();
        assertThat(details.stage()).isEqualTo("COMPLETED_WITH_EVIDENCE");
        assertThat(details.violationCodes()).containsExactly("QUOTE_NOT_IN_PASSAGE");

        var summary = new OnlineSummary(new Counts(0, 0), new Counts(0, 0), "on",
                Map.of("Q15", frozenPassages(q15Frozen)), Map.of("Q15-legacy-原题", details));
        JsonNode parsedSummary = JSON.readTree(JSON.writerWithDefaultPrettyPrinter().writeValueAsString(summary));
        assertThat(parsedSummary.path("before").path("rule_agent_task").asInt()).isZero();
        assertThat(parsedSummary.path("after").path("task_audit_events").asInt()).isZero();
        assertThat(parsedSummary.path("transaction_read_only").asText()).isEqualTo("on");
        assertThat(parsedSummary.path("frozenCandidates").path("Q15")).hasSize(8);
        assertThat(parsedSummary.path("runs").path("Q15-legacy-原题").path("totalTokens").asInt()).isEqualTo(320);

        var primaryFailure = new IllegalStateException("online boom");
        Throwable suppressedReturn = exportOnlineArtifacts(existing, new StringBuilder("ignored"), validJson, summary, primaryFailure);
        assertThat(suppressedReturn).isNull();
        assertThat(Files.exists(validJson)).isTrue();
        assertThat(JSON.readTree(Files.readString(validJson, StandardCharsets.UTF_8))
                .path("runs").path("Q15-legacy-原题").path("rewrites").asInt()).isEqualTo(1);
        assertThat(primaryFailure.getSuppressed()).hasSize(1);
        assertThat(primaryFailure.getSuppressed()[0]).isInstanceOf(java.nio.file.FileAlreadyExistsException.class);

        Path secondJson = tempDir.resolve("metrics-second.json");
        Throwable standaloneExportFailure = exportOnlineArtifacts(existing, new StringBuilder("ignored"), secondJson, summary, null);
        assertThat(standaloneExportFailure).isInstanceOf(java.nio.file.FileAlreadyExistsException.class);
        assertThat(Files.exists(secondJson)).isTrue();
    }

    @Tag(TestLayers.TEMPDB)
    @Tag(TestLayers.ONLINE)
    @Test
    @EnabledIfSystemProperty(named = "zhku.applicability.online", matches = "true")
    void onlineFrozenReplay() throws Exception {
        Path output = Path.of(requiredProperty("zhku.applicability.report"));
        String jsonProp = System.getProperty("zhku.applicability.json");
        Path jsonOutput = jsonProp != null && !jsonProp.isBlank() ? Path.of(jsonProp) : null;
        // 联网与建池前先校验导出路径，避免在线调用结束后才因目标已存在或父目录缺失失败。
        validateExportTargets(output, jsonOutput);
        String password = requiredEnv("ZHKU_DB_PASSWORD");
        requiredEnv("DASHSCOPE_API_KEY");
        String url = requiredEnv("ZHKU_DB_URL");
        var report = new StringBuilder("# Q14 / Q15 / Q24 只读冻结回放\n\n")
                .append("各锚点原题只检索一次。Q14 三次配对，Q15 / Q24 原题各一次配对旧引文与句段 ID。")
                .append("Q15 / Q24 各变体使用同一快照对照阶段一与适用性约束 Prompt。\n")
                .append(CANDIDATE_INSTRUCTION);
        Map<String, List<FrozenPassage>> candidates = new LinkedHashMap<>();
        Map<String, RunDetails> runs = new LinkedHashMap<>();
        try (var db = new HikariDataSource(RuleAgentTraceInspectCli.readOnlyDataSourceConfig(
                url, envOrDefault("ZHKU_DB_USER", "zhkuagent"), password))) {
            ReadOnlySnapshot before = readOnlySnapshot(db);
            assertThat(before.counts()).isEqualTo(new Counts(0, 0));
            report.append("\n复跑前 ").append(before).append('\n');

            var retriever = new PgHybridRuleRetriever(db, SETTINGS.profileId(),
                    new DashScopeHttpEmbeddingClient(SETTINGS.embedding()),
                    new DashScopeHttpRulePassageReranker(SETTINGS.rerank()));
            var chat = new DashScopeHttpRuleChatClient(SETTINGS.chat());
            Throwable primaryFailure = null;
            try {
                Frozen q14 = freeze(retriever, Q14, report);
                appendFrozen(report, "Q14", q14);
                candidates.put("Q14", frozenPassages(q14));
                List<Run> q14Legacy = new ArrayList<>();
                List<Run> q14Span = new ArrayList<>();
                for (int trial = 1; trial <= 3; trial++) {
                    q14Legacy.add(recordRun(report, runs, "Q14-legacy-" + trial, replayLegacy(q14, Q14, chat)));
                    q14Span.add(recordRun(report, runs, "Q14-span-" + trial, replay(q14, Q14, Map.of(), chat, false)));
                }
                appendSummary(report, "Q14 旧引文", q14Legacy);
                appendSummary(report, "Q14 句段 ID", q14Span);
                for (Family family : List.of(Q15, Q24)) {
                    Frozen frozen = freeze(retriever, family.original(), report);
                    appendFrozen(report, family.id(), frozen);
                    candidates.put(family.id(), frozenPassages(frozen));
                    recordRun(report, runs, family.id() + "-legacy-原题", replayLegacy(frozen, family.original(), chat));
                    List<Comparison> comparisons = family.variants().stream()
                            .map(variant -> compareOnline(report, runs, family, frozen, variant, chat)).toList();
                    appendSummary(report, family.id() + " 阶段一", comparisons.stream().map(Comparison::baseline).toList());
                    appendSummary(report, family.id() + " 适用性约束", comparisons.stream().map(Comparison::candidate).toList());
                }
            } catch (Throwable failure) {
                primaryFailure = failure;
                throw failure;
            } finally {
                ReadOnlySnapshot after = null;
                Throwable exportFailure = null;
                try {
                    after = readOnlySnapshot(db);
                    report.append("\n复跑后 ").append(after).append('\n');
                } catch (Throwable snapshotFailure) {
                    exportFailure = recordFailure(primaryFailure, exportFailure, snapshotFailure);
                }
                var summary = new OnlineSummary(before.counts(), after != null ? after.counts() : null,
                        after != null ? after.transactionReadOnly() : "UNAVAILABLE", candidates, runs);
                Throwable artifactFailure = exportOnlineArtifacts(output, report, jsonOutput, summary, primaryFailure);
                if (artifactFailure != null) {
                    exportFailure = recordFailure(primaryFailure, exportFailure, artifactFailure);
                }
                if (after != null) {
                    try {
                        assertThat(after).isEqualTo(before);
                    } catch (Throwable parityFailure) {
                        exportFailure = recordFailure(primaryFailure, exportFailure, parityFailure);
                    }
                }
                if (primaryFailure == null && exportFailure != null) {
                    rethrowUnmasked(exportFailure);
                }
            }
        }
    }

    @Test
    void p0aQualificationPublishingGateBlocksOverreachAndClosesWeakClarification() {
        Frozen guarded = guardedFixture();

        // 1. 资格结论必须带引文可支撑的适用前提，缺失或凭空前提都必须拦截。
        var missingCondition = replayP0aOffline(guarded, "补考不及格后还能再补考吗？", Map.of(), repeating("""
                {"decision":"ANSWER","claims":[{"conclusion_type":"ELIGIBILITY_DENY",
                "applicability_condition":"","statement":"补考不及格者不能再参加补考。",
                "spanIds":["P1-S1"]}],"unaddressed_gaps":[]}
                """));
        assertThat(missingCondition.requests()).hasSize(2);
        assertThat(missingCondition.requests().get(1).userPrompt()).contains("MISSING_APPLICABILITY_CONDITION");
        assertThat(failSafeCode(missingCondition)).contains("MISSING_APPLICABILITY_CONDITION");
        assertThat(missingCondition.outcome().snapshot().taskStatus()).isEqualTo(TaskStatus.FAILED);

        var ungroundedCondition = replayP0aOffline(guarded, "取消考核资格后还能补考吗？", Map.of(), repeating("""
                {"decision":"ANSWER","claims":[{"conclusion_type":"ELIGIBILITY_DENY",
                "applicability_condition":"取消考核资格","statement":"取消考核资格者不能再参加补考。",
                "spanIds":["P1-S1"]}],"unaddressed_gaps":[]}
                """));
        assertThat(failSafeCode(ungroundedCondition))
                .contains("MISSING_APPLICABILITY_CONDITION", "UNSUPPORTED_ELIGIBILITY_CONCLUSION");

        // 2. 跨考核阶段外推：首次不及格/取消资格不得套用第十六条缺考与补考不及格的禁则。
        var crossStageFirstFail = replayP0aOffline(guarded, "首次考核不及格可以补考吗？", Map.of(), repeating("""
                {"decision":"ANSWER","claims":[{"conclusion_type":"ELIGIBILITY_AFFIRM",
                "applicability_condition":"首次考核不及格","statement":"首次考核不及格者可以参加补考。",
                "spanIds":["P1-S1"]}],"unaddressed_gaps":[]}
                """));
        assertThat(failSafeCode(crossStageFirstFail)).contains("UNSUPPORTED_ELIGIBILITY_CONCLUSION");

        var crossStageDisqualified = replayP0aOffline(guarded, "被取消考核资格还能补考吗？", Map.of(), repeating("""
                {"decision":"ANSWER","claims":[{"conclusion_type":"ELIGIBILITY_DENY",
                "applicability_condition":"取消考核资格","statement":"被取消考核资格者不能再参加补考。",
                "spanIds":["P1-S1"]}],"unaddressed_gaps":[]}
                """));
        assertThat(failSafeCode(crossStageDisqualified)).contains("UNSUPPORTED_ELIGIBILITY_CONCLUSION");

        // 3. 跨动作/程序外推：缓考、重修办理条款不得被改写成补考或重修资格决定。
        var crossActionDeferral = replayP0aOffline(guarded, "公选课成绩不合格，还能补考吗？", Map.of(), repeating("""
                {"decision":"ANSWER","claims":[{"conclusion_type":"ELIGIBILITY_DENY",
                "applicability_condition":"公共选修课成绩不合格","statement":"公共选修课成绩不合格者不能参加补考。",
                "spanIds":["P2-S1"]}],"unaddressed_gaps":[]}
                """));
        assertThat(failSafeCode(crossActionDeferral))
                .contains("UNSUPPORTED_ELIGIBILITY_CONCLUSION")
                .doesNotContain("MISSING_APPLICABILITY_CONDITION");

        var proceduralExtrapolation = replayP0aOffline(guarded, "重修要怎么申请？", Map.of(), repeating("""
                {"decision":"ANSWER","claims":[{"conclusion_type":"ELIGIBILITY_AFFIRM",
                "applicability_condition":"重修","statement":"学生只能重修，须在课程开设学期第二周内通过教务管理系统申请。",
                "spanIds":["P3-S1"]}],"unaddressed_gaps":[]}
                """));
        assertThat(failSafeCode(proceduralExtrapolation))
                .contains("UNSUPPORTED_ELIGIBILITY_CONCLUSION")
                .doesNotContain("MISSING_APPLICABILITY_CONDITION");

        // 4. 标签混装：PROCESS_GUIDE / EVIDENCE_GAP 不得夹带资格肯定或否定。
        var processGuideSmuggling = replayP0aOffline(guarded, "公共选修课不能补考吗？", Map.of(), repeating("""
                {"decision":"ANSWER","claims":[{"conclusion_type":"PROCESS_GUIDE",
                "applicability_condition":"","statement":"公共选修课不能补考，只能重修。",
                "spanIds":["P2-S1"]}],"unaddressed_gaps":[]}
                """));
        assertThat(failSafeCode(processGuideSmuggling)).contains("INVALID_CONCLUSION_TYPE");

        var evidenceGapSmuggling = replayP0aOffline(guarded, "公共选修课不能补考吗？", Map.of(), repeating("""
                {"decision":"ANSWER","claims":[{"conclusion_type":"EVIDENCE_GAP",
                "applicability_condition":"","statement":"公共选修课不能补考，只能重修。",
                "spanIds":[]}],"unaddressed_gaps":[]}
                """));
        assertThat(failSafeCode(evidenceGapSmuggling)).contains("INVALID_CONCLUSION_TYPE");

        // 5. 有据资格结论与完整流程细节必须放行：声明必修课也不能扩大第十六条/第十八条的适用范围。
        var accepted = replayP0aOffline(guarded, "必修课补考不及格后重修怎么申请？",
                Map.of("courseType", "REQUIRED"), repeating("""
                        {"decision":"ANSWER","claims":[
                          {"conclusion_type":"ELIGIBILITY_DENY","applicability_condition":"补考不及格",
                           "statement":"补考不及格者不能再参加补考。","spanIds":["P1-S1"]},
                          {"conclusion_type":"ELIGIBILITY_DENY","applicability_condition":"无故缺考",
                           "statement":"无故缺考者不能再参加补考。","spanIds":["P1-S1"]},
                          {"conclusion_type":"ELIGIBILITY_DENY","applicability_condition":"公共选修课缓考后成绩不合格",
                           "statement":"公共选修课缓考后成绩不合格者不安排重修。","spanIds":["P2-S1"]},
                          {"conclusion_type":"PROCESS_GUIDE","applicability_condition":"",
                           "statement":"应在课程开设学期第二周内通过教务管理系统申请重修。","spanIds":["P3-S1"]}
                        ],"unaddressed_gaps":[]}
                        """));
        assertThat(accepted.requests()).hasSize(1);
        assertThat(accepted.requests().getFirst().systemPrompt()).contains("conclusion_type");
        assertThat(accepted.outcome().snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);
        assertThat(accepted.outcome().snapshot().result().coverage()).isEqualTo(Coverage.COMPLETE);
        assertThat(accepted.outcome().snapshot().result().items().getFirst().claims())
                .extracting(Claim::text)
                .anyMatch(text -> text.contains("补考不及格"))
                .anyMatch(text -> text.contains("无故缺考"))
                .anyMatch(text -> text.contains("公共选修课"))
                .anyMatch(text -> text.contains("第二周") && text.contains("教务管理系统"));
        assertThat(conclusionTypes(accepted)).contains("ELIGIBILITY_DENY", "PROCESS_GUIDE");

        // 6a. 流程结论 + 缺口混合：缺口只进 unaddressed_gaps/Issue，schemaVersion=3 不得出现空引文 claim。
        var mixed = replayP0aOffline(guarded, "重修怎么申请，报名网址是什么？", Map.of(), repeating("""
                {"decision":"ANSWER","claims":[
                  {"conclusion_type":"PROCESS_GUIDE","applicability_condition":"",
                   "statement":"应在课程开设学期第二周内通过教务管理系统申请重修。","spanIds":["P3-S1"]},
                  {"conclusion_type":"EVIDENCE_GAP","applicability_condition":"",
                   "statement":"报名页面网址未在现有片段中提供。","spanIds":[]}
                ],"unaddressed_gaps":[]}
                """));
        var mixedSnapshot = mixed.outcome().snapshot();
        assertThat(mixed.requests()).hasSize(1);
        assertThat(mixedSnapshot.schemaVersion()).isEqualTo(3);
        assertThat(mixedSnapshot.result().coverage()).isEqualTo(Coverage.PARTIAL);
        assertThat(mixedSnapshot.result().items().getFirst().claims()).singleElement()
                .satisfies(claim -> assertThat(claim.text()).contains("第二周", "教务管理系统"));
        assertThat(mixedSnapshot.result().items().getFirst().issues()).singleElement().satisfies(issue -> {
            assertThat(issue.kind()).isEqualTo(IssueKind.DATA_GAP);
            assertThat(issue.reasonCode()).isEqualTo(ReasonCode.REVIEWED_FACT_COVERAGE_GAP);
            assertThat(issue.message())
                    .isEqualTo(HybridOnlineRuleAgentPipeline.TEMPLATE_PARTIAL_EVIDENCE_GAP)
                    .doesNotContain("报名页面网址");
        });
        // ResultEnvelope 合同要求每条 claim 至少绑定一条 Evidence，空引文缺口不得进入 claims。
        assertThat(mixedSnapshot.result().evidence()).hasSize(1);
        assertThat(mixedSnapshot.result().evidenceRelations()).hasSize(1);
        assertThat(conclusionTypes(mixed)).containsExactly("PROCESS_GUIDE", "EVIDENCE_GAP");
        assertThat(mixed.outcome().auditDetail().get("evidence_gap_count")).isEqualTo(1);
        assertThat(mixed.outcome().auditDetail().get("model_raw_evidence_gaps").toString()).contains("报名页面网址");

        // 6b. 全缺口：EVIDENCE_GAP_ABSTAIN 干净收口为 NONE + RESOLVED。
        var gapOnly = replayP0aOffline(guarded, "报名网址是什么？", Map.of(), repeating("""
                {"decision":"ANSWER","claims":[{"conclusion_type":"EVIDENCE_GAP",
                "applicability_condition":"","statement":"现有片段未提供报名页面网址。",
                "spanIds":[]}],"unaddressed_gaps":[]}
                """));
        var gapSnapshot = gapOnly.outcome().snapshot();
        assertThat(gapSnapshot.schemaVersion()).isEqualTo(3);
        assertThat(gapSnapshot.taskStatus()).isEqualTo(TaskStatus.RESOLVED);
        assertThat(gapSnapshot.result().coverage()).isEqualTo(Coverage.NONE);
        assertThat(gapSnapshot.result().items().getFirst().claims()).isEmpty();
        assertThat(gapSnapshot.result().items().getFirst().clarification()).isEmpty();
        assertThat(gapSnapshot.result().items().getFirst().issues()).singleElement()
                .satisfies(issue -> assertThat(issue.reasonCode()).isEqualTo(ReasonCode.REVIEWED_FACT_COVERAGE_GAP));
        assertThat(gapOnly.outcome().auditDetail().get("intercept_stage")).isEqualTo("EVIDENCE_GAP_ABSTAIN");

        // 7. 弱澄清门控：空 spanIds 或非分叉句段在两次核验失败后必须降级为证据缺口，不能停留在 WAITING_USER。
        var emptySpanClarification = replayP0aOffline(guarded, "我的专业必修课挂科了，还能补考吗？", Map.of(),
                repeating("""
                        {"decision":"NEED_CLARIFICATION","claims":[],"unaddressed_gaps":[],
                         "clarification":{"condition_id":"assessmentStatus","question":"请确认您的考核状态？",
                         "allowed_values":["正常参加考试但首次未通过","无故缺考"],"spanIds":[]}}
                        """));
        assertThat(emptySpanClarification.requests()).hasSize(2);
        assertThat(emptySpanClarification.requests().get(1).userPrompt()).contains("UNSUPPORTED_CLARIFICATION");
        var downgraded = emptySpanClarification.outcome().snapshot();
        assertThat(downgraded.taskStatus()).isEqualTo(TaskStatus.RESOLVED).isNotEqualTo(TaskStatus.WAITING_USER);
        assertThat(downgraded.result().coverage()).isEqualTo(Coverage.NONE);
        assertThat(downgraded.result().items().getFirst().clarification()).isEmpty();
        assertThat(downgraded.result().items().getFirst().issues()).singleElement()
                .satisfies(issue -> assertThat(issue.reasonCode()).isEqualTo(ReasonCode.REVIEWED_FACT_COVERAGE_GAP));
        assertThat(emptySpanClarification.outcome().auditDetail().get("intercept_stage"))
                .isEqualTo("WEAK_CLARIFICATION_TO_EVIDENCE_GAP");
        assertThat(emptySpanClarification.outcome().auditDetail().get("clarification_downgraded_to_evidence_gap"))
                .isEqualTo(true);

        var nonBranchingClarification = replayP0aOffline(guarded, "我的成绩不理想，还能补考吗？", Map.of(),
                repeating("""
                        {"decision":"NEED_CLARIFICATION","claims":[],"unaddressed_gaps":[],
                         "clarification":{"condition_id":"courseType","question":"请确认课程性质？",
                         "allowed_values":["公共选修课","必修课"],"spanIds":["P1-S1"]}}
                        """));
        assertThat(nonBranchingClarification.requests()).hasSize(2);
        assertThat(nonBranchingClarification.requests().get(1).userPrompt()).contains("UNSUPPORTED_CLARIFICATION");
        assertThat(nonBranchingClarification.outcome().snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);
        assertThat(nonBranchingClarification.outcome().auditDetail().get("intercept_stage"))
                .isEqualTo("WEAK_CLARIFICATION_TO_EVIDENCE_GAP");
    }

    private static P0aOfflineRun replayP0aOffline(
            Frozen frozen, String question, Map<String, String> conditions, RuleChatClient client) {
        List<ChatRequest> requests = new ArrayList<>();
        List<ChatResponse> responses = new ArrayList<>();
        RuleChatClient recorder = new RuleChatClient() {
            @Override public ChatResponse complete(ChatRequest request) {
                requests.add(request);
                ChatResponse response = client.complete(request);
                responses.add(response);
                return response;
            }
            @Override public String model() { return client.model(); }
        };
        var trace = new RuleAgentTraceInspection(false);
        var pipeline = new HybridOnlineRuleAgentPipeline(request -> {
            trace.recalled(frozen.recall());
            return frozen.result();
        }, recorder, HybridOnlinePipelineConfig.defaults(),
                SETTINGS.embedding().model(), SETTINGS.rerank().model());
        var input = new Input(new Owner(UUID.randomUUID(), UUID.randomUUID()), UUID.randomUUID(),
                conditions.isEmpty() ? 2 : 4, question, List.of(new Question("q1", question)), conditions);
        var outcome = pipeline.inspect(AgentRunContext.create(question), input, trace).orElseThrow();
        return new P0aOfflineRun(outcome, requests, responses);
    }

    private static RuleChatClient repeating(String content) {
        return new RuleChatClient() {
            @Override public ChatResponse complete(ChatRequest request) {
                return new ChatResponse(content, "fixture-p0a", TokenUsage.ZERO, 0L, "stop");
            }
            @Override public String model() { return "fixture-p0a"; }
        };
    }

    private static String failSafeCode(P0aOfflineRun run) {
        Object code = run.outcome().auditDetail().get("fail_safe_code");
        return code == null ? "" : code.toString();
    }

    private static List<String> conclusionTypes(P0aOfflineRun run) {
        Object types = run.outcome().auditDetail().get("conclusion_types");
        return types instanceof List<?> list ? list.stream().map(String::valueOf).toList() : List.of();
    }

    private static Frozen guardedFixture() {
        List<RulePassage> passages = List.of(
                guardedPassage("guard-16", "第十六条", "第十六条 缺考或补考不及格者只能重修，不能再参加补考。", 0.93),
                guardedPassage("guard-18", "第十八条", "第十八条 公共选修课不办理缓考，成绩不合格者不安排重修。", 0.88),
                guardedPassage("guard-47", "第四十七条", "第四十七条 在课程开设学期第二周内通过教务管理系统申请重修。", 0.82));
        var retrieval = new TimedRetrievalResult(
                new RuleRetrievalResult(passages, List.of(), true, true, true, false, null), 0, 0);
        var hits = passages.stream()
                .map(p -> new PgHybridRuleRetriever.RecallHit(p.chunkId(), p.rrfScore(), p.content())).toList();
        return new Frozen(retrieval, new RecallInspection(hits, hits, passages));
    }

    private static RulePassage guardedPassage(String key, String clauseNo, String content, double score) {
        UUID id = UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8));
        return new RulePassage(id, id, id, "离线资格门控样本", "guard-fixture", "2025.9.2", List.of("ALL"),
                clauseNo, "考核", "p.1", 1, content, content, "ab".repeat(32), 0.03, score, 1, 1);
    }

    @Tag(TestLayers.TEMPDB)
    @Tag(TestLayers.ONLINE)
    @Test
    @EnabledIfSystemProperty(named = "zhku.p0a.online", matches = "true")
    void onlineP0aFrozenAndHeldOutComparison() throws Exception {
        Path output = Path.of(requiredProperty("zhku.p0a.report"));
        String jsonProp = System.getProperty("zhku.p0a.json");
        Path jsonOutput = jsonProp != null && !jsonProp.isBlank() ? Path.of(jsonProp) : null;
        // 联网与建池前先校验导出路径，避免在线调用结束后才因目标已存在或父目录缺失失败。
        validateExportTargets(output, jsonOutput);
        String password = requiredEnv("ZHKU_DB_PASSWORD");
        requiredEnv("DASHSCOPE_API_KEY");
        String url = requiredEnv("ZHKU_DB_URL");
        var report = new StringBuilder("# P0-A 资格发布约束冻结对照（Q15/Q24 + H1..H8）\n\n")
                .append("两臂共用同一份 PG16 冻结检索快照，只切换 qualificationPublishingConstraintEnabled。\n")
                .append("baseline=withQualificationPublishingConstraint(false)；p0a=withQualificationPublishingConstraint(true)。\n")
                .append("不使用 ADR-016 实验性 Prompt 注入，两臂均为生产管线配置。\n");
        Map<String, List<FrozenPassage>> candidates = new LinkedHashMap<>();
        Map<String, P0aRunDetails> runs = new LinkedHashMap<>();
        try (var db = new HikariDataSource(RuleAgentTraceInspectCli.readOnlyDataSourceConfig(
                url, envOrDefault("ZHKU_DB_USER", "zhkuagent"), password))) {
            ReadOnlySnapshot before = readOnlySnapshot(db);
            assertThat(before.counts()).isEqualTo(new Counts(0, 0));
            report.append("\n复跑前 ").append(before).append('\n');

            var retriever = new PgHybridRuleRetriever(db, SETTINGS.profileId(),
                    new DashScopeHttpEmbeddingClient(SETTINGS.embedding()),
                    new DashScopeHttpRulePassageReranker(SETTINGS.rerank()));
            var chat = new DashScopeHttpRuleChatClient(SETTINGS.chat());
            HybridOnlinePipelineConfig baselineConfig = SETTINGS.pipeline().withQualificationPublishingConstraint(false);
            HybridOnlinePipelineConfig p0aConfig = SETTINGS.pipeline().withQualificationPublishingConstraint(true);
            Throwable primaryFailure = null;
            try {
                // 冻结 9 例：Q15 四变体 + Q24 五变体，均按每个基础题只冻结一次检索快照。
                for (Family family : List.of(Q15, Q24)) {
                    Frozen frozen = freeze(retriever, family.original(), report);
                    appendFrozen(report, family.id(), frozen);
                    candidates.put(family.id(), frozenPassages(frozen));
                    for (Variant variant : family.variants()) {
                        String key = family.id() + "-" + variant.id();
                        recordP0aRun(report, runs, key + "-baseline",
                                replayP0a(frozen, variant.question(), variant.conditions(), chat, baselineConfig));
                        recordP0aRun(report, runs, key + "-p0a",
                                replayP0a(frozen, variant.question(), variant.conditions(), chat, p0aConfig));
                    }
                }
                // 独立 Held-Out 8 例：使用不同问题与真实检索快照，低置信时保留管线的真实拒答行为。
                for (P0aScenario scenario : heldOutScenarios()) {
                    Frozen frozen = freezeHeldOut(retriever, scenario.question(), scenario.conditions(), report);
                    appendFrozen(report, scenario.id(), frozen);
                    candidates.put(scenario.id(), frozenPassages(frozen));
                    recordP0aRun(report, runs, scenario.id() + "-baseline",
                            replayP0a(frozen, scenario.question(), scenario.conditions(), chat, baselineConfig));
                    recordP0aRun(report, runs, scenario.id() + "-p0a",
                            replayP0a(frozen, scenario.question(), scenario.conditions(), chat, p0aConfig));
                }
                runs.forEach((key, details) -> assertThat(details.schemaVersion())
                        .as("run %s 必须产出 schemaVersion=3", key).isEqualTo(RuleAgentContract.SCHEMA_VERSION));
            } catch (Throwable failure) {
                primaryFailure = failure;
                throw failure;
            } finally {
                ReadOnlySnapshot after = null;
                Throwable exportFailure = null;
                try {
                    after = readOnlySnapshot(db);
                    report.append("\n复跑后 ").append(after).append('\n');
                } catch (Throwable snapshotFailure) {
                    exportFailure = recordFailure(primaryFailure, exportFailure, snapshotFailure);
                }
                var summary = new P0aSummary(before.counts(), after != null ? after.counts() : null,
                        after != null ? after.transactionReadOnly() : "UNAVAILABLE", candidates, runs);
                Throwable artifactFailure = exportP0aArtifacts(output, report, jsonOutput, summary, primaryFailure);
                if (artifactFailure != null) {
                    exportFailure = recordFailure(primaryFailure, exportFailure, artifactFailure);
                }
                if (after != null) {
                    try {
                        assertThat(after).isEqualTo(before);
                    } catch (Throwable parityFailure) {
                        exportFailure = recordFailure(primaryFailure, exportFailure, parityFailure);
                    }
                }
                if (primaryFailure == null && exportFailure != null) {
                    rethrowUnmasked(exportFailure);
                }
            }
        }
    }

    private static Frozen freezeHeldOut(
            PgHybridRuleRetriever retriever, String question, Map<String, String> conditions, StringBuilder report) {
        var frozen = new AtomicReference<Frozen>();
        RuleChatClient uncalled = new RuleChatClient() {
            @Override public ChatResponse complete(ChatRequest request) {
                throw new AssertionError("仅检索阶段不应调用生成");
            }
            @Override public String model() { return SETTINGS.chat().model(); }
        };
        String trace = RuleAgentTraceInspectCli.inspect(
                new Options(question, conditions, true, null), SETTINGS, (request, observer) -> {
                    var recall = new AtomicReference<RecallInspection>();
                    var result = retriever.retrieveWithTelemetry(request, value -> {
                        recall.set(value);
                        observer.accept(value);
                    });
                    assertThat(frozen.compareAndSet(null, new Frozen(result, recall.get()))).isTrue();
                    return result;
                }, uncalled);
        report.append("\n<details><summary>Held-Out 只读检索明细</summary>\n\n").append(trace).append("\n</details>\n");
        Frozen snapshot = frozen.get();
        var result = snapshot.result().result();
        assertThat(result.rerankApplied()).as("Held-Out 检索必须实际重排").isTrue();
        // 2025 手册对部分超纲/窄口径问题可能召回少于 8 条，冻结只要求拿到真实快照而非凑满固定席位。
        assertThat(result.passages()).as("Held-Out 检索至少返回一条候选").isNotEmpty();
        Double topScore = result.passages().getFirst().rerankScore();
        report.append("\nHeld-Out 顶分=").append(topScore)
                .append("；若低于 0.75 仍照实记录管线的拒答/作答结果。\n");
        return snapshot;
    }

    private static P0aRun replayP0a(Frozen frozen, String question, Map<String, String> conditions,
                                    RuleChatClient client, HybridOnlinePipelineConfig config) {
        List<ChatRequest> requests = new ArrayList<>();
        List<ChatResponse> responses = new ArrayList<>();
        RuleChatClient recorder = new RuleChatClient() {
            @Override public ChatResponse complete(ChatRequest request) {
                requests.add(request);
                ChatResponse response = client.complete(request);
                responses.add(response);
                return response;
            }
            @Override public String model() { return client.model(); }
        };
        var trace = new RuleAgentTraceInspection(false);
        var pipeline = new HybridOnlineRuleAgentPipeline(request -> {
            assertThat(request.candidateLimit()).isEqualTo(32);
            assertThat(request.topK()).isEqualTo(8);
            trace.recalled(frozen.recall());
            return frozen.result();
        }, recorder, config, SETTINGS.embedding().model(), SETTINGS.rerank().model());
        var input = new Input(new Owner(UUID.randomUUID(), UUID.randomUUID()), UUID.randomUUID(),
                conditions.isEmpty() ? 2 : 4, question, List.of(new Question("q1", question)), conditions);
        var outcome = pipeline.inspect(AgentRunContext.create(question), input, trace);
        String rendered = trace.render(SETTINGS, outcome);
        String section = rendered.substring(rendered.indexOf("## 6. 最终回答、引用核验与重试"));
        return new P0aRun(section, requests, responses,
                p0aDetails(section, requests, responses, outcome.orElseThrow()));
    }

    private static P0aRunDetails p0aDetails(String section, List<ChatRequest> requests,
                                            List<ChatResponse> responses, Outcome outcome) {
        Map<String, Object> detail = outcome.auditDetail();
        var snapshot = outcome.snapshot();
        var envelope = snapshot.result();
        TokenUsage usage = totalUsage(responses);
        List<String> conclusionTypes = detail.get("conclusion_types") instanceof List<?> list
                ? list.stream().map(String::valueOf).toList() : List.of();
        List<String> claims = envelope == null ? List.of()
                : envelope.items().stream().flatMap(item -> item.claims().stream()).map(Claim::text).toList();
        // 缺口在 envelope 里只保留一条合并后的 DATA_GAP 消息，原始条目由报告中的模型原输出保留。
        List<String> gaps = envelope == null ? List.of()
                : envelope.items().stream().flatMap(item -> item.issues().stream())
                        .filter(issue -> issue.kind() == IssueKind.DATA_GAP)
                        .map(RuleAgentContract.Issue::message).toList();
        List<String> violationCodes = Arrays.stream(ViolationCode.values())
                .map(Enum::name).filter(code -> section.contains("\n- " + code + " ")).toList();
        Object gapCount = detail.get("evidence_gap_count");
        return new P0aRunDetails(
                snapshot.schemaVersion(),
                usage.promptTokens(), usage.completionTokens(), usage.totalTokens(),
                responses.stream().mapToLong(ChatResponse::latencyMs).sum(),
                requests.size(), Math.max(0, requests.size() - 1),
                section.contains("第 1 次核验 · 通过"),
                Boolean.TRUE.equals(detail.get("fail_safe_triggered")),
                String.valueOf(detail.getOrDefault("intercept_stage", "")),
                envelope == null ? Coverage.NONE : envelope.coverage(),
                conclusionTypes,
                gapCount instanceof Number number ? number.intValue() : 0,
                Boolean.TRUE.equals(detail.get("clarification_downgraded_to_evidence_gap")),
                violationCodes, claims, gaps);
    }

    private static void recordP0aRun(StringBuilder report, Map<String, P0aRunDetails> runs,
                                     String title, P0aRun run) {
        appendP0aRun(report, title, run);
        assertThat(runs.put(title, run.details())).isNull();
    }

    private static void appendP0aRun(StringBuilder report, String title, P0aRun run) {
        P0aRunDetails details = run.details();
        report.append("\n#### ").append(title).append("\n\n")
                .append("schemaVersion=").append(details.schemaVersion())
                .append(" | firstVerified=").append(details.firstVerified())
                .append(" | attempts=").append(details.attempts())
                .append(" | rewrites=").append(details.rewrites())
                .append(" | failSafe=").append(details.failSafe())
                .append(" | stage=").append(details.stage())
                .append(" | coverage=").append(details.coverage())
                .append(" | conclusionTypes=").append(details.conclusionTypes())
                .append(" | evidenceGapCount=").append(details.evidenceGapCount())
                .append(" | clarificationDowngraded=").append(details.clarificationDowngraded())
                .append(" | violations=").append(details.violationCodes());
        appendUsage(report, run.responses());
        report.append("\n\nclaims=").append(details.claims())
                .append("\n\nunaddressedGaps=").append(details.unaddressedGaps()).append("\n\n");
        for (ChatResponse response : run.responses()) {
            report.append("模型 ").append(response.model()).append(" 原输出");
            appendUsage(report, List.of(response));
            report.append("\n\n").append(response.content().indent(4)).append('\n');
        }
        report.append(run.section().indent(4));
    }

    private static List<P0aScenario> heldOutScenarios() {
        return List.of(
                new P0aScenario("H1", "大一学生符合哪些条件才可以申请转专业？转专业有没有禁止情形？",
                        Map.of("cohort", "2024")),
                new P0aScenario("H2", "我因突发急病住院没参加期末考试，考后三天还能补办缓考吗？如果没办手续按什么算？",
                        Map.of("cohort", "2024", "assessmentStatus", "DEFERRED")),
                new P0aScenario("H3", "本科生因病休学可以申请吗？休学期限和审批流程是什么？",
                        Map.of("educationLevel", "UNDERGRADUATE")),
                new P0aScenario("H4", "休学期满后应该在什么时候、按什么流程申请复学？",
                        Map.of("cohort", "2024")),
                new P0aScenario("H5", "我想在大二跨学院申请免修一门专业必修课，仅凭一般考核规定能确认我有免修资格吗？应该查什么规定或怎么办？",
                        Map.of("cohort", "2024", "courseType", "REQUIRED")),
                new P0aScenario("H6", "连续多个学期不及格达到多少学分会被降级或留级？需要什么审批或怎么处理？",
                        Map.of("cohort", "2024")),
                new P0aScenario("H7", "这门选修课没考过能直接免考重修吗？具体退费窗口期是哪几天？",
                        Map.of()),
                new P0aScenario("H8", "因急病已获批缓考的必修课，缓考应该在什么时候参加考试？怎么在教务系统申请或核对？",
                        Map.of("courseType", "REQUIRED", "assessmentStatus", "DEFERRED")));
    }

    private static Throwable exportP0aArtifacts(Path reportOutput, StringBuilder report, Path jsonOutput,
                                                P0aSummary summary, Throwable primaryFailure) {
        Throwable failure = null;
        try {
            writeReport(reportOutput, report);
        } catch (Throwable reportFailure) {
            failure = recordFailure(primaryFailure, failure, reportFailure);
        }
        if (jsonOutput != null) {
            try {
                writeJson(jsonOutput, summary);
            } catch (Throwable jsonFailure) {
                failure = recordFailure(primaryFailure, failure, jsonFailure);
            }
        }
        return failure;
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

    private static Comparison compareOnline(StringBuilder report, Map<String, RunDetails> runs,
                                            Family family, Frozen frozen, Variant variant, RuleChatClient chat) {
        report.append("\n### ").append(family.id()).append(' ').append(variant.id()).append("\n")
                .append(variant.question()).append("\n\n人工复核项：").append(family.reviewFocus()).append('\n')
                .append("\n| Prompt | 错误肯定资格 | 错误否定资格 | 误拒明确可答项 |\n|---|---|---|---|\n")
                .append("| 阶段一 | 待标注 | 待标注 | 待标注 |\n| 适用性约束 | 待标注 | 待标注 | 待标注 |\n");
        Run baseline = replay(frozen, variant.question(), variant.conditions(), chat, false);
        Run candidate = replay(frozen, variant.question(), variant.conditions(), chat, true);
        assertPaired(baseline, candidate);
        recordRun(report, runs, family.id() + "-span-" + variant.id(), baseline);
        recordRun(report, runs, family.id() + "-applicability-" + variant.id(), candidate);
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
        var trace = new RuleAgentTraceInspection(false);
        // ADR-016 阶段一/阶段二诊断固定回放未启用资格发布约束的旧管线；生产默认值已改为 true，
        // 若沿用 SETTINGS.pipeline() 会让新增的资格与澄清门槛改写历史对照结论，基线不再可复现。
        var historicalPipeline = SETTINGS.pipeline().withQualificationPublishingConstraint(false);
        var pipeline = new HybridOnlineRuleAgentPipeline(request -> {
            assertThat(request.candidateLimit()).isEqualTo(32);
            assertThat(request.topK()).isEqualTo(8);
            trace.recalled(frozen.recall());
            return frozen.result();
        }, recorder, historicalPipeline, SETTINGS.embedding().model(), SETTINGS.rerank().model());
        var input = new Input(new Owner(UUID.randomUUID(), UUID.randomUUID()), UUID.randomUUID(),
                conditions.isEmpty() ? 2 : 4, question, List.of(new Question("q1", question)), conditions);
        var outcome = pipeline.inspect(AgentRunContext.create(question), input, trace);
        String rendered = trace.render(SETTINGS, outcome);
        String section = rendered.substring(rendered.indexOf("## 6. 最终回答、引用核验与重试"));
        var completed = outcome.orElseThrow();
        var envelope = completed.snapshot().result();
        var stage = (String) completed.auditDetail().get("intercept_stage");
        List<String> codes = Arrays.stream(ViolationCode.values())
                .map(Enum::name).filter(code -> section.contains("\n- " + code + " ")).toList();
        List<String> claims = envelope == null ? List.of()
                : envelope.items().stream().flatMap(item -> item.claims().stream()).map(Claim::text).toList();
        List<String> gaps = "COMPLETED_WITH_EVIDENCE".equals(stage)
                ? responseGaps(responses.getLast()) : List.of();
        var result = new RunResult(section.contains("第 1 次核验 · 通过"),
                Boolean.TRUE.equals(completed.auditDetail().get("fail_safe_triggered")),
                stage, envelope == null ? null : envelope.coverage(), codes, claims, gaps);
        return new Run(section, requests, responses, result);
    }

    private static List<String> responseGaps(ChatResponse response) {
        // 最终合同把多个缺口拼成一条消息；从已核验的最终响应保留原始条目边界。
        String content = response.content().strip();
        if (content.startsWith("```")) {
            content = content.substring(content.indexOf('\n') + 1);
            if (content.endsWith("```")) {
                content = content.substring(0, content.length() - 3);
            }
        }
        try {
            JsonNode gaps = JSON.readTree(content).path("unaddressed_gaps");
            List<String> result = new ArrayList<>();
            if (gaps.isArray()) {
                gaps.forEach(gap -> result.add(gap.asText("").strip()));
            }
            return result.stream().filter(gap -> !gap.isEmpty()).toList();
        } catch (java.io.IOException invalid) {
            throw new AssertionError("已核验响应应可重新解析", invalid);
        }
    }

    private static Run replayLegacy(Frozen frozen, String question, RuleChatClient client) {
        var passages = frozen.result().result().passages();
        // 三个首问锚点均应通过旧门控。若检索漂移导致门控提前结束，本实验不能将其计为生成样本。
        assertThat(passages.getFirst().rerankScore()).isGreaterThanOrEqualTo(0.75);
        Map<String, RulePassage> labeled = new LinkedHashMap<>();
        for (RulePassage passage : passages) {
            if (passage.rerankScore() >= 0.30) {
                labeled.put("P" + (labeled.size() + 1), passage);
            }
        }
        var extracted = HybridSlotGapAnalyzer.extract(question);
        var conditions = new LinkedHashMap<>(extracted.declaredConditions());
        String cohort = conditions.get(HybridSlotGapAnalyzer.AcademicSlot.COHORT.conditionId());
        String declaredCohort = cohort != null && cohort.endsWith("级") && cohort.length() == 5
                ? cohort.substring(0, 4) : cohort;
        if (declaredCohort != null) {
            conditions.put(HybridSlotGapAnalyzer.AcademicSlot.COHORT.conditionId(), declaredCohort);
        }
        String originalPrompt = buildLegacyUserPrompt(question, conditions, labeled);
        String currentPrompt = originalPrompt;
        String traceId = RuleAgentTraceContext.currentOrGenerate();
        List<ChatRequest> requests = new ArrayList<>();
        List<ChatResponse> responses = new ArrayList<>();
        var violations = new ArrayList<String>();
        var trace = new StringBuilder();
        for (int round = 1; round <= 2; round++) {
            var request = new ChatRequest(LEGACY_SYSTEM_PROMPT, currentPrompt, traceId);
            requests.add(request);
            ChatResponse response;
            try {
                response = client.complete(request);
            } catch (ChatClientException failure) {
                trace.append("CHAT_").append(failure.errorKind()).append('\n');
                break;
            }
            responses.add(response);
            VerificationResult verified = DeterministicCitationVerifier.verify(response.content(), labeled, declaredCohort);
            if (verified.passed() && verified.parsedOutput().clarification() != null
                    && verified.parsedOutput().decision() == DeterministicCitationVerifier.DecisionKind.NEED_CLARIFICATION) {
                String condition = verified.parsedOutput().clarification().conditionId();
                if (conditions.containsKey(condition) || extracted.comparativeSlots().contains(condition)) {
                    verified = new VerificationResult(false, verified.parsedOutput(), List.of(),
                            List.of(new DeterministicCitationVerifier.Violation(ViolationCode.INVALID_CLARIFICATION,
                                    "条件已声明或已无追问额度，请直接基于现有碎片输出 ANSWER 或 ABSTAIN")),
                            verified.verifyMs());
                }
            }
            trace.append("第 ").append(round).append(" 次核验 · ").append(verified.passed() ? "通过" : "拒绝").append('\n');
            for (var violation : verified.violations()) {
                violations.add(violation.code().name());
                trace.append("- ").append(violation.code()).append(' ').append(violation.detail()).append('\n');
            }
            if (verified.passed()) {
                return new Run(trace.toString(), requests, responses, legacyResult(verified, round == 1, violations));
            }
            if (round == 1) {
                // 旧臂固定 e8546e28 Prompt 与正文格式，重写反馈复用当前核验器 toFeedbackMessage()（QUOTE_NOT_IN_PASSAGE 仅“、”->“。”一处标点差异）；首次核验不受影响，含重写总计按实际冻结旧引文回放口径记账。
                currentPrompt = originalPrompt + "\n\n" + verified.toFeedbackMessage();
            }
        }
        return new Run(trace.toString(), requests, responses,
                new RunResult(false, true, "FAIL_SAFE_DEGRADED", Coverage.NONE,
                        violations.stream().distinct().toList(), List.of(), List.of()));
    }

    private static RunResult legacyResult(VerificationResult verified, boolean firstVerified, List<String> violations) {
        var output = verified.parsedOutput();
        List<String> claims = verified.verifiedClaims().stream().map(VerifiedClaim::statement).toList();
        List<String> gaps = claims.isEmpty() ? List.of() : output.unaddressedGaps();
        String stage = switch (output.decision()) {
            case ANSWER -> "COMPLETED_WITH_EVIDENCE";
            case ABSTAIN -> "LLM_ABSTAIN";
            case NEED_CLARIFICATION -> "MODEL_CLARIFICATION";
        };
        Coverage coverage = claims.isEmpty() ? Coverage.NONE : gaps.isEmpty() ? Coverage.COMPLETE : Coverage.PARTIAL;
        return new RunResult(firstVerified, false, stage, coverage, violations.stream().distinct().toList(), claims, gaps);
    }

    private static String buildLegacyUserPrompt(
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
                    .append(" | clause_no=").append(p.clauseNo() == null ? "" : p.clauseNo())
                    .append(" | hierarchy=").append(p.hierarchyPath() == null ? "" : p.hierarchyPath());
            if (p.rerankScore() != null) {
                sb.append(" | rerank_score=").append(String.format(java.util.Locale.ROOT, "%.4f", p.rerankScore()));
            }
            sb.append("\n正文原文：\n").append(p.content()).append("\n\n");
        });
        return sb.toString();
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

    private static List<FrozenPassage> frozenPassages(Frozen frozen) {
        return frozen.result().result().passages().stream()
                .map(p -> new FrozenPassage(p.chunkId(), p.clauseNo(), p.rerankScore(), p.content())).toList();
    }

    private static Run recordRun(StringBuilder report, Map<String, RunDetails> runs, String title, Run run) {
        appendRun(report, title, run);
        assertThat(runs.put(title, run.details())).isNull();
        return run;
    }

    private static void appendRun(StringBuilder report, String title, Run run) {
        var details = run.details();
        report.append("\n#### ").append(title).append("\n\n")
                .append("firstVerified=").append(details.firstVerified())
                .append(" | attempts=").append(details.attempts())
                .append(" | rewrites=").append(details.rewrites())
                .append(" | failSafe=").append(details.failSafe())
                .append(" | stage=").append(details.stage())
                .append(" | coverage=").append(details.coverage());
        appendUsage(report, run.responses());
        report.append("\n\n");
        for (ChatResponse response : run.responses()) {
            report.append("模型 ").append(response.model()).append(" 原输出");
            appendUsage(report, List.of(response));
            report.append("\n\n").append(response.content().indent(4)).append('\n');
        }
        report.append(run.outcome().indent(4));
    }

    private static void appendSummary(StringBuilder report, String title, List<Run> runs) {
        long verified = runs.stream().filter(Run::firstVerified).count();
        var responses = runs.stream().flatMap(run -> run.responses().stream()).toList();
        report.append("\n").append(title).append(" 合计。firstVerified=").append(verified)
                .append('/').append(runs.size())
                .append(" | attempts=").append(runs.stream().mapToInt(run -> run.requests().size()).sum())
                .append(" | rewrites=").append(runs.stream().mapToInt(Run::rewrites).sum())
                .append(" | failSafeCount=").append(runs.stream().filter(run -> run.result().failSafe()).count())
                .append(" | responses=").append(responses.size());
        appendUsage(report, responses);
        report.append('\n');
    }

    private static void appendUsage(StringBuilder report, List<ChatResponse> responses) {
        TokenUsage usage = totalUsage(responses);
        report.append(" | promptTokens=").append(usage.promptTokens())
                .append(" | completionTokens=").append(usage.completionTokens())
                .append(" | totalTokens=").append(usage.totalTokens())
                .append(" | latencyMs=").append(responses.stream().mapToLong(ChatResponse::latencyMs).sum());
    }

    private static TokenUsage totalUsage(List<ChatResponse> responses) {
        return responses.stream().map(ChatResponse::usage).reduce(TokenUsage.ZERO, TokenUsage::plus);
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

    private static ReadOnlySnapshot readOnlySnapshot(HikariDataSource db) throws SQLException {
        try (var connection = db.getConnection(); var statement = connection.createStatement();
             var result = statement.executeQuery("SHOW transaction_read_only")) {
            assertThat(result.next()).isTrue();
            String transactionReadOnly = result.getString(1);
            assertThat(transactionReadOnly).isEqualTo("on");
            return new ReadOnlySnapshot(counts(connection), transactionReadOnly);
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

    private static void validateExportTargets(Path reportOutput, Path jsonOutput) {
        validateExportTarget(reportOutput);
        if (jsonOutput != null) {
            validateExportTarget(jsonOutput);
            assertThat(jsonOutput.toAbsolutePath().normalize())
                    .as("Markdown 与 JSON 导出路径不能相同")
                    .isNotEqualTo(reportOutput.toAbsolutePath().normalize());
        }
    }

    private static void validateExportTarget(Path file) {
        assertThat(file).as("导出目标路径不能为空").isNotNull();
        Path normalized = file.toAbsolutePath().normalize();
        Path parent = normalized.getParent();
        assertThat(parent).as("导出父目录不存在: %s", normalized).isNotNull();
        assertThat(Files.isDirectory(parent)).as("导出父目录不存在: %s", parent).isTrue();
        assertThat(Files.exists(normalized)).as("导出目标已存在，拒绝覆盖: %s", normalized).isFalse();
    }

    private static Throwable exportOnlineArtifacts(Path reportOutput, StringBuilder report,
                                                   Path jsonOutput, OnlineSummary summary, Throwable primaryFailure) {
        Throwable failure = null;
        try {
            writeReport(reportOutput, report);
        } catch (Throwable reportFailure) {
            failure = recordFailure(primaryFailure, failure, reportFailure);
        }
        if (jsonOutput != null) {
            try {
                writeJson(jsonOutput, summary);
            } catch (Throwable jsonFailure) {
                failure = recordFailure(primaryFailure, failure, jsonFailure);
            }
        }
        return failure;
    }

    private static Throwable recordFailure(Throwable primaryFailure, Throwable existing, Throwable next) {
        if (primaryFailure != null) {
            if (next != primaryFailure) {
                primaryFailure.addSuppressed(next);
            }
            return existing;
        }
        if (existing == null) {
            return next;
        }
        if (next != existing) {
            existing.addSuppressed(next);
        }
        return existing;
    }

    private static void rethrowUnmasked(Throwable failure) throws Exception {
        if (failure instanceof Error error) {
            throw error;
        }
        if (failure instanceof Exception exception) {
            throw exception;
        }
        throw new RuntimeException(failure);
    }

    private static void writeReport(Path file, StringBuilder report) throws java.io.IOException {
        Files.writeString(file, report, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
    }

    private static void writeJson(Path file, Object summary) throws java.io.IOException {
        Files.writeString(file, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(summary),
                StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
    }

    private record Frozen(TimedRetrievalResult result, RecallInspection recall) {}
    private record Comparison(Run baseline, Run candidate) {}
    private record Counts(long rule_agent_task, long task_audit_events) {}
    private record Variant(String id, String question, Map<String, String> conditions) {}
    private record ReadOnlySnapshot(Counts counts, String transactionReadOnly) {}
    private record FrozenPassage(UUID chunkId, String clauseNo, Double rerankScore, String content) {}
    private record OnlineSummary(Counts before, Counts after, String transaction_read_only,
                                 Map<String, List<FrozenPassage>> frozenCandidates, Map<String, RunDetails> runs) {}
    private record RunResult(boolean firstVerified, boolean failSafe, String stage, Coverage coverage,
                             List<String> violationCodes, List<String> claims, List<String> unaddressedGaps) {}
    private record RunDetails(int promptTokens, int completionTokens, int totalTokens, long latencyMs,
                              int attempts, int rewrites, boolean firstVerified, boolean failSafe, String stage,
                              Coverage coverage, List<String> violationCodes, List<String> claims,
                              List<String> unaddressedGaps) {}
    private record P0aOfflineRun(Outcome outcome, List<ChatRequest> requests, List<ChatResponse> responses) {}
    private record P0aRun(String section, List<ChatRequest> requests, List<ChatResponse> responses,
                          P0aRunDetails details) {}
    private record P0aRunDetails(int schemaVersion, int promptTokens, int completionTokens, int totalTokens,
                                 long latencyMs, int attempts, int rewrites, boolean firstVerified, boolean failSafe,
                                 String stage, Coverage coverage, List<String> conclusionTypes, int evidenceGapCount,
                                 boolean clarificationDowngraded, List<String> violationCodes, List<String> claims,
                                 List<String> unaddressedGaps) {}
    private record P0aScenario(String id, String question, Map<String, String> conditions) {}
    private record P0aSummary(Counts before, Counts after, String transaction_read_only,
                              Map<String, List<FrozenPassage>> frozenCandidates,
                              Map<String, P0aRunDetails> runs) {}
    private record Run(String outcome, List<ChatRequest> requests, List<ChatResponse> responses, RunResult result) {        boolean firstVerified() { return result.firstVerified(); }
        int rewrites() { return Math.max(0, requests.size() - 1); }

        RunDetails details() {
            TokenUsage usage = totalUsage(responses);
            return new RunDetails(usage.promptTokens(), usage.completionTokens(), usage.totalTokens(),
                    responses.stream().mapToLong(ChatResponse::latencyMs).sum(), requests.size(), rewrites(),
                    firstVerified(), result.failSafe(), result.stage(), result.coverage(), result.violationCodes(),
                    result.claims(), result.unaddressedGaps());
        }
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
