package com.zhku.knowledge.ruleagent;

import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.ruleagent.PassageSpanIndexer.Span;
import com.zhku.knowledge.ruleagent.SubquestionRetrievalPlanner.SubquestionSpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Step 5 跨度与证据装配的离线测试：证明 Markdown 表格行永远作为一个 UTF-16 原文区间，
 * 且预算裁剪只能丢无关行，不能拆表头或丢但书/脚注。
 */
class TableSpanPackingAndCitationTest {

    @Test
    void midPassageTableKeepsCaptionHeaderAndDataRowsAtomic() {
        String content = String.join("\n", List.of(
                "第一条 总则说明。",
                "附表1 学分绩点换算表",
                "| 分数段 | 等级 | 绩点 |",
                "| --- | --- | --- |",
                "| 90-100 | 优秀 | 4.0-5.0 |",
                "| 80-89 | 良好；通过！ | 3.0-3.9 |",
                "| <60 | 不及格。（一）需要重修！ | 0.0 |",
                "后续说明文字。")) + "\n";

        assertThat(PassageSpanIndexer.isMarkdownTableHeaderSpan(content)).isTrue();
        Map<String, Span> spans = PassageSpanIndexer.index("P1", content);

        Span prose = spanContaining(spans, content, "第一条 总则说明。");
        assertThat(prose.text(content).strip()).isEqualTo("第一条 总则说明。");

        Span header = spanContaining(spans, content, "附表1 学分绩点换算表");
        assertThat(header.text(content))
                .contains("附表1 学分绩点换算表")
                .contains("| 分数段 | 等级 | 绩点 |")
                .contains("| --- | --- | --- |");
        assertThat(PassageSpanIndexer.isMarkdownTableHeaderSpan(header.text(content))).isTrue();

        // 行内出现句号、分号、感叹号和（一）时也不得被 BOUNDARY 正则拆开。
        for (String row : List.of(
                "| 90-100 | 优秀 | 4.0-5.0 |",
                "| 80-89 | 良好；通过！ | 3.0-3.9 |",
                "| <60 | 不及格。（一）需要重修！ | 0.0 |")) {
            Span rowSpan = spanContaining(spans, content, row);
            assertThat(rowSpan.text(content).strip()).isEqualTo(row);
            // 整行只应落在一个跨度里；若被拆开，会同时有多个跨度包含该行片段。
            assertThat(spans.values().stream()
                    .filter(span -> span.text(content).contains(row))
                    .count()).isEqualTo(1);
        }
    }

    @Test
    void shortTableRowsMergeSoEverySpanMeetsMinimumQuoteLength() {
        String content = String.join("\n", List.of(
                "表2 短行合并表",
                "| 编号 | 分数段 | 说明 |",
                "| --- | --- | --- |",
                "| 1 | 5 | 无 |",
                "| 2 | 90-100 | 优秀，绩点为 4.0-5.0 |",
                "| 3 | — | — |")) + "\n";

        Map<String, Span> spans = PassageSpanIndexer.index("P1", content);
        for (Span span : spans.values()) {
            assertThat(DeterministicCitationVerifier.nonWhitespaceLength(
                    span.text(content), 0, span.text(content).length()))
                    .as("每个跨度都必须达到最小引文长度: %s", span.text(content))
                    .isGreaterThanOrEqualTo(DeterministicCitationVerifier.MIN_QUOTE_CHARS);
        }

        Span merged = spanContaining(spans, content, "90-100");
        assertThat(merged.text(content))
                .contains("| 1 | 5 | 无 |")
                .contains("| 2 | 90-100 | 优秀，绩点为 4.0-5.0 |")
                .contains("| 3 | — | — |");
    }

