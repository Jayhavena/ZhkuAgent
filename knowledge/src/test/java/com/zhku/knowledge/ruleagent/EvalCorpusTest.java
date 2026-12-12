package com.zhku.knowledge.ruleagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

class EvalCorpusTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PATH = "仲恺农业工程学院选修课程管理办法 > 第四条";
    private static final String TEXT = "第四条 两类课程。\n学生自行选课！";
    private static final String DEV_KEY = "handbook-2025-article-4";

    @Test
    void devVerifiesVerbatimChecksumBeforeIgnoringPdfWhitespace() throws Exception {
        var row = row("仲恺农业工程学院选修课程管理办法 > 第一章 > 第四条", TEXT);
        String raw = "第四条　两类\n课程。学生自行选课！";
        var anchor = JSON.createObjectNode().put("key", DEV_KEY).put("checksum", sha(raw))
                .put("text", raw).put("hierarchyPath", PATH);
        var corpus = bind(List.of(row), anchor);
        assertThat(corpus.unmapped()).isEmpty();
        assertThat(corpus.key(row.id())).isEqualTo(DEV_KEY);
        assertThat(corpus.locator(row.id())).isEqualTo("PDF第76页");
        assertThat(bind(List.of(row), anchor.put("text", TEXT)).unmapped().getFirst())
                .containsEntry("code", "ANCHOR_CHECKSUM_MISMATCH");
        assertThat(bind(List.of(row("另一规章 > 第四条", TEXT)), anchor.put("text", raw)).unmapped().getFirst())
                .containsEntry("code", "ANCHOR_NOT_FOUND");
    }

    @Test
    void r2RequiresUniquePathContentAndExactZeroBasedSentenceAnchors() throws Exception {
        var row = row(PATH, TEXT);
        var other = row("另一规章 > 第四条", TEXT);
        var anchor = frozen();
        var corpus = bind(List.of(row, other), anchor);
        assertThat(corpus.unmapped()).isEmpty();
        assertThat(corpus.key(row.id())).isEqualTo("clause-0004");
        assertThat(corpus.key(other.id())).isEqualTo(other.id().toString());
        assertThat(bind(List.of(row, row(PATH, TEXT)), anchor).unmapped().getFirst())
                .containsEntry("code", "ANCHOR_AMBIGUOUS");
        assertThat(bind(List.of(row(PATH, TEXT + "但有例外。")), anchor).unmapped().getFirst())
                .containsEntry("code", "ANCHOR_NOT_FOUND");
        anchor.putArray("sentenceIndices").add(2);
        assertThat(bind(List.of(row), anchor).unmapped().getFirst()).containsEntry("code", "ANCHOR_SENTENCE_MISMATCH");
        anchor = frozen();
        anchor.putArray("sentences").add("第一条。").add("学生自行选课！");
        assertThat(bind(List.of(row), anchor).unmapped().getFirst()).containsEntry("code", "ANCHOR_SENTENCE_MISMATCH");
    }

    @Test
    void parentRecallExpandsChildKeysButCitationRequiresOverlappingSpan() throws Exception {
        var parent = row(PATH, "前置条件。\n" + TEXT + "完整规则。");
        var childText = "[" + PATH + "] " + TEXT;
        var child = new EvalCorpus.Chunk(UUID.randomUUID(), parent.source(), EvalCorpus.HANDBOOK_SHA,
                "2025.9.2", "PDF第76页", PATH, sha(childText), childText, true, parent.id());
        var anchor = frozen().put("key", "clause-0004-child-06").put("text", childText);
        anchor.putArray("sentences").add("[" + PATH + "] 第四条 两类课程。").add("学生自行选课！");
        var corpus = bind(List.of(parent, child), anchor);
        assertThat(corpus.unmapped()).isEmpty();
        assertThat(corpus.keys(parent.id())).containsExactly("clause-0004-child-06");
        var unrelated = proof(parent, parent.source(), parent.checksum(), "2025.9.2", "前置条件。");
        assertThat(corpus.citationKey(unrelated)).isEqualTo(parent.id().toString());
        var linked = new RuleAgentContract.Evidence("e1", parent.source(), parent.id(), parent.version(),
                parent.checksum(), 6, 9, "第四条", UUID.randomUUID());
        assertThat(corpus.citationKey(linked)).isEqualTo("clause-0004-child-06");
    }

    @Test
    void evidenceMustMatchSourceChecksumVersionAndUtf16Span() throws Exception {
        var row = row(PATH, TEXT);
        var corpus = bind(List.of(row), frozen());
        assertThat(corpus.valid(proof(row, row.source(), row.checksum(), "2025.9.2", "第四条"))).isTrue();
        assertThat(corpus.valid(proof(row, row.source(), row.checksum(), "2025.9.2", "第三条"))).isFalse();
        assertThat(corpus.valid(proof(row, UUID.randomUUID(), row.checksum(), "2025.9.2", "第四条"))).isFalse();
        assertThat(corpus.valid(proof(row, row.source(), sha("other"), "2025.9.2", "第四条"))).isFalse();
        assertThat(corpus.valid(proof(row, row.source(), row.checksum(), "2026", "第四条"))).isFalse();
        assertThat(corpus.valid(proof(row, row.source(), row.checksum(), "2025.9.2", TEXT + "x"))).isFalse();
    }

    @Test
    void rejectsWrongProfileAndWritableSessionWithoutQueryingAnyModel() throws Exception {
        var settings = RuleAgentTraceInspectCli.Settings.onlineDefaults("test");
        var ds = mock(DataSource.class);
        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        var rs = mock(ResultSet.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true);
        when(rs.getInt("dimensions")).thenReturn(settings.embedding().dimensions());
        assertThatThrownBy(() -> EvalCorpus.load(ds, settings, List.of()))
                .hasMessage("EMBEDDING_PROFILE_MISMATCH");
        when(rs.getString("model")).thenReturn(settings.embedding().model());
        when(conn.isReadOnly()).thenReturn(true);
        when(rs.getString("read_only")).thenReturn("off");
        assertThatThrownBy(() -> EvalCorpus.load(ds, settings, List.of())).hasMessage("DB_NOT_READ_ONLY");
    }

    private static RuleAgentContract.Evidence proof(EvalCorpus.Chunk row, UUID source, String checksum,
                                                     String version, String quote) {
        return new RuleAgentContract.Evidence("e1", source, row.id(), version, checksum,
                0, quote.length(), quote, UUID.randomUUID());
    }

    private static EvalCorpus.Chunk row(String path, String text) throws Exception {
        return new EvalCorpus.Chunk(UUID.randomUUID(), UUID.randomUUID(), EvalCorpus.HANDBOOK_SHA,
                "2025.9.2", "PDF第76页", path, sha(text), text, true, null);
    }

    private static ObjectNode frozen() {
        ObjectNode anchor = JSON.createObjectNode().put("key", "clause-0004").put("text", TEXT)
                .put("hierarchyPath", PATH);
        anchor.putArray("sentences").add("第四条 两类课程。").add("学生自行选课！");
        anchor.putArray("sentenceIndices").add(1);
        return anchor;
    }

    private static EvalCorpus bind(List<EvalCorpus.Chunk> rows, JsonNode anchor) {
        var item = JSON.createObjectNode().put("caseId", "case1");
        item.putArray("anchors").add(anchor);
        return new EvalCorpus(rows, List.of(item), "frozen");
    }

    private static String sha(String text) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    }
}
