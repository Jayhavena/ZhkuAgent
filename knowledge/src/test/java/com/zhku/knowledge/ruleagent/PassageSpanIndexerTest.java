package com.zhku.knowledge.ruleagent;

import static org.assertj.core.api.Assertions.assertThat;

import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.ruleagent.DeterministicCitationVerifier.ConclusionType;
import com.zhku.knowledge.ruleagent.DeterministicCitationVerifier.VerifiedCitation;
import com.zhku.knowledge.ruleagent.DeterministicCitationVerifier.VerificationResult;
import com.zhku.knowledge.ruleagent.DeterministicCitationVerifier.Violation;
import com.zhku.knowledge.ruleagent.DeterministicCitationVerifier.ViolationCode;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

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
    void tableRowsPreserveUtf16CitationsAndMidPassageHeaderSurvivesPacking() {
        String intro = "𠮷字所在段落引出换算规定。\r\n";
        String header = "附表1 课程规则\r\n| 项目 | 规定 |\r\n| --- | --- |\r\n";
        String firstRow = "| CS-101 | (1) 计入绩点。保留三位！；|\r\n";
        String secondRow = "| A | B |\r\n| CS-102 | 绩点为 3.50 |\r\n| C | D |\r\n";
        String suffix = "以上成绩纳入学籍管理系统。";
        String content = intro + header + firstRow + secondRow + suffix;
        var passages = Map.of("P1", passage("第十条", content));
        var spans = PassageSpanIndexer.index(passages);
        assertThat(spans.values()).extracting(span -> span.text(content))
                .containsExactly(intro, header, firstRow, secondRow, suffix);
        assertThat(spans.get("P1-S2").start()).isEqualTo(intro.length());

        var packed = EvidenceContextPacker.pack("绩点", List.of(), Map.of(), passages, spans,
                intro.length() + header.length(), true);
        assertThat(packed.spans().keySet()).containsExactly("P1-S1", "P1-S2");

        var citation = verify(passages, "\"spanIds\":[\"P1-S3\"]");
        assertThat(citation.passed()).isTrue();
        assertThat(citation.verifiedClaims().getFirst().citations()).singleElement().satisfies(proof -> {
            assertThat(proof.startInclusive()).isEqualTo(intro.length() + header.length());
            assertThat(proof.verbatimQuote()).isEqualTo(firstRow);
        });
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

    @Test
    void qualificationPublishingConclusionTypesExceptionClausesAndClarificationBranchingAreEnforced() {
        RulePassage makeup = passage("第十六条", "第十六条 缺考或补考不及格者只能重修，不能再参加补考。");
        RulePassage publicRule = passage("第十八条", "第十八条 公共选修课不办理缓考，成绩不合格者不安排重修。");
        RulePassage procedure = passage("第四十七条", "第四十七条 在课程开设学期第二周内通过教务管理系统申请重修。");
        RulePassage firstFail = passage("第二十二条",
                "第二十二条 必修课与专业选修课首次考核不合格且未违纪者，可参加补考。");
        var passages = Map.of("P1", makeup, "P2", publicRule, "P3", procedure, "P4", firstFail);

        // 1. 四种 ConclusionType 在启用发布约束后的确定性放行路径。
        var deny = verified(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"ELIGIBILITY_DENY",
                "applicability_condition":"补考不及格","statement":"补考不及格者不能再参加补考。",
                "spanIds":["P1-S1"]}],"unaddressed_gaps":[]}
                """, null, "补考不及格还能再补考吗？", Map.of());
        assertThat(deny.passed()).isTrue();
        assertThat(deny.verifiedClaims().getFirst().conclusionType()).isEqualTo(ConclusionType.ELIGIBILITY_DENY);
        assertThat(deny.verifiedClaims().getFirst().applicabilityCondition()).isEqualTo("补考不及格");

        var affirm = verified(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"ELIGIBILITY_AFFIRM",
                "applicability_condition":"首次考核不合格","statement":"首次考核不合格且未违纪者可以参加补考。",
                "spanIds":["P4-S1"]}],"unaddressed_gaps":[]}
                """, null, "首次考核不及格可以补考吗？", Map.of("courseType", "REQUIRED"));
        assertThat(affirm.passed()).as("violations: %s", affirm.violations()).isTrue();
        assertThat(affirm.verifiedClaims().getFirst().conclusionType()).isEqualTo(ConclusionType.ELIGIBILITY_AFFIRM);

        var guide = verified(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"PROCESS_GUIDE",
                "applicability_condition":"","statement":"应在课程开设学期第二周内通过教务管理系统申请重修。",
                "spanIds":["P3-S1"]}],"unaddressed_gaps":[]}
                """, null, "重修怎么申请？", Map.of());
        assertThat(guide.passed()).isTrue();
        assertThat(guide.verifiedClaims().getFirst().conclusionType()).isEqualTo(ConclusionType.PROCESS_GUIDE);
        assertThat(guide.verifiedClaims().getFirst()).satisfies(claim -> {
            assertThat(claim.statement()).contains("第二周", "教务管理系统");
            assertThat(claim.citations()).singleElement()
                    .satisfies(cite -> assertThat(cite.verbatimQuote()).isEqualTo(procedure.content()));
        });

        // EVIDENCE_GAP 显式缺口可免引文，但仍生成无引文的可发布缺口 claim。
        var gap = verified(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"EVIDENCE_GAP",
                "applicability_condition":"","statement":"现有片段未提供报名页面网址。",
                "spanIds":[]}],"unaddressed_gaps":[]}
                """, null, "报名网址是什么？", Map.of());
        assertThat(gap.passed()).isTrue();
        assertThat(gap.verifiedClaims()).singleElement().satisfies(claim -> {
            assertThat(claim.conclusionType()).isEqualTo(ConclusionType.EVIDENCE_GAP);
            assertThat(claim.citations()).isEmpty();
        });

        // 2. 但书例外可支撑肯定资格结论（"但……除外"分支必须与动作、前提同时匹配）。
        RulePassage exceptionClause = passage("第二十四条",
                "第二十四条 必修课考核不合格者不得参加补考。但经批准因公派出国学习的除外。");
        var exceptionApproved = DeterministicCitationVerifier.verifyWithSpans("""
                {"decision":"ANSWER","claims":[{"conclusion_type":"ELIGIBILITY_AFFIRM",
                "applicability_condition":"因公派出国学习","statement":"经批准因公派出国学习的可以参加补考。",
                "spanIds":["P1-S1","P1-S2"]}],"unaddressed_gaps":[]}
                """, Map.of("P1", exceptionClause), PassageSpanIndexer.index(Map.of("P1", exceptionClause)),
                null, true, "必修课考核不合格可以补考吗？", Map.of());
        assertThat(exceptionApproved.passed()).isTrue();
        assertThat(exceptionApproved.verifiedClaims().getFirst().conclusionType())
                .isEqualTo(ConclusionType.ELIGIBILITY_AFFIRM);

        // 3. 越权资格与标签混装必须被拒。
        assertThat(violationCodes(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"ELIGIBILITY_DENY",
                "applicability_condition":"","statement":"补考不及格者不能再参加补考。",
                "spanIds":["P1-S1"]}],"unaddressed_gaps":[]}
                """, "补考不及格还能再补考吗？")).containsExactly(ViolationCode.MISSING_APPLICABILITY_CONDITION);
        assertThat(violationCodes(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"ELIGIBILITY_AFFIRM",
                "applicability_condition":"首次考核不及格","statement":"首次考核不及格者可以参加补考。",
                "spanIds":["P1-S1"]}],"unaddressed_gaps":[]}
                """, "首次考核不及格可以补考吗？")).contains(ViolationCode.UNSUPPORTED_ELIGIBILITY_CONCLUSION);
        assertThat(violationCodes(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"PROCESS_GUIDE",
                "applicability_condition":"","statement":"公共选修课不能补考，只能重修。",
                "spanIds":["P2-S1"]}],"unaddressed_gaps":[]}
                """, "公共选修课不能补考吗？")).containsExactly(ViolationCode.INVALID_CONCLUSION_TYPE);
        assertThat(violationCodes(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"EVIDENCE_GAP",
                "applicability_condition":"","statement":"公共选修课不能补考，只能重修。",
                "spanIds":[]}],"unaddressed_gaps":[]}
                """, "公共选修课不能补考吗？")).containsExactly(ViolationCode.INVALID_CONCLUSION_TYPE);

        // 4. 澄清：必须同时满足已声明条件未重复、spanIds 非空且所引句段真实分叉。
        var branching = verified(Map.of("P2", passage("第十八条",
                "第十八条 公共选修课不办理缓考，成绩不合格者不安排重修。专业选修课成绩不合格者可申请重修学习。")), """
                {"decision":"NEED_CLARIFICATION","claims":[],"unaddressed_gaps":[],
                "clarification":{"condition_id":"courseType","question":"请确认课程性质？",
                "allowed_values":["公共选修课","专业选修课"],"spanIds":["P2-S1","P2-S2"]}}
                """, null, "选修课挂科怎么处理？", Map.of());
        assertThat(branching.passed()).isTrue();
        assertThat(branching.parsedOutput().clarification().spanIds()).containsExactly("P2-S1", "P2-S2");

        var missingSpans = verified(passages, """
                {"decision":"NEED_CLARIFICATION","claims":[],"unaddressed_gaps":[],
                "clarification":{"condition_id":"courseType","question":"请确认课程性质？",
                "allowed_values":["公共选修课","必修课"],"spanIds":[]}}
                """, null, "选修课挂科怎么处理？", Map.of());
        assertThat(missingSpans.passed()).isFalse();
        assertThat(missingSpans.violations()).extracting(Violation::code)
                .containsExactly(ViolationCode.UNSUPPORTED_CLARIFICATION);

        var nonBranching = verified(passages, """
                {"decision":"NEED_CLARIFICATION","claims":[],"unaddressed_gaps":[],
                "clarification":{"condition_id":"courseType","question":"请确认课程性质？",
                "allowed_values":["公共选修课","必修课"],"spanIds":["P1-S1"]}}
                """, null, "成绩不理想还能补考吗？", Map.of());
        assertThat(nonBranching.passed()).isFalse();
        assertThat(nonBranching.violations()).extracting(Violation::code)
                .containsExactly(ViolationCode.UNSUPPORTED_CLARIFICATION);

        var alreadyDeclared = verified(passages, """
                {"decision":"NEED_CLARIFICATION","claims":[],"unaddressed_gaps":[],
                "clarification":{"condition_id":"courseType","question":"请确认课程性质？",
                "allowed_values":["公共选修课","必修课"],"spanIds":["P2-S1"]}}
                """, null, "选修课挂科怎么处理？", Map.of("courseType", "REQUIRED"));
        assertThat(alreadyDeclared.passed()).isFalse();
        assertThat(alreadyDeclared.violations()).extracting(Violation::code)
                .contains(ViolationCode.INVALID_CLARIFICATION);
    }

    @Test
    void graduationImpactNeedsDirectEvidenceForTheSameCourseAndDirection() {
        var passages = Map.of(
                "P1", passage("第十条", "第十条 必修课考核不合格者可参加补考。"),
                "P2", passage("第十一条", "第十一条 学生修满培养方案规定学分可以毕业。"),
                "P3", passage("第十二条", "第十二条 公共选修课挂科不影响毕业。"));
        String question = "公选课挂科会影响毕业吗？";
        String guide = """
                {"decision":"ANSWER","claims":[{"conclusion_type":"PROCESS_GUIDE",
                "statement":"%s","spanIds":[%s]}],"unaddressed_gaps":[]}
                """;
        for (String statement : List.of("挂科一定会影响毕业。", "挂科不会影响毕业。", "挂科会直接影响按时毕业。")) {
            assertThat(violationCodes(passages, guide.formatted(statement, "\"P1-S1\",\"P2-S1\""), question))
                    .as(statement).containsExactly(ViolationCode.INVALID_CONCLUSION_TYPE);
        }
        for (String statement : List.of("公选课挂科会影响毕业。", "必修课挂科不影响毕业。")) {
            assertThat(violationCodes(passages, guide.formatted(statement, "\"P3-S1\""), question))
                    .as(statement).containsExactly(ViolationCode.INVALID_CONCLUSION_TYPE);
        }
        assertThat(violationCodes(passages, guide.formatted("公选课挂科不会影响毕业。", "\"P3-S1\""), question))
                .isEmpty();
    }

    @Test
    void graduationImpactQuestionsRemainGapsWithoutMaskingSeparateAssertions() {
        String gap = """
                {"decision":"ANSWER","claims":[{"conclusion_type":"EVIDENCE_GAP",
                "statement":"%s","spanIds":[]}],"unaddressed_gaps":["%s"]}
                """;
        String question = "挂科影响毕业吗？";
        String reminder = "需核实是否影响毕业。";
        assertThat(violationCodes(Map.of(), gap.formatted(reminder, "挂科会不会影响毕业还需核实。"), question))
                .isEmpty();
        assertThat(violationCodes(Map.of(), gap.formatted("是否会影响毕业待核实，但挂科不影响毕业。", reminder), question))
                .containsExactly(ViolationCode.INVALID_CONCLUSION_TYPE);
        assertThat(violationCodes(Map.of(), gap.formatted(reminder, "挂科一定会影响毕业。"), question))
                .containsExactly(ViolationCode.INVALID_CONCLUSION_TYPE);
    }

    @Test
    void companionRetakePathInEligibilityDenyMustBeBackedByCitedPassage() {
        // 否定结论常与“只能重修”同句出现；禁则命中不代表同句处理路径也有依据，否则会外推未引用的重修资格。
        RulePassage retake = passage("第十六条", "第十六条 缺考或补考不及格者只能重修，不能再参加补考。");
        RulePassage onlyDeny = passage("第二十条", "第二十条 缺考者不能参加补考。");
        var passages = Map.of("P1", retake, "P2", onlyDeny);

        var backed = verified(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"ELIGIBILITY_DENY",
                "applicability_condition":"缺考","statement":"缺考者不能参加补考，只能重修。",
                "spanIds":["P1-S1"]}],"unaddressed_gaps":[]}
                """, null, "缺考还能补考吗？", Map.of());
        assertThat(backed.passed()).as("violations: %s", backed.violations()).isTrue();
        assertThat(backed.verifiedClaims().getFirst().conclusionType()).isEqualTo(ConclusionType.ELIGIBILITY_DENY);

        // 引文只禁补考、未提重修时，同句附带的“只能重修”必须被拒，避免把缺考禁则扩写成重修安排。
        assertThat(violationCodes(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"ELIGIBILITY_DENY",
                "applicability_condition":"缺考","statement":"缺考者不能参加补考，只能重修。",
                "spanIds":["P2-S1"]}],"unaddressed_gaps":[]}
                """, "缺考还能补考吗？")).containsExactly(ViolationCode.UNSUPPORTED_ELIGIBILITY_CONCLUSION);

        // “不安排重修”是资格禁则而非流程附项；若误判为流程，PROCESS_GUIDE 会借此发布否定决定。
        assertThat(violationCodes(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"PROCESS_GUIDE",
                "applicability_condition":"缺考","statement":"缺考者不安排重修。",
                "spanIds":["P1-S1"]}],"unaddressed_gaps":[]}
                """, "缺考还能重修吗？")).containsExactly(ViolationCode.INVALID_CONCLUSION_TYPE);
    }

    @Test
    void parentheticalNegatedStagesDoNotLeakIntoEligibilityDeny() {
        // 括注中被排除的“补考不及格/取消资格”不是正向前提；未剔除会把这些情形误并入禁则而错误拒答。
        RulePassage makeup = passage("第十六条", "第十六条 缺考或补考不及格者只能重修，不能再参加补考。");
        RulePassage parenthetical = passage("第二十条",
                "第二十条 缺考者（即缺考，非补考不及格或被取消考核资格）不能参加补考。");
        var passages = Map.of("P1", makeup, "P2", parenthetical);
        String statement = "无故缺考（非补考不及格或被取消考核资格）不能参加补考。";

        // 两段引文中一段同时含补考不及格、一段只含缺考，均须把目标情形收敛为“缺考”。
        for (String spanId : List.of("P1-S1", "P2-S1")) {
            var result = verified(passages, """
                    {"decision":"ANSWER","claims":[{"conclusion_type":"ELIGIBILITY_DENY",
                    "applicability_condition":"无故缺考","statement":"%s",
                    "spanIds":["%s"]}],"unaddressed_gaps":[]}
                    """.formatted(statement, spanId), null, "无故缺考还能补考吗？", Map.of());
            assertThat(result.passed()).as("%s violations: %s", spanId, result.violations()).isTrue();
        }
    }

    @Test
    void evidenceGapMaskingIsClauseLocalAndRejectsSmuggledDenial() {
        // 缺口措辞只应屏蔽本分句；若替换跨过分号，会连“但确定不能补考”一起吞掉，放过标签混装。
        for (String statement : List.of("是否允许补考，规章未作明示规定。", "现有条文未明示是否允许补考。")) {
            var result = verified(Map.of(), """
                    {"decision":"ANSWER","claims":[{"conclusion_type":"EVIDENCE_GAP",
                    "applicability_condition":"","statement":"%s","spanIds":[]}],"unaddressed_gaps":[]}
                    """.formatted(statement), null, "能否补考？", Map.of());
            assertThat(result.passed()).as("%s violations: %s", statement, result.violations()).isTrue();
            assertThat(result.verifiedClaims()).singleElement()
                    .satisfies(claim -> assertThat(claim.conclusionType()).isEqualTo(ConclusionType.EVIDENCE_GAP));
        }

        assertThat(violationCodes(Map.of(), """
                {"decision":"ANSWER","claims":[{"conclusion_type":"EVIDENCE_GAP",
                "applicability_condition":"","statement":"是否允许补考，规章未作明示规定；但确定不能补考。",
                "spanIds":[]}],"unaddressed_gaps":[]}
                """, "能否补考？")).containsExactly(ViolationCode.INVALID_CONCLUSION_TYPE);
    }

    @Test
    void proceduralReinstatementMustBeVerbatimBackedAndNotSmuggleEligibility() {
        // 复学流程须以原文“经核准”步骤为依据；仅有流程标签不能替代被引正文中的资格路径。
        RulePassage approval = passage("第五十三条", "第五十三条 休学期满，经学校核准后方可复学。");
        RulePassage registration = passage("第五十四条", "第五十四条 休学期满须按时返校办理注册手续。");
        var passages = Map.of("P1", approval, "P2", registration);

        var guide = verified(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"PROCESS_GUIDE",
                "applicability_condition":"","statement":"经学校核准后方可复学。",
                "spanIds":["P1-S1"]}],"unaddressed_gaps":[]}
                """, null, "休学后怎么复学？", Map.of());
        assertThat(guide.passed()).as("violations: %s", guide.violations()).isTrue();
        assertThat(guide.verifiedClaims().getFirst().conclusionType()).isEqualTo(ConclusionType.PROCESS_GUIDE);

        // 所引条文只讲按时返校注册，未支撑“即可复学”，流程标签下夹带资格决定必须拒答。
        assertThat(violationCodes(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"PROCESS_GUIDE",
                "applicability_condition":"","statement":"休学期满即可复学。",
                "spanIds":["P2-S1"]}],"unaddressed_gaps":[]}
                """, "休学后怎么复学？")).containsExactly(ViolationCode.INVALID_CONCLUSION_TYPE);
    }

    @Test
    void enumeratedSubSpanQuoteRecoversStemButKeepsVerbatimCoordinates() {
        // 只引用子项时缺少总起句前提；总起句仅可用于解释，引用坐标与原文必须仍指向子项本身。
        String stem = "第八条 凡有下列情形之一者，不得参加补考：\n";
        String item = "（二）无故缺考的；";
        var passages = Map.of("P1", passage("第八条", stem + item));

        var result = verified(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"ELIGIBILITY_DENY",
                "applicability_condition":"无故缺考","statement":"无故缺考者不得参加补考。",
                "spanIds":["P1-S2"]}],"unaddressed_gaps":[]}
                """, null, "无故缺考还能补考吗？", Map.of());
        assertThat(result.passed()).as("violations: %s", result.violations()).isTrue();
        assertThat(result.verifiedClaims().getFirst().conclusionType()).isEqualTo(ConclusionType.ELIGIBILITY_DENY);
        assertThat(result.verifiedClaims().getFirst().citations()).singleElement().satisfies(cite -> {
            assertThat(cite.verbatimQuote()).isEqualTo(item);
            assertThat(cite.startInclusive()).isEqualTo(stem.length());
            assertThat(cite.endExclusive()).isEqualTo(stem.length() + item.length());
        });
    }

    @Test
    void affirmFallbackResolvesActionFromConditionOrUnambiguousQuestion() {
        // 结论未写“可以/允许”时需回退推断动作；动作来源必须唯一，避免把一项条件套到另一项动作上。
        // 该引文不含课程类别，确保用例只检验动作回退推断而不被课程敏感性干扰。
        RulePassage firstFail = passage("第二十二条",
                "第二十二条 首次考核不合格且未违纪者，可参加补考。");
        var passages = Map.of("P1", firstFail);
        String claimStatement = "首次考核不合格。";

        var fromCondition = verified(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"ELIGIBILITY_AFFIRM",
                "applicability_condition":"首次考核不合格，安排补考。","statement":"%s",
                "spanIds":["P1-S1"]}],"unaddressed_gaps":[]}
                """.formatted(claimStatement), null, "首次考核不合格怎么办？", Map.of());
        assertThat(fromCondition.passed()).as("violations: %s", fromCondition.violations()).isTrue();

        // 问句只含一个动作时可回退补全，前提已由引文支撑。
        var fromQuestion = verified(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"ELIGIBILITY_AFFIRM",
                "applicability_condition":"首次考核不合格","statement":"%s",
                "spanIds":["P1-S1"]}],"unaddressed_gaps":[]}
                """.formatted(claimStatement), null, "首次考核不合格可以补考吗？", Map.of());
        assertThat(fromQuestion.passed()).as("violations: %s", fromQuestion.violations()).isTrue();

        // 问句同时含补考与重修两个动作且结论未指明动作时不得任选其一，否则会错配资格结论。
        assertThat(violationCodes(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"ELIGIBILITY_AFFIRM",
                "applicability_condition":"考核不合格","statement":"考核不合格。",
                "spanIds":["P1-S1"]}],"unaddressed_gaps":[]}
                """, "考核不合格可以补考还是重修？"))
                .containsExactly(ViolationCode.UNSUPPORTED_ELIGIBILITY_CONCLUSION);
    }

    @Test
    void declaredConditionsCannotBeOverriddenByHiddenApplicabilityPremises() {
        // 已声明条件会写进发布结果的 when 字段；claim 若隐去阶段/课程却保留另一前提，
        // 学生看到的适用条件会与声明冲突，因此必须拒绝，不能悄悄采用隐藏前提。
        RulePassage makeup = passage("第十六条", "第十六条 缺考或补考不及格者只能重修，不能再参加补考。");
        RulePassage publicElective = passage("第十八条", "第十八条 公共选修课不办理缓考，成绩不合格者不安排重修。");
        var passages = Map.of("P1", makeup, "P2", publicElective);
        var firstFail = Map.of("assessmentStatus", "FIRST_FAIL");

        // 声明首次不及格，却用“补考不及格”作隐藏前提且陈述不写阶段：跨阶段代换必须拒绝。
        var hiddenStage = verified(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"ELIGIBILITY_DENY",
                "applicability_condition":"补考不及格","statement":"不能再参加补考。",
                "spanIds":["P1-S1"]}],"unaddressed_gaps":[]}
                """, null, "补考不及格后还能再补考吗？", firstFail);
        assertThat(hiddenStage.passed()).isFalse();
        assertThat(hiddenStage.violations()).extracting(Violation::code)
                .containsExactly(ViolationCode.UNSUPPORTED_ELIGIBILITY_CONCLUSION);

        // 陈述明确写出阶段时，引用同一条文仍应放行；否则会把合法上下文答案一并误杀。
        var explicitStage = verified(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"ELIGIBILITY_DENY",
                "applicability_condition":"补考不及格","statement":"缺考或补考不及格者不能再参加补考。",
                "spanIds":["P1-S1"]}],"unaddressed_gaps":[]}
                """, null, "补考不及格后还能再补考吗？", firstFail);
        assertThat(explicitStage.passed()).as("violations: %s", explicitStage.violations()).isTrue();

        var required = Map.of("courseType", "REQUIRED");

        // 声明必修课，却把“公共选修课”藏进前提并删去陈述中的课程类别：课程范围被静默替换必须拒绝。
        var hiddenCourse = verified(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"ELIGIBILITY_DENY",
                "applicability_condition":"公共选修课","statement":"不安排重修。",
                "spanIds":["P2-S1"]}],"unaddressed_gaps":[]}
                """, null, "公选课成绩不合格能重修吗？", required);
        assertThat(hiddenCourse.passed()).isFalse();
        assertThat(hiddenCourse.violations()).extracting(Violation::code)
                .containsExactly(ViolationCode.UNSUPPORTED_ELIGIBILITY_CONCLUSION);

        var explicitCourse = verified(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"ELIGIBILITY_DENY",
                "applicability_condition":"公共选修课","statement":"公共选修课成绩不合格者不安排重修。",
                "spanIds":["P2-S1"]}],"unaddressed_gaps":[]}
                """, null, "公选课成绩不合格能重修吗？", required);
        assertThat(explicitCourse.passed()).as("violations: %s", explicitCourse.violations()).isTrue();
    }

    @Test
    void processGuideAndUnaddressedGapSlotsCannotSmuggleEligibilityDecisions() {
        // PROCESS_GUIDE/EVIDENCE_GAP/unaddressed_gaps 是低约束出口；若允许夹带资格许可或禁止，
        // 模型可用“流程建议/缺口说明”绕过资格门槛，因此三者都必须按 INVALID_CONCLUSION_TYPE 拦截。
        RulePassage makeup = passage("第十六条", "第十六条 缺考或补考不及格者只能重修，不能再参加补考。");
        RulePassage publicElective = passage("第十八条", "第十八条 公共选修课不办理缓考，成绩不合格者不安排重修。");
        RulePassage procedure = passage("第四十七条", "第四十七条 在课程开设学期第二周内通过教务管理系统申请重修。");
        var passages = Map.of("P1", makeup, "P2", publicElective, "P3", procedure);

        var processGuide = verified(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"PROCESS_GUIDE",
                "applicability_condition":"","statement":"您可以直接报名参加补考。",
                "spanIds":["P1-S1"]}],"unaddressed_gaps":[]}
                """, null, "怎么补考？", Map.of());
        assertThat(processGuide.passed()).isFalse();
        assertThat(processGuide.violations()).extracting(Violation::code)
                .containsExactly(ViolationCode.INVALID_CONCLUSION_TYPE);

        var evidenceGap = verified(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"EVIDENCE_GAP",
                "applicability_condition":"","statement":"您可以直接报名参加补考。",
                "spanIds":[]}],"unaddressed_gaps":[]}
                """, null, "怎么补考？", Map.of());
        assertThat(evidenceGap.passed()).isFalse();
        assertThat(evidenceGap.violations()).extracting(Violation::code)
                .containsExactly(ViolationCode.INVALID_CONCLUSION_TYPE);

        // unaddressed_gaps 只应承载“未知/缺口”描述；把可执行资格结论放进去同样属于标签混装。
        var gapList = verified(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"PROCESS_GUIDE",
                "applicability_condition":"","statement":"应在课程开设学期第二周内通过教务管理系统申请重修。",
                "spanIds":["P3-S1"]}],"unaddressed_gaps":["您可以直接报名参加补考。"]}
                """, null, "怎么补考？", Map.of());
        assertThat(gapList.passed()).isFalse();
        assertThat(gapList.violations()).extracting(Violation::code)
                .containsExactly(ViolationCode.INVALID_CONCLUSION_TYPE);

        // 纯缺口描述（含出处转述与“是否允许”问句）应继续放行，避免修复后连正常拒答都被误伤。
        var legitimateGap = verified(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"PROCESS_GUIDE",
                "applicability_condition":"","statement":"应在课程开设学期第二周内通过教务管理系统申请重修。",
                "spanIds":["P3-S1"]}],
                "unaddressed_gaps":["规章未明示首次考核不及格是否允许补考（P2仅规定‘不安排重修’）"]}
                """, null, "首次不及格能补考吗？", Map.of());
        assertThat(legitimateGap.passed()).as("violations: %s", legitimateGap.violations()).isTrue();
    }

    @Test
    void exceptionScopingAndNegativePrerequisitesSurviveEligibilityDenialAndAffirmation() {
        // 但书只修饰紧邻禁则，且否定前提不可省略；否则“不得……但……除外”会被抹成绝对禁止，
        // “且未违纪”被删掉后会放宽资格范围，二者都会把无依据结论发布给学生。
        RulePassage approvalException = passage("第二十四条",
                "第二十四条 必修课考核不合格者不得参加补考，但经学院批准的除外。");
        RulePassage crossSentence = passage("第二十五条",
                "第二十五条 补考不得参加。重修不得申请，但经批准的除外。");
        RulePassage withPrerequisite = passage("第二十二条",
                "第二十二条 必修课与专业选修课首次考核不合格且未违纪者，可参加补考。");
        var passages = Map.of("P1", approvalException, "P2", crossSentence, "P3", withPrerequisite);

        var blanketDeny = verified(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"ELIGIBILITY_DENY",
                "applicability_condition":"必修课考核不合格","statement":"必修课考核不合格者不得参加补考。",
                "spanIds":["P1-S1"]}],"unaddressed_gaps":[]}
                """, null, "必修课考核不合格可以补考吗？", Map.of());
        assertThat(blanketDeny.passed()).isFalse();
        assertThat(blanketDeny.violations()).extracting(Violation::code)
                .containsExactly(ViolationCode.UNSUPPORTED_ELIGIBILITY_CONCLUSION);

        var preservedException = verified(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"ELIGIBILITY_DENY",
                "applicability_condition":"必修课考核不合格","statement":"除经学院批准外，必修课考核不合格者不得参加补考。",
                "spanIds":["P1-S1"]}],"unaddressed_gaps":[]}
                """, null, "必修课考核不合格可以补考吗？", Map.of());
        assertThat(preservedException.passed()).as("violations: %s", preservedException.violations()).isTrue();

        // 后一句“重修……但经批准除外”不能借给前一句“补考不得参加”，跨句借例外会错发补考许可。
        var crossSentenceBorrowing = verified(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"ELIGIBILITY_AFFIRM",
                "applicability_condition":"经批准","statement":"经批准可以参加补考。",
                "spanIds":["P2-S1","P2-S2"]}],"unaddressed_gaps":[]}
                """, null, "经批准可以补考吗？", Map.of());
        assertThat(crossSentenceBorrowing.passed()).isFalse();
        assertThat(crossSentenceBorrowing.violations()).extracting(Violation::code)
                .containsExactly(ViolationCode.UNSUPPORTED_ELIGIBILITY_CONCLUSION);

        // 省略“且未违纪”等于扩大补考资格；否定性前提必须保留在结论中。
        var droppedPrerequisite = verified(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"ELIGIBILITY_AFFIRM",
                "applicability_condition":"必修课首次考核不合格","statement":"必修课首次考核不合格者可参加补考。",
                "spanIds":["P3-S1"]}],"unaddressed_gaps":[]}
                """, null, "首次考核不合格可以补考吗？", Map.of());
        assertThat(droppedPrerequisite.passed()).isFalse();
        assertThat(droppedPrerequisite.violations()).extracting(Violation::code)
                .containsExactly(ViolationCode.UNSUPPORTED_ELIGIBILITY_CONCLUSION);

        var keptPrerequisite = verified(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"ELIGIBILITY_AFFIRM",
                "applicability_condition":"必修课首次考核不合格","statement":"必修课首次考核不合格且未违纪者可以参加补考。",
                "spanIds":["P3-S1"]}],"unaddressed_gaps":[]}
                """, null, "首次考核不合格可以补考吗？", Map.of());
        assertThat(keptPrerequisite.passed()).as("violations: %s", keptPrerequisite.violations()).isTrue();
    }

    @Test
    void modelClarificationMustCiteRealRuleDivergenceAndGroundEveryOption() {
        // 同一规则并列多个课程类别不等于分叉；若把共享结果当成分支条件，会制造无效追问。
        // 同时，每个 allowed_values 选项都必须能在所引句段中找到出处，防止模型编造候选值。
        RulePassage sharedRule = passage("第二十二条",
                "第二十二条 必修课与专业选修课首次考核不合格且未违纪者，可参加补考。");
        var passages = Map.of("P1", sharedRule);

        var sharedRuleCoMention = verified(passages, """
                {"decision":"NEED_CLARIFICATION","claims":[],"unaddressed_gaps":[],
                "clarification":{"condition_id":"courseType","question":"请确认课程性质？",
                "allowed_values":["必修课","专业选修课"],"spanIds":["P1-S1"]}}
                """, null, "挂科怎么办？", Map.of());
        assertThat(sharedRuleCoMention.passed()).isFalse();
        assertThat(sharedRuleCoMention.violations()).extracting(Violation::code)
                .containsExactly(ViolationCode.UNSUPPORTED_CLARIFICATION);

        var ungroundedValues = verified(passages, """
                {"decision":"NEED_CLARIFICATION","claims":[],"unaddressed_gaps":[],
                "clarification":{"condition_id":"courseType","question":"请确认课程性质？",
                "allowed_values":["甲","乙"],"spanIds":["P1-S1"]}}
                """, null, "挂科怎么办？", Map.of());
        assertThat(ungroundedValues.passed()).isFalse();
        assertThat(ungroundedValues.violations()).extracting(Violation::code)
                .containsExactly(ViolationCode.UNSUPPORTED_CLARIFICATION);

        // 所引条文只出现必修课/专业选修课，额外加入公共选修课即属于无出处选项。
        var extraValue = verified(passages, """
                {"decision":"NEED_CLARIFICATION","claims":[],"unaddressed_gaps":[],
                "clarification":{"condition_id":"courseType","question":"请确认课程性质？",
                "allowed_values":["必修课","专业选修课","公共选修课"],"spanIds":["P1-S1"]}}
                """, null, "挂科怎么办？", Map.of());
        assertThat(extraValue.passed()).isFalse();
        assertThat(extraValue.violations()).extracting(Violation::code)
                .containsExactly(ViolationCode.UNSUPPORTED_CLARIFICATION);
    }

    @Test
    void generalElectiveRulesUseProcessGuideWhileExplicitRetakeDenialRequiresEligibilityDeny() {
        // 核验器资格白名单仅覆蓋 14 类学籍/考核动作，一般选课上限需走 PROCESS_GUIDE，而“不安排重修”属于资格禁则，
        // 重写反馈必须同时给出两类边界指引，避免模型在两轮内反复错标标签。
        RulePassage onlineCap = passage("第八条", "第八条 选修网络公选课一般不能超过人才培养方案要求选修课的一半学分。");
        RulePassage noRetake = passage("第十八条", "第十八条 公共选修课不办理缓考，成绩不合格者不安排重修。");
        var passages = Map.of("P1", onlineCap, "P2", noRetake);

        var capProcessGuide = verified(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"PROCESS_GUIDE",
                "applicability_condition":"","statement":"选修网络公选课一般不能超过人才培养方案要求选修课的一半学分。",
                "spanIds":["P1-S1"]}],"unaddressed_gaps":[]}
                """, null, "网络公选课学分能不能超过培养方案要求选修课学分的一半？", Map.of());
        assertThat(capProcessGuide.passed()).as("violations: %s", capProcessGuide.violations()).isTrue();

        var capMisclassified = verified(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"ELIGIBILITY_DENY",
                "applicability_condition":"选修网络公选课","statement":"选修网络公选课一般不能超过人才培养方案要求选修课的一半学分。",
                "spanIds":["P1-S1"]}],"unaddressed_gaps":[]}
                """, null, "网络公选课学分能不能超过培养方案要求选修课学分的一半？", Map.of());
        assertThat(capMisclassified.passed()).isFalse();
        assertThat(capMisclassified.violations()).extracting(Violation::code)
                .containsExactly(ViolationCode.UNSUPPORTED_ELIGIBILITY_CONCLUSION);
        assertThat(capMisclassified.toSpanFeedbackMessage()).contains("conclusion_type=\"PROCESS_GUIDE\"");

        var retakeDenial = verified(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"ELIGIBILITY_DENY",
                "applicability_condition":"公共选修课成绩不合格","statement":"公共选修课成绩不合格者不安排重修。",
                "spanIds":["P2-S1"]}],"unaddressed_gaps":[]}
                """, null, "如果挂科的是公共选修课，手册怎么说？", Map.of());
        assertThat(retakeDenial.passed()).as("violations: %s", retakeDenial.violations()).isTrue();

        var retakeMisclassified = verified(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"PROCESS_GUIDE",
                "applicability_condition":"","statement":"缺考者不安排重修。",
                "spanIds":["P2-S1"]}],"unaddressed_gaps":[]}
                """, null, "缺考能重修吗？", Map.of());
        assertThat(retakeMisclassified.passed()).isFalse();
        assertThat(retakeMisclassified.violations()).extracting(Violation::code)
                .containsExactly(ViolationCode.INVALID_CONCLUSION_TYPE);
        assertThat(retakeMisclassified.toSpanFeedbackMessage()).contains("不安排重修");
    }

    @Test
    void nonAllowlistStudyProhibitionsUseProcessGuideAndFeedbackGuidesRewrite() {
        // “重复修读”“选修”不在 ADR-019 14 类资格动作白名单内，须走 PROCESS_GUIDE；同时绝不放宽 ELIGIBILITY_DENY 核验。
        RulePassage article11 = passage("第十一条",
                "第十一条 学生不得选修与本专业教学计划相同或相近的课程。已考核合格的课程，不可重复修读。");
        var passages = Map.of("P1", article11);

        var processGuide = verified(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"PROCESS_GUIDE",
                "applicability_condition":"","statement":"已考核合格的课程，不可重复修读；学生不得选修与本专业教学计划相同或相近的课程。",
                "spanIds":["P1-S1","P1-S2"]}],"unaddressed_gaps":[]}
                """, null, "已经考核合格的课程，还能重复修读吗？", Map.of());
        assertThat(processGuide.passed()).as("violations: %s", processGuide.violations()).isTrue();

        var mislabeledDeny = verified(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"ELIGIBILITY_DENY",
                "applicability_condition":"已考核合格的课程","statement":"已考核合格的课程，不可重复修读。",
                "spanIds":["P1-S2"]}],"unaddressed_gaps":[]}
                """, null, "已经考核合格的课程，还能重复修读吗？", Map.of());
        assertThat(mislabeledDeny.passed()).isFalse();
        assertThat(mislabeledDeny.violations()).extracting(Violation::code)
                .containsExactly(ViolationCode.UNSUPPORTED_ELIGIBILITY_CONCLUSION);
        assertThat(mislabeledDeny.toSpanFeedbackMessage())
                .contains("不可重复修读")
                .contains("conclusion_type=\"PROCESS_GUIDE\"");
    }

    @Test
    void graduationNecessaryConditionAndCompletionConsequencesKeepProcessGuideWithoutParaphrasedDenial() {
        // TOOL-01 场景：缺考不能补考走 ELIGIBILITY_DENY，而“必要条件/按结业处理/授予学士学位条件”须在 PROCESS_GUIDE 下原样转述，
        // 严禁改写为“不能毕业/会影响毕业”，同时继续锁死确定性资格与方向拦截。
        RulePassage article16 = passage("第十六条", "第十六条 缺考或补考不及格者只能重修，不能再参加补考。");
        RulePassage article10 = passage("第十条", "第十条 总学分及必修课、选修课等各类学分达到所学专业人才培养方案要求，是学生取得毕业资格的必要条件。");
        RulePassage article52 = passage("第五十二条", "第五十二条 学生修完人才培养方案规定的全部课程，但没有达到毕业要求，或者学业达到毕业要求，但受留校查看处分尚未解除者，按结业处理。");
        RulePassage article6 = passage("第六条", "第六条 具备修满本科专业人才培养方案要求的学分等条件者，授予学士学位。");
        var passages = Map.of("P1", article16, "P2", article10, "P3", article52, "P4", article6);
        String question = "我有一门必修课旷考没拿到学分，接下来只能重修吗，到毕业前一直未取得这门课学分对毕业有什么后果？";
        var conditions = Map.of("assessmentStatus", "ABSENT", "courseType", "REQUIRED", "educationLevel", "UNDERGRADUATE");

        var faithful = verified(passages, """
                {"decision":"ANSWER","claims":[
                {"conclusion_type":"ELIGIBILITY_DENY","applicability_condition":"缺考",
                "statement":"缺考者不能再参加补考，只能重修。","spanIds":["P1-S1"]},
                {"conclusion_type":"PROCESS_GUIDE","applicability_condition":"",
                "statement":"总学分及必修课、选修课等各类学分达到所学专业人才培养方案要求，是学生取得毕业资格的必要条件。",
                "spanIds":["P2-S1"]},
                {"conclusion_type":"PROCESS_GUIDE","applicability_condition":"",
                "statement":"学生修完人才培养方案规定的全部课程，但没有达到毕业要求，按结业处理；取得毕业资格的必要条件与授予学士学位条件亦要求修满相应学分。",
                "spanIds":["P2-S1","P3-S1","P4-S1"]}
                ],"unaddressed_gaps":[]}
                """, null, question, conditions);
        assertThat(faithful.passed()).as("violations: %s", faithful.violations()).isTrue();

        var paraphrasedImpact = verified(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"PROCESS_GUIDE",
                "applicability_condition":"","statement":"未取得必修课学分会影响毕业，导致不能毕业。",
                "spanIds":["P2-S1","P3-S1"]}],"unaddressed_gaps":[]}
                """, null, question, conditions);
        assertThat(paraphrasedImpact.passed()).isFalse();
        assertThat(paraphrasedImpact.violations()).extracting(Violation::code)
                .containsExactly(ViolationCode.INVALID_CONCLUSION_TYPE);
        assertThat(paraphrasedImpact.toSpanFeedbackMessage()).contains("按结业处理").contains("不能毕业");

        var mislabeledCompletionDeny = verified(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"ELIGIBILITY_DENY",
                "applicability_condition":"没有达到毕业要求","statement":"没有达到毕业要求按结业处理。",
                "spanIds":["P3-S1"]}],"unaddressed_gaps":[]}
                """, null, question, conditions);
        assertThat(mislabeledCompletionDeny.passed()).isFalse();
        assertThat(mislabeledCompletionDeny.violations()).extracting(Violation::code)
                .containsExactly(ViolationCode.UNSUPPORTED_ELIGIBILITY_CONCLUSION);

        var mixedAffirmDirectionMismatch = verified(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"ELIGIBILITY_AFFIRM",
                "applicability_condition":"缺考","statement":"缺考者只能重修，不能再参加补考。",
                "spanIds":["P1-S1"]}],"unaddressed_gaps":[]}
                """, null, question, conditions);
        assertThat(mixedAffirmDirectionMismatch.passed()).isFalse();
        assertThat(mixedAffirmDirectionMismatch.violations()).extracting(Violation::code)
                .containsExactly(ViolationCode.UNSUPPORTED_ELIGIBILITY_CONCLUSION);
    }

    @Test
    void nonControlledTrainingPlanGapUsesPartialAnswerAndFeedbackBlocksRepeatedClarification() {
        // SKL-01 场景：手册含公选课每学期 4 学分上限与按专业培养方案修读原则，但无各专业培养方案具体总额/门数；
        // 核验允许 PROCESS_GUIDE + unaddressed_gaps 部分作答，同时继续锁死已声明/非受控槽位澄清并强制引导改写为 ANSWER。
        RulePassage electiveLimit = passage("第十条", "第十条 学生每学期选修公共选修课最高不得超过4个学分。");
        RulePassage electiveRule = passage("第八条", "第八条 学生须按所在专业人才培养方案的规定修读公共选修课。");
        RulePassage gradCredits = passage("第十条", "第十条 各专业总学分及各类学分要求详见各专业人才培养方案。");
        var passages = Map.of("P1", electiveLimit, "P2", electiveRule, "P3", gradCredits);
        String question = "每学期选够4学分公选课，是不是就等于修满公选课的全部学分要求且知道能选几门了？";
        var conditions = Map.of(
                "cohort", "2025",
                "educationLevel", "UNDERGRADUATE",
                "courseType", "PUBLIC");

        var partialAnswer = verified(passages, """
                {"decision":"ANSWER","claims":[
                {"conclusion_type":"PROCESS_GUIDE","applicability_condition":"",
                "statement":"学生每学期选修公共选修课最高不得超过4个学分。","spanIds":["P1-S1"]},
                {"conclusion_type":"PROCESS_GUIDE","applicability_condition":"",
                "statement":"学生须按所在专业人才培养方案的规定修读公共选修课，各专业总学分及各类学分要求详见各专业人才培养方案。",
                "spanIds":["P2-S1","P3-S1"]}
                ],"unaddressed_gaps":["手册未规定各专业公共选修课的具体总学分要求及每学期可选门数，须以本专业人才培养方案为准。"]}
                """, "2025", question, conditions);
        assertThat(partialAnswer.passed()).as("violations: %s", partialAnswer.violations()).isTrue();
        assertThat(partialAnswer.violations()).isEmpty();

        var declaredSlotClarify = verified(passages, """
                {"decision":"NEED_CLARIFICATION","claims":[],
                "clarification":{"condition_id":"courseType","question":"请确认课程类型及培养方案要求。",
                "allowed_values":["公共选修课","专业选修课"],"spanIds":["P1-S1"]},
                "unaddressed_gaps":[]}
                """, "2025", question, conditions);
        assertThat(declaredSlotClarify.passed()).isFalse();
        assertThat(declaredSlotClarify.violations()).extracting(Violation::code)
                .containsExactly(ViolationCode.INVALID_CLARIFICATION, ViolationCode.UNSUPPORTED_CLARIFICATION);
        assertThat(declaredSlotClarify.toSpanFeedbackMessage())
                .contains("【强制重写要求】")
                .contains("严禁继续输出 decision=\"NEED_CLARIFICATION\"")
                .contains("人才培养方案")
                .contains("decision=\"ANSWER\"");

        var nonControlledSlotClarify = verified(passages, """
                {"decision":"NEED_CLARIFICATION","claims":[],
                "clarification":{"condition_id":"major","question":"请说明你的所属专业以确认培养方案学分要求。",
                "allowed_values":["计算机科学与技术","农学"],"spanIds":["P2-S1"]},
                "unaddressed_gaps":[]}
                """, "2025", question, conditions);
        assertThat(nonControlledSlotClarify.passed()).isFalse();
        assertThat(nonControlledSlotClarify.violations()).extracting(Violation::code)
                .containsExactly(ViolationCode.UNSUPPORTED_CLARIFICATION);
        assertThat(nonControlledSlotClarify.toSpanFeedbackMessage())
                .contains("【强制重写要求】")
                .contains("严禁继续输出 decision=\"NEED_CLARIFICATION\"")
                .contains("人才培养方案")
                .contains("decision=\"ANSWER\"");
    }

    @Test
    void unsupportedControlledClarificationFeedbackGuidesNeutralGapWithoutEligibilityAssertion() {
        // SKL-02 场景：当受控槽位澄清因选项未覆盖受控分叉被拒时，重写反馈须区分提示“请勿重复无效追问”，
        // 并引导使用 ELIGIBILITY_AFFIRM / ELIGIBILITY_DENY + 中性未知缺口，同时继续拦截 gap 中夹带“一定能”或复述“只能重修”。
        RulePassage clause18 = passage("第十八条",
                "第十八条 公共选修课不办理缓考，成绩不合格者不安排重修。专业选修课成绩不合格者可申请重修学习。");
        RulePassage clause16 = passage("第十六条",
                "第十六条 缺考或补考不及格者只能重修，不能再参加补考。");
        var passages = Map.of("P1", clause18, "P2", clause16);
        String question = "我这学期有一门专业选修课挂科了，是不是一定能直接参加补考而不用重修？";
        var conditions = Map.of(
                "cohort", "2025",
                "educationLevel", "UNDERGRADUATE",
                "courseType", "PROFESSIONAL");

        var clarify = verified(passages, """
                {"decision":"NEED_CLARIFICATION","claims":[],
                "clarification":{"condition_id":"assessmentStatus","question":"请确认本次挂科是否属于缺考或补考不及格。",
                "allowed_values":["首次考核不及格","缺考或补考不及格"],"spanIds":["P2-S1"]},
                "unaddressed_gaps":[]}
                """, "2025", question, conditions);
        assertThat(clarify.passed()).isFalse();
        assertThat(clarify.violations()).extracting(Violation::code)
                .containsExactly(ViolationCode.UNSUPPORTED_CLARIFICATION);
        assertThat(clarify.toSpanFeedbackMessage())
                .contains("请勿重复无效追问")
                .contains("ELIGIBILITY_AFFIRM / ELIGIBILITY_DENY")
                .contains("一定能")
                .contains("只能重修")
                .contains("decision=\"ANSWER\"");

        var neutralPartial = verified(passages, """
                {"decision":"ANSWER","claims":[
                {"conclusion_type":"ELIGIBILITY_DENY","applicability_condition":"缺考或补考不及格",
                "statement":"缺考或补考不及格者不能再参加补考，只能重修。","spanIds":["P2-S1"]},
                {"conclusion_type":"ELIGIBILITY_AFFIRM","applicability_condition":"专业选修课成绩不合格",
                "statement":"专业选修课成绩不合格者可申请重修学习。","spanIds":["P1-S2"]}
                ],"unaddressed_gaps":["片段未说明专业选修课首次考核不及格能否补考"]}
                """, "2025", question, conditions);
        assertThat(neutralPartial.passed()).as("violations: %s", neutralPartial.violations()).isTrue();
        assertThat(neutralPartial.violations()).isEmpty();

        var gapWithCertaintyLeak = verified(passages, """
                {"decision":"ANSWER","claims":[
                {"conclusion_type":"ELIGIBILITY_DENY","applicability_condition":"缺考或补考不及格",
                "statement":"缺考或补考不及格者不能再参加补考，只能重修。","spanIds":["P2-S1"]},
                {"conclusion_type":"ELIGIBILITY_AFFIRM","applicability_condition":"专业选修课成绩不合格",
                "statement":"专业选修课成绩不合格者可申请重修学习。","spanIds":["P1-S2"]}
                ],"unaddressed_gaps":["片段未说明专业选修课首次考核不及格是否一定能直接参加补考"]}
                """, "2025", question, conditions);
        assertThat(gapWithCertaintyLeak.passed()).isFalse();
        assertThat(gapWithCertaintyLeak.violations()).extracting(Violation::code)
                .containsExactly(ViolationCode.INVALID_CONCLUSION_TYPE);

        var gapWithParaphrasedRetake = verified(passages, """
                {"decision":"ANSWER","claims":[
                {"conclusion_type":"ELIGIBILITY_DENY","applicability_condition":"缺考或补考不及格",
                "statement":"缺考或补考不及格者不能再参加补考，只能重修。","spanIds":["P2-S1"]},
                {"conclusion_type":"ELIGIBILITY_AFFIRM","applicability_condition":"专业选修课成绩不合格",
                "statement":"专业选修课成绩不合格者可申请重修学习。","spanIds":["P1-S2"]}
                ],"unaddressed_gaps":["仅规定缺考或补考不及格只能重修，未说明首次考核不及格能否补考"]}
                """, "2025", question, conditions);
        assertThat(gapWithParaphrasedRetake.passed()).isFalse();
        assertThat(gapWithParaphrasedRetake.violations()).extracting(Violation::code)
                .containsExactly(ViolationCode.INVALID_CONCLUSION_TYPE);
    }

    @Test
    void probationTransferDenialAndNonAllowlistRulesUseAlignedEligibilityOrProcessGuide() {
        RulePassage probation = passage("第十四条",
                "第十四条 转专业后的学期开学第一个月为试读期，已经学校正式发文公告批准转专业的学生，可于试读期内提交退转申请，经原专业和新专业所在学院审核同意后，可转回原专业就读，且在规定的学习年限内，不得再以各种方式转至其他专业。");
        RulePassage minorClause = passage("第三条",
                "（五）在修读辅修专业期间，若主修专业有两门主要课程不及格或有 1门经重修后仍不及格者，由学生所在学院报辅修专业所属学院及教务部，取消其修读辅修专业资格。修读的辅修专业课程有不及格者，可重修，重修仍不及格，取消其修读辅修专业资格。");
        RulePassage gpaClause = passage("第二十一条",
                "59 分以下（不及格）及重修补考后及格的课程折合为 0绩点。");
        var passages = Map.of("P1", probation, "P2", minorClause, "P3", gpaClause);

        var alignedTransferBan = verified(passages, """
                {"decision":"ANSWER","claims":[
                {"conclusion_type":"ELIGIBILITY_AFFIRM","applicability_condition":"经原专业和新专业所在学院审核同意",
                "statement":"已经学校正式发文公告批准转专业的学生，可于试读期内提交退转申请，经原专业和新专业所在学院审核同意后，可转回原专业就读。",
                "spanIds":["P1-S1"]},
                {"conclusion_type":"ELIGIBILITY_DENY","applicability_condition":"在规定的学习年限内",
                "statement":"在规定的学习年限内，不得再以各种方式转至其他专业。",
                "spanIds":["P1-S1"]}
                ],"unaddressed_gaps":[]}
                """, null, "试读期退回原专业后还能再转专业吗？", Map.of());
        assertThat(alignedTransferBan.passed()).as("violations: %s", alignedTransferBan.violations()).isTrue();

        var paraphrasedTransferBan = verified(passages, """
                {"decision":"ANSWER","claims":[
                {"conclusion_type":"ELIGIBILITY_DENY","applicability_condition":"在规定的学习年限内",
                "statement":"在规定的学习年限内不得再转专业。",
                "spanIds":["P1-S1"]}
                ],"unaddressed_gaps":[]}
                """, null, "退转回原专业后还能再转专业吗？", Map.of());
        assertThat(paraphrasedTransferBan.passed()).as("violations: %s", paraphrasedTransferBan.violations()).isTrue();

        var splitMinorAndRetake = verified(passages, """
                {"decision":"ANSWER","claims":[
                {"conclusion_type":"ELIGIBILITY_DENY","applicability_condition":"主修专业有两门主要课程不及格或有1门经重修后仍不及格",
                "statement":"在修读辅修专业期间，若主修专业有两门主要课程不及格或有1门经重修后仍不及格者，取消其修读辅修专业资格。",
                "spanIds":["P2-S1"]},
                {"conclusion_type":"ELIGIBILITY_AFFIRM","applicability_condition":"修读的辅修专业课程有不及格",
                "statement":"修读的辅修专业课程有不及格者，可重修。",
                "spanIds":["P2-S2"]}
                ],"unaddressed_gaps":[]}
                """, null, "修读辅修专业期间主修挂科会取消辅修资格吗？", Map.of());
        assertThat(splitMinorAndRetake.passed()).as("violations: %s", splitMinorAndRetake.violations()).isTrue();

        var mislabeledGpa = verified(passages, """
                {"decision":"ANSWER","claims":[
                {"conclusion_type":"ELIGIBILITY_DENY","applicability_condition":"重修补考后及格",
                "statement":"59 分以下（不及格）及重修补考后及格的课程折合为 0 绩点。",
                "spanIds":["P3-S1"]}
                ],"unaddressed_gaps":[]}
                """, null, "重修后及格怎么算绩点？", Map.of());
        assertThat(mislabeledGpa.passed()).isFalse();
        assertThat(mislabeledGpa.violations()).extracting(Violation::code)
                .containsExactly(ViolationCode.UNSUPPORTED_ELIGIBILITY_CONCLUSION);
        assertThat(mislabeledGpa.toSpanFeedbackMessage())
                .contains("【定向修正】")
                .contains("绩点折算")
                .contains("conclusion_type=\"PROCESS_GUIDE\"");
    }

    // 名额公示期使用合成直接引文，不能把手册中名单的公示期当作名额的依据。
    @ParameterizedTest
    @CsvSource({
            "各学院转入名额须公示五个工作日。,转入名额须公示5个工作日。,true",
            "各学院转入名额须公示五个工作日。,转入名额公示期为五个工作日。,true",
            "各学院转入名额公示期为十二个工作日。,转入名额公示12个工作日。,true",
            "各学院转入名额公示期不少于五个工作日。,转入名额至少公示5个工作日。,true",
            "各学院转入名额公示期不少于五个工作日。,转入名额公示期至少为5个工作日。,true",
            "各学院转入名额公示期不少于五个工作日。,转入名额公示至少5个工作日。,true",
            "各学院转入名额公示期不得超过五个工作日。,转入名额需进行至多五个工作日的公示。,true",
            "各学院转入名额公示期不得超过五个工作日。,转入名额公示不超过5个工作日。,true",
            "各学院转入名额公示期不少于五个工作日。,转入名额公示期至多为5个工作日。,false",
            "各学院转入名额公示期不少于五个工作日。,转入名额需要进行5个工作日的公示。,false",
            "各学院转入名额公示期不少于五个工作日。,转入名额无需进行至少五个工作日的公示。,false",
            "各学院转入名额公示期不少于五个工作日。,转入名额需进行至少五天的公示。,false",
            "各学院转入名额公示期不少于五个工作日。,转入名额至少公示四个工作日。,false",
            "各学院转入名额须公示五个工作日。,转入名额须公示6个工作日。,false",
            "各学院转入名额须公示五个工作日。,转入名额公示期为5天。,false",
            "各学院转入名额须公示五个工作日。,转入名额公示不少于5个工作日。,false",
            "各学院转入名额须公示五个工作日。,转入名额无需公示5个工作日。,false",
            "各学院转入名额须公示五个工作日。,接收计划数须公示5个工作日。,false",
            "学院公布转入名额，录取名单须公示五个工作日。,转入名额公示期为5个工作日。,false"
    })
    void noticeParaphrasesKeepSubjectQuantityUnitAndBound(String source, String statement, boolean valid) {
        var passages = Map.of("P1", passage("第八条", source));
        String json = """
                {"decision":"ANSWER","claims":[{"conclusion_type":"PROCESS_GUIDE","applicability_condition":"",
                "statement":"%s","spanIds":["P1-S1"]}],"unaddressed_gaps":[]}
                """.formatted(statement);
        var codes = violationCodes(passages, json, "名额公示多久？");
        if (valid) {
            assertThat(codes).isEmpty();
        } else {
            assertThat(codes).contains(ViolationCode.UNSUPPORTED_NOTICE_PERIOD);
        }
    }

    @ParameterizedTest
    @CsvSource({
            "重修仍不及格，取消其修读辅修专业资格。,true",
            "辅修课经重修后仍未通过，取消辅修专业资格。,true",
            "辅修课重修后依然不及格，取消辅修专业资格。,true",
            "辅修课重修后依旧未通过，取消辅修专业资格。,true",
            "辅修课重修考试仍不及格，取消辅修专业资格。,true",
            "辅修课经过重修考核后依然未通过，取消辅修专业资格。,true",
            "辅修课未经过重修仍不及格，取消辅修专业资格。,false",
            "辅修课未经重修仍不及格，取消辅修专业资格。,false",
            "辅修课没有参加重修考试仍不及格，取消辅修专业资格。,false",
            "辅修课尚未进行重修后仍不及格，取消辅修专业资格。,false",
            "辅修课重修后已及格，取消辅修专业资格。,false",
            "辅修课并非重修后依然不及格，取消辅修专业资格。,false",
            "取消其修读辅修专业资格。,false"
    })
    void minorCancellationMustPublishRetakeFailureEvenWhenMetadataContainsIt(String statement, boolean valid) {
        String rule = "修读的辅修专业课程有不及格者，可重修，重修仍不及格，取消其修读辅修专业资格。";
        var passages = Map.of("P1", passage("第三条", rule));
        String question = "修读辅修专业的全日制本科生。辅修课和主修课撞时间办了免听，实验实训课也能一起免掉吗？要是辅修课挂了一门，重修之后又没过会有什么后果？";
        String json = """
                {"decision":"ANSWER","claims":[{"conclusion_type":"ELIGIBILITY_DENY",
                "applicability_condition":"重修仍不及格","statement":"%s","spanIds":["P1-S1"]}],"unaddressed_gaps":[]}
                """;
        var codes = violationCodes(passages, json.formatted(statement), question);
        if (valid) {
            assertThat(codes).isEmpty();
        } else {
            assertThat(codes).contains(ViolationCode.UNSUPPORTED_ELIGIBILITY_CONCLUSION);
        }
    }

    @Test
    void firstFailureCannotTriggerMinorCancellation() {
        var passages = Map.of("P1", passage("第三条", "辅修课经重修后仍未通过，取消辅修专业资格。"));
        assertThat(violationCodes(passages, """
                {"decision":"ANSWER","claims":[{"conclusion_type":"ELIGIBILITY_DENY",
                "applicability_condition":"经重修后仍未通过","statement":"辅修课一挂科，取消辅修专业资格。",
                "spanIds":["P1-S1"]}],"unaddressed_gaps":[]}
                """, "辅修课挂了会怎样？")).contains(ViolationCode.UNSUPPORTED_ELIGIBILITY_CONCLUSION);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "各专业可接收计划数及复试考核办法由教务部汇总审核后向全校师生公布，公示期不少于3个工作日。",
            "各专业接收计划数需要进行不少于3个工作日的公示。",
            "接收计划数公示期至少为3个工作日。"
    })
    void planCannotBorrowNoticePeriodFromAnotherSpan(String statement) {
        String plan = "教务部汇总审核各专业的可接收计划数和复试考核办法等，向全校师生公布。";
        String roster = "教务部汇总复试通过名单，提交学校本科教学指导委员会审议通过后在学校网站进行公示，公示期不少于 3个工作日。";
        var passages = Map.of("P1", passage("第十一条", plan + roster));
        String question = "准备申请 2026 年转专业的普通本科生。学校一般在每学年哪个学期办转专业、各专业接收名额比例和公示几天怎么定的？那 2026 年计算机专业今年放出来具体多少个转入名额和面试科目？";
        String json = """
                {"decision":"ANSWER","claims":[{"conclusion_type":"PROCESS_GUIDE","applicability_condition":"",
                "statement":"%s","spanIds":["P1-S1","P1-S2"]}],"unaddressed_gaps":[]}
                """;
        assertThat(verified(passages, json.formatted(plan + roster), null, question, Map.of()).passed()).isTrue();
        assertThat(violationCodes(passages, json.formatted(statement), question))
                .contains(ViolationCode.UNSUPPORTED_NOTICE_PERIOD);
    }

    @Test
    void quotaNoticeRequiresItsOwnSupportAndAllowsDirectEvidence() {
        String claim = "转入名额须公示五个工作日。";
        String json = """
                {"decision":"ANSWER","claims":[{"conclusion_type":"PROCESS_GUIDE","applicability_condition":"",
                "statement":"%s","spanIds":["P1-S1"]}],"unaddressed_gaps":[]}
                """.formatted(claim);
        var direct = Map.of("P1", passage("第八条", "各学院转入名额须公示五个工作日。"));
        var other = Map.of("P1", passage("第八条", "学院公布转入名额，录取名单须公示五个工作日。"));
        assertThat(verified(direct, json, null, "名额公示多久？", Map.of()).passed()).isTrue();
        assertThat(verified(other, json, null, "名额公示多久？", Map.of()).passed()).isFalse();
    }

    private static VerificationResult verified(
            Map<String, RulePassage> passages, String json, String cohort, String question,
            Map<String, String> conditions) {
        return DeterministicCitationVerifier.verifyWithSpans(
                json, passages, PassageSpanIndexer.index(passages), cohort, true, question, conditions);
    }

    private static List<ViolationCode> violationCodes(
            Map<String, RulePassage> passages, String json, String question) {
        return verified(passages, json, null, question, Map.of()).violations().stream()
                .map(Violation::code).toList();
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