    @Test
    void utf16OffsetsStayExactWithSupplementaryCharactersAndMarkupSymbols() {
        String content = "表3 特殊字符\n"
                + "| 项目 | 说明 |\n"
                + "| --- | --- |\n"
                + "| 符号 | <tag> & \"𠮷\" |\n"
                + "| 范围 | 成绩>=90 或 <60 |\n"
                + "后续说明。\n";

        Map<String, Span> spans = PassageSpanIndexer.index("P1", content);
        int cursor = 0;
        for (Span span : spans.values()) {
            assertThat(span.start()).as("跨度必须从上一段末尾无缝续接").isEqualTo(cursor);
            assertThat(span.end()).isGreaterThan(span.start());
            assertThat(span.text(content)).isEqualTo(content.substring(span.start(), span.end()));
            if (span.start() < content.length()) {
                assertThat(Character.isLowSurrogate(content.charAt(span.start())))
                        .as("跨度起点不能落在代理对中间").isFalse();
            }
            if (span.end() > 0) {
                assertThat(Character.isHighSurrogate(content.charAt(span.end() - 1)))
                        .as("跨度终点不能落在代理对中间").isFalse();
            }
            cursor = span.end();
        }
        assertThat(cursor).isEqualTo(content.length());

        Span supplementary = spanContaining(spans, content, "𠮷");
        assertThat(supplementary.text(content)).contains("<tag> & \"𠮷\"");
        int index = content.indexOf("𠮷");
        assertThat(supplementary.start()).isLessThanOrEqualTo(index);
        assertThat(supplementary.end()).isGreaterThanOrEqualTo(index + 2);
    }

    @Test
    void packingAtPassageStartKeepsHeaderMatchedAndProvisoRows() {
        assertPackingKeepsMandatoryRows(false);
    }

    @Test
    void packingAfterIntroProseKeepsHeaderMatchedAndProvisoRows() {
        assertPackingKeepsMandatoryRows(true);
    }

    @Test
    void citationVerificationReturnsExactVerbatimSubstringsForHeaderAndMatchedRow() {
        TableCase table = tableCase(false);
        Map<String, Span> spans = PassageSpanIndexer.index("P1", table.content());

        RulePassage passage = passage(table.content());
        String headerId = spanIdContaining(spans, table.content(), "| --- |");
        String matchedId = spanIdContaining(spans, table.content(), "CS-101");

        String json = """
                {"decision":"ANSWER","claims":[{
                  "statement":"绩点换算表规定 90-100 为优秀，低于 60 为不及格。",
                  "spanIds":["%s","%s"]
                }],"unaddressed_gaps":[]}
                """.formatted(headerId, matchedId);

        DeterministicCitationVerifier.VerificationResult verification =
                DeterministicCitationVerifier.verifyWithSpans(
                        json, Map.of("P1", passage), spans, null);

        assertThat(verification.violations()).isEmpty();
        assertThat(verification.passed()).isTrue();
        assertThat(verification.verifiedClaims()).hasSize(1);
        assertThat(verification.verifiedClaims().getFirst().citations())
                .allSatisfy(citation -> assertThat(citation.verbatimQuote())
                        .isEqualTo(passage.content().substring(
                                citation.startInclusive(), citation.endExclusive())));

        String joined = verification.verifiedClaims().getFirst().citations().stream()
                .map(DeterministicCitationVerifier.VerifiedCitation::verbatimQuote)
                .reduce("", (left, right) -> left + right);
        assertThat(joined)
                .contains("| --- |")
                .contains("CS-101")
                .contains("<60")
                .contains(">=90")
                .contains("&")
                .contains("𠮷");
    }

