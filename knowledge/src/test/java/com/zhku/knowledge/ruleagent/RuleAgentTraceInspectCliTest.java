package com.zhku.knowledge.ruleagent;

import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.RecallHit;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.RecallInspection;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.TimedRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RulePassageReranker;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.VersionConflict;
import com.zhku.knowledge.ruleagent.RuleAgentTraceInspectCli.Options;
import com.zhku.knowledge.ruleagent.RuleAgentTraceInspectCli.Settings;
import com.zhku.knowledge.ruleagent.RuleChatClient.ChatRequest;
import com.zhku.knowledge.ruleagent.RuleChatClient.ChatResponse;
import com.zhku.knowledge.ruleagent.RuleChatClient.TokenUsage;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RuleAgentTraceInspectCliTest {

    private static final String QUESTION = "因突发重大疾病住院如何补办缓考？";
    private static final String QUOTE = "因突发重大疾病住院并提交医院诊断证明的，可在考后三日内补办缓考。";
    private static final String PARENT_BODY = "第二十三条 " + QUOTE + "\n" + "补充说明。".repeat(1500) + "【父条款原文末尾】";
    private static final String LEAF_TEXT = "诊断子块摘录：" + QUOTE;
    private static final Settings SETTINGS = Settings.onlineDefaults("test-profile");

    @Test
    void fullReportUsesActualPackedPromptsAndRecordsCitationRewrite() {
        RulePassage fused = passage(null);
        RulePassage reranked = fused.withRerankScore(0.92);
        List<ChatRequest> calls = new ArrayList<>();
        RuleChatClient chat = new RuleChatClient() {
            @Override
            public ChatResponse complete(ChatRequest request) {
                calls.add(request);
                String citation = calls.size() == 1 ? "P1-S9999" : "P1-S1";
                return new ChatResponse(answer(citation), "stub", TokenUsage.ZERO, 1L, "stop");
            }

            @Override
            public String model() {
                return "stub";
            }
        };
        String report = RuleAgentTraceInspectCli.inspect(
                Options.parse(new String[]{"--query", QUESTION, "--cohort", "2025级", "--confirmed", "educationLevel=UNDERGRADUATE"}),
                SETTINGS, (request, observer) -> {
                    assertThat(request.cohort()).isEqualTo("2025");
                    assertThat(request.query()).contains(QUESTION, "已补充条件");
                    assertThat(request.candidateLimit()).isEqualTo(32);
                    assertThat(request.topK()).isEqualTo(8);
                    observer.accept(recall(fused));
                    return result(reranked, List.of());
                }, chat);
        assertThat(calls).hasSize(2);
        assertThat(report).containsSubsequence(
                "## 1. 生效配置", "## 2. 双路粗排", "## 3. RRF 与父条款回溯",
                "## 4. 重排分数、拒答与冲突判定", "## 5. 完整 System / User Prompt", "## 6. 最终回答、引用核验与重试");
        assertThat(report).contains("每路 Top 32 → 最终 Top 8", "qwen3.7-text-rerank", "qwen3-rerank",
                fused.matchedChunkId().toString(), "score=0.33", "score=5.5", LEAF_TEXT, PARENT_BODY,
                "rerank_score=0.92", "拒答线 < 0.75", "min_passage_rerank_score=0.3", "下限 0.20", "version_conflict=false",
                "实际提交生成客户端 · 核验重写 1", "UNKNOWN_SPAN_ID", "第 2 次核验 · 通过",
                "生成调用=2 | 核验重写=1 | 核验次数=2", "COMPLETED_WITH_EVIDENCE", "可在考后三日内补办缓考", "c1 → e1 (CLAIM)");
        for (ChatRequest call : calls) {
            assertThat(report).contains(call.systemPrompt(), call.userPrompt());
            assertThat(call.userPrompt()).contains("[P1-S1] 第二十三条 " + QUOTE)
                    .doesNotContain("【父条款原文末尾】");
        }
        assertThat(calls.getLast().userPrompt()).contains("上一次 JSON 输出未通过确定性核验");
        assertThat(report).doesNotContain("诊断预览");
    }

    @Test
    void retrievalOnlyBuildsPromptWithoutCallingGeneration() {
        RulePassage fused = passage(null);
        RuleChatClient chat = mock(RuleChatClient.class);
        when(chat.model()).thenReturn("stub");
        String report = RuleAgentTraceInspectCli.inspect(
                Options.parse(new String[]{"--query", QUESTION, "--retrieval-only", "--output", "trace.md"}),
                SETTINGS, (request, observer) -> {
                    observer.accept(recall(fused));
                    return result(fused.withRerankScore(0.75), List.of());
                }, chat);
        verify(chat, never()).complete(any());
        assertThat(report).contains("retrieval-only", "通过生成前门控，已在 Prompt 边界停止",
                "诊断预览（未提交生成客户端）", "System Prompt", "User Prompt", "[P1-S1] 第二十三条 " + QUOTE,
                "仅检索模式已构建 Prompt，本次未生成最终回答。", "生成调用=0 | 核验重写=0 | 核验次数=0");
    }

    @Test
    void gateReportsShowUnsentPromptAndActualLowScoreOrConflictDecision() {
        RulePassage fused = passage(null);
        RuleChatClient chat = mock(RuleChatClient.class);
        when(chat.model()).thenReturn("stub");
        var current = versionedPassage(fused, "2025.9.2", "2025", 0.88);
        var older = versionedPassage(fused, "2024.9.1", "2024", 0.85);
        String low = RuleAgentTraceInspectCli.inspect(Options.parse(new String[]{"--query", QUESTION}), SETTINGS,
                (request, observer) -> {
                    observer.accept(recall(fused));
                    return scored(List.of(current.withRerankScore(0.74), older.withRerankScore(0.72)));
                }, chat);
        assertThat(low).contains("低分拒答条件满足=true", "FAST_ABSTAIN_LOW_RERANK", "version_conflict=false",
                "通过门控后保留候选数=0", "诊断预览", PARENT_BODY);
        String conflicting = RuleAgentTraceInspectCli.inspect(Options.parse(new String[]{"--query", QUESTION}), SETTINGS,
                (request, observer) -> {
                    observer.accept(recall(fused));
                    assertThat(request.deferRerankedConflicts()).isTrue();
                    return scored(List.of(current, older));
                }, chat);
        assertThat(conflicting).contains("version_conflict=true", "PRE_LLM_VERSION_CONFLICT",
                "WAITING_USER", "诊断预览", "cohorts=[2024, 2025]");

        var secondClause = new RulePassage(UUID.randomUUID(), UUID.randomUUID(), fused.sourceId(), fused.sourceTitle(),
                fused.docFamilyId(), "2025.9.2", List.of("ALL"), "第十六条", "教务/重修", "p.21", 21,
                "第十六条 缺考或补考不及格者只能重修，不能再参加补考。", "第十六条", "cd".repeat(32), 0.025, 0.62, 2, 3);
        String grayZone = RuleAgentTraceInspectCli.inspect(
                Options.parse(new String[]{"--query", QUESTION, "--cohort", "2025", "--retrieval-only"}), SETTINGS,
                (request, observer) -> {
                    observer.accept(recall(fused));
                    return scored(List.of(current.withRerankScore(0.68), secondClause));
                }, chat);
        assertThat(grayZone).contains("低分拒答条件满足=false", "corroborating_rerank_score=0.62",
                "gray_zone_admitted=true", "通过生成前门控");
        verify(chat, never()).complete(any());
    }

    @Test
    void passageFloorIsInclusiveAndCanBeDisabled() {
        var top = passage(0.75);
        var equal = passage(0.30);
        var low = passage(0.29999);
        var options = Options.parse(new String[]{"--query", QUESTION, "--retrieval-only"});
        var chat = mock(RuleChatClient.class);
        when(chat.model()).thenReturn("stub");

        String filtered = RuleAgentTraceInspectCli.inspect(options, SETTINGS,
                (request, observer) -> scored(List.of(top, equal, low)), chat);
        assertThat(filtered).contains("低分拒答条件满足=false", "通过门控后保留候选数=2",
                top.chunkId().toString(), equal.chunkId().toString(), "retained=false");
        assertThat(filtered.substring(filtered.indexOf("## 5. ")))
                .contains("### P1 ###", "### P2 ###", "rerank_score=0.3000")
                .doesNotContain("### P3 ###");

        String rollback = RuleAgentTraceInspectCli.inspect(options,
                Settings.onlineDefaults("test-profile", HybridOnlinePipelineConfig.defaults(0.18, 0.0)),
                (request, observer) -> {
                    assertThat(request.deferRerankedConflicts()).isFalse();
                    return scored(List.of(top.withRerankScore(0.70), equal, low));
                }, chat);
        assertThat(rollback).contains("拒答线 < 0.18", "通过门控后保留候选数=3")
                .doesNotContain("retained=false");
        verify(chat, never()).complete(any());
    }

    @Test
    void excludedVersionCannotTriggerConflictAndAnEmptyContextAbstains() {
        var top = versionedPassage(passage(null), "2025.9.2", "2025", 0.80);
        var older = versionedPassage(top, "2024.9.1", "2024", 0.61);
        var chat = mock(RuleChatClient.class);
        when(chat.model()).thenReturn("stub");
        var options = Options.parse(new String[]{"--query", QUESTION, "--retrieval-only"});

        String filtered = RuleAgentTraceInspectCli.inspect(options,
                Settings.onlineDefaults("test-profile", HybridOnlinePipelineConfig.defaults(0.75, 0.65)),
                (request, observer) -> scored(List.of(top, older)), chat);
        assertThat(filtered).contains("版本冲突重排绝对分下限 0.20", "通过门控后保留候选数=1", "version_conflict=false",
                "通过生成前门控");

        String empty = RuleAgentTraceInspectCli.inspect(options,
                Settings.onlineDefaults("test-profile", HybridOnlinePipelineConfig.defaults(0.75, 0.90)),
                (request, observer) -> scored(List.of(top, older)), chat);
        assertThat(empty).contains("FAST_ABSTAIN_EMPTY", "通过门控后保留候选数=0");
        verify(chat, never()).complete(any());
    }

    @Test
    void rrfDegradationDoesNotApplySemanticScoreThresholds() {
        var candidate = passage(null);
        var chat = mock(RuleChatClient.class);
        when(chat.model()).thenReturn("stub");
        String report = RuleAgentTraceInspectCli.inspect(
                Options.parse(new String[]{"--query", QUESTION, "--retrieval-only"}), SETTINGS,
                (request, observer) -> new TimedRetrievalResult(new RuleRetrievalResult(
                        List.of(candidate), List.of(), true, true, false, true, "TIMEOUT"), 1, 1), chat);
        assertThat(report).contains("低分拒答条件满足=不适用", "通过门控后保留候选数=1",
                "通过生成前门控", "[P1-S1] 第二十三条 " + QUOTE)
                .doesNotContain("【父条款原文末尾】");
        verify(chat, never()).complete(any());
    }

    @Test
    void cliWithActualRetrieverOnlyIssuesReadQueries() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        Statement localSetting = mock(Statement.class);
        PreparedStatement lexical = mock(PreparedStatement.class);
        ResultSet noHits = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.createStatement()).thenReturn(localSetting);
        when(connection.prepareStatement(startsWith("SELECT chunk.id AS chunk_id"))).thenReturn(lexical);
        when(lexical.executeQuery()).thenReturn(noHits);
        RulePassageReranker reranker = (query, candidates, topN, trace) ->
                new RulePassageReranker.RerankOutcome(candidates, false, false, null);
        PgHybridRuleRetriever retriever = new PgHybridRuleRetriever(dataSource, "test-profile", null, reranker);
        RuleChatClient chat = mock(RuleChatClient.class);
        when(chat.model()).thenReturn("stub");

        String report = RuleAgentTraceInspectCli.inspect(Options.parse(new String[]{"--query", QUESTION}), SETTINGS,
                retriever::retrieveWithTelemetry, chat);

        assertThat(report).contains("FAST_ABSTAIN_EMPTY", "hits=0", "实际生成调用数=0");
        verify(dataSource).getConnection();
        verify(connection).setReadOnly(true);
        verify(connection).prepareStatement(startsWith("SELECT chunk.id AS chunk_id"));
        // 两条语句共享召回截止点。JDBC 以秒向上取整，0 表示无超时。
        int maxSeconds = Math.ceilDiv(RuleAgentContract.DEFAULT_BUDGET.maxRunMillis(), 1000);
        var seconds = ArgumentCaptor.forClass(Integer.class);
        var order = inOrder(localSetting, lexical);
        order.verify(localSetting).setQueryTimeout(seconds.capture());
        assertThat(seconds.getValue()).isBetween(1, maxSeconds);
        order.verify(localSetting).execute("SET LOCAL pg_trgm.word_similarity_threshold = 0.25");
        order.verify(localSetting).close();
        verifyNoMoreInteractions(localSetting);
        int settingSeconds = seconds.getValue();
        order.verify(lexical).setQueryTimeout(seconds.capture());
        assertThat(seconds.getValue()).isBetween(1, settingSeconds);
        order.verify(lexical).executeQuery();
        verify(lexical).executeQuery();
        verify(lexical, never()).executeUpdate();
        verify(lexical, never()).execute();
        verify(chat, never()).complete(any());

        var config = RuleAgentTraceInspectCli.readOnlyDataSourceConfig(
                "jdbc:postgresql://localhost/test", "test", "test-fixture");
        assertThat(config.isReadOnly()).isTrue();
        assertThat(config.getDataSourceProperties()).containsEntry("readOnlyMode", "always");
        assertThat(config.getConnectionInitSql()).isEqualTo("SET SESSION CHARACTERISTICS AS TRANSACTION READ ONLY");
    }

    @Test
    void validatesArgumentsBeforeDatabaseOrModelConfiguration() {
        assertThatThrownBy(() -> Options.parse(new String[]{"--retrieval-only"})).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Options.parse(new String[]{"--query", QUESTION, "--output", "trace.json"}))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Options.parse(new String[]{"--query", QUESTION, "--cohort", "2025", "--confirmed", "cohort=2024"}))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(Options.parse(new String[]{"--query", QUESTION, "--output", "trace.txt"}).output()).hasFileName("trace.txt");
    }

    @Test
    void resolvePipelineConfigHonorsCrossRefFollowProperty() {
        var defaults = new org.springframework.mock.env.MockEnvironment();
        assertThat(RuleAgentTraceInspectCli.resolvePipelineConfig(defaults).crossRefFollowEnabled()).isTrue();
        var disabled = new org.springframework.mock.env.MockEnvironment()
                .withProperty(HybridOnlinePipelineConfig.CROSS_REF_FOLLOW_ENABLED_PROPERTY, "false");
        assertThat(RuleAgentTraceInspectCli.resolvePipelineConfig(disabled).crossRefFollowEnabled()).isFalse();
    }

    private static RulePassage passage(Double score) {
        return new RulePassage(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "本科学生手册",
                "test-family", "2025.9.2", List.of("ALL"), "第二十三条", "教务/考核", "p.20", 20,
                PARENT_BODY, LEAF_TEXT, "ab".repeat(32), 0.032, score, 1, 2);
    }

    private static RulePassage versionedPassage(RulePassage p, String version, String cohort, double score) {
        return new RulePassage(UUID.randomUUID(), UUID.randomUUID(), p.sourceId(), p.sourceTitle(),
                p.docFamilyId(), version, List.of(cohort), p.clauseNo(), p.hierarchyPath(), p.sourceLocator(),
                p.pageNumber(), p.content(), p.matchedSnippet(), p.contentChecksum(), p.rrfScore(), score, 2, 2);
    }

    private static TimedRetrievalResult scored(List<RulePassage> passages) {
        return new TimedRetrievalResult(new RuleRetrievalResult(passages, List.of(), true, true, true, false, null), 1, 1);
    }

    private static RecallInspection recall(RulePassage parent) {
        return new RecallInspection(List.of(new RecallHit(parent.matchedChunkId(), 0.33, LEAF_TEXT)),
                List.of(new RecallHit(parent.matchedChunkId(), 5.5, LEAF_TEXT)), List.of(parent));
    }

    private static TimedRetrievalResult result(RulePassage reranked, List<VersionConflict> conflicts) {
        return new TimedRetrievalResult(new RuleRetrievalResult(List.of(reranked), conflicts, true, true, true, false, null), 1, 1);
    }

    private static String answer(String spanId) {
        return """
                {"decision":"ANSWER","claims":[{"statement":"可在考后三日内补办缓考。",
                 "spanIds":["%s"]}],"unaddressed_gaps":[]}
                """.formatted(spanId);
    }
}
