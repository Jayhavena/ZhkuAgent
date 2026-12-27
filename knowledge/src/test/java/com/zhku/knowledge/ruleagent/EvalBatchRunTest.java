package com.zhku.knowledge.ruleagent;

import static com.zhku.knowledge.ruleagent.RuleAgentEvalBatchCli.JSON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.RecallInspection;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.TimedRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.ruleagent.RuleAgentEvalBatchCli.Options;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

class EvalBatchRunTest {
    @TempDir Path folder;
    private static final UUID FIXTURE_ID = UUID.fromString("00000000-0000-4000-8000-000000000023");
    static final String FIRST = """
            {"question":"因突发重大疾病住院如何补办缓考？","caseId":"Q1","anchors":[]}
            """;

    @Test
    void offlinePipelineProjectsEvidenceAndUsageWithoutSessionSecrets() throws Exception {
        var output = runFixture(FIRST);
        assertThat(output).doesNotContain("originalToken", "continuationToken", "sessionNonce");
        var row = JSON.readTree(output);
        assertThat(row.path("outcome").asText()).as(output).isEqualTo("ANSWER");
        assertThat(row.at("/citations/0/valid").asBoolean()).isTrue();
        assertThat(row.at("/citations/0/revision").asText()).isEqualTo("2025.9.2");
        assertThat(row.at("/contextKeys/0").asText()).isEqualTo(FIXTURE_ID.toString());
        assertThat(row.at("/metrics/tokens").asInt()).as(output).isEqualTo(10);
    }

    @Test
    void currentBuildProducesQualityGateRows() throws Exception {
        // 四种模式走同一份离线语料和真实查证管线，外部能力使用固定替身，避免 CI 需要凭证。
        String input = """
                {"caseId":"BASE","variant":"A","question":"因突发重大疾病住院如何补办缓考？","scenario":{},"anchors":[]}
                {"caseId":"MEMORY","variant":"B","question":"因突发重大疾病住院如何补办缓考？","scenario":{"cohort":"2025","educationLevel":"UNDERGRADUATE"},"anchors":[]}
                {"caseId":"SKILL","variant":"C","question":"因突发重大疾病住院如何补办缓考？","scenario":{"skill":"auto"},"anchors":[]}
                {"caseId":"OVERRIDE","variant":"D","question":"2024级因突发重大疾病住院如何补办缓考？","scenario":{"cohort":"2025","skill":"auto"},"anchors":[]}
                """;
        var output = runFixture(input);
        assertThat(output.lines().count()).isEqualTo(4);
        String path = System.getProperty("zhku.eval.qualityOut");
        if (path != null) {
            var file = Path.of(path).toAbsolutePath();
            Files.createDirectories(file.getParent());
            Files.writeString(file, output);
        }
    }

    private String runFixture(String input) throws Exception {
        var source = UUID.randomUUID();
        var id = FIXTURE_ID;
        var text = "第二十三条 因突发重大疾病住院并提交医院诊断证明的，可在考后三日内补办缓考。";
        var sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        var cases = RuleAgentEvalBatchCli.parseInput(input);
        var chunk = new EvalCorpus.Chunk(id, source, EvalCorpus.HANDBOOK_SHA, "2025.9.2",
                "p.20", "教务/考核", sha, text, true, null);
        var corpus = new EvalCorpus(List.of(chunk), cases, "test");
        var budget = RuleAgentProviderCallBudget.bounded(10);
        var passage = new RulePassage(id, id, source, "本科学生手册", "test-family", "2025.9.2",
                List.of("ALL"), "第二十三条", "教务/考核", "p.20", 20, text, text, sha, 0.032, 0.95, 1, 2);
        RuleChatClient chat = new RuleChatClient() {
            public String model() { return "stub"; }
            public ChatResponse complete(ChatRequest request) {
                budget.acquire("chat:stub");
                return new ChatResponse("""
                        {"decision":"ANSWER","claims":[{"statement":"可在考后三日内补办缓考。",
                          "spanIds":["P1-S1"]}],"unaddressed_gaps":[]}
                        """, model(), new TokenUsage(7,3,10), 1L, "stop");
            }
        };
        var evaluator = new EvalBatchCase(RuleAgentEvalBatchCli.settings(new MockEnvironment()), corpus,
                (request, observer) -> {
                    observer.accept(new RecallInspection(List.of(), List.of(), List.of(passage)));
                    return new TimedRetrievalResult(new RuleRetrievalResult(List.of(passage), List.of(),
                            true, true, true, false, null), 1, 1);
                }, chat, proof -> true, budget, RuleAgentTokenBudget.unlimited());
        assertThat(EvalBatchRun.run(new Options(null, folder, false, 10, 60), cases, budget, evaluator::evaluate)).isZero();
        return Files.readString(folder.resolve("results.jsonl"));
    }

