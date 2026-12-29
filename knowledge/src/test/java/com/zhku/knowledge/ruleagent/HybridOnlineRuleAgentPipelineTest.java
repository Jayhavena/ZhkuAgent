package com.zhku.knowledge.ruleagent;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.zhku.agent.agent.runtime.AgentRunContext;
import com.zhku.agent.agent.runtime.AgentRunState;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.CandidateScore;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.RetrievalTelemetry;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.TimedRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RulePassageReranker;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalPort;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalRequest;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.VersionConflict;
import com.zhku.knowledge.ruleagent.RuleAgentContract.AnswerSource;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Coverage;
import com.zhku.knowledge.ruleagent.RuleAgentContract.CreateTask;
import com.zhku.knowledge.ruleagent.RuleAgentContract.EvidenceRole;
import com.zhku.knowledge.ruleagent.RuleAgentContract.IssueKind;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Message;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Owner;
import com.zhku.knowledge.ruleagent.RuleAgentContract.ReasonCode;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskSnapshot;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskStatus;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.AuditEvent;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.ReliabilityConfig;
import com.zhku.knowledge.ruleagent.RuleChatClient.ChatClientException;
import com.zhku.knowledge.ruleagent.RuleChatClient.ChatResponse;
import com.zhku.knowledge.ruleagent.RuleChatClient.ErrorKind;
import com.zhku.knowledge.ruleagent.RuleChatClient.TokenUsage;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import static org.assertj.core.api.Assertions.*;

/**
 * PR 3 在线闭环管线离线单元测试：覆盖版本冲突前置拦截、强制 RE_RETRIEVE、混合槽位澄清、
 * 低置信快速拒答、Layer-1 确定性引文核验拦截/重写与 Fail-Safe 降级，以及 H2 V24 + 闭环 v3 契约核对。
 */
class HybridOnlineRuleAgentPipelineTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UUID SRC_ACADEMIC = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID SRC_2022 = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID SRC_2024 = UUID.fromString("33333333-3333-3333-3333-333333333333");

    private Owner owner;
    private JdbcRuleAgentTaskStateRepository repository;
    private Queue<Runnable> executorQueue;
    private Clock clock;

    @BeforeEach
    void setUp() {
        owner = new Owner(UUID.randomUUID(), UUID.randomUUID());
        executorQueue = new ConcurrentLinkedQueue<>();
        Instant fixed = Instant.parse("2026-11-28T10:00:00Z");
        clock = Clock.fixed(fixed, ZoneOffset.UTC);

        String dbName = "zhku_pr3_offline_" + UUID.randomUUID().toString().replace("-", "");
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1",
                "sa",
                "");
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V24__create_rule_agent_task_reliability_tables.sql"),
                new ClassPathResource("db/migration/V26__add_rule_agent_observability_columns.sql"),
                new ClassPathResource("db/migration/V27__persist_rule_agent_cancel_intent.sql"),
                new ClassPathResource("db/migration/V28__add_rule_agent_orphan_queued_index.sql"),
                new ClassPathResource("db/migration/V29__add_rule_agent_capacity_lock.sql"),
                new ClassPathResource("db/migration/V31__add_ttft_ms_and_sse_stream_audit.sql"))
                .execute(dataSource);
        repository = new JdbcRuleAgentTaskStateRepository(dataSource, new DataSourceTransactionManager(dataSource));
    }

    @ParameterizedTest
    @ValueSource(strings = {"选课后没去考试会怎样", "公选课毕业需要修多少学分"})
    void handbookQuestionsKeepTheirOwnDecisionPath(String question) throws Exception {
        boolean exam = question.contains("考试");
        var first = passage(SRC_ACADEMIC, "handbook", "v1", List.of(), "第一条",
                exam ? "未办理手续按缺考处理。" : "公选课毕业需要修满六学分。", 0.99);
        var other = passage(SRC_ACADEMIC, "handbook", "v1", List.of(), "第二条", "因病可办理缓考。", 0.98);
        RuleRetrievalPort retriever = req -> new TimedRetrievalResult(
                new RuleRetrievalResult(exam ? List.of(first, other) : List.of(first), List.of(),
                        true, true, true, false, null), 1L, 1L);
        NoticeEvidenceGroupPort port = new NoticeEvidenceGroupPort() {
            public List<RulePassage> requireCompleteGroups(List<RulePassage> p) { return p; }
            public List<Scope> scopes() {
                String family = "course_notice:2026-2027-2:" + (exam ? "COMMON:GENERAL_RULE" : "PUBLIC_ELECTIVE:CREDIT_RULE");
                return List.of(new Scope("2024", family), new Scope("2025", family));
            }
        };
        assertThat(NoticeScopePrompt.ask("按照选课通知，" + question, Map.of(), port)
                .orElseThrow().conditionId()).isEqualTo("cohort");
        RuleChatClient chat = new RuleChatClient() {
            public ChatResponse complete(ChatRequest request) {
                assertThat(exam).isFalse();
                return new ChatResponse("""
                        {"decision":"ANSWER","claims":[{"conclusion_type":"PROCESS_GUIDE","applicability_condition":"","statement":"公选课毕业需要修满六学分。","spanIds":["P1-S1"]}],"unaddressed_gaps":[]}
                        """, "stub", TokenUsage.ZERO, 1L, "stop");
            }
            public String model() { return "stub"; }
        };
        var factory = new HybridOnlineRuleAgentFactory(retriever, chat, HybridOnlinePipelineConfig.defaults(),
                "stub-embedding", "stub-rerank", e -> true,
                RuleAgentProviderCallBudget.unlimited(), RuleAgentTokenBudget.unlimited(),
                com.zhku.knowledge.retrieval.structured.CrossReferenceLookupPort.NOOP, port);
        try (var store = new RuleAgentTaskStore(executorQueue::add, factory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                repository, ReliabilityConfig.defaults())) {
            var ticket = store.create(owner, new CreateTask(question, UUID.randomUUID()));
            drainQueue();
            var item = store.snapshot(owner, ticket.taskId()).result().items().getFirst();
            if (exam) assertThat(item.clarification().getFirst().conditionId()).isEqualTo("assessmentStatus");
            else {
                assertThat(item.clarification()).isEmpty();
                assertThat(item.claims()).hasSize(1);
            }
        }
    }

    @Test
    void oneCohortWindowCannotEstablishUniformity() throws Exception {
        var window = passage(SRC_ACADEMIC, "course_notice:2026-2027-2:MAJOR_ELECTIVE:COURSE_SELECTION",
                "notice-v1", List.of("2025"), "专业选修课", "专业选修课于周三开放办理。", 0.99);
        RuleRetrievalPort retriever = req -> new TimedRetrievalResult(
                new RuleRetrievalResult(List.of(window), List.of(), true, true, true, false, null), 1L, 1L);
        RuleChatClient chat = new RuleChatClient() {
            public ChatResponse complete(ChatRequest request) {
                return new ChatResponse("""
                        {"decision":"ANSWER","claims":[{"conclusion_type":"PROCESS_GUIDE","applicability_condition":"","statement":"专业选修课于周三开放办理。","spanIds":["P1-S1"]}],"unaddressed_gaps":[]}
                        """, "stub", TokenUsage.ZERO, 1L, "stop");
            }
            public String model() { return "stub"; }
        };
        var factory = new HybridOnlineRuleAgentFactory(retriever, chat, HybridOnlinePipelineConfig.defaults(),
                "stub-embedding", "stub-rerank");
        try (var store = new RuleAgentTaskStore(executorQueue::add, factory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                repository, ReliabilityConfig.defaults())) {
            for (String suffix : List.of("", "不同年级是否统一？", "不同年级都同时开始吗？")) {
                var ticket = store.create(owner, new CreateTask("我是2025级本科生，专业选修课何时开放？" + suffix, UUID.randomUUID()));
                drainQueue();
                var item = store.snapshot(owner, ticket.taskId()).result().items().getFirst();
                assertThat(item.claims()).hasSize(1);
                assertThat(item.coverage()).as(suffix).isEqualTo(suffix.isEmpty() ? Coverage.COMPLETE : Coverage.PARTIAL);
                if (!suffix.isEmpty()) assertThat(item.issues().getFirst().message()).contains("其他年级");
            }
        }
    }

    @Test
    void singleCohortNoticeNeverReachesChatForMismatchedOrPersonalQuestions() throws Exception {
        RulePassage notice = passage(SRC_ACADEMIC, com.zhku.knowledge.retrieval.CourseNoticeIndex.FAMILY,
                "synthetic", List.of("2026"), "选课", "2026级全日制本科生选课截止时间为1月6日。", 0.93);
        RuleRetrievalPort retriever = req -> new TimedRetrievalResult(
                new RuleRetrievalResult(List.of(notice), List.of(), true, true, true, false, null), 1L, 1L);
        RuleChatClient chat = new RuleChatClient() {
            public ChatResponse complete(ChatRequest request) { throw new AssertionError("unexpected model call"); }
            public String model() { return "stub"; }
        };
        var factory = new HybridOnlineRuleAgentFactory(retriever, chat, HybridOnlinePipelineConfig.defaults(),
                "stub-embedding", "stub-rerank");
        try (var store = new RuleAgentTaskStore(executorQueue::add, factory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                repository, ReliabilityConfig.defaults())) {
            for (String question : List.of("2025级全日制本科生的选课截止时间是什么时候？", "2026级研究生选课截止时间是什么时候？",
                    "2026级全日制本科生，我的选课报名是否成功？", "选课截止时间是什么时候？")) {
                var ticket = store.create(owner, new CreateTask(question, UUID.randomUUID()));
                drainQueue();
                var snapshot = store.snapshot(owner, ticket.taskId());
                assertThat(snapshot.taskStatus()).isEqualTo(TaskStatus.RESOLVED);
                assertThat(snapshot.result().items().getFirst().claims()).isEmpty();
                assertThat(snapshot.result().evidence()).isEmpty();
            }
        }
    }

    @Test
    void incompleteCrossPageNoticeGroupNeverReachesChat() throws Exception {
        RulePassage half = passage(SRC_ACADEMIC, "course_notice:2026-2027-2:COMMON:GENERAL_RULE",
                "notice-v1", List.of("2025"), "课表", "6.合成跨页课表条款前半句，所有课程安", 0.92);
        RuleRetrievalPort retriever = req -> new TimedRetrievalResult(
                new RuleRetrievalResult(List.of(half), List.of(), true, true, true, false, null), 1L, 1L);
        RuleChatClient chat = new RuleChatClient() {
            public ChatResponse complete(ChatRequest request) { throw new AssertionError("incomplete cross-page group must not reach model"); }
            public String model() { return "stub"; }
        };
        NoticeEvidenceGroupPort incompleteGuard = passages -> List.of();
        var factory = new HybridOnlineRuleAgentFactory(retriever, chat, HybridOnlinePipelineConfig.defaults(),
                "stub-embedding", "stub-rerank", e -> true,
                RuleAgentProviderCallBudget.unlimited(), RuleAgentTokenBudget.unlimited(),
                com.zhku.knowledge.retrieval.structured.CrossReferenceLookupPort.NOOP, incompleteGuard);
        try (var store = new RuleAgentTaskStore(executorQueue::add, factory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                repository, ReliabilityConfig.defaults())) {
            var ticket = store.create(owner, new CreateTask("2025级什么时候打印最终版课表？", UUID.randomUUID()));
            drainQueue();
            var snapshot = store.snapshot(owner, ticket.taskId());
            assertThat(snapshot.taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            assertThat(snapshot.result().items().getFirst().claims()).isEmpty();
            assertThat(snapshot.result().evidence()).isEmpty();
        }
    }

    @Test
    void crossPageGroupCrossingTopKBoundaryIsExcludedAtomicallyFromChatRequest() throws Exception {
        UUID groupId = UUID.randomUUID();
        RulePassage single = passage(SRC_ACADEMIC, "course_notice:2026-2027-2:COMMON:GENERAL_RULE",
                "notice-v1", List.of("2025"), "课表", "1.合成单页独立条款，用于测试跨边界跳过逻辑。", 0.96);
        RulePassage g1 = passage(SRC_ACADEMIC, "course_notice:2026-2027-2:COMMON:GENERAL_RULE",
                "notice-v1", List.of("2025"), "课表", "9.合成跨页第一段文字，应当整组跳过而非截断。", 0.95);
        RulePassage g2 = passage(SRC_ACADEMIC, "course_notice:2026-2027-2:COMMON:GENERAL_RULE",
                "notice-v1", List.of("2025"), "课表", "排以合成跨页第二段最终内容为准。", 0.94);
        Map<UUID, UUID> groups = Map.of(g1.chunkId(), groupId, g2.chunkId(), groupId);
        NoticeEvidenceGroupPort port = new NoticeEvidenceGroupPort() {
            @Override public List<RulePassage> requireCompleteGroups(List<RulePassage> passages) { return passages; }
            @Override public Map<UUID, UUID> groupIds(List<RulePassage> passages) { return groups; }
        };
        RuleRetrievalPort retriever = req -> new TimedRetrievalResult(
                new RuleRetrievalResult(List.of(single, g1, g2), List.of(), true, true, true, false, null), 1L, 1L);
        List<RuleChatClient.ChatRequest> requests = new ArrayList<>();
        RuleChatClient chat = new RuleChatClient() {
            public ChatResponse complete(ChatRequest request) {
                requests.add(request);
                return new ChatResponse("{\"decision\":\"ABSTAIN\",\"claims\":[],\"unaddressed_gaps\":[],\"abstain_reason\":\"test\"}",
                        "stub", TokenUsage.ZERO, 1L, "stop");
            }
            public String model() { return "stub"; }
        };
        var base = HybridOnlinePipelineConfig.defaults();
        var top2 = new HybridOnlinePipelineConfig(
                base.abstainRerankThreshold(), base.minPassageRerankScore(), base.candidateLimit(),
                2, base.maxRewriteAttempts(), base.catalogueVersion(), base.defaultReferenceRevision(),
                base.qualificationPublishingConstraintEnabled(), base.supplementaryRetrievalEnabled(),
                base.maxSupplementaryQueries(), base.evidencePackingEnabled(), base.maxPackedEvidenceChars(),
                base.rerankRelativeDropRatio(), base.rrfFallbackRelativeFloor(), base.rrfFallbackMaxPassages(),
                base.maxTotalPromptTokens(), base.reservedOutputTokens(), base.skillLoopEnabled(),
                base.abstainGrayZoneMinTop1(), base.abstainGrayZoneMinTop2(), base.crossRefFollowEnabled());
        var factory = new HybridOnlineRuleAgentFactory(retriever, chat, top2,
                "stub-embedding", "stub-rerank", e -> true,
                RuleAgentProviderCallBudget.unlimited(), RuleAgentTokenBudget.unlimited(),
                com.zhku.knowledge.retrieval.structured.CrossReferenceLookupPort.NOOP, port);
        try (var store = new RuleAgentTaskStore(executorQueue::add, factory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                repository, ReliabilityConfig.defaults())) {
            store.create(owner, new CreateTask("2025级什么时候打印最终版课表？", UUID.randomUUID()));
            drainQueue();
            assertThat(requests).hasSize(1);
            String prompt = requests.getFirst().userPrompt();
            assertThat(prompt).contains("合成单页独立条款");
            assertThat(prompt).doesNotContain("合成跨页第一段文字");
            assertThat(prompt).doesNotContain("合成跨页第二段最终内容");
        }
    }

    @Test
    void crossPageGroupWithBudgetForOnlyOnePageNeverCallsModel() throws Exception {
        UUID groupId = UUID.randomUUID();
        String p1Text = "9.合成超长跨页第一段：" + "甲".repeat(300);
        String p2Text = "排以合成超长跨页第二段为准：" + "乙".repeat(300);
        RulePassage g1 = passage(SRC_ACADEMIC, "course_notice:2026-2027-2:COMMON:GENERAL_RULE",
                "notice-v1", List.of("2025"), "课表", p1Text, 0.95);
        RulePassage g2 = passage(SRC_ACADEMIC, "course_notice:2026-2027-2:COMMON:GENERAL_RULE",
                "notice-v1", List.of("2025"), "课表", p2Text, 0.94);
        Map<UUID, UUID> groups = Map.of(g1.chunkId(), groupId, g2.chunkId(), groupId);
        NoticeEvidenceGroupPort port = new NoticeEvidenceGroupPort() {
            @Override public List<RulePassage> requireCompleteGroups(List<RulePassage> passages) { return passages; }
            @Override public Map<UUID, UUID> groupIds(List<RulePassage> passages) { return groups; }
        };
        RuleRetrievalPort retriever = req -> new TimedRetrievalResult(
                new RuleRetrievalResult(List.of(g1, g2), List.of(), true, true, true, false, null), 1L, 1L);
        AtomicInteger calls = new AtomicInteger();
        RuleChatClient chat = new RuleChatClient() {
            public ChatResponse complete(ChatRequest request) {
                calls.incrementAndGet();
                throw new AssertionError("budget fits only one page; must not send half group to model");
            }
            public String model() { return "stub"; }
        };
        // 预算严格落在“单页能放下，两页放不下”的区间。
        var base = HybridOnlinePipelineConfig.defaults();
        String sys = HybridOnlineRuleAgentPipeline.systemPrompt(base);
        int onePageBudget = PromptTokenBudget.estimateTokens(sys) + 520;
        var tight = new HybridOnlinePipelineConfig(
                base.abstainRerankThreshold(), base.minPassageRerankScore(), base.candidateLimit(),
                4, 1, base.catalogueVersion(), base.defaultReferenceRevision(),
                base.qualificationPublishingConstraintEnabled(), base.supplementaryRetrievalEnabled(),
                base.maxSupplementaryQueries(), false, base.maxPackedEvidenceChars(),
                base.rerankRelativeDropRatio(), base.rrfFallbackRelativeFloor(), base.rrfFallbackMaxPassages(),
                onePageBudget + 100, 100, false,
                base.abstainGrayZoneMinTop1(), base.abstainGrayZoneMinTop2(), false);
        var factory = new HybridOnlineRuleAgentFactory(retriever, chat, tight,
                "stub-embedding", "stub-rerank", e -> true,
                RuleAgentProviderCallBudget.unlimited(), RuleAgentTokenBudget.unlimited(),
                com.zhku.knowledge.retrieval.structured.CrossReferenceLookupPort.NOOP, port);
        try (var store = new RuleAgentTaskStore(executorQueue::add, factory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                repository, ReliabilityConfig.defaults())) {
            var ticket = store.create(owner, new CreateTask("2025级什么时候打印最终版课表？", UUID.randomUUID()));
            drainQueue();
            assertThat(calls.get()).isZero();
            var snapshot = store.snapshot(owner, ticket.taskId());
            assertThat(snapshot.result().evidence()).isEmpty();
        }
    }

    @Test
    void partialCrossPageCitationTriggersRewriteAndNeverSendsHalfGroupOnRewriteOverBudget() throws Exception {
        UUID groupId = UUID.randomUUID();
        String p1Text = "9.合成跨页前半句规则，请核对示例清单内容。" + "甲".repeat(80);
        String p2Text = "排以合成跨页后半句最终发布结果为准。" + "乙".repeat(80);
        RulePassage g1 = passage(SRC_ACADEMIC, "course_notice:2026-2027-2:COMMON:GENERAL_RULE",
                "notice-v1", List.of("2025"), "课表", p1Text, 0.95);
        RulePassage g2 = passage(SRC_ACADEMIC, "course_notice:2026-2027-2:COMMON:GENERAL_RULE",
                "notice-v1", List.of("2025"), "课表", p2Text, 0.94);
        Map<UUID, UUID> groups = Map.of(g1.chunkId(), groupId, g2.chunkId(), groupId);
        NoticeEvidenceGroupPort port = new NoticeEvidenceGroupPort() {
            @Override public List<RulePassage> requireCompleteGroups(List<RulePassage> passages) { return passages; }
            @Override public Map<UUID, UUID> groupIds(List<RulePassage> passages) { return groups; }
        };
        RuleRetrievalPort retriever = req -> new TimedRetrievalResult(
                new RuleRetrievalResult(List.of(g1, g2), List.of(), true, true, true, false, null), 1L, 1L);
        List<RuleChatClient.ChatRequest> requests = new ArrayList<>();
        RuleChatClient chat = new RuleChatClient() {
            public ChatResponse complete(ChatRequest request) {
                requests.add(request);
                // 首轮故意只引用 P1-S1（半组），验证核验器拦截并触发重写。
                String onlyHalf = """
                        {"decision":"ANSWER","claims":[{"conclusion_type":"PROCESS_GUIDE","applicability_condition":"","statement":"测试仅引用前半句","spanIds":["P1-S1"]}],"unaddressed_gaps":[]}
                        """;
                return new ChatResponse(onlyHalf, "stub", TokenUsage.ZERO, 1L, "stop");
            }
            public String model() { return "stub"; }
        };
        // 用真实估算算出首轮刚好容纳整组、加入重写反馈后放不下整组的预算。
        var base = HybridOnlinePipelineConfig.defaults();
        var labeled = Map.of("P1", g1, "P2", g2);
        var spans = PassageSpanIndexer.index(labeled);
        var probe = EvidencePromptAssembler.assemble(
                new PromptTokenBudget(20000, 100), HybridOnlineRuleAgentPipeline.systemPrompt(base),
                "2025级什么时候打印最终版课表？", Map.of("cohort", "2025"), List.of(),
                labeled, spans, "", Map.of("P1", groupId.toString(), "P2", groupId.toString()));
        int round1ExactLimit = (int) probe.ledger().estimatedTokens() + 5;
        var tightRewrite = new HybridOnlinePipelineConfig(
                base.abstainRerankThreshold(), base.minPassageRerankScore(), base.candidateLimit(),
                4, 1, base.catalogueVersion(), base.defaultReferenceRevision(),
                base.qualificationPublishingConstraintEnabled(), base.supplementaryRetrievalEnabled(),
                base.maxSupplementaryQueries(), false, base.maxPackedEvidenceChars(),
                base.rerankRelativeDropRatio(), base.rrfFallbackRelativeFloor(), base.rrfFallbackMaxPassages(),
                round1ExactLimit + 100, 100, false,
                base.abstainGrayZoneMinTop1(), base.abstainGrayZoneMinTop2(), false);
        var factory = new HybridOnlineRuleAgentFactory(retriever, chat, tightRewrite,
                "stub-embedding", "stub-rerank", e -> true,
                RuleAgentProviderCallBudget.unlimited(), RuleAgentTokenBudget.unlimited(),
                com.zhku.knowledge.retrieval.structured.CrossReferenceLookupPort.NOOP, port);
        try (var store = new RuleAgentTaskStore(executorQueue::add, factory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                repository, ReliabilityConfig.defaults())) {
            var ticket = store.create(owner, new CreateTask("2025级什么时候打印最终版课表？", UUID.randomUUID()));
            drainQueue();
            // 首轮含完整两组；重写因反馈超出整组预算直接拦截，不得发送半组作为第二轮请求。
            assertThat(requests).hasSize(1);
            assertThat(requests.getFirst().userPrompt()).contains("合成跨页前半句规则").contains("合成跨页后半句最终发布结果");
            var snapshot = store.snapshot(owner, ticket.taskId());
            assertThat(snapshot.result().items().getFirst().claims()).isEmpty();
        }
    }

    @Test
    void completeCrossPageCitationPublishesBothPagesWithIndependentEvidence() throws Exception {
        UUID groupId = UUID.randomUUID();
        String p1Text = "9.合成跨页示例第一页内容：模拟学生须核对最终示例清单，全部安";
        String p2Text = "排以合成测试系统最终发布的示例清单为准。";
        RulePassage g1 = passage(SRC_ACADEMIC, "course_notice:2026-2027-2:COMMON:GENERAL_RULE",
                "notice-v1", List.of("2025"), "课表", p1Text, 0.95);
        RulePassage g2 = passage(SRC_ACADEMIC, "course_notice:2026-2027-2:COMMON:GENERAL_RULE",
                "notice-v1", List.of("2025"), "课表", p2Text, 0.94);
        Map<UUID, UUID> groups = Map.of(g1.chunkId(), groupId, g2.chunkId(), groupId);
        NoticeEvidenceGroupPort port = new NoticeEvidenceGroupPort() {
            @Override public List<RulePassage> requireCompleteGroups(List<RulePassage> passages) { return passages; }
            @Override public Map<UUID, UUID> groupIds(List<RulePassage> passages) { return groups; }
        };
        RuleRetrievalPort retriever = req -> new TimedRetrievalResult(
                new RuleRetrievalResult(List.of(g1, g2), List.of(), true, true, true, false, null), 1L, 1L);
        List<RuleChatClient.ChatRequest> requests = new ArrayList<>();
        RuleChatClient chat = new RuleChatClient() {
            public ChatResponse complete(ChatRequest request) {
                requests.add(request);
                String both = """
                        {"decision":"ANSWER","claims":[{"conclusion_type":"PROCESS_GUIDE","applicability_condition":"","statement":"所有安排以合成测试系统最终发布的示例清单为准。","spanIds":["P1-S1","P2-S1"]}],"unaddressed_gaps":[]}
                        """;
                return new ChatResponse(both, "stub", TokenUsage.ZERO, 1L, "stop");
            }
            public String model() { return "stub"; }
        };
        var base = HybridOnlinePipelineConfig.defaults();
        var cfg = new HybridOnlinePipelineConfig(
                base.abstainRerankThreshold(), base.minPassageRerankScore(), base.candidateLimit(),
                4, 1, base.catalogueVersion(), base.defaultReferenceRevision(),
                base.qualificationPublishingConstraintEnabled(), base.supplementaryRetrievalEnabled(),
                base.maxSupplementaryQueries(), false, base.maxPackedEvidenceChars(),
                base.rerankRelativeDropRatio(), base.rrfFallbackRelativeFloor(), base.rrfFallbackMaxPassages(),
                base.maxTotalPromptTokens(), base.reservedOutputTokens(), false,
                base.abstainGrayZoneMinTop1(), base.abstainGrayZoneMinTop2(), false);
        var factory = new HybridOnlineRuleAgentFactory(retriever, chat, cfg,
                "stub-embedding", "stub-rerank", e -> true,
                RuleAgentProviderCallBudget.unlimited(), RuleAgentTokenBudget.unlimited(),
                com.zhku.knowledge.retrieval.structured.CrossReferenceLookupPort.NOOP, port);
        try (var store = new RuleAgentTaskStore(executorQueue::add, factory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                repository, ReliabilityConfig.defaults())) {
            var ticket = store.create(owner, new CreateTask("2025级什么时候打印最终版课表？", UUID.randomUUID()));
            drainQueue();
            assertThat(requests).hasSize(1);
            assertThat(requests.getFirst().userPrompt()).contains(p1Text).contains(p2Text);
            var snapshot = store.snapshot(owner, ticket.taskId());
            assertThat(snapshot.taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            assertThat(snapshot.result().items().getFirst().claims()).hasSize(1);
            assertThat(snapshot.result().evidence())
                    .extracting(RuleAgentContract.Evidence::chunkId)
                    .containsExactlyInAnyOrder(g1.chunkId(), g2.chunkId());
        }
    }

    @Test
    void crossPageClaimExceedingFinalEvidenceFragmentBudgetIsSkippedWithoutHalfGroup() throws Exception {
        checkFinalGroupBudget(true);
    }

    @Test
    void completeGroupAtExactBudgetCoversBothTopics() throws Exception {
        checkFinalGroupBudget(false);
    }

    private void checkFinalGroupBudget(boolean fillLastSlot) throws Exception {
        UUID groupId = UUID.randomUUID();
        List<RulePassage> passages = new ArrayList<>();
        StringBuilder claimsJson = new StringBuilder();
        for (int i = 1; i <= 6; i++) {
            String text = i + ".合成单页示例条款第" + i + "条，说明冲突规则。";
            passages.add(passage(SRC_ACADEMIC, "course_notice:2026-2027-2:COMMON:GENERAL_RULE",
                    "notice-v1", List.of("2025"), "课表", text, 0.99 - i * 0.001));
            if (i > 1) claimsJson.append(',');
            claimsJson.append("""
                    {"conclusion_type":"PROCESS_GUIDE","applicability_condition":"","statement":"单页条款%d","spanIds":["P%d-S1"]}
                    """.formatted(i, i));
        }
        // 使用第 7、8 个片段槽位构造 2 段跨页组，再在首条单页片段内提供第二个独立句段，共占满 7 槽。
        String extra = "1.合成单页示例条款第1条，说明冲突规则。另附第二句独立规定内容说明。";
        passages.set(0, passage(SRC_ACADEMIC, "course_notice:2026-2027-2:COMMON:GENERAL_RULE",
                "notice-v1", List.of("2025"), "课表", extra, 0.99));
        RulePassage g1 = passage(SRC_ACADEMIC, "course_notice:2026-2027-2:COMMON:GENERAL_RULE",
                "notice-v1", List.of("2025"), "课表", "9.停开处理须查阅下一页。", 0.90);
        RulePassage g2 = passage(SRC_ACADEMIC, "course_notice:2026-2027-2:COMMON:GENERAL_RULE",
                "notice-v1", List.of("2025"), "课表", "停开后按补充规定处理。", 0.89);
        passages.add(g1);
        passages.add(g2);
        Map<UUID, UUID> groups = Map.of(g1.chunkId(), groupId, g2.chunkId(), groupId);
        NoticeEvidenceGroupPort port = new NoticeEvidenceGroupPort() {
            @Override public List<RulePassage> requireCompleteGroups(List<RulePassage> p) { return p; }
            @Override public Map<UUID, UUID> groupIds(List<RulePassage> p) { return groups; }
        };
        RuleRetrievalPort retriever = req -> new TimedRetrievalResult(
                new RuleRetrievalResult(passages, List.of(), true, true, true, false, null), 1L, 1L);
        RuleChatClient chat = new RuleChatClient() {
            public ChatResponse complete(ChatRequest request) {
                // 7 个单页引用先占 7 个证据槽，第 8 条跨页 claim 需要 2 槽（7+2=9 > maxEvidenceFragments=8）。
                String json = """
                        {"decision":"ANSWER","claims":[%s,%s{"conclusion_type":"PROCESS_GUIDE","applicability_condition":"","statement":"跨页边界条款","spanIds":["P7-S1","P8-S1"]}],"unaddressed_gaps":[]}
                        """.formatted(claimsJson, fillLastSlot ? """
                        {"conclusion_type":"PROCESS_GUIDE","applicability_condition":"","statement":"单页补充条款","spanIds":["P1-S2"]},
                        """ : "");
                return new ChatResponse(json, "stub", TokenUsage.ZERO, 1L, "stop");
            }
            public String model() { return "stub"; }
        };
        var base = HybridOnlinePipelineConfig.defaults();
        var cfg = new HybridOnlinePipelineConfig(
                base.abstainRerankThreshold(), base.minPassageRerankScore(), base.candidateLimit(),
                8, 1, base.catalogueVersion(), base.defaultReferenceRevision(),
                base.qualificationPublishingConstraintEnabled(), base.supplementaryRetrievalEnabled(),
                base.maxSupplementaryQueries(), false, base.maxPackedEvidenceChars(),
                base.rerankRelativeDropRatio(), base.rrfFallbackRelativeFloor(), base.rrfFallbackMaxPassages(),
                base.maxTotalPromptTokens(), base.reservedOutputTokens(), false,
                base.abstainGrayZoneMinTop1(), base.abstainGrayZoneMinTop2(), false);
        var factory = new HybridOnlineRuleAgentFactory(retriever, chat, cfg,
                "stub-embedding", "stub-rerank", e -> true,
                RuleAgentProviderCallBudget.unlimited(), RuleAgentTokenBudget.unlimited(),
                com.zhku.knowledge.retrieval.structured.CrossReferenceLookupPort.NOOP, port);
        try (var store = new RuleAgentTaskStore(executorQueue::add, factory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                repository, ReliabilityConfig.defaults())) {
            var ticket = store.create(owner, new CreateTask("2025级选课冲突和停开怎么办？", UUID.randomUUID()));
            drainQueue();
            var snapshot = store.snapshot(owner, ticket.taskId());
            var emittedChunks = snapshot.result().evidence().stream()
                    .map(RuleAgentContract.Evidence::chunkId).toList();
            var item = snapshot.result().items().getFirst();
            if (!fillLastSlot) {
                assertThat(emittedChunks).hasSize(8).contains(g1.chunkId(), g2.chunkId());
                assertThat(item.coverage()).isEqualTo(Coverage.COMPLETE);
                return;
            }
            assertThat(emittedChunks).hasSize(7);
            assertThat(emittedChunks).doesNotContain(g1.chunkId()).doesNotContain(g2.chunkId());
            assertThat(snapshot.result().items().getFirst().claims())
                    .extracting(RuleAgentContract.Claim::text)
                    .doesNotContain("跨页边界条款");
            assertThat(item.coverage()).isEqualTo(Coverage.PARTIAL);
        }
    }

    @Test
    void topKEvictedCrossPageGroupNeverReachesPlannerChatRequest() throws Exception {
        UUID groupId = UUID.randomUUID();
        List<RulePassage> passages = new ArrayList<>();
        // 前 7 条为单页普通片段；跨页组 g1 位于第 8 位（下标 7），g2 位于第 9 位（下标 8）。
        // topK=2 使 labelGroups 为空（跨页组被 TopK 整组淘汰），而 SkillToolLoop 按前 8 条截断时会只留下 g1！
        for (int i = 1; i <= 7; i++) {
            passages.add(passage(SRC_ACADEMIC, "course_notice:2026-2027-2:COMMON:GENERAL_RULE",
                    "notice-v1", List.of("2025"), "课表",
                    i + ".合成单页条款，参见《合成办法》第十条。", 0.99 - i * 0.001));
        }
        RulePassage g1 = passage(SRC_ACADEMIC, "course_notice:2026-2027-2:COMMON:GENERAL_RULE",
                "notice-v1", List.of("2025"), "课表", "9.合成跨页第一段文字，不得作为半组传给规划模型。", 0.85);
        RulePassage g2 = passage(SRC_ACADEMIC, "course_notice:2026-2027-2:COMMON:GENERAL_RULE",
                "notice-v1", List.of("2025"), "课表", "排以合成跨页第二段最终规定为准。", 0.84);
        passages.add(g1);
        passages.add(g2);
        Map<UUID, UUID> groups = Map.of(g1.chunkId(), groupId, g2.chunkId(), groupId);
        NoticeEvidenceGroupPort port = new NoticeEvidenceGroupPort() {
            @Override public List<RulePassage> requireCompleteGroups(List<RulePassage> p) { return p; }
            @Override public Map<UUID, UUID> groupIds(List<RulePassage> p) { return groups; }
        };
        RuleRetrievalPort retriever = req -> new TimedRetrievalResult(
                new RuleRetrievalResult(passages, List.of(), true, true, true, false, null), 1L, 1L);
        var targetChunk = UUID.randomUUID();
        var crossRef = new com.zhku.knowledge.retrieval.structured.CrossReferenceLookupPort() {
            @Override public List<ClauseTarget> resolveTargets(ClauseLookupRequest request) {
                return List.of(new ClauseTarget(targetChunk, "合成办法", "course_notice:2026-2027-2:COMMON:GENERAL_RULE",
                        "notice-v1", "第十条", "合成办法 > 第十条"));
            }
            @Override public List<RulePassage> fetchClause(ClauseFetchRequest request) {
                return List.of();
            }
            @Override public java.util.Set<String> listKnownRegulationRoots(String docFamilyId) {
                return java.util.Set.of("合成办法");
            }
        };
        List<RuleChatClient.ChatRequest> requests = new ArrayList<>();
        AtomicInteger plannerCalls = new AtomicInteger();
        RuleChatClient chat = new RuleChatClient() {
            public ChatResponse complete(ChatRequest request) {
                requests.add(request);
                if (request.userPrompt().contains("available_refs")) {
                    plannerCalls.incrementAndGet();
                    return new ChatResponse("{\"action\":\"finish\"}", "stub", TokenUsage.ZERO, 1L, "stop");
                }
                return new ChatResponse("{\"decision\":\"ABSTAIN\",\"claims\":[],\"unaddressed_gaps\":[],\"abstain_reason\":\"test\"}",
                        "stub", TokenUsage.ZERO, 1L, "stop");
            }
            public String model() { return "stub"; }
        };
        var base = HybridOnlinePipelineConfig.defaults();
        var cfg = new HybridOnlinePipelineConfig(
                base.abstainRerankThreshold(), base.minPassageRerankScore(), base.candidateLimit(),
                2, 1, base.catalogueVersion(), base.defaultReferenceRevision(),
                base.qualificationPublishingConstraintEnabled(), true,
                2, false, base.maxPackedEvidenceChars(),
                base.rerankRelativeDropRatio(), base.rrfFallbackRelativeFloor(), base.rrfFallbackMaxPassages(),
                base.maxTotalPromptTokens(), base.reservedOutputTokens(), true,
                base.abstainGrayZoneMinTop1(), base.abstainGrayZoneMinTop2(), true);
        var factory = new HybridOnlineRuleAgentFactory(retriever, chat, cfg,
                "stub-embedding", "stub-rerank", e -> true,
                RuleAgentProviderCallBudget.unlimited(), RuleAgentTokenBudget.unlimited(),
                crossRef, port);
        try (var store = new RuleAgentTaskStore(executorQueue::add, factory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                repository, ReliabilityConfig.defaults())) {
            store.create(owner, new CreateTask("2025级什么时候打印最终版课表？", UUID.randomUUID()));
            drainQueue();
            for (var req : requests) {
                boolean hasG1 = req.userPrompt().contains("合成跨页第一段文字");
                boolean hasG2 = req.userPrompt().contains("合成跨页第二段最终规定");
                assertThat(hasG1)
                        .as("ChatRequest must never contain half of a cross-page group (g1 without g2)")
                        .isEqualTo(hasG2);
            }
            assertThat(plannerCalls.get()).isZero();
        }
    }

    @Test
    void existingPlannerLoopStopsWhenSupplementIntroducesCrossPageGroup() throws Exception {
        UUID groupId = UUID.randomUUID();
        List<RulePassage> initial = new ArrayList<>();
        for (int i = 1; i <= 7; i++) {
            initial.add(passage(SRC_ACADEMIC, "course_notice:2026-2027-2:COMMON:GENERAL_RULE",
                    "notice-v1", List.of("2025"), "课表",
                    i + ".合成初始单页条款，参见《合成办法》第十条。", 0.99 - i * 0.001));
        }
        RulePassage g1 = passage(SRC_ACADEMIC, "course_notice:2026-2027-2:COMMON:GENERAL_RULE",
                "notice-v1", List.of("2025"), "课表", "9.合成补查跨页第一段，不得作为半组进入规划。", 0.98);
        RulePassage g2 = passage(SRC_ACADEMIC, "course_notice:2026-2027-2:COMMON:GENERAL_RULE",
                "notice-v1", List.of("2025"), "课表", "排以合成补查跨页第二段为准。", 0.97);
        Map<UUID, UUID> groups = Map.of(g1.chunkId(), groupId, g2.chunkId(), groupId);
        // 初始 7 条无跨页组；补查带回 g1+g2 后，若继续走已有规划循环则会把 g1 放在第 8 位而 g2 截掉！
        NoticeEvidenceGroupPort port = new NoticeEvidenceGroupPort() {
            @Override public List<RulePassage> requireCompleteGroups(List<RulePassage> p) { return p; }
            @Override public Map<UUID, UUID> groupIds(List<RulePassage> p) {
                return p.stream().anyMatch(x -> groups.containsKey(x.chunkId())) ? groups : Map.of();
            }
        };
        RuleRetrievalPort retriever = req -> new TimedRetrievalResult(
                new RuleRetrievalResult(initial, List.of(), true, true, true, false, null), 1L, 1L);
        var crossRef = new com.zhku.knowledge.retrieval.structured.CrossReferenceLookupPort() {
            @Override public List<ClauseTarget> resolveTargets(ClauseLookupRequest request) {
                return List.of(new ClauseTarget(g1.chunkId(), "合成办法", "course_notice:2026-2027-2:COMMON:GENERAL_RULE",
                        "notice-v1", "第十条", "合成办法 > 第十条"));
            }
            @Override public List<RulePassage> fetchClause(ClauseFetchRequest request) {
                return List.of(g1, g2);
            }
            @Override public java.util.Set<String> listKnownRegulationRoots(String docFamilyId) {
                return java.util.Set.of("合成办法");
            }
        };
        List<RuleChatClient.ChatRequest> requests = new ArrayList<>();
        AtomicInteger plannerCalls = new AtomicInteger();
        RuleChatClient chat = new RuleChatClient() {
            public ChatResponse complete(ChatRequest request) {
                requests.add(request);
                if (request.userPrompt().contains("available_refs")) {
                    int call = plannerCalls.incrementAndGet();
                    if (call == 1) {
                        String refId;
                        try {
                            var refNode = JSON.readTree(request.userPrompt()).path("available_refs");
                            refId = refNode.isArray() && !refNode.isEmpty()
                                    ? refNode.get(0).path("ref").asText() : "";
                        } catch (Exception ex) {
                            throw new IllegalStateException(ex);
                        }
                        return new ChatResponse("{\"action\":\"follow\",\"ref\":\"" + refId + "\"}",
                                "stub", TokenUsage.ZERO, 1L, "stop");
                    }
                    return new ChatResponse("{\"action\":\"finish\"}", "stub", TokenUsage.ZERO, 1L, "stop");
                }
                return new ChatResponse("{\"decision\":\"ABSTAIN\",\"claims\":[],\"unaddressed_gaps\":[],\"abstain_reason\":\"test\"}",
                        "stub", TokenUsage.ZERO, 1L, "stop");
            }
            public String model() { return "stub"; }
        };
        var base = HybridOnlinePipelineConfig.defaults();
        var cfg = new HybridOnlinePipelineConfig(
                base.abstainRerankThreshold(), base.minPassageRerankScore(), base.candidateLimit(),
                4, 1, base.catalogueVersion(), base.defaultReferenceRevision(),
                base.qualificationPublishingConstraintEnabled(), true,
                2, false, base.maxPackedEvidenceChars(),
                base.rerankRelativeDropRatio(), base.rrfFallbackRelativeFloor(), base.rrfFallbackMaxPassages(),
                base.maxTotalPromptTokens(), base.reservedOutputTokens(), true,
                base.abstainGrayZoneMinTop1(), base.abstainGrayZoneMinTop2(), true);
        var factory = new HybridOnlineRuleAgentFactory(retriever, chat, cfg,
                "stub-embedding", "stub-rerank", e -> true,
                RuleAgentProviderCallBudget.unlimited(), RuleAgentTokenBudget.unlimited(),
                crossRef, port);
        try (var store = new RuleAgentTaskStore(executorQueue::add, factory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                repository, ReliabilityConfig.defaults())) {
            store.create(owner, new CreateTask("2025级什么时候打印最终版课表？", UUID.randomUUID()));
            drainQueue();
            assertThat(plannerCalls.get())
                    .as("Expected initial single-page planner call before supplement introduced cross-page group")
                    .isEqualTo(1);
            for (var req : requests) {
                boolean hasG1 = req.userPrompt().contains("合成补查跨页第一段");
                boolean hasG2 = req.userPrompt().contains("合成补查跨页第二段");
                assertThat(hasG1)
                        .as("Planner/answer ChatRequest must never contain half of a cross-page group (g1 without g2)")
                        .isEqualTo(hasG2);
            }
        }
    }

    @Test
    void versionConflictPreLlmInterceptionResumesWithForcedReRetrieveAndAuditTrail() throws Exception {
        RulePassage p2022 = passage(
                SRC_2022, "cohort_credit_policy", "2022.9.1", List.of("2022"), "第三十一条",
                "第三十一条 2022级全日制本科生每学期总修读学分上限为20学分，毕业总学分要求160学分。", 0.91);
        RulePassage p2024 = passage(
                SRC_2024, "cohort_credit_policy", "2024.9.1", List.of("2024"), "第三十一条",
                "第三十一条 2024级全日制本科生每学期总修读学分上限为24学分，毕业总学分要求155学分。", 0.90);

        List<RuleRetrievalRequest> capturedRequests = new ArrayList<>();
        RuleRetrievalPort retriever = req -> {
            capturedRequests.add(req);
            if (req.cohort() == null) {
                return new TimedRetrievalResult(
                        new RuleRetrievalResult(
                                List.of(p2022, p2024),
                                List.of(new VersionConflict("cohort_credit_policy", List.of("2022.9.1", "2024.9.1"), List.of("2022", "2024"))),
                                true, true, true, false, null),
                        12L, 35L);
            }
            return new TimedRetrievalResult(
                    new RuleRetrievalResult(List.of(p2024), List.of(), true, true, true, false, null),
                    9L, 28L);
        };

        AtomicInteger chatCalls = new AtomicInteger();
        RuleChatClient chatClient = new RuleChatClient() {
            @Override
            public ChatResponse complete(ChatRequest req) {
                chatCalls.incrementAndGet();
                return new ChatResponse("""
                        {
                          "decision":"ANSWER",
                          "claims":[{
                            "statement":"2024级全日制本科生每学期总修读学分上限为24学分，毕业总学分要求155学分。",
                            "spanIds":["P1-S1"]
                          }],
                          "unaddressed_gaps":[]
                        }
                        """, "qwen-plus", new TokenUsage(420, 68, 488), 310L, "stop");
            }

            @Override
            public String model() {
                return "qwen-plus";
            }
        };

        var factory = new HybridOnlineRuleAgentFactory(
                retriever, chatClient, HybridOnlinePipelineConfig.defaults(),
                "qwen3.7-text-embedding-flash", "qwen3.7-text-rerank");

        try (var store = new RuleAgentTaskStore(
                executorQueue::add, factory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                repository, ReliabilityConfig.defaults())) {
            var created = store.create(owner, new CreateTask("本科生每学期总修读学分上限是多少？", UUID.randomUUID()));
            drainQueue();

            TaskSnapshot waiting = store.snapshot(owner, created.taskId());
            assertThat(waiting.taskStatus()).isEqualTo(TaskStatus.WAITING_USER);
            assertThat(waiting.runState()).isEqualTo(AgentRunState.INCOMPLETE);
            assertThat(waiting.continuationToken()).isNotNull();
            assertThat(waiting.execution().modelAttemptCount()).isZero();
            assertThat(waiting.execution().answerSource()).isEqualTo(AnswerSource.VERIFIED_RULE_ONLY);
            assertThat(waiting.result().items().getFirst().clarification()).singleElement()
                    .satisfies(c -> {
                        assertThat(c.conditionId()).isEqualTo("cohort");
                        assertThat(c.allowedValues()).containsExactlyInAnyOrder("2022", "2024");
                    });
            assertThat(waiting.result().items().getFirst().issues())
                    .anyMatch(i -> i.kind() == IssueKind.CONFLICT && i.reasonCode() == ReasonCode.UNRESOLVED_CONFLICT);
            assertThat(waiting.result().evidenceRelations())
                    .filteredOn(r -> r.role() == EvidenceRole.CONFLICT)
                    .hasSize(2);
            assertThat(chatCalls.get()).isZero();

            for (var unsafe : List.of("我不是2024级", "2024届", "2022级还是2024级", "2022级或者2024")) {
                assertThatThrownBy(() -> store.message(owner, created.taskId(),
                        new Message(unsafe, waiting.continuationToken(), waiting.version(), UUID.randomUUID())))
                        .isInstanceOfSatisfying(RuleAgentTaskStore.Failure.class, ex ->
                                assertThat(ex.code).isEqualTo(RuleAgentTaskStore.Code.NEEDS_CONFIRMATION));
            }
            // 两位入学年份同样要触发全新检索。
            store.message(owner, created.taskId(),
                    new Message("我是24级", waiting.continuationToken(), waiting.version(), UUID.randomUUID()));
            drainQueue();

            TaskSnapshot resolved = store.snapshot(owner, created.taskId());
            assertThat(resolved.taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            assertThat(resolved.runState()).isEqualTo(AgentRunState.SUCCEEDED);
            assertThat(resolved.execution().answerSource()).isEqualTo(AnswerSource.LIVE_AGENT);
            assertThat(resolved.result().items().getFirst().claims()).singleElement()
                    .satisfies(c -> assertThat(c.text()).contains("24学分").doesNotContain("20学分"));

            assertThat(capturedRequests).hasSize(2);
            assertThat(capturedRequests.get(0).cohort()).isNull();
            assertThat(capturedRequests.get(1).cohort()).isEqualTo("2024");
            assertThat(capturedRequests.get(1).query()).contains("2024级");

            List<AuditEvent> events = store.auditEvents(created.taskId());
            assertThat(events).extracting(AuditEvent::eventType)
                    .containsExactly(
                            "TASK_CREATED", "TASK_CLAIMED", "TASK_WAITING_USER",
                            "TASK_CLARIFICATION_RESUMED", "TASK_CLAIMED", "RE_RETRIEVE", "TASK_COMPLETED");

            AuditEvent reRetrieveEvent = events.stream()
                    .filter(e -> "RE_RETRIEVE".equals(e.eventType()))
                    .findFirst().orElseThrow();
            assertThat(reRetrieveEvent.detailJson()).contains("\"cohortFilter\":\"2024\"");

            AuditEvent completedEvent = events.getLast();
            assertThat(completedEvent.tokenUsageJson()).contains("\"total_tokens\":488").contains("qwen-plus");
            JsonNode detailNode = JSON.readTree(completedEvent.detailJson());
            assertThat(detailNode.path("re_retrieved").asBoolean()).isTrue();
            assertThat(detailNode.path("retrieval_ms").asLong()).isEqualTo(9L);
            assertThat(detailNode.path("rerank_ms").asLong()).isEqualTo(28L);
            assertThat(detailNode.path("llm_ms").asLong()).isEqualTo(310L);
            assertThat(detailNode.path("verifier_passed").asBoolean()).isTrue();
        }
    }

    @Test
    void hybridSlotClarificationTriggersOnlyWhenMissingCourseTypeBranchesAndSkipsWhenDeclared() {
        RulePassage pubElective = passage(
                SRC_ACADEMIC, "student_handbook_public_elective", "2025.9.2", List.of("ALL"), "第十八条",
                "第十八条 公共选修课原则上不组织期初补考，考核不合格且未取得学分者需重新选课或按规定重修。", 0.89);
        RulePassage requiredRetake = passage(
                SRC_ACADEMIC, "student_handbook_academic", "2025.9.2", List.of("ALL"), "第二十四条",
                "第二十四条 必修课与专业选修课考核不合格者应当参加重修；首次考核不合格未违纪可参加期初免费补考。", 0.87);

        RuleRetrievalPort retriever = req -> {
            if (req.query().contains("公共选修课")) {
                return new TimedRetrievalResult(
                        new RuleRetrievalResult(List.of(pubElective), List.of(), true, true, true, false, null),
                        8L, 20L);
            }
            return new TimedRetrievalResult(
                    new RuleRetrievalResult(List.of(pubElective, requiredRetake), List.of(), true, true, true, false, null),
                    10L, 22L);
        };

        AtomicInteger chatCalls = new AtomicInteger();
        RuleChatClient chatClient = new RuleChatClient() {
            @Override
            public ChatResponse complete(ChatRequest req) {
                chatCalls.incrementAndGet();
                return new ChatResponse("""
                        {
                          "decision":"ANSWER",
                          "claims":[{
                            "statement":"公共选修课不组织期初补考，考核不合格需重新选课或按规定重修。",
                            "spanIds":["P1-S1"]
                          }],
                          "unaddressed_gaps":[]
                        }
                        """, "qwen-plus", new TokenUsage(300, 50, 350), 200L, "stop");
            }

            @Override
            public String model() {
                return "qwen-plus";
            }
        };

        var factory = new HybridOnlineRuleAgentFactory(
                retriever, chatClient, HybridOnlinePipelineConfig.defaults(),
                "qwen3.7-text-embedding-flash", "qwen3.7-text-rerank");

        try (var store = new RuleAgentTaskStore(
                executorQueue::add, factory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                repository, ReliabilityConfig.defaults())) {
            // 1. 缺课程性质 -> WAITING_USER 追问 -> 回复 "公共选修课" -> 强制 RE_RETRIEVE -> RESOLVED
            var ambiguous = store.create(owner, new CreateTask("选修课挂科能不能补考", UUID.randomUUID()));
            drainQueue();
            TaskSnapshot wait = store.snapshot(owner, ambiguous.taskId());
            assertThat(wait.taskStatus()).isEqualTo(TaskStatus.WAITING_USER);
            assertThat(wait.result().items().getFirst().clarification().getFirst().conditionId())
                    .isEqualTo("courseType");
            assertThat(chatCalls.get()).isZero();

            store.message(owner, ambiguous.taskId(),
                    new Message("公共选修课", wait.continuationToken(), wait.version(), UUID.randomUUID()));
            drainQueue();
            TaskSnapshot done = store.snapshot(owner, ambiguous.taskId());
            assertThat(done.taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            assertThat(chatCalls.get()).isEqualTo(1);
            assertThat(store.auditEvents(ambiguous.taskId()))
                    .extracting(AuditEvent::eventType)
                    .contains("RE_RETRIEVE");

            // 2. 首问已明确声明课程性质 -> 禁止过度追问，单轮直接进入生成解决
            var explicit = store.create(owner, new CreateTask("公共选修课挂科能补考吗", UUID.randomUUID()));
            drainQueue();
            TaskSnapshot explicitDone = store.snapshot(owner, explicit.taskId());
            assertThat(explicitDone.taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            assertThat(chatCalls.get()).isEqualTo(2);

            // 3. 回归 Bug A："选修课挂科能不能办理缓考或者重修？"不得将"办理缓考"误判为已办缓考而掩盖课程性质分叉
            var deferralEligibility = store.create(owner, new CreateTask("选修课挂科能不能办理缓考或者重修？", UUID.randomUUID()));
            drainQueue();
            TaskSnapshot deferralWait = store.snapshot(owner, deferralEligibility.taskId());
            assertThat(deferralWait.taskStatus()).isEqualTo(TaskStatus.WAITING_USER);
            assertThat(deferralWait.result().items().getFirst().clarification().getFirst().conditionId())
                    .isEqualTo("courseType");
            assertThat(chatCalls.get()).isEqualTo(2);

            // 4. 回归 Bug B：逗号从句带修饰语的单一明确主体问句（如"公选课考砸没及格，下学期初学校会组织免费补考吗？"）应单轮直答
            var colloquialExplicit = store.create(owner, new CreateTask("公选课考砸没及格，下学期初学校会组织免费补考吗？", UUID.randomUUID()));
            drainQueue();
            TaskSnapshot colloquialDone = store.snapshot(owner, colloquialExplicit.taskId());
            assertThat(colloquialDone.taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            assertThat(chatCalls.get()).isEqualTo(3);

            // 5. 反向安全边界：含无关其它课程名或否定词时绝不能误提取 courseType=PUBLIC
            var otherSubject = HybridSlotGapAnalyzer.extract("我公选课没过，体育课能重修吗");
            var negatedSubject = HybridSlotGapAnalyzer.extract("不是公选课能缓考吗");
            assertThat(otherSubject.declaredConditions()).doesNotContainKey("courseType");
            assertThat(negatedSubject.declaredConditions()).doesNotContainKey("courseType");
        }
    }

    @Test
    void lowRerankScoreFastAbstainsWithoutCallingLlm() {
        RulePassage weak = passage(
                SRC_ACADEMIC, "student_handbook_academic", "2025.9.2", List.of("ALL"), "第二条",
                "第二条 本规定适用于仲恺农业工程学院普通全日制本科学生。", 0.74999);
        RuleRetrievalPort retriever = req -> new TimedRetrievalResult(
                new RuleRetrievalResult(List.of(weak), List.of(), true, true, true, false, null),
                5L, 15L);

        AtomicInteger chatCalls = new AtomicInteger();
        RuleChatClient neverCalled = new RuleChatClient() {
            @Override
            public ChatResponse complete(ChatRequest req) {
                chatCalls.incrementAndGet();
                throw new AssertionError("低相关性拒答门槛触发时严禁调用大模型");
            }

            @Override
            public String model() {
                return "qwen-plus";
            }
        };

        var factory = new HybridOnlineRuleAgentFactory(
                retriever, neverCalled, HybridOnlinePipelineConfig.defaults(),
                "qwen3.7-text-embedding-flash", "qwen3.7-text-rerank");

        try (var store = new RuleAgentTaskStore(
                executorQueue::add, factory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                repository, ReliabilityConfig.defaults())) {
            var created = store.create(owner, new CreateTask("校外租房水电补贴能报销多少？", UUID.randomUUID()));
            drainQueue();
            TaskSnapshot snap = store.snapshot(owner, created.taskId());
            assertThat(snap.taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            assertThat(snap.runState()).isEqualTo(AgentRunState.INCOMPLETE);
            assertThat(snap.execution().modelAttemptCount()).isZero();
            assertThat(snap.execution().answerSource()).isEqualTo(AnswerSource.NONE);
            assertThat(snap.result().items().getFirst().claims()).isEmpty();
            assertThat(snap.result().items().getFirst().issues()).singleElement()
                    .satisfies(i -> assertThat(i.kind()).isEqualTo(IssueKind.DATA_GAP));
            assertThat(chatCalls.get()).isZero();
        }
    }

    @Test
    void rerankThresholdEqualityKeepsEvidenceAndPassageFloorCanBeDisabled() {
        String question = "无故旷考怎么处理？";
        RulePassage top = passage(SRC_ACADEMIC, "academic", "2025.9.2", List.of("ALL"), "第二十三条",
                "第二十三条 旷考课程成绩以零分记入成绩档案。", 0.75);
        RulePassage atFloor = passage(SRC_ACADEMIC, "academic", "2025.9.2", List.of("ALL"), "第二十四条",
                "第二十四条 不得参加正常补考。", 0.30);
        RulePassage belowFloor = passage(SRC_ACADEMIC, "academic", "2025.9.2", List.of("ALL"), "第二十五条",
                "第二十五条 登记入学后的学费。", 0.29999);
        var request = new RuleAgentRunner.Input(owner, UUID.randomUUID(), 2, question,
                List.of(new RuleAgentRunner.Question("q1", question)), Map.of());
        AtomicReference<String> prompt = new AtomicReference<>();
        RuleChatClient chat = new RuleChatClient() {
            @Override
            public ChatResponse complete(ChatRequest request) {
                prompt.set(request.userPrompt());
                return new ChatResponse("""
                        {"decision":"ANSWER","claims":[{"statement":"旷考成绩记零分。",
                        "spanIds":["P1-S1"]}],
                        "unaddressed_gaps":[]}
                        """, "stub", TokenUsage.ZERO, 0L, "stop");
            }

            @Override
            public String model() {
                return "stub";
            }
        };
        RuleRetrievalPort retrieval = q -> new TimedRetrievalResult(new RuleRetrievalResult(
                List.of(top, atFloor, belowFloor), List.of(), true, true, true, false, null), 1, 1);

        var filtered = new HybridOnlineRuleAgentPipeline(
                retrieval, chat, HybridOnlinePipelineConfig.defaults(), "stub", "stub");
        assertThat(filtered.run(AgentRunContext.create(question), request).snapshot().runState()).isEqualTo(AgentRunState.SUCCEEDED);
        assertThat(prompt.get()).contains(atFloor.content()).doesNotContain(belowFloor.content());

        var rollback = new HybridOnlineRuleAgentPipeline(
                retrieval, chat, HybridOnlinePipelineConfig.defaults(0.18, 0.0), "stub", "stub");
        rollback.run(AgentRunContext.create(question), request);
        assertThat(prompt.get()).contains(atFloor.content(), belowFloor.content());
    }

    @Test
    void layer1VerifierBlocksFabricatedCitationAndTriggersOneBoundedRewriteSuccess() {
        RulePassage p1 = passage(
                SRC_ACADEMIC, "student_handbook_academic", "2025.9.2", List.of("ALL"), "第二十三条",
                "第二十三条 学生无故不参加期末考试或考试迟到超过规定时间未入场的，按旷考认定；旷考课程成绩以零分记入成绩档案，不得参加正常补考。", 0.93);
        RuleRetrievalPort retriever = req -> new TimedRetrievalResult(
                new RuleRetrievalResult(List.of(p1), List.of(), true, true, true, false, null),
                6L, 18L);

        AtomicInteger attemptCounter = new AtomicInteger();
        AtomicReference<String> secondPrompt = new AtomicReference<>();
        RuleChatClient chatClient = new RuleChatClient() {
            @Override
            public ChatResponse complete(ChatRequest req) {
                int round = attemptCounter.incrementAndGet();
                if (round == 1) {
                    // 第一轮编造句段 ID，必须触发同轮重写
                    return new ChatResponse("""
                            {
                              "decision":"ANSWER",
                              "claims":[{
                                "statement":"按第九十九条规定，旷考直接扣10学分。",
                                "spanIds":["P1-S99"]
                              }],
                              "unaddressed_gaps":[]
                            }
                            """, "qwen-plus", new TokenUsage(200, 40, 240), 150L, "stop");
                }
                secondPrompt.set(req.userPrompt());
                return new ChatResponse("""
                        {
                          "decision":"ANSWER",
                          "claims":[{
                            "statement":"学生无故不参加期末考试按旷考认定，成绩以零分记入档案且不得参加正常补考。",
                            "spanIds":["P1-S1","P1-S2"]
                          }],
                          "unaddressed_gaps":[]
                        }
                        """, "qwen-plus", new TokenUsage(280, 45, 325), 170L, "stop");
            }

            @Override
            public String model() {
                return "qwen-plus";
            }
        };

        var factory = new HybridOnlineRuleAgentFactory(
                retriever, chatClient, HybridOnlinePipelineConfig.defaults(),
                "qwen3.7-text-embedding-flash", "qwen3.7-text-rerank");

        try (var store = new RuleAgentTaskStore(
                executorQueue::add, factory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                repository, ReliabilityConfig.defaults())) {
            var created = store.create(owner, new CreateTask("无故旷考怎么处理？", UUID.randomUUID()));
            drainQueue();

            TaskSnapshot snap = store.snapshot(owner, created.taskId());
            assertThat(snap.taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            assertThat(snap.execution().modelAttemptCount()).isEqualTo(2);
            assertThat(snap.result().items().getFirst().claims()).singleElement()
                    .satisfies(c -> assertThat(c.text()).contains("零分").doesNotContain("第九十九条"));
            assertThat(secondPrompt.get()).contains("UNKNOWN_SPAN_ID");

            List<AuditEvent> events = store.auditEvents(created.taskId());
            assertThat(events).extracting(AuditEvent::eventType)
                    .containsExactly("TASK_CREATED", "TASK_CLAIMED", "VERIFICATION_RETRY", "TASK_COMPLETED");
            AuditEvent completed = events.getLast();
            assertThat(completed.tokenUsageJson()).contains("\"total_tokens\":565");
        }
    }

    @Test
    void persistentVerificationFailureAndLlmTimeoutTriggerFailSafeWithRawClausesOnly() {
        RulePassage p1 = passage(
                SRC_2024, "cohort_credit_policy", "2024.9.1", List.of("2024"), "第三十一条",
                "第三十一条 2024级全日制本科生每学期总修读学分上限为24学分，毕业总学分要求155学分。", 0.92);
        RulePassage p2022 = passage(
                SRC_2022, "cohort_credit_policy", "2022.9.1", List.of("2022"), "第三十一条",
                "第三十一条 2022级全日制本科生每学期总修读学分上限为20学分，毕业总学分要求160学分。", 0.41);
        RuleRetrievalPort retriever = req -> new TimedRetrievalResult(
                new RuleRetrievalResult(List.of(p1, p2022), List.of(), true, true, true, false, null),
                7L, 19L);

        // Case 1: 两次均尝试跨年级混引 -> Fail-Safe 降级，仅展示原文，禁止输出未核实结论
        RuleChatClient persistentlyHallucinating = new RuleChatClient() {
            @Override
            public ChatResponse complete(ChatRequest req) {
                return new ChatResponse("""
                        {
                          "decision":"ANSWER",
                          "claims":[{
                            "statement":"2024级每学期最多修20学分。",
                            "spanIds":["P2-S1"]
                          }],
                          "unaddressed_gaps":[]
                        }
                        """, "qwen-plus", new TokenUsage(120, 30, 150), 90L, "stop");
            }

            @Override
            public String model() {
                return "qwen-plus";
            }
        };

        var factoryFailVerify = new HybridOnlineRuleAgentFactory(
                retriever, persistentlyHallucinating, HybridOnlinePipelineConfig.defaults(),
                "qwen3.7-text-embedding-flash", "qwen3.7-text-rerank");

        // Case 2: 上游模型 TIMEOUT -> 同样 Fail-Safe 安全降级并附关联原文
        RuleChatClient timeoutClient = new RuleChatClient() {
            @Override
            public ChatResponse complete(ChatRequest req) {
                throw new ChatClientException(ErrorKind.TIMEOUT, "timeout");
            }

            @Override
            public String model() {
                return "qwen-plus";
            }
        };
        var factoryTimeout = new HybridOnlineRuleAgentFactory(
                retriever, timeoutClient, HybridOnlinePipelineConfig.defaults(),
                "qwen3.7-text-embedding-flash", "qwen3.7-text-rerank");

        try (var store1 = new RuleAgentTaskStore(
                executorQueue::add, factoryFailVerify, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                repository, ReliabilityConfig.defaults());
             var store2 = new RuleAgentTaskStore(
                     executorQueue::add, factoryTimeout, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                     repository, ReliabilityConfig.defaults())) {

            var t1 = store1.create(owner, new CreateTask("2024级每学期最多修读多少学分？", UUID.randomUUID()));
            drainQueue();
            TaskSnapshot failSnap1 = store1.snapshot(owner, t1.taskId());
            assertThat(failSnap1.taskStatus()).isEqualTo(TaskStatus.FAILED);
            assertThat(failSnap1.runState()).isEqualTo(AgentRunState.FAILED);
            assertThat(failSnap1.execution().answerSource()).isEqualTo(AnswerSource.VERIFIED_RULE_ONLY);
            assertThat(failSnap1.result().items().getFirst().claims()).isEmpty();
            assertThat(failSnap1.result().items().getFirst().issues()).singleElement()
                    .satisfies(i -> {
                        assertThat(i.kind()).isEqualTo(IssueKind.PROCESSING_FAILURE);
                        assertThat(i.reasonCode()).isEqualTo(ReasonCode.INVALID_MODEL_RESPONSE);
                    });
            assertThat(failSnap1.result().evidence()).isNotEmpty();
            assertThat(failSnap1.result().evidenceRelations())
                    .allSatisfy(r -> assertThat(r.role()).isEqualTo(EvidenceRole.SCOPE));
            assertThat(store1.auditEvents(t1.taskId()))
                    .extracting(AuditEvent::eventType)
                    .containsExactly("TASK_CREATED", "TASK_CLAIMED", "VERIFICATION_RETRY", "FAIL_SAFE_DEGRADED", "TASK_FAILED");

            var t2 = store2.create(owner, new CreateTask("2024级每学期最多修读多少学分？", UUID.randomUUID()));
            drainQueue();
            TaskSnapshot failSnap2 = store2.snapshot(owner, t2.taskId());
            assertThat(failSnap2.taskStatus()).isEqualTo(TaskStatus.FAILED);
            assertThat(failSnap2.execution().answerSource()).isEqualTo(AnswerSource.VERIFIED_RULE_ONLY);
            assertThat(failSnap2.result().items().getFirst().issues().getFirst().reasonCode())
                    .isEqualTo(ReasonCode.MODEL_TIMEOUT);
            assertThat(store2.auditEvents(t2.taskId()))
                    .extracting(AuditEvent::eventType)
                    .containsExactly("TASK_CREATED", "TASK_CLAIMED", "FAIL_SAFE_DEGRADED", "TASK_FAILED");
        }
    }

    @Test
    void layer1VerifierDirectInvariantsCoverWhitespaceAndUngroundedClauseNumbers() {
        RulePassage p1 = passage(
                SRC_ACADEMIC, "student_handbook_academic", "2025.9.2", List.of("ALL"), "第二十六条",
                "第二十六条 学生每门课程无故缺课累计达到或超过该课程教学时数三分之一者，\n任课教师应当报请开课学院审核并取消期末考试资格。",
                0.95);
        RulePassage p2 = passage(
                SRC_ACADEMIC, "student_handbook_academic", "2025.9.2", List.of("ALL"), "第二十四条",
                "第二十四条 必修课考核不合格者应当重修。但有下列情形之一的除外：一、免修。",
                0.60);

        // 1. 空白/换行无关逐字对齐必须还原精确原始 UTF-16 跨度
        var wsAligned = DeterministicCitationVerifier.verify("""
                {
                  "decision":"ANSWER",
                  "claims":[{
                    "statement":"第二十六条规定无故缺课达到或超过三分之一将取消期末考试资格。",
                    "citations":[{"passage_id":"P1","clause_no":"第26条","quote":"无故缺课累计达到或超过该课程教学时数三分之一者， 任课教师应当报请开课学院审核并取消期末考试资格。"}]
                  }],
                  "unaddressed_gaps":[]
                }
                """, java.util.Map.of("P1", p1, "P2", p2), null);
        assertThat(wsAligned.passed()).isTrue();
        var cited = wsAligned.verifiedClaims().getFirst().citations().getFirst();
        assertThat(p1.content().substring(cited.startInclusive(), cited.endExclusive()))
                .isEqualTo(cited.verbatimQuote());
        assertThat(cited.endExclusive() - cited.startInclusive()).isEqualTo(cited.verbatimQuote().length());

        // 2. 结论中夹带所引 P1 未支撑的第二十八条（UNGROUNDED_CLAUSE_REFERENCE）必须拦截
        var ungroundedClause = DeterministicCitationVerifier.verify("""
                {
                  "decision":"ANSWER",
                  "claims":[{
                    "statement":"根据第二十六条和第28条，缺课超过三分之一取消考试资格。",
                    "citations":[{"passage_id":"P1","clause_no":"第二十六条","quote":"无故缺课累计达到或超过该课程教学时数三分之一者"}]
                  }],
                  "unaddressed_gaps":[]
                }
                """, java.util.Map.of("P1", p1, "P2", p2), null);
        assertThat(ungroundedClause.passed()).isFalse();
        assertThat(ungroundedClause.violations())
                .anyMatch(v -> v.code() == DeterministicCitationVerifier.ViolationCode.UNGROUNDED_CLAUSE_REFERENCE);
    }

    @Test
    void spanBackfillAcrossMultipleSpansAndPassagesProducesExactV3EvidenceAndDeduplicatesSharedSpans() {
        String s1 = "第二十一条 因病休学期满申请复学的学生，应当在学期开学前两周内提交复学申请。";
        String s2 = "\n因病休学者须同时提交二级甲等以上医院出具的康复诊断证明，经校医院复查合格后方可办理。";
        String s3 = "\n逾期两周未办理复学手续且未申请继续休学者，按自动退学处理。";
        String p2s1 = "第二十二条 复学学生原则上编入原专业下一年级学习，原专业停办的可转入相近专业。";
        String p2s2 = "\n教务处审核批准复学后，学生应在规定期限内完成选课与报到注册手续。";
        RulePassage p1 = passage(
                SRC_ACADEMIC, "student_handbook_academic", "2025.9.2", List.of("ALL"), "第二十一条",
                s1 + s2 + s3, 0.94);
        RulePassage p2 = passage(
                SRC_ACADEMIC, "student_handbook_academic", "2025.9.2", List.of("ALL"), "第二十二条",
                p2s1 + p2s2, 0.86);

        RuleRetrievalPort retriever = req -> new TimedRetrievalResult(
                new RuleRetrievalResult(List.of(p1, p2), List.of(), true, true, true, false, null),
                7L, 18L);

        AtomicReference<String> capturedUserPrompt = new AtomicReference<>();
        RuleChatClient chatClient = new RuleChatClient() {
            @Override
            public ChatResponse complete(ChatRequest req) {
                capturedUserPrompt.set(req.userPrompt());
                // c1 乱序跨段并引用 P2-S2，c2 复用 P2-S2 并引出非相邻 P1-S3，验证合并、共享去重与 v3 偏移精确性。
                return new ChatResponse("""
                        {
                          "decision":"ANSWER",
                          "claims":[
                            {
                              "statement":"因病休学期满申请复学须在开学前两周内提交申请及二级甲等以上医院康复证明，经校医院复查合格并完成选课注册。",
                              "spanIds":["P1-S2","P1-S1","P2-S2"]
                            },
                            {
                              "statement":"批准复学后须按期完成选课注册，逾期两周未办理且未申请继续休学者按自动退学处理。",
                              "spanIds":["P2-S2","P1-S3"]
                            }
                          ],
                          "unaddressed_gaps":[]
                        }
                        """, "qwen-plus", new TokenUsage(360, 80, 440), 180L, "stop");
            }

            @Override
            public String model() {
                return "qwen-plus";
            }
        };

        var factory = new HybridOnlineRuleAgentFactory(
                retriever, chatClient, HybridOnlinePipelineConfig.defaults(),
                "qwen3.7-text-embedding-flash", "qwen3.7-text-rerank");

        try (var store = new RuleAgentTaskStore(
                executorQueue::add, factory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                repository, ReliabilityConfig.defaults())) {
            var created = store.create(owner, new CreateTask("休学期满申请复学需要提交哪些材料，逾期未办理会怎么处理？", UUID.randomUUID()));
            drainQueue();

            TaskSnapshot snap = store.snapshot(owner, created.taskId());
            assertThat(capturedUserPrompt.get())
                    .contains("[P1-S1]", "[P1-S2]", "[P1-S3]", "[P2-S1]", "[P2-S2]");
            assertThat(snap.taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            assertThat(snap.runState()).isEqualTo(AgentRunState.SUCCEEDED);
            assertThat(snap.execution().modelAttemptCount()).isEqualTo(1);
            assertThat(snap.result().coverage()).isEqualTo(Coverage.COMPLETE);
            assertThat(snap.result().items().getFirst().claims()).hasSize(2);

            assertThat(snap.result().evidence()).satisfiesExactly(
                    e1 -> {
                        assertThat(e1.id()).isEqualTo("e1");
                        assertThat(e1.chunkId()).isEqualTo(p1.chunkId());
                        assertThat(e1.quote()).isEqualTo(s1 + s2);
                        assertThat(e1.startInclusive()).isZero();
                        assertThat(e1.endExclusive()).isEqualTo((s1 + s2).length());
                        assertThat(e1.checksum()).isEqualTo(p1.contentChecksum());
                    },
                    e2 -> {
                        assertThat(e2.id()).isEqualTo("e2");
                        assertThat(e2.chunkId()).isEqualTo(p2.chunkId());
                        assertThat(e2.quote()).isEqualTo(p2s2);
                        assertThat(e2.startInclusive()).isEqualTo(p2.content().indexOf(p2s2));
                        assertThat(e2.endExclusive()).isEqualTo(p2.content().length());
                        assertThat(e2.checksum()).isEqualTo(p2.contentChecksum());
                    },
                    e3 -> {
                        assertThat(e3.id()).isEqualTo("e3");
                        assertThat(e3.chunkId()).isEqualTo(p1.chunkId());
                        assertThat(e3.quote()).isEqualTo(s3);
                        assertThat(e3.startInclusive()).isEqualTo(p1.content().indexOf(s3));
                        assertThat(e3.endExclusive()).isEqualTo(p1.content().length());
                        assertThat(e3.checksum()).isEqualTo(p1.contentChecksum());
                    });

            assertThat(snap.result().evidenceRelations()).extracting(
                    r -> r.evidenceId() + ":" + r.role().name() + ":" + r.targetId())
                    .containsExactly("e1:CLAIM:c1", "e2:CLAIM:c1", "e2:CLAIM:c2", "e3:CLAIM:c2");
        }
    }

    @Test
    void missedExamWithoutLiteralKuangKaoTriggersAssessmentClarificationAndMissingCitationsRetryGuidesUnaddressedGaps() {
        RulePassage absentRule = passage(
                SRC_ACADEMIC, "zhku_student_handbook_2025", "2025.9.2", List.of("ALL"), "第四十五条",
                "第四十五条 未在规定时间内办理缓考手续或缓考申请未获批准而参加考核的，按缺考处理，该课程考核成绩记为“0”分。",
                0.88);
        RulePassage makeupRule = passage(
                SRC_ACADEMIC, "zhku_student_handbook_2025", "2025.9.2", List.of("ALL"), "第十六条",
                "第十六条 缺考或补考不及格者只能重修，不能再参加补考。", 0.85);

        List<RuleRetrievalRequest> capturedRequests = new ArrayList<>();
        RuleRetrievalPort retriever = req -> {
            capturedRequests.add(req);
            return new TimedRetrievalResult(
                    new RuleRetrievalResult(List.of(absentRule, makeupRule), List.of(), true, true, true, false, null),
                    9L, 21L);
        };

        AtomicInteger attemptCounter = new AtomicInteger();
        AtomicReference<String> retryPrompt = new AtomicReference<>();
        RuleChatClient chatClient = new RuleChatClient() {
            @Override
            public ChatResponse complete(ChatRequest req) {
                int round = attemptCounter.incrementAndGet();
                if (round == 1) {
                    return new ChatResponse("""
                            {
                              "decision":"ANSWER",
                              "claims":[
                                {
                                  "statement":"未在规定时间内办理缓考手续按缺考处理，成绩记为“0”分。",
                                  "spanIds":["P1-S1"]
                                },
                                {
                                  "statement":"缺考后续奖学金扣分细则以学院通知为准。",
                                  "spanIds":[]
                                }
                              ],
                              "unaddressed_gaps":[]
                            }
                            """, "qwen-plus", new TokenUsage(240, 60, 300), 120L, "stop");
                }
                retryPrompt.set(req.userPrompt());
                return new ChatResponse("""
                        {
                          "decision":"ANSWER",
                          "claims":[
                            {
                              "statement":"未办理缓考手续直接缺考按0分记，且只能重修不能参加补考。",
                              "spanIds":["P1-S1","P2-S1"]
                            }
                          ],
                          "unaddressed_gaps":["未提供奖学金扣分条款"]
                        }
                        """, "qwen-plus", new TokenUsage(310, 70, 380), 140L, "stop");
            }

            @Override
            public String model() {
                return "qwen-plus";
            }
        };

        var factory = new HybridOnlineRuleAgentFactory(
                retriever, chatClient, HybridOnlinePipelineConfig.defaults(),
                "qwen3.7-text-embedding-flash", "qwen3-rerank");

        try (var store = new RuleAgentTaskStore(
                executorQueue::add, factory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                repository, ReliabilityConfig.defaults())) {
            var created = store.create(owner, new CreateTask("我这次没去参加期末考试，会被怎么处理？", UUID.randomUUID()));
            drainQueue();

            TaskSnapshot waiting = store.snapshot(owner, created.taskId());
            assertThat(waiting.taskStatus()).isEqualTo(TaskStatus.WAITING_USER);
            assertThat(waiting.result().items().getFirst().clarification()).singleElement()
                    .satisfies(c -> assertThat(c.conditionId()).isEqualTo("assessmentStatus"));
            assertThat(attemptCounter.get()).isZero();

            store.message(owner, created.taskId(),
                    new Message("无故缺考", waiting.continuationToken(), waiting.version(), UUID.randomUUID()));
            drainQueue();

            TaskSnapshot done = store.snapshot(owner, created.taskId());
            assertThat(done.taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            assertThat(done.result().coverage()).isEqualTo(Coverage.PARTIAL);
            assertThat(done.execution().modelAttemptCount()).isEqualTo(2);
            assertThat(capturedRequests).hasSize(2);
            assertThat(capturedRequests.get(1).query()).contains("缺考").contains("旷考");
            assertThat(retryPrompt.get()).contains("MISSING_CITATIONS").contains("unaddressed_gaps");
            assertThat(store.auditEvents(created.taskId()))
                    .extracting(AuditEvent::eventType)
                    .containsExactly(
                            "TASK_CREATED", "TASK_CLAIMED", "TASK_WAITING_USER",
                            "TASK_CLARIFICATION_RESUMED", "TASK_CLAIMED", "RE_RETRIEVE",
                            "VERIFICATION_RETRY", "TASK_COMPLETED");
        }
    }

    @Test
    void observabilityDetailJsonTokenDedupAndInterceptStagesArePersistedWithoutBodyLeak() throws Exception {
        String bodyText1 = "第二十三条 学生无故不参加期末考试按旷考认定，成绩以零分记入成绩档案，不得参加正常补考。";
        String bodyText2 = "第二十四条 必修课考核不合格应当参加重修。";
        RulePassage p1 = passage(
                SRC_ACADEMIC, "student_handbook_academic", "2025.9.2", List.of("ALL"), "第二十三条", bodyText1, 0.94);
        RulePassage p2 = passage(
                SRC_ACADEMIC, "student_handbook_academic", "2025.9.2", List.of("ALL"), "第二十四条", bodyText2, 0.52);
        RulePassage weak = passage(
                SRC_ACADEMIC, "student_handbook_academic", "2025.9.2", List.of("ALL"), "第二条",
                "第二条 本规定适用于全日制普通本科学生。", 0.07);

        RetrievalTelemetry richTelemetry = new RetrievalTelemetry(
                42L, 11L, 7L, 5L, 2L,
                18, 12, 9,
                "text-embedding-v4", 19, 19,
                "qwen3-rerank", 160, 0, 160,
                java.util.Map.of(
                        p1.chunkId(), new CandidateScore(0.1125, 9.45),
                        p2.chunkId(), new CandidateScore(0.2890, 4.10)));

        RuleRetrievalPort retriever = req -> {
            String q = req.query();
            if (q.contains("全空")) {
                return new TimedRetrievalResult(
                        new RuleRetrievalResult(List.of(), List.of(), true, true, false, false, null),
                        6L, 0L,
                        new RetrievalTelemetry(15L, 3L, 2L, 1L, 0L, 0, 0, 0, "text-embedding-v4", 12, 12, null, 0, 0, 0, java.util.Map.of()));
            }
            if (q.contains("双路故障")) {
                return new TimedRetrievalResult(
                        new RuleRetrievalResult(List.of(), List.of(), false, false, false, true, "TIMEOUT"),
                        8L, 0L,
                        new RetrievalTelemetry(5L, 0L, 0L, 0L, 0L, 0, 0, 0, null, 0, 0, null, 0, 0, 0, java.util.Map.of()));
            }
            if (q.contains("低分拒答")) {
                return new TimedRetrievalResult(
                        new RuleRetrievalResult(List.of(weak), List.of(), true, true, true, false, "FALLBACK_MODEL:qwen3-rerank"),
                        9L, 33L,
                        new RetrievalTelemetry(20L, 4L, 3L, 2L, 1L, 4, 2, 1, "text-embedding-v4", 14, 14, "qwen3-rerank", 90, 0, 90,
                                java.util.Map.of(weak.chunkId(), new CandidateScore(0.61, 1.2))));
            }
            return new TimedRetrievalResult(
                    new RuleRetrievalResult(List.of(p1, p2), List.of(), true, true, true, false, "FALLBACK_MODEL:qwen3-rerank"),
                    65L, 110L, richTelemetry);
        };

        AtomicInteger retryChatSeq = new AtomicInteger();
        RuleChatClient chatClient = new RuleChatClient() {
            @Override
            public ChatResponse complete(ChatRequest req) {
                if (req.userPrompt().contains("模型拒答")) {
                    return new ChatResponse("""
                            {"decision":"ABSTAIN","claims":[],"unaddressed_gaps":[],"abstain_reason":"未覆盖校外事项"}
                            """, "qwen-plus-latest", new TokenUsage(180, 25, 205), 140L, "stop");
                }
                if (req.userPrompt().contains("持续失败")) {
                    return new ChatResponse("""
                            {"decision":"ANSWER","claims":[{"statement":"编造第九十九条","spanIds":["P1-S99"]}],"unaddressed_gaps":[]}
                            """, "qwen-plus-latest", new TokenUsage(100, 20, 120), 80L, "stop");
                }
                int seq = retryChatSeq.incrementAndGet();
                if (seq == 1) {
                    return new ChatResponse("""
                            {"decision":"ANSWER","claims":[{"statement":"第九十九条编造","spanIds":["P1-S99"]}],"unaddressed_gaps":[]}
                            """, "qwen-plus-2025-07-28", new TokenUsage(210, 40, 250), 130L, "stop");
                }
                return new ChatResponse("""
                        {
                          "decision":"ANSWER",
                          "claims":[{
                            "statement":"学生无故不参加期末考试按旷考认定，成绩以零分记入成绩档案，不得参加正常补考。",
                            "spanIds":["P1-S1"]
                          }],
                          "unaddressed_gaps":[]
                        }
                        """, "qwen-plus-2025-07-28", new TokenUsage(290, 50, 340), 160L, "stop");
            }

            @Override
            public String model() {
                return "qwen-plus";
            }
        };

        var factory = new HybridOnlineRuleAgentFactory(
                retriever, chatClient, HybridOnlinePipelineConfig.defaults(),
                "qwen3.7-text-embedding-flash", "qwen3.7-text-rerank");

        try (var store = new RuleAgentTaskStore(
                executorQueue::add, factory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                repository, ReliabilityConfig.defaults())) {

            // 1. 重写后通过（COMPLETED_WITH_EVIDENCE）：验证子阶段耗时、候选得分、无正文泄露、三模型账本与增量去重
            var retryTask = store.create(owner, new CreateTask("无故旷考怎么处理？", UUID.randomUUID()));
            drainQueue();
            List<AuditEvent> retryEvents = store.auditEvents(retryTask.taskId());
            AuditEvent retryEv = retryEvents.stream().filter(e -> "VERIFICATION_RETRY".equals(e.eventType())).findFirst().orElseThrow();
            AuditEvent doneEv = retryEvents.getLast();

            // VERIFICATION_RETRY 只记第 1 次尝试增量（250），不含累计汇总字段
            JsonNode retryTu = JSON.readTree(retryEv.tokenUsageJson());
            assertThat(retryTu.path("scope").asText()).isEqualTo("attempt_delta");
            assertThat(retryTu.path("stage").asText()).isEqualTo("chat_attempt_1");
            assertThat(retryTu.path("model").asText()).isEqualTo("qwen-plus-2025-07-28");
            assertThat(retryTu.path("total_tokens").asInt()).isEqualTo(250);
            assertThat(retryTu.has("grand_total_tokens")).isFalse();
            assertThat(retryTu.has("chat_total_tokens")).isFalse();

            // TASK_COMPLETED 记 turn_summary（590 chat + 19 embed + 160 rerank = 769），且记录实际运行模型名
            JsonNode doneTu = JSON.readTree(doneEv.tokenUsageJson());
            assertThat(doneTu.path("scope").asText()).isEqualTo("turn_summary");
            assertThat(doneTu.path("total_tokens").asInt()).isEqualTo(590);
            assertThat(doneTu.path("chat_prompt_tokens").asInt()).isEqualTo(500);
            assertThat(doneTu.path("chat_completion_tokens").asInt()).isEqualTo(90);
            assertThat(doneTu.path("chat_total_tokens").asInt()).isEqualTo(590);
            assertThat(doneTu.path("embedding_tokens").asInt()).isEqualTo(19);
            assertThat(doneTu.path("rerank_tokens").asInt()).isEqualTo(160);
            assertThat(doneTu.path("grand_total_tokens").asInt()).isEqualTo(769);
            assertThat(doneTu.path("chat_model").asText()).isEqualTo("qwen-plus-2025-07-28");
            assertThat(doneTu.path("embedding_model").asText()).isEqualTo("text-embedding-v4");
            assertThat(doneTu.path("rerank_model").asText()).isEqualTo("qwen3-rerank");
            assertThat(doneTu.path("calls")).hasSize(4);
            int callsSum = 0;
            for (JsonNode c : doneTu.path("calls")) {
                callsSum += c.path("total_tokens").asInt();
            }
            assertThat(callsSum).isEqualTo(769);

            // 跨全部审计事件按 grand_total_tokens / chat_total_tokens 累加绝不重复计费
            int allEventsGrandSum = 0;
            int allEventsChatSum = 0;
            for (AuditEvent ev : retryEvents) {
                if (ev.tokenUsageJson() != null) {
                    JsonNode node = JSON.readTree(ev.tokenUsageJson());
                    allEventsGrandSum += node.path("grand_total_tokens").asInt(0);
                    allEventsChatSum += node.path("chat_total_tokens").asInt(0);
                }
            }
            assertThat(allEventsGrandSum).isEqualTo(769);
            assertThat(allEventsChatSum).isEqualTo(590);

            JsonNode detail = JSON.readTree(doneEv.detailJson());
            assertThat(detail.path("intercept_stage").asText()).isEqualTo("COMPLETED_WITH_EVIDENCE");
            assertThat(detail.path("slot_analyze_ms").asLong()).isGreaterThanOrEqualTo(0L);
            assertThat(detail.path("embedding_ms").asLong()).isEqualTo(42L);
            assertThat(detail.path("vector_sql_ms").asLong()).isEqualTo(11L);
            assertThat(detail.path("lexical_sql_ms").asLong()).isEqualTo(7L);
            assertThat(detail.path("rrf_parent_ms").asLong()).isEqualTo(5L);
            assertThat(detail.path("conflict_detect_ms").asLong()).isGreaterThanOrEqualTo(2L);
            assertThat(detail.path("vector_candidate_count").asInt()).isEqualTo(18);
            assertThat(detail.path("lexical_candidate_count").asInt()).isEqualTo(12);
            assertThat(detail.path("fused_parent_count").asInt()).isEqualTo(9);
            assertThat(detail.path("retrieval_availability").path("vectorAvailable").asBoolean()).isTrue();
            assertThat(detail.path("retrieval_availability").path("rerankApplied").asBoolean()).isTrue();
            assertThat(detail.path("context_chars").asInt()).isEqualTo(bodyText1.length() + bodyText2.length());
            assertThat(detail.path("adopted_evidence_chars").asInt()).isEqualTo(bodyText1.length());
            assertThat(detail.path("coverage").asText()).isEqualTo("COMPLETE");
            assertThat(detail.path("issue_kinds")).isEmpty();
            assertThat(detail.path("issue_reason_codes")).isEmpty();

            JsonNode topK = detail.path("top_k_candidates");
            assertThat(topK).hasSize(2);
            assertThat(topK.get(0).path("chunkId").asText()).isEqualTo(p1.chunkId().toString());
            assertThat(topK.get(0).path("cosineDistance").asDouble()).isCloseTo(0.1125, within(1e-6));
            assertThat(topK.get(0).path("lexicalScore").asDouble()).isCloseTo(9.45, within(1e-6));
            assertThat(topK.get(0).path("rerankScore").asDouble()).isCloseTo(0.94, within(1e-6));
            assertThat(topK.get(0).path("adopted").asBoolean()).isTrue();
            assertThat(topK.get(1).path("adopted").asBoolean()).isFalse();
            // 严禁写入条款正文文本
            assertThat(topK.toString()).doesNotContain("按旷考认定").doesNotContain("不得参加正常补考").doesNotContain("content").doesNotContain("quote");

            // 2. 验证各个拦截分支的显式 intercept_stage 与零重复计费（Fail-Safe）
            var emptyTask = store.create(owner, new CreateTask("全空检索问题", UUID.randomUUID()));
            var degradedTask = store.create(owner, new CreateTask("双路故障问题", UUID.randomUUID()));
            var lowRerankTask = store.create(owner, new CreateTask("低分拒答问题", UUID.randomUUID()));
            var llmAbstainTask = store.create(owner, new CreateTask("模型拒答问题", UUID.randomUUID()));
            var failSafeTask = store.create(owner, new CreateTask("持续失败问题", UUID.randomUUID()));
            drainQueue();

            assertThat(JSON.readTree(store.auditEvents(emptyTask.taskId()).getLast().detailJson())
                    .path("intercept_stage").asText()).isEqualTo("FAST_ABSTAIN_EMPTY");
            assertThat(JSON.readTree(store.auditEvents(degradedTask.taskId()).getLast().detailJson())
                    .path("intercept_stage").asText()).isEqualTo("RETRIEVAL_FULLY_DEGRADED");
            assertThat(JSON.readTree(store.auditEvents(lowRerankTask.taskId()).getLast().detailJson())
                    .path("intercept_stage").asText()).isEqualTo("FAST_ABSTAIN_LOW_RERANK");
            assertThat(JSON.readTree(store.auditEvents(llmAbstainTask.taskId()).getLast().detailJson())
                    .path("intercept_stage").asText()).isEqualTo("LLM_ABSTAIN");

            List<AuditEvent> failEvents = store.auditEvents(failSafeTask.taskId());
            AuditEvent failSafeDiag = failEvents.stream().filter(e -> "FAIL_SAFE_DEGRADED".equals(e.eventType())).findFirst().orElseThrow();
            assertThat(failSafeDiag.tokenUsageJson())
                    .as("FAIL_SAFE_DEGRADED 诊断事件不得重复写入累计 Token，防止与 TASK_FAILED 双重计费")
                    .isNull();
            AuditEvent taskFailedEv = failEvents.getLast();
            assertThat(JSON.readTree(taskFailedEv.detailJson()).path("intercept_stage").asText())
                    .isEqualTo("FAIL_SAFE_DEGRADED");
            assertThat(JSON.readTree(taskFailedEv.tokenUsageJson()).path("chat_total_tokens").asInt()).isEqualTo(240);
        }
    }

    @Test
    void allFivePipelineSnapshotsSerializeCleanlyForFrontendV3Contract() throws Exception {
        RulePassage p2022 = passage(
                SRC_2022, "cohort_credit_policy", "2022.9.1", List.of("2022"), "第三十一条",
                "第三十一条 2022级全日制本科生每学期总修读学分上限为20学分，毕业总学分要求160学分。", 0.91);
        RulePassage p2024 = passage(
                SRC_2024, "cohort_credit_policy", "2024.9.1", List.of("2024"), "第三十一条",
                "第三十一条 2024级全日制本科生每学期总修读学分上限为24学分，毕业总学分要求155学分。", 0.90);
        RulePassage pPublic = passage(
                SRC_ACADEMIC, "student_handbook_public_elective", "2025.9.2", List.of("ALL"), "第十八条",
                "第十八条 公共选修课不办理缓考，成绩不合格者不安排重修。专业选修课成绩不合格者可申请重修学习。", 0.89);
        RulePassage pRequired = passage(
                SRC_ACADEMIC, "student_handbook_academic", "2025.9.2", List.of("ALL"), "第二十二条",
                "第二十二条 公共选修课原则上不单独组织期初补考；必修课与专业选修课首次考核不合格且未违纪者，可参加下学期初组织的一次免费补考。", 0.88);
        RulePassage pWeak = passage(
                SRC_ACADEMIC, "student_handbook_academic", "2025.9.2", List.of("ALL"), "第二条",
                "第二条 所有全日制普通本科学生都必须按人才培养方案要求参加选修课学习。", 0.08);
        RulePassage pFailSafe = passage(
                SRC_2024, "cohort_2024_special_rules", "2024.9.1", List.of("2024"), "第四十一条",
                " 第四十一条 2024级卓越农林实验班学生须在第3学期前选定校内外双导师并完成不少于4学分的产教融合实践模块。", 0.92);

        RuleRetrievalPort retriever = req -> {
            String q = req.query();
            if (q.contains("学分上限") && req.cohort() == null) {
                return new TimedRetrievalResult(
                        new RuleRetrievalResult(
                                List.of(p2022, p2024),
                                List.of(new VersionConflict("cohort_credit_policy", List.of("2022.9.1", "2024.9.1"), List.of("2022", "2024"))),
                                true, true, true, false, null),
                        10L, 25L);
            }
            if (q.contains("选修课挂科")) {
                return new TimedRetrievalResult(
                        new RuleRetrievalResult(List.of(pPublic, pRequired), List.of(), true, true, true, false, null),
                        9L, 22L);
            }
            if (q.contains("校外租房")) {
                return new TimedRetrievalResult(
                        new RuleRetrievalResult(List.of(pWeak), List.of(), true, true, true, false, null),
                        5L, 12L);
            }
            if (q.contains("双导师")) {
                return new TimedRetrievalResult(
                        new RuleRetrievalResult(List.of(pFailSafe), List.of(), true, true, true, false, null),
                        7L, 18L);
            }
            return new TimedRetrievalResult(
                    new RuleRetrievalResult(List.of(p2024, pRequired), List.of(), true, true, true, false, null),
                    11L, 30L);
        };

        RuleChatClient chatClient = new RuleChatClient() {
            @Override
            public ChatResponse complete(ChatRequest req) {
                if (req.userPrompt().contains("双导师")) {
                    throw new ChatClientException(ErrorKind.TIMEOUT, "simulated timeout");
                }
                return new ChatResponse("""
                        {
                          "decision":"ANSWER",
                          "claims":[
                            {
                              "statement":"2024级全日制本科生每学期总修读学分上限为24学分。",
                              "spanIds":["P1-S1"]
                            },
                            {
                              "statement":"必修课首次考核不合格且未违纪者，可参加下学期初组织的一次免费补考。",
                              "spanIds":["P2-S1"]
                            }
                          ],
                          "unaddressed_gaps":[]
                        }
                        """, "qwen-plus", new TokenUsage(320, 75, 395), 210L, "stop");
            }

            @Override
            public String model() {
                return "qwen-plus";
            }
        };

        var factory = new HybridOnlineRuleAgentFactory(
                retriever, chatClient, HybridOnlinePipelineConfig.defaults(),
                "qwen3.7-text-embedding-flash", "qwen3.7-text-rerank");

        List<TaskSnapshot> snapshots = new ArrayList<>();
        try (var store = new RuleAgentTaskStore(
                executorQueue::add, factory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                repository, ReliabilityConfig.defaults())) {
            // 1. WAITING_USER (pre-LLM VersionConflict)
            var tConflict = store.create(owner, new CreateTask("本科生每学期总修读学分上限是多少？", UUID.randomUUID()));
            drainQueue();
            TaskSnapshot conflictWait = store.snapshot(owner, tConflict.taskId());
            assertThat(conflictWait.taskStatus()).isEqualTo(TaskStatus.WAITING_USER);
            snapshots.add(conflictWait);

            // 2. WAITING_USER (hybrid slot gap)
            var tSlot = store.create(owner, new CreateTask("选修课挂科怎么处理？", UUID.randomUUID()));
            drainQueue();
            TaskSnapshot slotWait = store.snapshot(owner, tSlot.taskId());
            assertThat(slotWait.taskStatus()).isEqualTo(TaskStatus.WAITING_USER);
            snapshots.add(slotWait);

            // 3. RESOLVED (Layer-1 verified multi-evidence answer with when map)
            var tAnswer = store.create(owner, new CreateTask("2024级本科生必修课挂科补考和学分上限怎么算？", UUID.randomUUID()));
            drainQueue();
            TaskSnapshot verifiedAnswer = store.snapshot(owner, tAnswer.taskId());
            assertThat(verifiedAnswer.taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            assertThat(verifiedAnswer.result().coverage()).isEqualTo(Coverage.COMPLETE);
            assertThat(verifiedAnswer.result().evidence()).hasSize(2);
            assertThat(verifiedAnswer.result().items().getFirst().claims().getFirst().when())
                    .containsEntry("cohort", "2024")
                    .containsEntry("courseType", "REQUIRED");
            snapshots.add(verifiedAnswer);

            // 4. RESOLVED (fast low-rerank abstain)
            var tAbstain = store.create(owner, new CreateTask("校外租房水电补贴怎么报销？", UUID.randomUUID()));
            drainQueue();
            TaskSnapshot abstainSnap = store.snapshot(owner, tAbstain.taskId());
            assertThat(abstainSnap.taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            assertThat(abstainSnap.result().coverage()).isEqualTo(Coverage.NONE);
            snapshots.add(abstainSnap);

            // 5. FAILED (Fail-Safe with raw clauses attached via EvidenceRole.SCOPE + leading whitespace preserved)
            var tFailSafe = store.create(owner, new CreateTask("2024级卓越农林实验班双导师怎么安排？", UUID.randomUUID()));
            drainQueue();
            TaskSnapshot failSafeSnap = store.snapshot(owner, tFailSafe.taskId());
            assertThat(failSafeSnap.taskStatus()).isEqualTo(TaskStatus.FAILED);
            assertThat(failSafeSnap.result().evidence()).singleElement()
                    .satisfies(e -> assertThat(pFailSafe.content().substring((int) e.startInclusive(), (int) e.endExclusive()))
                            .isEqualTo(e.quote()));
            snapshots.add(failSafeSnap);
        }

        // 与 RuleAgentTaskController 使用一致的 Jackson 配置序列化，并支持导出给前端 JS v3 契约校验
        ObjectMapper controllerMapper = JsonMapper.builder()
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .build();
        String serialized = controllerMapper.writerWithDefaultPrettyPrinter().writeValueAsString(snapshots);
        JsonNode root = JSON.readTree(serialized);
        assertThat(root.isArray()).isTrue();
        assertThat(root).hasSize(5);

        String exportPath = System.getProperty("zhku.pr3.exportContractSnapshots");
        if (exportPath != null && !exportPath.isBlank()) {
            Path target = Path.of(exportPath);
            if (target.getParent() != null) {
                Files.createDirectories(target.getParent());
            }
            Files.writeString(target, serialized + "\n", StandardCharsets.UTF_8);
        }
    }

    @Test
    void evidenceGapAndWeakClarificationCloseoutsKeepSchemaV3EnvelopeSeparateFromAuditMetadata() throws Exception {
        RulePassage procedure = passage(
                SRC_ACADEMIC, "student_handbook_academic", "2025.9.2", List.of("ALL"), "第四十七条",
                "第四十七条 在课程开设学期第二周内通过教务管理系统申请重修。", 0.93);
        RuleRetrievalPort retriever = req -> new TimedRetrievalResult(
                new RuleRetrievalResult(List.of(procedure), List.of(), true, true, true, false, null),
                5L, 12L);

        RuleChatClient chatClient = new RuleChatClient() {
            @Override
            public ChatResponse complete(ChatRequest req) {
                if (req.userPrompt().contains("报名网址")) {
                    // 显式缺口：无引文 claim 只能进入 unaddressed_gaps/Issue，不得进入 wire envelope 的 claims。
                    return new ChatResponse("""
                            {
                              "decision":"ANSWER",
                              "claims":[{
                                "conclusion_type":"EVIDENCE_GAP",
                                "applicability_condition":"",
                                "statement":"现有片段未提供报名页面网址。",
                                "spanIds":[]
                              }],
                              "unaddressed_gaps":[]
                            }
                            """, "stub", new TokenUsage(120, 20, 140), 60L, "stop");
                }
                // 无分叉句段的弱澄清：两次核验都被拒后必须收口为证据缺口，而不是让学生停在等待态。
                return new ChatResponse("""
                        {
                          "decision":"NEED_CLARIFICATION",
                          "claims":[],
                          "unaddressed_gaps":[],
                          "clarification":{
                            "condition_id":"assessmentStatus",
                            "question":"请确认您的考核状态？",
                            "allowed_values":["正常参加考试但首次未通过","无故缺考"],
                            "spanIds":[]
                          }
                        }
                        """, "stub", new TokenUsage(110, 18, 128), 55L, "stop");
            }

            @Override
            public String model() {
                return "stub";
            }
        };

        var factory = new HybridOnlineRuleAgentFactory(
                retriever, chatClient, HybridOnlinePipelineConfig.defaults(),
                "qwen3.7-text-embedding-flash", "qwen3.7-text-rerank");

        try (var store = new RuleAgentTaskStore(
                executorQueue::add, factory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                repository, ReliabilityConfig.defaults())) {
            var gapTask = store.create(owner, new CreateTask("校内课程重修报名网址是什么？", UUID.randomUUID()));
            var weakTask = store.create(owner, new CreateTask("我的专业必修课挂科了，还能补考吗？", UUID.randomUUID()));
            drainQueue();

            TaskSnapshot gap = store.snapshot(owner, gapTask.taskId());
            assertThat(gap.schemaVersion()).isEqualTo(3);
            assertThat(gap.taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            assertThat(gap.result().coverage()).isEqualTo(Coverage.NONE);
            assertThat(gap.result().items().getFirst().claims()).isEmpty();
            assertThat(gap.result().items().getFirst().clarification()).isEmpty();
            assertThat(gap.result().evidence()).isEmpty();
            assertThat(gap.result().items().getFirst().issues()).singleElement().satisfies(issue -> {
                assertThat(issue.kind()).isEqualTo(IssueKind.DATA_GAP);
                assertThat(issue.reasonCode()).isEqualTo(ReasonCode.REVIEWED_FACT_COVERAGE_GAP);
                assertThat(issue.message())
                        .isEqualTo(HybridOnlineRuleAgentPipeline.TEMPLATE_EVIDENCE_GAP_ABSTAIN)
                        .doesNotContain("报名页面网址");
            });
            JsonNode gapDetail = JSON.readTree(store.auditEvents(gapTask.taskId()).getLast().detailJson());
            assertThat(gapDetail.path("intercept_stage").asText()).isEqualTo("EVIDENCE_GAP_ABSTAIN");
            assertThat(gapDetail.path("evidence_gap_count").asInt()).isEqualTo(1);
            assertThat(gapDetail.path("conclusion_types").toString()).contains("EVIDENCE_GAP");
            assertThat(gapDetail.path("model_raw_evidence_gaps").toString()).contains("报名页面网址");
            assertThat(gapDetail.path("qualification_guard_enabled").asBoolean()).isTrue();

            TaskSnapshot weak = store.snapshot(owner, weakTask.taskId());
            assertThat(weak.schemaVersion()).isEqualTo(3);
            assertThat(weak.taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            assertThat(weak.result().coverage()).isEqualTo(Coverage.NONE);
            assertThat(weak.result().items().getFirst().claims()).isEmpty();
            assertThat(weak.result().items().getFirst().clarification()).isEmpty();
            assertThat(weak.result().items().getFirst().issues()).singleElement().satisfies(issue -> {
                assertThat(issue.kind()).isEqualTo(IssueKind.DATA_GAP);
                assertThat(issue.reasonCode()).isEqualTo(ReasonCode.REVIEWED_FACT_COVERAGE_GAP);
            });
            List<AuditEvent> weakEvents = store.auditEvents(weakTask.taskId());
            assertThat(weakEvents).extracting(AuditEvent::eventType)
                    .containsExactly("TASK_CREATED", "TASK_CLAIMED", "VERIFICATION_RETRY", "TASK_COMPLETED");
            JsonNode weakDetail = JSON.readTree(weakEvents.getLast().detailJson());
            assertThat(weakDetail.path("intercept_stage").asText()).isEqualTo("WEAK_CLARIFICATION_TO_EVIDENCE_GAP");
            assertThat(weakDetail.path("clarification_downgraded_to_evidence_gap").asBoolean()).isTrue();

            // 审计元数据只落在 detail_json，禁止改写 schemaVersion=3 的 wire envelope 结构。
            for (TaskSnapshot snapshot : List.of(gap, weak)) {
                JsonNode wire = JSON.readTree(JSON.writeValueAsString(snapshot));
                assertThat(wire.path("schemaVersion").asInt()).isEqualTo(3);
                assertThat(wire.path("result").path("coverage").asText()).isEqualTo("NONE");
                assertThat(wire.path("result").path("evidence")).isEmpty();
                assertThat(wire.path("result").path("items").get(0).path("clarification")).isEmpty();
                assertThat(wire.path("result").path("items").get(0).path("claims")).isEmpty();
                assertThat(wire.toString())
                        .doesNotContain("clarification_downgraded_to_evidence_gap")
                        .doesNotContain("intercept_stage")
                        .doesNotContain("evidence_gap_count");
            }
        }
    }

    @Test
    void modelClarificationEvidenceUsesVerifiedSpanCoordinatesBeyondTheFirstTwoPassages() throws Exception {
        // 澄清追问的 Evidence 必须来自模型实际引用并通过核验的句段；若沿用 passages.limit(2)，
        // 会把无关的前两条候选当成追问依据发布给学生，引用坐标也会全部错位。
        RulePassage filler = passage(
                SRC_ACADEMIC, "student_handbook_academic", "2025.9.2", List.of("ALL"), "第二十三条",
                "第二十三条 学生无故不参加期末考试按旷考认定。", 0.92);
        RulePassage secondFiller = passage(
                SRC_ACADEMIC, "student_handbook_academic", "2025.9.2", List.of("ALL"), "第二十六条",
                "第二十六条 学生每门课程缺课累计达到三分之一者取消考试资格。", 0.90);
        RulePassage branching = passage(
                SRC_ACADEMIC, "student_handbook_public_elective", "2025.9.2", List.of("ALL"), "第十八条",
                "第十八条 公共选修课成绩不合格者不安排重修。专业选修课成绩不合格者可申请重修。", 0.88);
        RuleRetrievalPort retriever = req -> new TimedRetrievalResult(
                new RuleRetrievalResult(List.of(filler, secondFiller, branching),
                        List.of(), true, true, true, false, null), 7L, 19L);

        RuleChatClient chatClient = new RuleChatClient() {
            @Override
            public ChatResponse complete(ChatRequest req) {
                return new ChatResponse("""
                        {
                          "decision":"NEED_CLARIFICATION",
                          "claims":[],
                          "unaddressed_gaps":[],
                          "clarification":{
                            "condition_id":"courseType",
                            "question":"请确认您咨询的是公共选修课还是专业选修课？",
                            "allowed_values":["公共选修课","专业选修课"],
                            "spanIds":["P3-S1","P3-S2"]
                          }
                        }
                        """, "stub", new TokenUsage(120, 20, 140), 60L, "stop");
            }

            @Override
            public String model() {
                return "stub";
            }
        };

        var factory = new HybridOnlineRuleAgentFactory(
                retriever, chatClient, HybridOnlinePipelineConfig.defaults(),
                "qwen3.7-text-embedding-flash", "qwen3.7-text-rerank");

        try (var store = new RuleAgentTaskStore(
                executorQueue::add, factory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                repository, ReliabilityConfig.defaults())) {
            var created = store.create(owner, new CreateTask("我的成绩不理想，还能补考吗？", UUID.randomUUID()));
            drainQueue();

            TaskSnapshot waiting = store.snapshot(owner, created.taskId());
            assertThat(waiting.taskStatus()).isEqualTo(TaskStatus.WAITING_USER);
            assertThat(waiting.result().items().getFirst().clarification()).singleElement()
                    .satisfies(c -> {
                        assertThat(c.conditionId()).isEqualTo("courseType");
                        assertThat(c.question()).isEqualTo("公共选修课与专业选修课的适用规定存在差异，请确认您咨询的是公共选修课还是专业选修课。");
                        assertThat(c.allowedValues()).containsExactly("PUBLIC", "PROFESSIONAL");
                    });

            var spans = PassageSpanIndexer.index(Map.of("P3", branching));
            assertThat(waiting.result().evidence()).satisfiesExactly(
                    first -> {
                        assertThat(first.chunkId()).isEqualTo(branching.chunkId());
                        assertThat(first.quote())
                                .isEqualTo(spans.get("P3-S1").text(branching.content()));
                        assertThat(first.startInclusive()).isEqualTo(spans.get("P3-S1").start());
                        assertThat(first.endExclusive()).isEqualTo(spans.get("P3-S1").end());
                    },
                    second -> {
                        assertThat(second.chunkId()).isEqualTo(branching.chunkId());
                        assertThat(second.quote())
                                .isEqualTo(spans.get("P3-S2").text(branching.content()));
                        assertThat(second.startInclusive()).isEqualTo(spans.get("P3-S2").start());
                        assertThat(second.endExclusive()).isEqualTo(spans.get("P3-S2").end());
                    });
            // 未引用的前两条候选不得借澄清关系混入 Evidence。
            assertThat(waiting.result().evidence()).noneMatch(
                    evidence -> evidence.quote().contains(filler.content())
                            || evidence.quote().contains(secondFiller.content()));
        }
    }

    @Test
    void terminalWeakClarificationAuditKeepsFinalRejectionCodes() throws Exception {
        // 重试耗尽时追问会被降级为证据缺口；若审计只保留首轮违规码，复盘会误判最终拒答原因，
        // 因此 detail_json 必须同时记录降级标记和最终轮 UNSUPPORTED_CLARIFICATION。
        RulePassage makeup = passage(
                SRC_ACADEMIC, "student_handbook_academic", "2025.9.2", List.of("ALL"), "第十六条",
                "第十六条 缺考或补考不及格者只能重修，不能再参加补考。", 0.93);
        RuleRetrievalPort retriever = req -> new TimedRetrievalResult(
                new RuleRetrievalResult(List.of(makeup), List.of(), true, true, true, false, null), 5L, 15L);

        AtomicInteger attempts = new AtomicInteger();
        RuleChatClient chatClient = new RuleChatClient() {
            @Override
            public ChatResponse complete(ChatRequest req) {
                int round = attempts.incrementAndGet();
                if (round == 1) {
                    // 首轮重复选项触发 INVALID_CLARIFICATION，确保降级不是由首轮错误直接决定。
                    return new ChatResponse("""
                            {
                              "decision":"NEED_CLARIFICATION",
                              "claims":[],
                              "unaddressed_gaps":[],
                              "clarification":{
                                "condition_id":"courseType",
                                "question":"请确认课程性质？",
                                "allowed_values":["公共选修课","公共选修课"],
                                "spanIds":["P1-S1"]
                              }
                            }
                            """, "stub", new TokenUsage(100, 16, 116), 50L, "stop");
                }
                // 次轮选项合法但所引条文没有课程分叉，只能得到 UNSUPPORTED_CLARIFICATION。
                return new ChatResponse("""
                        {
                          "decision":"NEED_CLARIFICATION",
                          "claims":[],
                          "unaddressed_gaps":[],
                          "clarification":{
                            "condition_id":"courseType",
                            "question":"请确认课程性质？",
                            "allowed_values":["公共选修课","必修课"],
                            "spanIds":["P1-S1"]
                          }
                        }
                        """, "stub", new TokenUsage(105, 17, 122), 52L, "stop");
            }

            @Override
            public String model() {
                return "stub";
            }
        };

        var factory = new HybridOnlineRuleAgentFactory(
                retriever, chatClient, HybridOnlinePipelineConfig.defaults(),
                "qwen3.7-text-embedding-flash", "qwen3.7-text-rerank");

        try (var store = new RuleAgentTaskStore(
                executorQueue::add, factory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                repository, ReliabilityConfig.defaults())) {
            var created = store.create(owner, new CreateTask("我的成绩不理想，还能补考吗？", UUID.randomUUID()));
            drainQueue();

            assertThat(attempts.get()).isEqualTo(2);
            TaskSnapshot snapshot = store.snapshot(owner, created.taskId());
            assertThat(snapshot.taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            assertThat(snapshot.result().coverage()).isEqualTo(Coverage.NONE);
            assertThat(snapshot.result().items().getFirst().clarification()).isEmpty();

            JsonNode detail = JSON.readTree(store.auditEvents(created.taskId()).getLast().detailJson());
            assertThat(detail.path("intercept_stage").asText())
                    .isEqualTo("WEAK_CLARIFICATION_TO_EVIDENCE_GAP");
            assertThat(detail.path("clarification_downgraded_to_evidence_gap").asBoolean()).isTrue();
            List<String> finalCodes = new ArrayList<>();
            detail.path("clarification_downgrade_violation_codes").forEach(node -> finalCodes.add(node.asText()));
            // 只记录末轮违规码，避免把首轮 INVALID_CLARIFICATION 误当成最终拒答原因。
            assertThat(finalCodes).containsExactly("UNSUPPORTED_CLARIFICATION");
        }
    }

    @Test
    void skillsAndDefaultsStaySeparateFromEvidenceAndSurviveJdbcReload() throws Exception {
        String question = "公共选修课有什么学分要求？";
        var requests = new ArrayList<RuleRetrievalRequest>();
        var prompts = new ArrayList<RuleChatClient.ChatRequest>();
        var proof = passage(SRC_ACADEMIC, "credits", "2025.9.2", List.of("ALL"), "第三条",
                "第三条 公共选修课毕业要求为8学分。", 0.95);
        RuleRetrievalPort retriever = request -> {
            requests.add(request);
            return new TimedRetrievalResult(new RuleRetrievalResult(List.of(proof), List.of(),
                    true, true, true, false, null), 1, 1);
        };
        RuleChatClient chat = new RuleChatClient() {
            public String model() { return "offline"; }
            public ChatResponse complete(ChatRequest request) {
                prompts.add(request);
                return new ChatResponse("""
                        {"decision":"ANSWER","claims":[{"statement":"公共选修课毕业要求为8学分。",
                        "spanIds":["P1-S1"]}],"unaddressed_gaps":[]}
                        """, model(), new TokenUsage(10, 1, 11), 1, "stop");
            }
        };
        var factory = new HybridOnlineRuleAgentFactory(retriever, chat, HybridOnlinePipelineConfig.defaults(), "e", "r");
        try (var store = new RuleAgentTaskStore(executorQueue::add, factory, clock, new RuleAgentTaskStore.Limits(128, 32, 512),
                repository, ReliabilityConfig.defaults())) {
            var task = new CreateTask(question, UUID.randomUUID());
            var options = new TaskOptions("2025", "UNDERGRADUATE", "auto");
            var ticket = store.create(owner, task, "memory-key", "memory-trace", options);
            assertThat(store.create(owner, task, "memory-key", "memory-trace", options).duplicate()).isTrue();
            assertThatThrownBy(() -> store.create(owner, task, "memory-key", "memory-trace", TaskOptions.NONE))
                    .isInstanceOfSatisfying(RuleAgentTaskStore.Failure.class,
                            ex -> assertThat(ex.code).isEqualTo(RuleAgentTaskStore.Code.CONFLICT));
            var stored = repository.findTask(owner, ticket.taskId(), clock.instant());
            assertThat(stored.question()).isEqualTo(question);
            assertThat(stored.conditions()).containsEntry("@skill", "elective-credit").containsEntry("@version", "2.0.0");
            drainQueue();
            var result = store.snapshot(owner, ticket.taskId());
            assertThat(result.taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            assertThat(result.result().items().getFirst().claims().getFirst().when())
                    .containsEntry("cohort", "2025").containsEntry("educationLevel", "UNDERGRADUATE")
                    .doesNotContainKeys("@version", "@skill");
            assertThat(requests.getFirst().cohort()).isEqualTo("2025");
            assertThat(requests.getFirst().query()).contains("全日制本科");
            assertThat(prompts.getFirst().systemPrompt()).contains("核对公选课学分").doesNotContain("核对补考与重修");
            assertThat(prompts.getFirst().userPrompt()).doesNotContain("@skill", "核对公选课学分");
            var audit = JSON.readTree(store.auditEvents(ticket.taskId()).getLast().detailJson());
            assertThat(audit.path("skill_id").asText()).isEqualTo("elective-credit");
            assertThat(audit.path("skill_digest").asText()).matches("[0-9a-f]{64}");
            assertThat(audit.path("skill_applied").asBoolean()).isTrue();
            assertThat(audit.path("declared_conditions").has("cohort")).isFalse();
            store.create(owner, new CreateTask(question, UUID.randomUUID()));
            drainQueue();
            assertThat(requests.getLast().cohort()).isNull();
            assertThat(prompts.getLast().systemPrompt()).doesNotContain("核对公选课学分");
            // 同一份合成原文交替运行，统计实际组装的提示预算，不把桩返回的固定 token 当作实测。
            var elapsed = List.of(new ArrayList<Long>(), new ArrayList<Long>());
            long[] estimated = new long[2];
            for (int n = 0; n < 20; n++) {
                int variant = n % 2;
                var request = new CreateTask(question, UUID.randomUUID());
                int before = requests.size();
                long start = System.nanoTime();
                var accepted = store.create(owner, request, request.clientRequestId().toString(), "memory-trace",
                        variant == 0 ? TaskOptions.NONE : options);
                drainQueue();
                var snapshot = store.snapshot(owner, accepted.taskId());
                elapsed.get(variant).add((System.nanoTime() - start) / 1000);
                assertThat(snapshot.taskStatus()).isEqualTo(TaskStatus.RESOLVED);
                assertThat(snapshot.result().evidence().getFirst().sourceId()).isEqualTo(SRC_ACADEMIC);
                assertThat(requests.size() - before).isOne();
                var stats = JSON.readTree(store.auditEvents(accepted.taskId()).getLast().detailJson());
                assertThat(stats.path("verifier_passed").asBoolean()).isTrue();
                estimated[variant] = stats.required("prompt_budget_estimated_tokens").asLong();
            }
            var limited = HybridOnlinePipelineConfig.defaults().withPromptTokenBudget((int) estimated[1] - 1 + 1500, 1500);
            var pipeline = new HybridOnlineRuleAgentPipeline(retriever, chat, limited, "e", "r");
            var input = new RuleAgentRunner.Input(owner, ticket.taskId(), 2, question,
                    List.of(new RuleAgentRunner.Question("q1", question)), stored.conditions());
            var fallback = pipeline.run(AgentRunContext.create(question), input);
            assertThat(fallback.snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            assertThat(prompts.getLast().systemPrompt()).doesNotContain("核对公选课学分");
            assertThat(prompts.getLast().userPrompt()).contains("公共选修课毕业要求为8学分");
            for (int i = 0; i < 2; i++) {
                elapsed.get(i).sort(Long::compare);
                System.out.printf("MEMORY_SKILL variant=%d runs=%d prompt_estimate=%d p50_us=%d%n",
                        i, elapsed.get(i).size(), estimated[i], elapsed.get(i).get(4));
            }
        }
    }

    @Test
    void choicesNeverOverrideTheCurrentSubjectOrInjectArbitraryInstructions() {
        var options = new TaskOptions("2025", "UPGRADE", "auto");
        for (String q : List.of("2024级本科生能补考吗", "帮同学问补考", "2024级和2025级有区别吗")) {
            var stored = new java.util.HashMap<String, String>();
            options.freeze(q, stored);
            assertThat(TaskOptions.Frozen.from(stored).defaults()).isEmpty();
        }
        assertThat(StudentSkills.resolve("auto", "课程没通过后怎么办？").orElseThrow().name()).isEqualTo("exam-retake");
        assertThat(StudentSkills.resolve("auto", "公选课能补考吗").orElseThrow().name()).isEqualTo("exam-retake");
        assertThat(StudentSkills.resolve("auto", "公选课多少学分，挂科怎么补考")).isEmpty();
        assertThat(StudentSkills.resolve("off", "重修")).isEmpty();
        assertThat(StudentSkills.resolve("exam-retake", "公选课").orElseThrow().name()).isEqualTo("exam-retake");
        assertThat(StudentSkills.instructions("exam-retake", "obsolete")).isEmpty();
        assertThatThrownBy(() -> new TaskOptions("2025", null, "../skill")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TaskOptions("abc", null, "off")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void followUpIsBoundToOwnerAndRequeriesFromTypedContext() throws Exception {
        var requests = new ArrayList<RuleRetrievalRequest>();
        var prompts = new ArrayList<RuleChatClient.ChatRequest>();
        RuleRetrievalPort retriever = request -> {
            requests.add(request);
            var text = requests.size() == 1 ? "第三条 允许申请重修。" : "第四条 重修按学分收费。";
            var proof = passage(SRC_ACADEMIC, "retake", "2025.9.2", List.of("ALL"), "重修", text, 0.95);
            return new TimedRetrievalResult(new RuleRetrievalResult(List.of(proof), List.of(),
                    true, true, true, false, null), 1, 1);
        };
        RuleChatClient chat = new RuleChatClient() {
            public String model() { return "offline"; }
            public ChatResponse complete(ChatRequest request) {
                prompts.add(request);
                var claim = requests.size() == 1 ? "允许申请重修。" : "重修按学分收费。";
                return new ChatResponse("""
                        {"decision":"ANSWER","claims":[{"statement":"%s","spanIds":["P1-S1"]}],"unaddressed_gaps":[]}
                        """.formatted(claim), model(), new TokenUsage(10, 1, 11), 1, "stop");
            }
        };
        var factory = new HybridOnlineRuleAgentFactory(retriever, chat, HybridOnlinePipelineConfig.defaults(), "e", "r");
        var now = new AtomicReference<>(clock.instant());
        Clock ticking = new Clock() {
            public Instant instant() { return now.get(); }
            public ZoneId getZone() { return ZoneOffset.UTC; }
            public Clock withZone(ZoneId zone) { throw new UnsupportedOperationException(); }
        };
        try (var store = new RuleAgentTaskStore(executorQueue::add, factory, ticking, RuleAgentTaskStore.DEFAULT_LIMITS,
                repository, ReliabilityConfig.defaults())) {
            var parent = store.create(owner, new CreateTask("我是24级本科生，公选课挂科能申请重修吗？", UUID.randomUUID()),
                    "first", "trace", new TaskOptions("2025", null, "auto"));
            var child = new CreateTask("那要交钱吗？", UUID.randomUUID());
            var options = new TaskOptions("2025", "UPGRADE", "auto", parent.taskId());
            assertThatThrownBy(() -> store.create(owner, child, "next", "trace", options))
                    .isInstanceOfSatisfying(RuleAgentTaskStore.Failure.class, ex ->
                            assertThat(ex.code).isEqualTo(RuleAgentTaskStore.Code.CONFLICT));
            drainQueue();
            assertThat(store.snapshot(owner, parent.taskId()).taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            assertThat(store.studentContext(owner, parent.taskId()).suggestions())
                    .containsExactlyInAnyOrderEntriesOf(Map.of("cohort", "2024", "educationLevel", "UNDERGRADUATE"));
            for (var other : List.of(new Owner(owner.actorId(), UUID.randomUUID()), new Owner(UUID.randomUUID(), owner.sessionNonce()))) {
                assertThatThrownBy(() -> store.studentContext(other, parent.taskId()))
                        .isInstanceOfSatisfying(RuleAgentTaskStore.Failure.class, ex ->
                                assertThat(ex.code).isEqualTo(RuleAgentTaskStore.Code.NOT_AVAILABLE));
                assertThatThrownBy(() -> store.create(other, child, "next", "trace", options))
                        .isInstanceOfSatisfying(RuleAgentTaskStore.Failure.class, ex ->
                                assertThat(ex.code).isEqualTo(RuleAgentTaskStore.Code.NOT_AVAILABLE));
            }
            now.set(clock.instant().plusSeconds(2));
            var next = store.create(owner, child, "next", "trace", options);
            var stored = repository.findTask(owner, next.taskId(), now.get());
            assertThat(stored.question()).isEqualTo(child.question());
            assertThat(stored.conditions()).containsEntry("@skill", "exam-retake")
                    .containsEntry("@cohort", "2024").containsEntry("@educationLevel", "UNDERGRADUATE")
                    .containsEntry("@courseType", "PUBLIC").doesNotContainValue("允许申请重修。");
            drainQueue();
            var result = store.snapshot(owner, next.taskId());
            assertThat(result.taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            assertThat(result.result().items().getFirst().claims().getFirst().when())
                    .containsEntry("cohort", "2024").doesNotContainKeys("@parentTaskId", "@digest", "@topic");
            assertThat(store.studentContext(owner, next.taskId()).parentTaskId()).isEqualTo(parent.taskId());
            assertThat(store.studentContext(owner, next.taskId()).suggestions()).isEmpty();
            assertThat(requests).hasSize(2);
            assertThat(requests.getLast().query()).contains("那要交钱", "重修", "2024级").doesNotContain("我是", "允许申请重修");
            assertThat(requests.getLast().cohort()).isEqualTo("2024");
            assertThat(prompts.getLast().userPrompt()).contains("<conversation_history>", "重修按学分收费")
                    .doesNotContain("我是24级", "允许申请重修", parent.taskId().toString());
            assertThat(prompts.getLast().systemPrompt()).contains("核对补考与重修");
            var audit = JSON.readTree(store.auditEvents(next.taskId()).getLast().detailJson());
            assertThat(audit.path("follow_up").asBoolean()).isTrue();
            assertThat(audit.path("declared_conditions").has("cohort")).isFalse();
            var differentParent = new TaskOptions("2025", "UPGRADE", "auto", next.taskId());
            assertThatThrownBy(() -> store.create(owner, child, "next", "trace", differentParent))
                    .isInstanceOfSatisfying(RuleAgentTaskStore.Failure.class, ex ->
                            assertThat(ex.code).isEqualTo(RuleAgentTaskStore.Code.CONFLICT));
            now.set(repository.findTaskForExecution(parent.taskId()).orElseThrow().expiresAt());
            assertThat(store.create(owner, child, "next", "trace", options).duplicate()).isTrue();
            assertThatThrownBy(() -> store.create(owner, child, "expired", "trace", options))
                    .isInstanceOfSatisfying(RuleAgentTaskStore.Failure.class, ex ->
                            assertThat(ex.code).isEqualTo(RuleAgentTaskStore.Code.EXPIRED));
        }
    }

    private void drainQueue() {
        Runnable job;
        while ((job = executorQueue.poll()) != null) {
            job.run();
        }
    }

    @Test
    void supplementaryRetrievalRequiresCombinedEvidenceAndKeepsPrimaryRankOne() {
        String question = "期末考试如何申请缓考？如果缺考还能参加补考吗？";
        var input = new RuleAgentRunner.Input(owner, UUID.randomUUID(), 2, question,
                List.of(new RuleAgentRunner.Question("q1", question)), Map.of());
        var lead = passage(SRC_ACADEMIC, "exam", "2025.9.2", List.of("ALL"), "第一条",
                "期末考试缓考须于考前申请。旷考记零分。", 0.94);
        var unrelated = passage(SRC_ACADEMIC, "exam", "2025.9.2", List.of("ALL"), "第二条",
                "因缓考缺席的学生参加补考等同于正常考试。", 0.82);
        var focused = passage(SRC_ACADEMIC, "status", "2025.9.2", List.of("ALL"), "第三条",
                "未按规定办理手续的旷考学生不得参加补考。", 0.92);
        var requests = new ArrayList<RuleRetrievalRequest>();
        RuleRetrievalPort retriever = request -> {
            requests.add(request);
            var hits = request.query().equals(question) ? List.of(lead, unrelated) : List.of(lead, focused);
            return new TimedRetrievalResult(new RuleRetrievalResult(
                    hits, List.of(), true, true, true, false, null), 1, 1);
        };
        RuleChatClient chat = new RuleChatClient() {
            @Override
            public ChatResponse complete(ChatRequest request) {
                throw new AssertionError("仅检索模式不应调用生成");
            }

            @Override
            public String model() {
                return "stub";
            }
        };

        var config = new HybridOnlinePipelineConfig(0.75, 0.30, 8, 2, 0, "test", "2025.9.2");
        var baselineTrace = new RuleAgentTraceInspection(true);
        new HybridOnlineRuleAgentPipeline(retriever, chat, config.withSupplementaryRetrieval(false, 0), "stub", "stub")
                .inspect(AgentRunContext.create(question), input, baselineTrace);
        assertThat(requests).hasSize(1);
        assertThat(baselineTrace.effectivePassages()).containsExactly(lead, unrelated);

        requests.clear();
        var trace = new RuleAgentTraceInspection(true);
        new HybridOnlineRuleAgentPipeline(retriever, chat, config, "stub", "stub")
                .inspect(AgentRunContext.create(question), input, trace);
        assertThat(requests).hasSize(2);
        assertThat(requests.getLast().query()).isEqualTo("缓考 如果缺考还能参加补考吗");
        assertThat(requests.getLast().topK()).isEqualTo(2);
        assertThat(trace.effectivePassages()).containsExactly(lead, focused);
    }

    @Test
    void supplementaryVersionsAtRanksSevenAndEightTriggerClarification() {
        String question = "期末考试如何申请缓考？如果缺考还能参加补考吗？";
        var input = new RuleAgentRunner.Input(owner, UUID.randomUUID(), 2, question,
                List.of(new RuleAgentRunner.Question("q1", question)), Map.of());
        List<RulePassage> primary = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            primary.add(passage(SRC_ACADEMIC, "exam", "2025.9.2", List.of("ALL"), "第一条",
                    "期末考试缓考须于考前申请。旷考记零分。", 0.98));
        }
        var older = passage(SRC_2022, "makeup", "2022.9.1", List.of("2022"), "第三条",
                "未按规定办理手续的旷考学生不得参加补考。", 0.92);
        var newer = passage(SRC_ACADEMIC, "makeup", "2025.9.2", List.of("2025"), "第三条",
                "未按规定办理手续的旷考学生经审批可以参加补考。", 0.91);
        RuleRetrievalPort retriever = request -> new TimedRetrievalResult(new RuleRetrievalResult(
                request.query().equals(question) ? primary : List.of(older, newer),
                List.of(), true, true, true, false, null), 1, 1);
        var chat = org.mockito.Mockito.mock(RuleChatClient.class);
        var config = new HybridOnlinePipelineConfig(0.75, 0.30, 16, 8, 0, "test", "2025.9.2");
        var pipeline = new HybridOnlineRuleAgentPipeline(retriever, chat, config, "stub", "stub");
        var trace = new RuleAgentTraceInspection(true);
        pipeline.inspect(AgentRunContext.create(question), input, trace);

        assertThat(trace.effectivePassages().subList(6, 8)).containsExactly(older, newer);
        var outcome = pipeline.run(AgentRunContext.create(question), input);
        assertThat(outcome.snapshot().taskStatus()).isEqualTo(TaskStatus.WAITING_USER);
        org.mockito.Mockito.verify(chat, org.mockito.Mockito.never()).complete(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void supplementaryBudgetRejectsRetriesWithoutSpendingReservedCall() {
        var budget = RuleAgentProviderCallBudget.bounded(4);
        budget.acquire("primary");
        try (var ignored = budget.enterSupplementaryScope(1, 2)) {
            budget.acquire("embedding");
            budget.refundUnused();
            budget.acquire("embedding");
            budget.acquire("retry");
            assertThatThrownBy(() -> budget.acquire("rerank"))
                    .isInstanceOf(RuleAgentProviderCallBudget.ExhaustedException.class);
            assertThat(budget.snapshot().remaining()).isEqualTo(1);
        }
        try (var ignored = budget.enterSupplementaryScope(1, 2)) {
            assertThatThrownBy(() -> budget.acquire("embedding"))
                    .isInstanceOf(RuleAgentProviderCallBudget.ExhaustedException.class);
            assertThat(budget.snapshot().remaining()).isEqualTo(1);
        }
        budget.acquire("chat");
        assertThat(budget.snapshot().consumed()).isEqualTo(4);
        assertThat(budget.snapshot().rejected()).isEqualTo(2);
    }

    @Test
    void expiredSupplementaryWindowKeepsOuterRunAndCallBudgetAvailable() {
        var context = AgentRunContext.create("补检索窗口");
        var budget = RuleAgentProviderCallBudget.bounded(2);
        try (var deadline = new RuleAgentRunDeadline(context, Duration.ofSeconds(30)).start();
             var ignoredBudget = budget.enterSupplementaryScope(1, 2)) {
            try (var ignoredTime = RuleAgentRunDeadline.capWindow(Duration.ofNanos(1))) {
                assertThatThrownBy(() -> RuleAgentRunDeadline.synchronizeAndLimit(Duration.ofSeconds(1), timeout -> {
                    budget.acquire("embedding");
                    return timeout;
                })).isInstanceOf(RuleAgentRunDeadline.SubBudgetExceededException.class);
                assertThat(budget.snapshot().consumed()).isZero();
                RuleAgentRunDeadline.checkActive();
            }
            assertThat(RuleAgentRunDeadline.limit(Duration.ofSeconds(1))).isEqualTo(Duration.ofSeconds(1));
            assertThat(context.isStopRequested()).isFalse();
        }
    }

    @Test
    void packingRetainsEveryConsecutiveExceptionListItem() {
        String question = "如何办理缓考？";
        var source = passage(SRC_ACADEMIC, "exam", "2025.9.2", List.of("ALL"), "第一条",
                "缓考申请有下列情形之一： （一）已提交医院证明。 （二）已提交学院证明；"
                        + "材料已由教务处复核。 （三）已提交考试安排证明。 接下来介绍会议记录流程。", 0.94);
        var labeled = Map.of("P1", source);
        var spans = PassageSpanIndexer.index(labeled);
        var packed = EvidenceContextPacker.pack(question, List.of(), Map.of(), labeled, spans, 1, true);

        assertThat(packed.spans().values()).extracting(span -> span.text(source.content()).strip())
                .containsExactly("缓考申请有下列情形之一：", "（一）已提交医院证明。", "（二）已提交学院证明；",
                        "材料已由教务处复核。", "（三）已提交考试安排证明。");
        assertThat(packed.provisoBudgetOverflow()).isTrue();
    }

    @Test
    void evidencePackingPreservesOriginalExceptionsAndOffsetsAcrossGaps() {
        String question = "如何办理缓考？";
        String opening = "本办法适用于本科生办理缓考。";
        String filler = "此段介绍会议记录和档案归档流程。".repeat(100);
        String exception = "但无故旷考者不得参加正常补考。";
        var source = passage(SRC_ACADEMIC, "exam", "2025.9.2", List.of("ALL"), "第一条",
                opening + filler + exception, 0.94);
        var labeled = Map.of("P1", source);
        var spans = PassageSpanIndexer.index(labeled);
        var subquestions = SubquestionRetrievalPlanner.decompose(question, List.of());
        var baseline = EvidenceContextPacker.pack(question, subquestions, Map.of(), labeled, spans, 600, false);
        var packed = EvidenceContextPacker.pack(question, subquestions, Map.of(), labeled, spans, 600, true);

        assertThat(baseline.spans()).isSameAs(spans);
        assertThat(baseline.packedEvidenceChars()).isEqualTo(source.content().length());
        assertThat(packed.packingApplied()).isTrue();
        assertThat(packed.rawEvidenceChars()).isEqualTo(1629);
        assertThat(packed.packedEvidenceChars()).isEqualTo(589);
        assertThat(packed.preservedProvisoSpanCount()).isEqualTo(1);
        assertThat(packed.droppedSpanCount()).isEqualTo(65);
        assertThat(packed.estimatedPromptTokensSaved()).isEqualTo(693);
        assertThat(packed.provisoBudgetOverflow()).isFalse();
        assertThat(packed.spans().entrySet().iterator().next()).isEqualTo(spans.entrySet().iterator().next());
        assertThat(packed.spans().entrySet().stream().toList().getLast()).isEqualTo(spans.entrySet().stream().toList().getLast());
        assertThat(packed.spans().entrySet().stream().toList().getLast().getValue().text(source.content())).endsWith(exception);
    }

    @ParameterizedTest
    @ValueSource(strings = {"转专业接收计划数公示不少于3个工作日。", "各专业接收计划数需要进行不少于3个工作日的公示。"})
    void rewritesMisattributedNoticeBeforePublishingToStudent(String unsupported) {
        RulePassage source = passage(SRC_ACADEMIC, "student_handbook_academic", "2025.9.2", List.of("ALL"), "第十一条",
                "教务部汇总审核各专业的可接收计划数和复试考核办法等，向全校师生公布。教务部汇总复试通过名单，提交学校本科教学指导委员会审议通过后在学校网站进行公示，公示期不少于 3个工作日。", 0.93);
        RuleRetrievalPort retriever = req -> new TimedRetrievalResult(
                new RuleRetrievalResult(List.of(source), List.of(), true, true, true, false, null), 6L, 18L);
        String corrected = "复试通过名单经审议通过后公示，公示期不少于3个工作日。";
        AtomicInteger attempts = new AtomicInteger();
        RuleChatClient chat = new RuleChatClient() {
            @Override
            public ChatResponse complete(ChatRequest request) {
                String statement = attempts.incrementAndGet() == 1 ? unsupported : corrected;
                return new ChatResponse("""
                        {"decision":"ANSWER","claims":[{"statement":"%s","conclusion_type":"PROCESS_GUIDE",
                        "applicability_condition":"","spanIds":["P1-S1","P1-S2"]}],"unaddressed_gaps":[]}
                        """.formatted(statement), model(), TokenUsage.ZERO, 1L, "stop");
            }

            @Override
            public String model() {
                return "offline";
            }
        };
        var factory = new HybridOnlineRuleAgentFactory(retriever, chat, HybridOnlinePipelineConfig.defaults(),
                "embedding", "rerank");
        try (var store = new RuleAgentTaskStore(executorQueue::add, factory, clock,
                RuleAgentTaskStore.DEFAULT_LIMITS, repository, ReliabilityConfig.defaults())) {
            var task = store.create(owner, new CreateTask("转专业公示期有几天？", UUID.randomUUID()));
            drainQueue();
            TaskSnapshot snapshot = store.snapshot(owner, task.taskId());
            assertThat(snapshot.taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            assertThat(snapshot.result().items().getFirst().claims()).extracting(c -> c.text()).containsExactly(corrected);
            assertThat(snapshot.execution().modelAttemptCount()).isEqualTo(2);
        }
    }

    private static RulePassage passage(
            UUID sourceId,
            String docFamilyId,
            String docVersion,
            List<String> cohorts,
            String clauseNo,
            String content,
            double rerankScore
    ) {
        UUID chunkId = UUID.randomUUID();
        return new RulePassage(
                chunkId,
                chunkId,
                sourceId,
                "学生手册测试",
                docFamilyId,
                docVersion,
                cohorts,
                clauseNo,
                docFamilyId + " > " + clauseNo,
                "第1页",
                1,
                content,
                content,
                sha256(content),
                0.032,
                rerankScore,
                1,
                1);
    }

    private static String sha256(String content) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