    @Test
    void packingKeepsPlainTableFootnoteEvenWithoutProvisoKeywords() {
        StringBuilder builder = new StringBuilder()
                .append("表6 数据口径说明表\n")
                .append("| 指标 | 数值 | 口径说明 |\n")
                .append("| --- | --- | --- |\n");
        for (int index = 0; index < 12; index++) {
            if (index == 6) {
                builder.append("| CS-101 | 90-100 | 优秀 绩点换算 |\n");
            } else {
                builder.append("| 无关行").append(String.format("%02d", index))
                        .append(" | ").append("无关内容".repeat(10))
                        .append(" | 本行不参与命中 |\n");
            }
        }
        // 纯脚注不含“但/除外/另行规定”，只能靠表格脚注保护规则留存。
        builder.append("注：数据以教务系统为准。\n");
        String content = builder.toString();
        String question = "CS-101 90-100 优秀 绩点 换算";

        Map<String, Span> spans = PassageSpanIndexer.index("P1", content);
        Span matched = spanContaining(spans, content, "CS-101");
        int mandatoryLength = spans.values().stream()
                .filter(span -> span.start() == 0
                        || PassageSpanIndexer.isMarkdownTableHeaderSpan(span.text(content))
                        || span.text(content).stripTrailing().startsWith("注："))
                .mapToInt(span -> span.end() - span.start())
                .sum();
        int budget = mandatoryLength + matched.text(content).length() + 2;

        List<SubquestionSpec> subquestions = SubquestionRetrievalPlanner.decompose(question, List.of());
        EvidenceContextPacker.PackedEvidence evidence = EvidenceContextPacker.pack(
                question, subquestions, Map.of(), Map.of("P1", passage(content)), spans, budget, true);

        List<String> selected = evidence.spans().values().stream()
                .map(span -> span.text(content))
                .toList();
        assertThat(evidence.packingApplied()).isTrue();
        assertThat(evidence.provisoBudgetOverflow()).isFalse();
        assertThat(evidence.droppedSpanCount()).isPositive();
        assertThat(selected).anyMatch(text -> text.contains("注：") && text.contains("教务系统"));
        assertThat(selected).noneMatch(text -> text.contains("无关行00"));
    }

    @Test
    void degenerateHeaderOnlyTableMergesIntoPrecedingProseAndStaysCitable() {
        String content = "第一条 本条规定适用于全体全日制本科生日常教学管理与考核工作。\n"
                + "| |\n"
                + "| --- |\n";
        Map<String, Span> spans = PassageSpanIndexer.index("P1", content);

        assertThat(spans).hasSize(1);
        Span merged = spans.values().iterator().next();
        assertThat(merged.start()).isZero();
        assertThat(merged.end()).isEqualTo(content.length());
        assertThat(merged.text(content))
                .contains("第一条")
                .contains("| --- |");
        assertThat(DeterministicCitationVerifier.nonWhitespaceLength(
                content, 0, content.length()))
                .isGreaterThanOrEqualTo(DeterministicCitationVerifier.MIN_QUOTE_CHARS);

        RulePassage passage = passage(content);
        String spanId = spans.keySet().iterator().next();
        String json = """
                {"decision":"ANSWER","claims":[{
                  "statement":"第一条适用于全体全日制本科生日常教学管理。",
                  "spanIds":["%s"]
                }],"unaddressed_gaps":[]}
                """.formatted(spanId);

        DeterministicCitationVerifier.VerificationResult verification =
                DeterministicCitationVerifier.verifyWithSpans(
                        json, Map.of("P1", passage), spans, null);

        assertThat(verification.violations()).isEmpty();
        assertThat(verification.passed()).isTrue();
        assertThat(verification.verifiedClaims()).hasSize(1);
        assertThat(verification.verifiedClaims().getFirst().citations()).singleElement()
                .satisfies(citation -> assertThat(citation.verbatimQuote())
                        .contains("第一条")
                        .contains("| --- |"));
    }

