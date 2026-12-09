package com.zhku.knowledge.ruleagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhku.agent.agent.runtime.AgentRunContext;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.TimedRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalPort;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.ruleagent.DeterministicCitationVerifier.ViolationCode;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Coverage;
import com.zhku.knowledge.ruleagent.RuleAgentContract.CreateTask;
import com.zhku.knowledge.ruleagent.RuleAgentContract.IssueKind;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Message;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Owner;
import com.zhku.knowledge.ruleagent.RuleAgentContract.ReasonCode;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskSnapshot;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskStatus;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.ReliabilityConfig;
import com.zhku.knowledge.ruleagent.RuleChatClient.ChatRequest;
import com.zhku.knowledge.ruleagent.RuleChatClient.ChatResponse;
import com.zhku.knowledge.ruleagent.RuleChatClient.TokenUsage;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证 Pilot-S1 拒答、缺口与反问输出全模板收口契约：模型自由文本仅入内部审计日志，严禁透传至学生侧快照。
 */
@Timeout(30)
class RuleAgentTemplateLockoutTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UUID SRC = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1");

    @Test
    void llmAbstainAndEvidenceGapsUseFixedServerTemplatesWithoutModelTextLeakage() throws Exception {
        RulePassage proc = passage(
                "student_handbook_academic", "2025.9.2", List.of("ALL"), "第四十七条",
                "第四十七条 在课程开设学期第二周内通过教务管理系统申请重修。");
        RuleRetrievalPort retriever = req -> new TimedRetrievalResult(
                new RuleRetrievalResult(List.of(proc), List.of(), true, true, true, false, null), 4L, 8L);

        AtomicReference<String> nextPayload = new AtomicReference<>();
        RuleChatClient chat = fixedClient(nextPayload);
        var factory = new HybridOnlineRuleAgentFactory(
                retriever, chat, HybridOnlinePipelineConfig.defaults(),
                "qwen3.7-text-embedding-flash", "qwen3.7-text-rerank");

        Queue<Runnable> queue = new ConcurrentLinkedQueue<>();
        InMemoryRuleAgentTaskStateRepository repo = new InMemoryRuleAgentTaskStateRepository();
        Clock clock = Clock.fixed(Instant.parse("2026-12-09T06:00:00Z"), ZoneOffset.UTC);
        Owner owner = new Owner(UUID.randomUUID(), UUID.randomUUID());

        try (var store = new RuleAgentTaskStore(
                queue::add, factory, clock, RuleAgentTaskStore.DEFAULT_LIMITS, repo, ReliabilityConfig.defaults())) {

            // 1. LLM_ABSTAIN：abstain_reason 与 unaddressed_gaps 金丝雀字符串只能出现在内部审计，学生侧仅见固定拒答模板。
            nextPayload.set("""
                    {
                      "decision":"ABSTAIN",
                      "claims":[],
                      "unaddressed_gaps":["CANARY_RAW_ABSTAIN_GAP_991B"],
                      "abstain_reason":"CANARY_RAW_ABSTAIN_991A"
                    }
                    """);
            var abstainReceipt = store.create(owner, new CreateTask("校外租房如何备案？", UUID.randomUUID()));
            drain(queue);
            TaskSnapshot abstain = store.snapshot(owner, abstainReceipt.taskId());
            String abstainWire = JSON.writeValueAsString(abstain);
            assertThat(abstain.taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            assertThat(abstain.result().coverage()).isEqualTo(Coverage.NONE);
            assertThat(abstain.result().items().getFirst().issues()).singleElement().satisfies(issue -> {
                assertThat(issue.reasonCode()).isEqualTo(ReasonCode.UNSUPPORTED_DEMAND);
                assertThat(issue.message()).isEqualTo(HybridOnlineRuleAgentPipeline.TEMPLATE_LLM_ABSTAIN);
            });
            assertThat(abstainWire).doesNotContain("CANARY_RAW_ABSTAIN_991A", "CANARY_RAW_ABSTAIN_GAP_991B");
            JsonNode abstainAudit = JSON.readTree(store.auditEvents(abstainReceipt.taskId()).getLast().detailJson());
            assertThat(abstainAudit.path("model_raw_abstain_reason").asText()).isEqualTo("CANARY_RAW_ABSTAIN_991A");
            assertThat(abstainAudit.path("model_raw_unaddressed_gaps").toString()).contains("CANARY_RAW_ABSTAIN_GAP_991B");

            // 2. EVIDENCE_GAP_ABSTAIN：全缺口模型原文不透传，学生侧仅见固定缺口模板。
            nextPayload.set("""
                    {
                      "decision":"ANSWER",
                      "claims":[{
                        "conclusion_type":"EVIDENCE_GAP",
                        "applicability_condition":"",
                        "statement":"CANARY_RAW_GAP_992A",
                        "spanIds":[]
                      }],
                      "unaddressed_gaps":["CANARY_RAW_GAP_EXTRA_992B"]
                    }
                    """);
            var gapReceipt = store.create(owner, new CreateTask("重修报名网址是什么？", UUID.randomUUID()));
            drain(queue);
            TaskSnapshot gap = store.snapshot(owner, gapReceipt.taskId());
            String gapWire = JSON.writeValueAsString(gap);
            assertThat(gap.result().coverage()).isEqualTo(Coverage.NONE);
            assertThat(gap.result().items().getFirst().issues()).singleElement().satisfies(issue -> {
                assertThat(issue.reasonCode()).isEqualTo(ReasonCode.REVIEWED_FACT_COVERAGE_GAP);
                assertThat(issue.message()).isEqualTo(HybridOnlineRuleAgentPipeline.TEMPLATE_EVIDENCE_GAP_ABSTAIN);
            });
            assertThat(gapWire).doesNotContain("CANARY_RAW_GAP_992A", "CANARY_RAW_GAP_EXTRA_992B");
            JsonNode gapAudit = JSON.readTree(store.auditEvents(gapReceipt.taskId()).getLast().detailJson());
            assertThat(gapAudit.path("model_raw_evidence_gaps").toString())
                    .contains("CANARY_RAW_GAP_992A", "CANARY_RAW_GAP_EXTRA_992B");

            // 3. 部分覆盖 ANSWER：已核验 CLAIM 正常发布，未覆盖缺口 DATA_GAP 改用服务端固定模板。
            nextPayload.set("""
                    {
                      "decision":"ANSWER",
                      "claims":[
                        {
                          "conclusion_type":"PROCESS_GUIDE",
                          "applicability_condition":"",
                          "statement":"应在课程开设学期第二周内通过教务管理系统申请重修。",
                          "spanIds":["P1-S1"]
                        },
                        {
                          "conclusion_type":"EVIDENCE_GAP",
                          "applicability_condition":"",
                          "statement":"CANARY_PARTIAL_GAP_993A",
                          "spanIds":[]
                        }
                      ],
                      "unaddressed_gaps":["CANARY_UNADDRESSED_993B"]
                    }
                    """);
            var partialReceipt = store.create(owner, new CreateTask("重修怎么申请以及具体时间截止到几点？", UUID.randomUUID()));
            drain(queue);
            TaskSnapshot partial = store.snapshot(owner, partialReceipt.taskId());
            String partialWire = JSON.writeValueAsString(partial);
            assertThat(partial.taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            assertThat(partial.result().coverage()).isEqualTo(Coverage.PARTIAL);
            assertThat(partial.result().items().getFirst().claims()).singleElement()
                    .satisfies(c -> assertThat(c.text()).contains("教务管理系统申请重修"));
            assertThat(partial.result().items().getFirst().issues()).singleElement().satisfies(issue -> {
                assertThat(issue.kind()).isEqualTo(IssueKind.DATA_GAP);
                assertThat(issue.reasonCode()).isEqualTo(ReasonCode.REVIEWED_FACT_COVERAGE_GAP);
                assertThat(issue.message()).isEqualTo(HybridOnlineRuleAgentPipeline.TEMPLATE_PARTIAL_EVIDENCE_GAP);
            });
            assertThat(partialWire).doesNotContain("CANARY_PARTIAL_GAP_993A", "CANARY_UNADDRESSED_993B");
            JsonNode partialAudit = JSON.readTree(store.auditEvents(partialReceipt.taskId()).getLast().detailJson());
            assertThat(partialAudit.path("model_raw_evidence_gaps").toString())
                    .contains("CANARY_PARTIAL_GAP_993A", "CANARY_UNADDRESSED_993B");
        }
    }

    @Test
    void modelClarificationLocksAllFourConditionIdsAndDowngradesUnsupportedClarifications() throws Exception {
        RulePassage courseBranch = passage(
                "public_elective", "2025.9.2", List.of("ALL"), "第十八条",
                "第十八条 公共选修课成绩不合格者不安排重修。专业选修课成绩不合格者可申请重修。");
        RulePassage statusBranch = passage(
                "exam_rules", "2025.9.2", List.of("ALL"), "第十六条",
                "第十六条 违纪作弊者不得参加补考。补考不及格者只能重修，不能再参加补考。");
        RulePassage levelBranch = passage(
                "credit_rules", "2025.9.2", List.of("ALL"), "第七条",
                "第七条 专升本学生须修满100学分。全日制本科生须修满160学分。");
        RulePassage cohortBranch = passage(
                "cohort_rules", "2025.9.2", List.of("ALL"), "第三十条",
                "第三十条 2022级学生适用15学分上限。2024级学生适用20学分上限。");
        RulePassage retakes = passage(
                "retake_rules", "2025.9.2", List.of("ALL"), "第二十条",
                "第二十条 违纪学生应当接受教育并按规定重修。");

        AtomicReference<RulePassage> activePassage = new AtomicReference<>(courseBranch);
        RuleRetrievalPort retriever = req -> new TimedRetrievalResult(
                new RuleRetrievalResult(List.of(activePassage.get()), List.of(), true, true, true, false, null),
                3L, 6L);

        AtomicReference<String> nextPayload = new AtomicReference<>();
        RuleChatClient chat = fixedClient(nextPayload);
        var factory = new HybridOnlineRuleAgentFactory(
                retriever, chat, HybridOnlinePipelineConfig.defaults(),
                "qwen3.7-text-embedding-flash", "qwen3.7-text-rerank");

        Queue<Runnable> queue = new ConcurrentLinkedQueue<>();
        InMemoryRuleAgentTaskStateRepository repo = new InMemoryRuleAgentTaskStateRepository();
        Clock clock = Clock.fixed(Instant.parse("2026-12-09T06:05:00Z"), ZoneOffset.UTC);
        Owner owner = new Owner(UUID.randomUUID(), UUID.randomUUID());

        try (var store = new RuleAgentTaskStore(
                queue::add, factory, clock, RuleAgentTaskStore.DEFAULT_LIMITS, repo, ReliabilityConfig.defaults())) {

            // 1. courseType：反转乱序输入也会收口成服务端固定问句与固定顺序 [PUBLIC, PROFESSIONAL]。
            activePassage.set(courseBranch);
            nextPayload.set("""
                    {
                      "decision":"NEED_CLARIFICATION",
                      "claims":[],
                      "unaddressed_gaps":[],
                      "clarification":{
                        "condition_id":"courseType",
                        "question":"CANARY_RAW_Q_COURSE_994",
                        "allowed_values":["专业选修课","公共选修课"],
                        "spanIds":["P1-S1","P1-S2"]
                      }
                    }
                    """);
            var courseReceipt = store.create(owner, new CreateTask("成绩不合格怎么办？", UUID.randomUUID()));
            drain(queue);
            TaskSnapshot courseSnap = store.snapshot(owner, courseReceipt.taskId());
            assertThat(courseSnap.taskStatus()).isEqualTo(TaskStatus.WAITING_USER);
            assertThat(courseSnap.result().items().getFirst().clarification()).singleElement().satisfies(c -> {
                assertThat(c.conditionId()).isEqualTo("courseType");
                assertThat(c.question()).isEqualTo("公共选修课与专业选修课的适用规定存在差异，请确认您咨询的是公共选修课还是专业选修课。");
                assertThat(c.allowedValues()).containsExactly("PUBLIC", "PROFESSIONAL");
            });
            assertThat(JSON.writeValueAsString(courseSnap)).doesNotContain("CANARY_RAW_Q_COURSE_994");
            JsonNode courseAudit = JSON.readTree(store.auditEvents(courseReceipt.taskId()).getLast().detailJson());
            assertThat(courseAudit.path("model_raw_clarification").path("question").asText())
                    .isEqualTo("CANARY_RAW_Q_COURSE_994");

            // 2. assessmentStatus（含违纪与补考不及格规范枚举 + 中文回复继续流程）：
            activePassage.set(statusBranch);
            nextPayload.set("""
                    {
                      "decision":"NEED_CLARIFICATION",
                      "claims":[],
                      "unaddressed_gaps":[],
                      "clarification":{
                        "condition_id":"assessmentStatus",
                        "question":"CANARY_RAW_Q_STATUS_995",
                        "allowed_values":["违纪作弊","补考不及格"],
                        "spanIds":["P1-S1","P1-S2"]
                      }
                    }
                    """);
            var statusReceipt = store.create(owner, new CreateTask("还能再考试吗？", UUID.randomUUID()));
            drain(queue);
            TaskSnapshot statusSnap = store.snapshot(owner, statusReceipt.taskId());
            assertThat(statusSnap.taskStatus()).isEqualTo(TaskStatus.WAITING_USER);
            assertThat(statusSnap.result().items().getFirst().clarification()).singleElement().satisfies(c -> {
                assertThat(c.conditionId()).isEqualTo("assessmentStatus");
                assertThat(c.question()).isEqualTo("不同考核情形下的适用规定存在差异，请确认您当前属于以下哪一种考核状态。");
                assertThat(c.allowedValues()).containsExactly("MAKEUP_FAIL", "DISCIPLINARY_VIOLATION");
            });
            assertThat(JSON.writeValueAsString(statusSnap)).doesNotContain("CANARY_RAW_Q_STATUS_995");
            // 学生用中文答复"考试违纪"应可匹配规范枚举 DISCIPLINARY_VIOLATION 并推进到续答。
            activePassage.set(retakes);
            nextPayload.set("""
                    {
                      "decision":"ANSWER",
                      "claims":[{
                        "conclusion_type":"PROCESS_GUIDE",
                        "applicability_condition":"",
                        "statement":"违纪学生应当接受教育并按规定重修。",
                        "spanIds":["P1-S1"]
                      }],
                      "unaddressed_gaps":[]
                    }
                    """);
            store.message(owner, statusReceipt.taskId(),
                    new Message("考试违纪", statusSnap.continuationToken(), statusSnap.version(), UUID.randomUUID()));
            drain(queue);
            TaskSnapshot statusResumed = store.snapshot(owner, statusReceipt.taskId());
            assertThat(statusResumed.taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            assertThat(statusResumed.result().items().getFirst().claims().getFirst().when())
                    .containsEntry("assessmentStatus", "DISCIPLINARY_VIOLATION");

            // 3. educationLevel：
            activePassage.set(levelBranch);
            nextPayload.set("""
                    {
                      "decision":"NEED_CLARIFICATION",
                      "claims":[],
                      "unaddressed_gaps":[],
                      "clarification":{
                        "condition_id":"educationLevel",
                        "question":"CANARY_RAW_Q_LEVEL_996",
                        "allowed_values":["专升本学生","普通本科生"],
                        "spanIds":["P1-S1","P1-S2"]
                      }
                    }
                    """);
            var levelReceipt = store.create(owner, new CreateTask("毕业最低学分是多少？", UUID.randomUUID()));
            drain(queue);
            TaskSnapshot levelSnap = store.snapshot(owner, levelReceipt.taskId());
            assertThat(levelSnap.taskStatus()).isEqualTo(TaskStatus.WAITING_USER);
            assertThat(levelSnap.result().items().getFirst().clarification()).singleElement().satisfies(c -> {
                assertThat(c.conditionId()).isEqualTo("educationLevel");
                assertThat(c.question()).isEqualTo("不同培养层次（本科生、专升本、研究生）的适用规定存在差异，请确认您的培养层次。");
                assertThat(c.allowedValues()).containsExactly("UNDERGRADUATE", "UPGRADE");
            });
            assertThat(JSON.writeValueAsString(levelSnap)).doesNotContain("CANARY_RAW_Q_LEVEL_996");

            // 4. cohort：
            activePassage.set(cohortBranch);
            nextPayload.set("""
                    {
                      "decision":"NEED_CLARIFICATION",
                      "claims":[],
                      "unaddressed_gaps":[],
                      "clarification":{
                        "condition_id":"cohort",
                        "question":"CANARY_RAW_Q_COHORT_997",
                        "allowed_values":["2024级","2022级"],
                        "spanIds":["P1-S1","P1-S2"]
                      }
                    }
                    """);
            var cohortReceipt = store.create(owner, new CreateTask("选课学分上限怎么算？", UUID.randomUUID()));
            drain(queue);
            TaskSnapshot cohortSnap = store.snapshot(owner, cohortReceipt.taskId());
            assertThat(cohortSnap.taskStatus()).isEqualTo(TaskStatus.WAITING_USER);
            assertThat(cohortSnap.result().items().getFirst().clarification()).singleElement().satisfies(c -> {
                assertThat(c.conditionId()).isEqualTo("cohort");
                assertThat(c.question()).isEqualTo("不同入学年级的适用规章版本存在差异，请确认您的入学年级。");
                assertThat(c.allowedValues()).containsExactly("2022", "2024");
            });
            assertThat(JSON.writeValueAsString(cohortSnap)).doesNotContain("CANARY_RAW_Q_COHORT_997");

            // 5. 不受支持的 conditionId 或无法映射的选项必须降级为固定模板 EVIDENCE_GAP，严禁透传原文。
            activePassage.set(courseBranch);
            nextPayload.set("""
                    {
                      "decision":"NEED_CLARIFICATION",
                      "claims":[],
                      "unaddressed_gaps":[],
                      "clarification":{
                        "condition_id":"dormitoryType",
                        "question":"CANARY_UNSUPPORTED_DIM_Q_998",
                        "allowed_values":["CANARY_OPT_X","CANARY_OPT_Y"],
                        "spanIds":["P1-S1","P1-S2"]
                      }
                    }
                    """);
            var unsupportedDimReceipt = store.create(owner, new CreateTask("宿舍门禁怎么规定？", UUID.randomUUID()));
            drain(queue);
            TaskSnapshot unsupportedDim = store.snapshot(owner, unsupportedDimReceipt.taskId());
            assertThat(unsupportedDim.taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            assertThat(unsupportedDim.result().items().getFirst().clarification()).isEmpty();
            assertThat(unsupportedDim.result().items().getFirst().issues()).singleElement().satisfies(issue ->
                    assertThat(issue.message()).isEqualTo(HybridOnlineRuleAgentPipeline.TEMPLATE_WEAK_CLARIFICATION_GAP));
            assertThat(JSON.writeValueAsString(unsupportedDim))
                    .doesNotContain("dormitoryType", "CANARY_UNSUPPORTED_DIM_Q_998", "CANARY_OPT_X", "CANARY_OPT_Y");

            // 即使关闭 qualificationPublishingConstraint，非标准自由选项也绝不能透传给学生。
            var legacyFlagPipeline = new HybridOnlineRuleAgentPipeline(
                    retriever, chat,
                    HybridOnlinePipelineConfig.defaults().withQualificationPublishingConstraint(false),
                    "qwen3.7-text-embedding-flash", "qwen3.7-text-rerank");
            nextPayload.set("""
                    {
                      "decision":"NEED_CLARIFICATION",
                      "claims":[],
                      "unaddressed_gaps":[],
                      "clarification":{
                        "condition_id":"courseType",
                        "question":"CANARY_FREE_Q_999",
                        "allowed_values":["CANARY_FREE_OPT_1","CANARY_FREE_OPT_2"],
                        "spanIds":["P1-S1","P1-S2"]
                      }
                    }
                    """);
            var legacyOutcome = legacyFlagPipeline.run(
                    AgentRunContext.create("成绩不合格怎么办？"),
                    new RuleAgentRunner.Input(owner, UUID.randomUUID(), 2, "成绩不合格怎么办？",
                            List.of(new RuleAgentRunner.Question("q1", "成绩不合格怎么办？")), Map.of()));
            TaskSnapshot legacySnap = legacyOutcome.snapshot();
            assertThat(legacySnap.taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            assertThat(legacySnap.result().items().getFirst().clarification()).isEmpty();
            assertThat(legacySnap.result().items().getFirst().issues()).singleElement().satisfies(issue ->
                    assertThat(issue.message()).isEqualTo(HybridOnlineRuleAgentPipeline.TEMPLATE_WEAK_CLARIFICATION_GAP));
            assertThat(JSON.writeValueAsString(legacySnap))
                    .doesNotContain("CANARY_FREE_Q_999", "CANARY_FREE_OPT_1", "CANARY_FREE_OPT_2");
        }

        // 6. 校验器显式拒绝非白名单维度与不可映射选项。
        var spans = PassageSpanIndexer.index(Map.of("P1", courseBranch));
        var badCond = DeterministicCitationVerifier.verifyWithSpans("""
                {"decision":"NEED_CLARIFICATION","claims":[],"unaddressed_gaps":[],
                 "clarification":{"condition_id":"majorType","question":"专业？",
                 "allowed_values":["工科","农科"],"spanIds":["P1-S1"]}}
                """, Map.of("P1", courseBranch), spans, null, true, "怎么选修？", Map.of());
        assertThat(badCond.passed()).isFalse();
        assertThat(badCond.violations()).extracting(DeterministicCitationVerifier.Violation::code)
                .containsExactly(ViolationCode.UNSUPPORTED_CLARIFICATION);
        assertThat(DeterministicCitationVerifier.canonicalClarificationOptions("majorType", List.of("工科", "农科")))
                .isEmpty();
    }

    private static RuleChatClient fixedClient(AtomicReference<String> nextPayload) {
        AtomicInteger seq = new AtomicInteger();
        return new RuleChatClient() {
            @Override
            public ChatResponse complete(ChatRequest request) {
                seq.incrementAndGet();
                return new ChatResponse(nextPayload.get(), "stub", new TokenUsage(100, 30, 130), 25L, "stop");
            }

            @Override
            public String model() {
                return "stub";
            }
        };
    }

    private static void drain(Queue<Runnable> queue) {
        Runnable task;
        while ((task = queue.poll()) != null) {
            task.run();
        }
    }

    private static RulePassage passage(
            String family, String version, List<String> cohorts, String clauseNo, String content) {
        UUID chunkId = UUID.randomUUID();
        return new RulePassage(
                chunkId, chunkId, SRC, "学生手册测试", family, version, cohorts,
                clauseNo, family + " > " + clauseNo, "第1页", 1,
                content, content, sha256(content), 0.03, 0.92, 1, 1);
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
