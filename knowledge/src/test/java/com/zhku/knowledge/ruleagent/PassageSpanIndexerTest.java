package com.zhku.knowledge.ruleagent;

import static org.assertj.core.api.Assertions.assertThat;

import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.ruleagent.DeterministicCitationVerifier.Violation;
import com.zhku.knowledge.ruleagent.DeterministicCitationVerifier.ViolationCode;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class PassageSpanIndexerTest {

    @Test
    void splitsChineseSentencesAndNumberedItemsWithoutChangingUtf16Text() {
        String content = "一、申请要求如下\r\n（一）由学生提交纸质申请；\r\n（二）经所在学院审核。\n还须满足🐾相关条件！”\r\n\u3000附。  ";
        var spans = PassageSpanIndexer.index("P3", content);

        assertThat(spans.keySet()).containsExactly("P3-S1", "P3-S2", "P3-S3", "P3-S4");
        assertThat(PassageSpanIndexer.index("P3", content)).isEqualTo(spans);
        assertThat(spans.values().stream().map(span -> span.text(content)).collect(Collectors.joining()))
                .isEqualTo(content);
        assertThat(spans.get("P3-S2").text(content)).startsWith("（一）").endsWith("；");
        assertThat(spans.get("P3-S4").text(content)).contains("🐾相关条件！”").endsWith("附。  ");
    }

    @Test
    void mergesAdjacentSpansButPreservesDisjointAndCrossPassageCitations() {
        String first = "学生应向所在学院提出申请。";
        String second = "\n经所在学院审核后报教务部审批。";
        String skipped = "另有其他规则请参见附件。";
        String fourth = "获准后由教务部更新学籍。";
        String original = first + second + skipped + fourth;
        String other = "审批结果通过教务系统通知学生。";
        var passages = Map.of("P1", passage("第十条", original), "P2", passage("第十一条", other));
        var result = verify(passages, """
                "spanIds":["P1-S2","P1-S1","P1-S2","P1-S4","P2-S1"]
                """);

        assertThat(result.passed()).isTrue();
        assertThat(result.verifiedClaims().getFirst().citations()).satisfiesExactly(
                cite -> {
                    assertThat(cite.passageLabel()).isEqualTo("P1");
                    assertThat(cite.verbatimQuote()).isEqualTo(first + second);
                    assertThat(cite.startInclusive()).isZero();
                    assertThat(cite.endExclusive()).isEqualTo((first + second).length());
                },
                cite -> {
                    assertThat(cite.verbatimQuote()).isEqualTo(fourth);
                    assertThat(cite.startInclusive()).isEqualTo(original.indexOf(fourth));
                },
                cite -> {
                    assertThat(cite.passageLabel()).isEqualTo("P2");
                    assertThat(cite.verbatimQuote()).isEqualTo(other);
                });
    }

    @Test
    void repeatedQuoteRetainsTheSelectedOccurrence() {
        String repeated = "学生应向所在学院提出申请。";
        var result = verify(Map.of("P1", passage("第十条", repeated + repeated)), "\"spanIds\":[\"P1-S2\"]");

        assertThat(result.passed()).isTrue();
        var citation = result.verifiedClaims().getFirst().citations().getFirst();
        assertThat(citation.verbatimQuote()).isEqualTo(repeated);
        assertThat(citation.startInclusive()).isEqualTo(repeated.length());
        assertThat(citation.endExclusive()).isEqualTo(2 * repeated.length());
    }

    @Test
    void unknownIdAndLegacyFieldsFailEvenWhenMixedWithValidIds() {
        var passages = Map.of("P1", passage("第十条", "学生应向所在学院提出申请。"));
        assertThat(verify(passages, "\"spanIds\":[\"P1-S1\",\"P1-S99\"]").violations())
                .extracting(Violation::code).containsExactly(ViolationCode.UNKNOWN_SPAN_ID);
        assertThat(verify(passages, "\"spanIds\":[123]").violations())
                .extracting(Violation::code).containsExactly(ViolationCode.UNKNOWN_SPAN_ID);
        String legacy = """
                "citations":[{"passage_id":"P1","clause_no":"第十条","quote":"学生应向所在学院提出申请。"}]
                """;
        for (String fields : List.of(legacy, "\"spanIds\":[\"P1-S1\"]," + legacy)) {
            var result = verify(passages, fields);
            assertThat(result.violations()).extracting(Violation::code)
                    .containsExactly(ViolationCode.INVALID_SPAN_CITATIONS);
            assertThat(result.verifiedClaims()).isEmpty();
        }
    }

    @Test
    void q14StyleLongP3QuoteFailsWithCopyErrorButPassesUsingOnlyItsSpanId() {
        // 合成与 Q14 同类的长句及抄写偏差，冻结同一份 P3 原文比较两种引用方式。
        String longSentence = "学生因学习确有困难申请跟下一年级学习的，须在规定时间内提交书面申请，并由所在学院"
                + "核对已修课程和学分、提出审核意见后，将申请材料统一报送教务部审批。";
        String content = "下列规定适用于全日制本科生。" + longSentence;
        var passages = Map.of("P3", passage("第二十七条", content));
        String copied = longSentence.replace("统一报送", "报送");
        var baseline = DeterministicCitationVerifier.verify(answer("""
                "citations":[{"passage_id":"P3","clause_no":"第二十七条","quote":"%s"}]
                """.formatted(copied)), passages, null);

        assertThat(baseline.violations()).extracting(Violation::code).containsExactly(ViolationCode.QUOTE_NOT_IN_PASSAGE);
        var backfilled = verify(passages, "\"spanIds\":[\"P3-S2\"]");
        assertThat(backfilled.passed()).isTrue();
        assertThat(backfilled.verifiedClaims().getFirst().citations()).singleElement()
                .satisfies(cite -> assertThat(cite.verbatimQuote()).isEqualTo(longSentence));
    }

    private static DeterministicCitationVerifier.VerificationResult verify(Map<String, RulePassage> passages, String fields) {
        return DeterministicCitationVerifier.verifyWithSpans(answer(fields), passages, PassageSpanIndexer.index(passages), null);
    }

    private static String answer(String fields) {
        return """
                {"decision":"ANSWER","claims":[{"statement":"学生须提交申请。",%s}],"unaddressed_gaps":[]}
                """.formatted(fields);
    }

    private static RulePassage passage(String clauseNo, String content) {
        UUID id = UUID.randomUUID();
        return new RulePassage(id, id, id, "学生手册", "test-family", "2025", List.of("ALL"),
                clauseNo, clauseNo, "p.1", 1, content, content, "ab".repeat(32), 0.032, 0.9, 1, 1);
    }
}