    @Test
    void packingKeepsMultiSentenceTableFootnoteUnderTightBudget() {
        StringBuilder builder = new StringBuilder()
                .append("表7 多句脚注测试表\n")
                .append("| 指标 | 数值 | 口径说明 |\n")
                .append("| --- | --- | --- |\n");
        for (int index = 0; index < 12; index++) {
            if (index == 6) {
                builder.append("| CS-101 | 90-100 | 优秀 绩点换算 |\n");
            } else {
                builder.append("| 无关行").append(String.format("%02d", index))
                        .append(" | ").append("无关内容".repeat(10))
                        .append(" | 本行不参与命中 |\n");
            }
        }
        builder.append("注：数据以教务系统为准。交流项目采用原始分数。\n");
        String content = builder.toString();
        String question = "CS-101 90-100 优秀 绩点 换算";

        Map<String, Span> spans = PassageSpanIndexer.index("P1", content);
        Span matched = spanContaining(spans, content, "CS-101");
        int mandatoryLength = spans.values().stream()
                .filter(span -> span.start() == 0
                        || PassageSpanIndexer.isMarkdownTableHeaderSpan(span.text(content))
                        || span.text(content).contains("注：")
                        || span.text(content).contains("交流项目采用原始分数"))
                .mapToInt(span -> span.end() - span.start())
                .sum();
        int budget = mandatoryLength + matched.text(content).length() + 2;

        List<SubquestionSpec> subquestions = SubquestionRetrievalPlanner.decompose(question, List.of());
        EvidenceContextPacker.PackedEvidence evidence = EvidenceContextPacker.pack(
                question, subquestions, Map.of(), Map.of("P1", passage(content)), spans, budget, true);

        String joined = String.join("", evidence.spans().values().stream()
                .map(span -> span.text(content))
                .toList());
        assertThat(evidence.packingApplied()).isTrue();
        assertThat(evidence.provisoBudgetOverflow()).isFalse();
        assertThat(evidence.droppedSpanCount()).isPositive();
        assertThat(joined)
                .contains("注：数据以教务系统为准。")
                .contains("交流项目采用原始分数。")
                .doesNotContain("无关行00");
    }

    @Test
    void shortEmptyTableAfterBlankLineBetweenTablesMergesUntilMinimumQuoteLength() {
        String content = "| 课程类型 |\n| --- |\n\n| |\n| --- |\n";
        Map<String, Span> spans = PassageSpanIndexer.index("P1", content);

        assertThat(spans).isNotEmpty();
        for (Span span : spans.values()) {
            assertThat(DeterministicCitationVerifier.nonWhitespaceLength(
                    span.text(content), 0, span.text(content).length()))
                    .as("跨空行合并后每个区间都必须达到最小引文长度: %s", span.text(content))
                    .isGreaterThanOrEqualTo(DeterministicCitationVerifier.MIN_QUOTE_CHARS);
        }

        RulePassage passage = passage(content);
        String spanId = spans.keySet().iterator().next();
        String json = """
                {"decision":"ANSWER","claims":[{
                  "statement":"表格列出课程类型要求。",
                  "spanIds":["%s"]
                }],"unaddressed_gaps":[]}
                """.formatted(spanId);

        DeterministicCitationVerifier.VerificationResult verification =
                DeterministicCitationVerifier.verifyWithSpans(
                        json, Map.of("P1", passage), spans, null);

        assertThat(verification.violations()).isEmpty();
        assertThat(verification.passed()).isTrue();
    }

    // ------------------------------------------------------------------
    // 表格构造、预算与断言辅助
    // ------------------------------------------------------------------

    private static void assertPackingKeepsMandatoryRows(boolean leadingProse) {
        TableCase table = tableCase(leadingProse);
        Packed packed = pack(table, Integer.MAX_VALUE);

        int headerLength = spanContaining(packed.spans(), table.content(), "| --- |")
                .text(table.content()).length();
        assertThat(headerLength).isPositive();
        assertThat(packed.evidence().packingApplied())
                .as("原始证据必须超过本次收紧后的预算")
                .isTrue();
        assertThat(packed.evidence().provisoBudgetOverflow()).isFalse();
        assertThat(packed.evidence().droppedSpanCount()).isPositive();

        List<String> selected = packed.spans().values().stream()
                .map(span -> span.text(table.content()))
                .toList();
        assertThat(selected).anyMatch(text -> text.contains("| --- |"));
        assertThat(selected).anyMatch(text -> text.contains("CS-101") && text.contains("𠮷"));
        assertThat(selected).anyMatch(text -> text.contains("注：") && text.contains("另行规定"));
        assertThat(selected).anyMatch(text -> text.contains("附注") && text.contains("除外"));
        assertThat(selected).allSatisfy(text -> assertThat(text).doesNotContain("无关行00"));
        assertThat(selected).noneMatch(text -> text.contains("无关行00"));
    }