    @Test
    void stopsAtSoftLimitAndKeepsFirstRow() throws Exception {
        var cases = RuleAgentEvalBatchCli.parseInput(FIRST + FIRST.replace("Q1", "Q2"));
        var budget = RuleAgentProviderCallBudget.bounded(5);
        EvalBatchRun.run(new Options(null, folder, false, 5, 60), cases, budget, (item, ctx) -> {
            for (int i = 0; i < 4; i++) budget.acquire("embedding");
            var row = JSON.createObjectNode().put("status", "DONE");
            row.putArray("errors");
            return row;
        });
        assertThat(Files.readAllLines(folder.resolve("results.jsonl"))).hasSize(1);
        assertThat(Files.readString(folder.resolve("summary.json"))).contains("SOFT_LIMIT");
    }

    @Test
    void rejectsDuplicateIdsAndStopsBeforeFirstCase() throws Exception {
        assertThatThrownBy(() -> RuleAgentEvalBatchCli.parseInput(FIRST + FIRST)).isInstanceOf(IllegalArgumentException.class);
        Files.createFile(folder.resolve("STOP"));
        EvalBatchRun.run(new Options(null, folder, false, 10, 60), RuleAgentEvalBatchCli.parseInput(FIRST),
                RuleAgentProviderCallBudget.bounded(10), (item, ctx) -> { throw new AssertionError(); });
        assertThat(Files.readString(folder.resolve("summary.json"))).contains("STOPPED");
    }

    private com.fasterxml.jackson.databind.JsonNode batch(String statuses, int expectedCount) throws Exception {
        var input = new StringBuilder();
        for (int i = 0; i < statuses.length(); i++) input.append(FIRST.replace("Q1", "Q" + i));
        var items = RuleAgentEvalBatchCli.parseInput(input.toString());
        EvalBatchRun.run(new Options(null, folder, false, 50, 60), items,
                RuleAgentProviderCallBudget.bounded(50), (item, ctx) -> {
                    int index = Integer.parseInt(item.path("caseId").asText().substring(1));
                    if (statuses.charAt(index) == 'E') return EvalBatchCase.error("EXECUTION_ERROR");
                    return EvalBatchCase.error("INVALID_CITATION").put("status", "DONE");
                });
        assertThat(Files.readAllLines(folder.resolve("results.jsonl"))).hasSize(expectedCount);
        return JSON.readTree(folder.resolve("summary.json").toFile());
    }

    @Test
    void citationFailuresDoNotOpenCircuit() throws Exception {
        assertThat(batch("DDDDDD", 6).path("reason").asText()).isEqualTo("COMPLETED");
    }

    @Test
    void firstErrorCanRecoverBeforeMinimumSampleSize() throws Exception {
        assertThat(batch("EDDD", 4).path("reason").asText()).isEqualTo("COMPLETED");
    }

    @Test
    void threeConsecutiveErrorsStopImmediately() throws Exception {
        assertThat(batch("EEED", 3).path("reason").asText()).isEqualTo("CIRCUIT_OPEN");
    }

    @Test
    void circuitUsesRateAtFiveCases() throws Exception {
        assertThat(batch("EDEDDD", 5).path("reason").asText()).isEqualTo("CIRCUIT_OPEN");
    }

    @Test
    void exactlyTenPercentDoesNotTrip() throws Exception {
        assertThat(batch("DDDDDDDDDED", 11).path("reason").asText()).isEqualTo("COMPLETED");
    }

    @Test
    void tokenRejectionPublishesSummary() throws Exception {
        var options = Options.parse("--input", "cases", "--out", folder.toString(), "--max-calls", "20",
                "--seconds", "60", "--max-tokens", "10", "--vector-cache-dir", folder.toString());
        assertThat(options.cacheDir()).isEqualTo(folder);
        var tokens = options.tokens();
        var items = RuleAgentEvalBatchCli.parseInput(FIRST + FIRST.replace("Q1", "Q2"));
        EvalBatchRun.run(options, items, RuleAgentProviderCallBudget.bounded(20), (item, ctx) -> {
            tokens.settle(tokens.reserve("chat", 5), 4);
            tokens.reserve("chat", 8);
            throw new AssertionError();
        });
        var summary = JSON.readTree(folder.resolve("summary.json").toFile());
        assertThat(summary.path("reason").asText()).isEqualTo("TOKEN_LIMIT");
        assertThat(summary.at("/tokenBudget/limit").asInt()).isEqualTo(10);
        assertThat(summary.at("/tokenBudget/consumed").asInt()).isEqualTo(4);
        assertThat(summary.at("/tokenBudget/rejected").asInt()).isEqualTo(1);
        assertThat(summary.path("completed").asInt()).isEqualTo(1);
        assertThatThrownBy(() -> Options.parse("--input", "x", "--out", "y", "--preflight", "--max-tokens", "0"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void loopbackCannotMixRealAndLocalProviders() {
        var env = new MockEnvironment().withProperty("zhku.rule-agent.online.chat-endpoint", "http://127.0.0.1:9000/c");
        assertThatThrownBy(() -> RuleAgentEvalBatchCli.settings(env)).isInstanceOf(IllegalArgumentException.class);
        env.setProperty("zhku.rule-agent.online.embedding-endpoint", "http://127.0.0.1:9000/e");
        env.setProperty("zhku.rule-agent.online.rerank-endpoint", "http://127.0.0.1:9000/r");
        assertThat(RuleAgentEvalBatchCli.settings(env).chat().endpoint()).endsWith("/c");
    }
}
