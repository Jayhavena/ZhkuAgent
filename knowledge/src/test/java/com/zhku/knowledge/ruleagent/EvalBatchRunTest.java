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
    static final String FIRST = """
            {"question":"因突发重大疾病住院如何补办缓考？","caseId":"Q1","anchors":[]}
            """;

    @Test
    void offlinePipelineProjectsEvidenceAndUsageWithoutSessionSecrets() throws Exception {
        var source = UUID.randomUUID();
        var id = UUID.randomUUID();
        var text = "第二十三条 因突发重大疾病住院并提交医院诊断证明的，可在考后三日内补办缓考。";
        var sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        var cases = RuleAgentEvalBatchCli.parseInput(FIRST);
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
        var output = Files.readString(folder.resolve("results.jsonl"));
        assertThat(output).doesNotContain("originalToken", "continuationToken", "sessionNonce");
        var row = JSON.readTree(output);
        assertThat(row.path("outcome").asText()).as(output).isEqualTo("ANSWER");
        assertThat(row.at("/citations/0/valid").asBoolean()).isTrue();
        assertThat(row.at("/contextKeys/0").asText()).isEqualTo(id.toString());
        assertThat(row.at("/metrics/tokens").asInt()).as(output).isEqualTo(10);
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
}