    private static Packed pack(TableCase table, int requestedBudget) {
        Map<String, RulePassage> passages = Map.of("P1", passage(table.content()));
        Map<String, Span> spans = PassageSpanIndexer.index("P1", table.content());

        int matchedLength = spanContaining(spans, table.content(), "CS-101").text(table.content()).length();
        int mandatoryLength = spans.values().stream()
                .filter(span -> span.start() == 0
                        || PassageSpanIndexer.isMarkdownTableHeaderSpan(span.text(table.content()))
                        || span.text(table.content()).contains("另行规定")
                        || span.text(table.content()).contains("除外"))
                .mapToInt(span -> span.end() - span.start())
                .sum();
        int budget = requestedBudget == Integer.MAX_VALUE
                // 只给“表头 + 起始段 + 但书/脚注 + 命中行”留预算，逼出无关行裁剪。
                ? mandatoryLength + matchedLength + 2
                : requestedBudget;

        List<SubquestionSpec> subquestions =
                SubquestionRetrievalPlanner.decompose(table.question(), List.of());
        EvidenceContextPacker.PackedEvidence evidence = EvidenceContextPacker.pack(
                table.question(), subquestions, Map.of(), passages, spans, budget, true);
        return new Packed(evidence, evidence.spans());
    }

    private static TableCase tableCase(boolean leadingProse) {
        StringBuilder content = new StringBuilder();
        if (leadingProse) {
            content.append("以下是学分绩点换算说明。\n");
        }
        content.append("表4 学分绩点换算总表\n")
                .append("| 分数段 | 等级 | 绩点说明 |\n")
                .append("| --- | --- | --- |\n");
        for (int index = 0; index < 30; index++) {
            if (index == 5) {
                content.append("| CS-101 90-100 | 优秀 & 推荐免试 | <60 不及格，>=90 优秀，𠮷 标记 |\n");
            } else if (index == 19) {
                content.append("| 注：本条 | 仅适用于普通本科生 | 专升本学生另行规定 |\n");
            } else if (index == 25) {
                content.append("| 附注 | 成绩复核 | 体育课除外 |\n");
            } else {
                content.append("| 无关行").append(String.format("%02d", index))
                        .append(" | ").append("无关内容".repeat(12))
                        .append(" | 本行不参与查询命中 |\n");
            }
        }
        return new TableCase(content.toString(), "CS-101 90-100 优秀 绩点 换算");
    }

    private static RulePassage passage(String content) {
        UUID chunkId = UUID.randomUUID();
        return new RulePassage(
                chunkId, chunkId, UUID.randomUUID(), "学生手册测试", "table_family", "2025.9.2",
                List.of("ALL"), null, "第一章 总则 > 表4 学分绩点换算总表", "第5页", 5,
                content, content, sha256(content), 0.05, null, 1, 1);
    }

    private static Span spanContaining(Map<String, Span> spans, String content, String marker) {
        return spans.values().stream()
                .filter(span -> span.text(content).contains(marker))
                .findFirst()
                .orElseThrow(() -> new AssertionError("没有跨度包含: " + marker));
    }

    private static String spanIdContaining(Map<String, Span> spans, String content, String marker) {
        return spans.entrySet().stream()
                .filter(entry -> entry.getValue().text(content).contains(marker))
                .map(Map.Entry::getKey)
                .findFirst()
                .orElseThrow(() -> new AssertionError("没有跨度包含: " + marker));
    }

    private static String sha256(String content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(content.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private record TableCase(String content, String question) {
    }

    private record Packed(EvidenceContextPacker.PackedEvidence evidence, Map<String, Span> spans) {
        Packed {
            spans = new LinkedHashMap<>(spans);
        }
    }
}
