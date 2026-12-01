package com.zhku.knowledge.ruleagent;

import static org.assertj.core.api.Assertions.assertThat;

import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.ruleagent.DeterministicCitationVerifier.VerifiedCitation;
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

    @Test
    void spanIndexingCoversFullOriginalTextLosslesslyAcrossBoundaryShapes() {
        // 覆盖极短句、无标点条文、前导空白/全角空白/CRLF/但书尾注、UTF-16 代理对与混合中英文标点，确保切分完全可逆且无改写。
        assertThat(PassageSpanIndexer.index("P1", "")).isEmpty();

        List<String> samples = List.of(
                "免修。",
                "普通本科生修满培养方案规定的全部学分且符合学位授予条件",
                "  第三十二条\r\n一、免修；\r\n（一）转专业学生原已修读课程。\r\n但有下列情形之一的除外：考试作弊或旷考！\u3000注。",
                "学生𠀀应当遵守学校管理规定。\u00A0违纪处分条款适用🐾所有本科生。",
                "第一条 申请条件如下：1、已注册学籍;2、未受处分?《补充细则》另有规定的除外！”\n尾。"
        );

        for (int i = 0; i < samples.size(); i++) {
            String label = "P" + (i + 1);
            String content = samples.get(i);
            Map<String, PassageSpanIndexer.Span> spans = PassageSpanIndexer.index(label, content);

            assertThat(spans).isNotEmpty();
            assertThat(PassageSpanIndexer.index(label, content)).isEqualTo(spans);
            assertThat(spans.values().stream().map(span -> span.text(content)).collect(Collectors.joining()))
                    .as("样本 %s 拼接后必须与原 UTF-16 文本逐字一致", label)
                    .isEqualTo(content);

            int cursor = 0;
            int ordinal = 1;
            int totalNonWs = DeterministicCitationVerifier.nonWhitespaceLength(content, 0, content.length());
            for (var entry : spans.entrySet()) {
                assertThat(entry.getKey()).isEqualTo(label + "-S" + ordinal);
                PassageSpanIndexer.Span span = entry.getValue();
                assertThat(span.passageLabel()).isEqualTo(label);
                assertThat(span.start()).isEqualTo(cursor);
                assertThat(span.end()).isGreaterThan(span.start()).isLessThanOrEqualTo(content.length());
                assertThat(span.text(content)).isEqualTo(content.substring(span.start(), span.end()));
                // 切分边界不得劈开 UTF-16 代理对，确保下游字符串切片安全。
                if (span.start() < content.length()) {
                    assertThat(Character.isLowSurrogate(content.charAt(span.start()))).isFalse();
                }
                if (span.end() < content.length()) {
                    assertThat(Character.isLowSurrogate(content.charAt(span.end()))).isFalse();
                }
                if (totalNonWs >= DeterministicCitationVerifier.MIN_QUOTE_CHARS) {
                    assertThat(DeterministicCitationVerifier.nonWhitespaceLength(content, span.start(), span.end()))
                            .isGreaterThanOrEqualTo(DeterministicCitationVerifier.MIN_QUOTE_CHARS);
                }
                cursor = span.end();
                ordinal++;
            }
            assertThat(cursor).isEqualTo(content.length());
        }

        // 极短条款（少于 8 个非空白字符）经 spanId 回填后也应按原文总长下限通过核验。
        var shortPassages = Map.of("P1", passage("第一条", "免修。"));
        var shortResult = verify(shortPassages, "\"spanIds\":[\"P1-S1\"]");
        assertThat(shortResult.passed()).isTrue();
        assertThat(shortResult.verifiedClaims().getFirst().citations()).singleElement()
                .satisfies(cite -> assertThat(cite.verbatimQuote()).isEqualTo("免修。"));
    }

    @Test
    void crossMultiSpanAndMultiPassageBackfillRespectsMaxQuoteCapAndFinalVerifierInvariants() {
        String p1s1 = "学生按规定提交书面材料。";
        String p1s2 = "经学院初审后报教务部复核。";
        String p2s1 = "公共选修课未获得学分者可重新选课。";
        String p2s2 = "必修课首次考核不合格可申请补考。";
        String p2s3 = "\n缺考者不得参加当次正常补考。";
        String p2s4 = "获准重修者须按时参加课程教学。";
        String p3s1 = "转专业学生原已修读课程成绩有效。";
        String p3s2 = "超过培养方案规定的学分可予认定。";

        var passages = Map.of(
                "P1", passage("第十条", p1s1 + p1s2),
                "P2", passage("第十一条", p2s1 + p2s2 + p2s3 + p2s4),
                "P3", passage("第十二条", p3s1 + p3s2));
        var spans = PassageSpanIndexer.index(passages);

        String multiClaimJson = """
                {
                  "decision":"ANSWER",
                  "claims":[
                    {
                      "statement":"学生需按第十条、第十一条、第十二条提交材料并完成修读及学分认定。",
                      "spanIds":["P2-S2","P2-S1","P2-S2","P2-S4","P1-S2","P1-S1","P3-S2"]
                    },
                    {
                      "statement":"公共选修课未获学分及转专业课程认定适用第十一条与第十二条。",
                      "spanIds":["P2-S1","P3-S1"]
                    }
                  ],
                  "unaddressed_gaps":[]
                }
                """;
        var multiResult = DeterministicCitationVerifier.verifyWithSpans(multiClaimJson, passages, spans, null);
        assertThat(multiResult.passed()).isTrue();
        assertThat(multiResult.verifiedClaims()).hasSize(2);
        assertThat(multiResult.verifiedClaims().get(0).citations()).satisfiesExactly(
                c -> assertCitationMatches(c, "P2", p2s1 + p2s2),
                c -> assertCitationMatches(c, "P2", p2s4),
                c -> assertCitationMatches(c, "P1", p1s1 + p1s2),
                c -> assertCitationMatches(c, "P3", p3s2));
        assertThat(multiResult.verifiedClaims().get(1).citations()).satisfiesExactly(
                c -> assertCitationMatches(c, "P2", p2s1),
                c -> assertCitationMatches(c, "P3", p3s1));

        // 相邻句段合并若会超过 4096 字符合同上限，必须拆分保留两段独立引文而不是越界触发超长拒答。
        String long1 = "第一句前置说明：" + "甲".repeat(2200) + "。";
        String long2 = "第二句补充说明：" + "乙".repeat(2200) + "。";
        var longPassages = Map.of("P1", passage("第二十条", long1 + long2));
        var longResult = verify(longPassages, "\"spanIds\":[\"P1-S1\",\"P1-S2\"]");
        assertThat(longResult.passed()).isTrue();
        assertThat(longResult.verifiedClaims().getFirst().citations()).satisfiesExactly(
                c -> assertCitationMatches(c, "P1", long1),
                c -> assertCitationMatches(c, "P1", long2));

        // 服务端回填绝不绕过最终核验防线：空 spanIds、异年级片段与未绑定条款号必须继续拦截。
        assertThat(verify(passages, "\"spanIds\":[]").violations())
                .extracting(Violation::code).containsExactly(ViolationCode.MISSING_CITATIONS);

        UUID cohortId = UUID.randomUUID();
        var cohort2022Passage = new RulePassage(cohortId, cohortId, cohortId, "学生手册", "cohort-family", "2022",
                List.of("2022"), "第十一条", "第十一条", "p.1", 1, p2s1, p2s1, "ab".repeat(32), 0.03, 0.9, 1, 1);
        var cohortPassages = Map.of("P2", cohort2022Passage);
        var crossCohort = DeterministicCitationVerifier.verifyWithSpans(
                answer("\"spanIds\":[\"P2-S1\"]"), cohortPassages, PassageSpanIndexer.index(cohortPassages), "2024");
        assertThat(crossCohort.passed()).isFalse();
        assertThat(crossCohort.violations()).extracting(Violation::code).containsExactly(ViolationCode.CROSS_COHORT_PASSAGE);

        String ungroundedJson = """
                {"decision":"ANSWER","claims":[{"statement":"按第九十九条规定必须提交申请。","spanIds":["P1-S1"]}],"unaddressed_gaps":[]}
                """;
        var ungrounded = DeterministicCitationVerifier.verifyWithSpans(ungroundedJson, passages, spans, null);
        assertThat(ungrounded.passed()).isFalse();
        assertThat(ungrounded.violations()).extracting(Violation::code)
                .containsExactly(ViolationCode.UNGROUNDED_CLAUSE_REFERENCE);
    }

    private static void assertCitationMatches(VerifiedCitation citation, String expectedLabel, String expectedQuote) {
        assertThat(citation.passageLabel()).isEqualTo(expectedLabel);
        assertThat(citation.verbatimQuote()).isEqualTo(expectedQuote);
        assertThat(citation.passage().content().substring(citation.startInclusive(), citation.endExclusive()))
                .isEqualTo(expectedQuote);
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
