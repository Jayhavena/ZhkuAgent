package com.zhku.knowledge.ruleagent;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhku.knowledge.retrieval.structured.AcademicLexicalTokenizer;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 第一层：毫秒级确定性引用忠实度核验器（非 LLM 自检）。
 *
 * <p>为什么独立于生成模型做确定性代码核验：
 * <ul>
 *   <li>大模型自我复查存在同源盲区，无法可靠拦截微小的条款号漂移、数字改动或跨年级拼接；</li>
 *   <li>本核验器强制检查四项客观不变量：1) 引文来源必须在当轮父条款白名单内且条款号一致；
 *       2) {@code quote} 必须在原文中逐字（或空白无关严格序列）对齐并保留真实 UTF-16 偏移；
 *       3) 已声明年级时严禁引用不适用的异年级片段或声称异年级数字；
 *       4) 结论 {@code statement} 中提及的任何具体条款号必须可回溯至所引原文。</li>
 * </ul>
 */
public final class DeterministicCitationVerifier {

    static final int MIN_QUOTE_CHARS = 8;
    static final int MAX_QUOTE_CHARS = 4096;
    public static final Set<String> SUPPORTED_CLARIFICATION_CONDITIONS =
            Set.of("courseType", "assessmentStatus", "educationLevel", "cohort");
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Pattern CLAUSE_REF_PATTERN =
            Pattern.compile("第([0-9]{1,3}|[一二三四五六七八九十百零〇]{1,7})条");
    private static final Pattern COHORT_YEAR_PATTERN =
            Pattern.compile("(20[1-3][0-9])级");
    private static final Pattern STRICT_COHORT_OPTION =
            Pattern.compile("(?<![0-9])(20[1-3][0-9])(?:级)?(?![0-9])");

    public enum DecisionKind {
        ANSWER,
        ABSTAIN,
        NEED_CLARIFICATION
    }

    public enum ConclusionType {
        ELIGIBILITY_AFFIRM, ELIGIBILITY_DENY, PROCESS_GUIDE, EVIDENCE_GAP
    }

    public enum ViolationCode {
        INVALID_JSON,
        INVALID_DECISION,
        EMPTY_CLAIMS,
        EMPTY_CLAIM_STATEMENT,
        MISSING_CITATIONS,
        INVALID_SPAN_CITATIONS,
        UNKNOWN_SPAN_ID,
        UNKNOWN_PASSAGE_ID,
        CLAUSE_NO_MISMATCH,
        QUOTE_TOO_SHORT,
        QUOTE_NOT_IN_PASSAGE,
        CROSS_COHORT_PASSAGE,
        CLAIM_COHORT_CONTAMINATION,
        UNGROUNDED_CLAUSE_REFERENCE,
        UNSUPPORTED_NOTICE_PERIOD,
        INVALID_CLARIFICATION,
        INVALID_CONCLUSION_TYPE,
        MISSING_APPLICABILITY_CONDITION,
        UNSUPPORTED_ELIGIBILITY_CONCLUSION,
        UNSUPPORTED_CLARIFICATION,
        CROSS_PAGE_GROUP_INCOMPLETE
    }

    public record RawCitation(String passageId, String clauseNo, String quote, Integer sourceStart) {
        public RawCitation(String passageId, String clauseNo, String quote) {
            this(passageId, clauseNo, quote, null);
        }
    }

    public record RawClaim(String statement, List<RawCitation> citations, ConclusionType conclusionType,
                           String applicabilityCondition, boolean hasExplicitConclusionType) {
        public RawClaim(String statement, List<RawCitation> citations) {
            this(statement, citations, null, "", false);
        }
    }

    public record ParsedClarification(String conditionId, String question, List<String> allowedValues,
                                      List<String> spanIds) {
        public ParsedClarification(String conditionId, String question, List<String> allowedValues) {
            this(conditionId, question, allowedValues, List.of());
        }
    }

    public record ParsedModelOutput(
            DecisionKind decision,
            List<RawClaim> claims,
            List<String> unaddressedGaps,
            String abstainReason,
            ParsedClarification clarification
    ) {
    }

    public record VerifiedCitation(
            String passageLabel,
            RulePassage passage,
            int startInclusive,
            int endExclusive,
            String verbatimQuote
    ) {
    }

    public record VerifiedClaim(String statement, List<VerifiedCitation> citations, ConclusionType conclusionType,
                                String applicabilityCondition) {
        public VerifiedClaim(String statement, List<VerifiedCitation> citations) {
            this(statement, citations, null, "");
        }
    }

    public record Violation(ViolationCode code, String detail) {
    }

    public record VerificationResult(
            boolean passed,
            ParsedModelOutput parsedOutput,
            List<VerifiedClaim> verifiedClaims,
            List<Violation> violations,
            long verifyMs
    ) {
        public String toFeedbackMessage() {
            return feedback(false);
        }

        String toSpanFeedbackMessage() {
            return feedback(true);
        }

        private String feedback(boolean spanMode) {
            if (violations.isEmpty()) {
                return "";
            }
            boolean hasMissingCitations = violations.stream()
                    .anyMatch(v -> v.code() == ViolationCode.MISSING_CITATIONS);
            boolean hasQuoteMismatch = violations.stream()
                    .anyMatch(v -> v.code() == ViolationCode.QUOTE_NOT_IN_PASSAGE);
            StringBuilder sb = new StringBuilder("上一次 JSON 输出未通过确定性核验，请仅基于已有检索片段严格修正以下问题：\n");
            for (int i = 0; i < violations.size(); i++) {
                Violation v = violations.get(i);
                sb.append(i + 1).append(". [").append(v.code().name()).append("] ").append(v.detail()).append('\n');
                if (spanMode) {
                    sb.append(switch (v.code()) {
                        case INVALID_CONCLUSION_TYPE, MISSING_APPLICABILITY_CONDITION, UNSUPPORTED_ELIGIBILITY_CONCLUSION -> {
                            String targetedPrefix = "";
                            if (v.code() == ViolationCode.UNSUPPORTED_ELIGIBILITY_CONCLUSION
                                    && v.detail().contains("缺少明确的资格否定")) {
                                targetedPrefix = "【定向修正】仅该条被拒：正文未包含明示资格动作的明确禁止（绩点折算、不退还费用、不能获得辅修专业合格资格、不影响主修专业毕业和学位、只能转入某类专业、必须参加考核等均不属于资格否定）。"
                                        + "请仅把该条改为 conclusion_type=\"PROCESS_GUIDE\" 且 applicability_condition=\"\" 原样转述；其余原本合法的 ELIGIBILITY_AFFIRM（如“可重修”“可转回原专业”）与 ELIGIBILITY_DENY（如“取消其修读辅修专业资格”“不得再以各种方式转至其他专业”）保持独立 claim 不要一并改回 PROCESS_GUIDE。";
                            } else if (v.code() == ViolationCode.UNSUPPORTED_ELIGIBILITY_CONCLUSION
                                    && v.detail().contains("缺少动作、结论方向")) {
                                targetedPrefix = "【定向修正】请核对资格动作、结论方向与适用前提/例外是否与引文一致（如‘可转回原专业’用 ELIGIBILITY_AFFIRM、‘不得再以各种方式转至其他专业’或‘取消其转专业资格’用 ELIGIBILITY_DENY，各自仅写对应句段的条件词）。";
                            } else if (v.code() == ViolationCode.INVALID_CONCLUSION_TYPE
                                    && v.detail().contains("的流程包含")) {
                                targetedPrefix = "【定向修正】该条在 PROCESS_GUIDE 中触发了资格动作判定（如取消其转专业/修读辅修专业资格、不得再以各种方式转至其他专业、可转回原专业、可重修等）；请将其拆出或改用 ELIGIBILITY_AFFIRM / ELIGIBILITY_DENY 并直接摘录原文条件词填写 applicability_condition，其余规则（如不能获得辅修专业合格资格、不影响主修毕业和学位、不退还费用、须参加考核）留在 PROCESS_GUIDE。";
                            } else if (v.code() == ViolationCode.INVALID_CONCLUSION_TYPE
                                    && v.detail().contains("未覆盖缺口包含资格决定")) {
                                targetedPrefix = "【定向修正】unaddressed_gaps 中包含了资格断言或未注明来源的条文转述；请改用固定中性问句“未说明……能否/是否……”且不得夹带“一定能/只能重修/不得转专业”等断言，或当已引片段完整作答时置为 []。";
                            } else if (v.code() == ViolationCode.MISSING_APPLICABILITY_CONDITION) {
                                targetedPrefix = "【定向修正】请直接复用所引句段中的条件词/分句原词填写 applicability_condition（勿自造概括词），或对非资格动作改用 PROCESS_GUIDE 且 applicability_condition=\"\"。";
                            }
                            yield targetedPrefix
                                    + "【强制重写要求】严禁对已被拒绝的 claim 保留或微调无依据的资格断言！"
                                    + "ELIGIBILITY_AFFIRM / ELIGIBILITY_DENY 仅用于补考、缓考、重修、免修、结业换证、学位授予/授位、转专业/转回原专业、取消修读辅修专业资格、休学、复学、退学、毕业、评优等资格动作；"
                                    + "若原文是一般教学/选课规则或非上述动作的限制/处理后果（如不得选修、不可重复修读、不得退选、成绩无效、绩点折算、不能获得辅修专业合格资格、不影响主修专业毕业和学位、不退还费用、只能转入特定专业、必须参加考核、学分上限、学时、开课人数、办理时间、系统、跟读年级、审批流程、取得毕业资格的必要条件、按结业处理、发给结业/肄业证书、应予退学条件），请改用 conclusion_type=\"PROCESS_GUIDE\" 且 applicability_condition=\"\" 原样忠实转述原文，"
                                    + "严禁自行改写为“不能毕业”“会影响毕业”“不具备毕业资格”或“不授予学位”。"
                                    + "若原文已明确写明上述资格动作的许可或禁止（如不办理缓考、不安排重修、不能再参加补考、取消其转专业/修读辅修专业资格、可转回原专业、不得再以各种方式转至其他专业），请用 ELIGIBILITY_AFFIRM / ELIGIBILITY_DENY 并填写引文支撑的 applicability_condition（同句含禁止断言时严禁标为 ELIGIBILITY_AFFIRM），不要放入 PROCESS_GUIDE。"
                                    + "若所给句段未针对题中考核阶段（如首次考核不及格、被取消考核资格）与上述资格动作明示允许或禁止，"
                                    + "必须彻底删除该 ELIGIBILITY 主张（或改为 conclusion_type=\"EVIDENCE_GAP\"、spanIds=[]），"
                                    + "将其缺失说明写入 unaddressed_gaps。\n";
                        }
                        case INVALID_JSON ->
                                "请合并同类子项、精简陈述并控制总输出长度，确保输出完整闭合的合法 JSON 对象。\n";
                        case UNSUPPORTED_CLARIFICATION, INVALID_CLARIFICATION -> {
                            boolean forbiddenClarify = v.code() == ViolationCode.INVALID_CLARIFICATION
                                    || v.detail().contains("不支持的澄清条件维度");
                            yield (forbiddenClarify
                                    ? "【强制重写要求】本次 NEED_CLARIFICATION 未通过核验，严禁继续输出 decision=\"NEED_CLARIFICATION\" 去追问已声明条件或非受控信息（如所属专业、本专业人才培养方案具体学分/门数、个人已修学分或成绩记录）。"
                                    : "【强制重写要求】本次 NEED_CLARIFICATION 未通过核验（所引句段不支持受控候选值分叉），请勿重复无效追问。")
                                    + "请改用 decision=\"ANSWER\"：基于已有片段忠实作答（一般校规/限额用 PROCESS_GUIDE，明示的 14 类资格许可或禁止按 ELIGIBILITY_AFFIRM / ELIGIBILITY_DENY 填写前提），"
                                    + "并将未覆盖情形以简短中性句式写入 unaddressed_gaps（如“手册未写明各专业具体总学分与门数，以本专业人才培养方案为准”或“片段未说明首次考核不及格能否补考”，严禁在缺口中出现“一定能”、复述“可申请重修/只能重修/不能补考”或任何资格断言）；仅当整问完全无依据时用 ABSTAIN。\n";
                        }
                        case CROSS_PAGE_GROUP_INCOMPLETE ->
                                "【定向修正】该结论引用了跨页证据组中的部分句段；请在同一 claim 的 spanIds 中补齐该组全部相邻页句段，或改为 ABSTAIN。\n";
                        default -> "";
                    });
                }
            }
            if (spanMode) {
                sb.append("发布的规则结论必须用 spanIds 选择原文句段 ID，禁止输出旧 citations 字段。");
            } else {
                sb.append("请确保每个引用的 passage_id 存在于 P1..Pn 中、clause_no 与片段一致、quote 为片段中不少于 8 个字的连续原句。");
            }
            sb.append("不得引用或提及不适用年级的条文，也不得在 statement 中出现引用片段未支撑的条款号。");
            if (hasMissingCitations) {
                sb.append(" 若问题中有部分内容未被片段覆盖，请从 claims 中删除无引用条目并移入 unaddressed_gaps。");
            }
            if (hasQuoteMismatch && !spanMode) {
                sb.append(" 严禁对原文做任何删字、改写、跨行拼接或省略号缩略，必须直接逐字复制连续原句。");
            }
            return sb.toString();
        }
    }

    private DeterministicCitationVerifier() {
    }

    public static VerificationResult verify(
            String rawModelJson,
            Map<String, RulePassage> passagesByLabel,
            String declaredCohort
    ) {
        return verify(rawModelJson, passagesByLabel, null, declaredCohort, false, null, Map.of());
    }

    public static VerificationResult verifyWithSpans(
            String rawModelJson,
            Map<String, RulePassage> passagesByLabel,
            Map<String, PassageSpanIndexer.Span> spans,
            String declaredCohort
    ) {
        return verifyWithSpans(rawModelJson, passagesByLabel, spans, declaredCohort, false, null, Map.of());
    }

    public static VerificationResult verifyWithSpans(
            String rawModelJson, Map<String, RulePassage> passagesByLabel,
            Map<String, PassageSpanIndexer.Span> spans, String declaredCohort,
            boolean enforceQualificationPublishing, String userQuestion, Map<String, String> declaredConditions
    ) {
        return verify(rawModelJson, passagesByLabel, Objects.requireNonNull(spans), declaredCohort,
                enforceQualificationPublishing, userQuestion, declaredConditions);
    }

    private static VerificationResult verify(
            String rawModelJson,
            Map<String, RulePassage> passagesByLabel,
            Map<String, PassageSpanIndexer.Span> spans,
            String declaredCohort, boolean enforceQualificationPublishing,
            String userQuestion, Map<String, String> declaredConditions
    ) {
        long startedNs = System.nanoTime();
        Objects.requireNonNull(passagesByLabel, "passagesByLabel 不能为空");
        List<Violation> violations = new ArrayList<>();

        ParsedModelOutput parsed;
        try {
            parsed = parseModelOutput(rawModelJson, passagesByLabel, spans, enforceQualificationPublishing, violations);
        } catch (IllegalArgumentException invalid) {
            violations.add(new Violation(ViolationCode.INVALID_JSON, invalid.getMessage()));
            return finish(false, null, List.of(), violations, startedNs);
        }

        if (!violations.isEmpty()) {
            return finish(false, parsed, List.of(), violations, startedNs);
        }

        if (enforceQualificationPublishing) {
            for (String gap : parsed.unaddressedGaps()) {
                if (containsGapEligibility(gap)) {
                    violations.add(new Violation(ViolationCode.INVALID_CONCLUSION_TYPE, "未覆盖缺口包含资格决定"));
                    }
            }
            if (!violations.isEmpty()) {
                return finish(false, parsed, List.of(), violations, startedNs);
            }
        }

        if (parsed.decision() == DecisionKind.ABSTAIN) {
            return finish(true, parsed, List.of(), List.of(), startedNs);
        }

        if (parsed.decision() == DecisionKind.NEED_CLARIFICATION) {
            ParsedClarification c = parsed.clarification();
            if (c == null || c.conditionId().isBlank() || c.question().isBlank()
                    || c.allowedValues().size() < 2 || c.allowedValues().size() > 32) {
                violations.add(new Violation(
                        ViolationCode.INVALID_CLARIFICATION,
                        "NEED_CLARIFICATION 必须包含有效的 condition_id、question 及至少 2 个 allowed_values"));
                return finish(false, parsed, List.of(), violations, startedNs);
            }
            if (enforceQualificationPublishing) {
                if (c.question().length() > 2048 || c.allowedValues().stream().anyMatch(value -> value.length() > 128)
                        || new LinkedHashSet<>(c.allowedValues()).size() != c.allowedValues().size()) {
                    violations.add(new Violation(ViolationCode.INVALID_CLARIFICATION, "澄清问题或选项不符合发布约束"));
                    return finish(false, parsed, List.of(), violations, startedNs);
                }
                verifyClarification(c, passagesByLabel, spans, declaredCohort, declaredConditions, violations);
            }
            return finish(violations.isEmpty(), parsed, List.of(), violations, startedNs);
        }

        // decision == ANSWER：必须经过全量引用白名单、逐字对齐、年级约束与条款号归因校验。
        if (parsed.claims().isEmpty()) {
            violations.add(new Violation(ViolationCode.EMPTY_CLAIMS, "decision=ANSWER 时 claims 不能为空"));
            return finish(false, parsed, List.of(), violations, startedNs);
        }

        List<VerifiedClaim> verifiedClaims = new ArrayList<>();
        for (int idx = 0; idx < parsed.claims().size(); idx++) {
            RawClaim rawClaim = parsed.claims().get(idx);
            String claimTag = "claim[" + idx + "]";
            if (rawClaim.statement() == null || rawClaim.statement().isBlank()) {
                violations.add(new Violation(ViolationCode.EMPTY_CLAIM_STATEMENT, claimTag + " 结论 statement 不能为空"));
                continue;
            }
            boolean evidenceGap = rawClaim.conclusionType() == ConclusionType.EVIDENCE_GAP;
            if (enforceQualificationPublishing && evidenceGap) {
                verifyEvidenceGapLabel(rawClaim, claimTag, violations);
            }
            if (rawClaim.citations().isEmpty()) {
                // 仅显式声明的缺口可免引文，避免旧格式的无引文结论绕过发布核验。
                if (evidenceGap) {
                    verifiedClaims.add(new VerifiedClaim(rawClaim.statement().strip(), List.of(),
                            rawClaim.conclusionType(), rawClaim.applicabilityCondition()));
                    continue;
                }
                violations.add(new Violation(ViolationCode.MISSING_CITATIONS, claimTag + " 至少需要一条原文引用"));
            }

            List<VerifiedCitation> verifiedCitations = new ArrayList<>();
            for (RawCitation cite : rawClaim.citations()) {
                String label = cite.passageId() == null ? "" : cite.passageId().strip();
                RulePassage passage = passagesByLabel.get(label);
                if (passage == null) {
                    violations.add(new Violation(
                            ViolationCode.UNKNOWN_PASSAGE_ID,
                            claimTag + " 引用了不在白名单内的片段标识: " + label));
                    continue;
                }

                // 1) 条款号核验
                if (passage.clauseNo() != null && !passage.clauseNo().isBlank()) {
                    if (cite.clauseNo() == null || cite.clauseNo().isBlank()) {
                        violations.add(new Violation(
                                ViolationCode.CLAUSE_NO_MISMATCH,
                                claimTag + " 引用 " + label + " 时缺少条款号 " + passage.clauseNo()));
                        continue;
                    }
                    String expectedClause = AcademicLexicalTokenizer.normalizeClauseNo(passage.clauseNo());
                    String actualClause = AcademicLexicalTokenizer.normalizeClauseNo(cite.clauseNo());
                    if (!expectedClause.equals(actualClause)) {
                        violations.add(new Violation(
                                ViolationCode.CLAUSE_NO_MISMATCH,
                                claimTag + " 的条款号 " + cite.clauseNo() + " 与片段 " + label + " 实际条款号 "
                                        + passage.clauseNo() + " 不符"));
                        continue;
                    }
                }

                // 2) 年级适用白名单校验
                if (!isCohortCompatible(passage, declaredCohort)) {
                    violations.add(new Violation(
                            ViolationCode.CROSS_COHORT_PASSAGE,
                            claimTag + " 禁止在声明年级=" + declaredCohort + " 时引用适用年级="
                                    + passage.applicableCohorts() + " 的片段 " + label));
                    continue;
                }

                // 3) 原文逐字 / 空白无关严格对齐校验
                String quote = cite.quote() == null ? "" : cite.quote();
                if (cite.sourceStart() == null) {
                    quote = quote.strip();
                }
                int minNonWs = Math.max(1, Math.min(MIN_QUOTE_CHARS, nonWhitespaceLength(passage.content())));
                if (nonWhitespaceLength(quote) < minNonWs) {
                    violations.add(new Violation(
                            ViolationCode.QUOTE_TOO_SHORT,
                            claimTag + " 在片段 " + label + " 的引文过短（需不少于 " + minNonWs + " 个非空白字符）"));
                    continue;
                }

                Optional<SpanMatch> span = cite.sourceStart() == null
                        ? findVerbatimSpan(passage.content(), quote)
                        : verifyExactSpan(passage.content(), quote, cite.sourceStart());
                if (span.isEmpty()) {
                    violations.add(new Violation(
                            ViolationCode.QUOTE_NOT_IN_PASSAGE,
                            claimTag + " 的引文未能与片段 " + label + " 原文逐字对齐"));
                    continue;
                }

                SpanMatch matched = span.get();
                // 合同限制单段 Evidence 长度 <= 4096；正常条款一般远小于该上限，超长时防御性核查边界。
                if (matched.verbatimQuote().length() > MAX_QUOTE_CHARS) {
                    violations.add(new Violation(
                            ViolationCode.QUOTE_NOT_IN_PASSAGE,
                            claimTag + " 的引文超过 4096 字符合同上限"));
                    continue;
                }
                verifiedCitations.add(new VerifiedCitation(
                        label, passage, matched.startInclusive(), matched.endExclusive(), matched.verbatimQuote()));
            }

            // 即使引文全部核验失败，也要识别流程标签下无依据的资格决定。
            if (enforceQualificationPublishing
                    && (rawClaim.conclusionType() == ConclusionType.PROCESS_GUIDE || !verifiedCitations.isEmpty())) {
                verifyEligibility(rawClaim, verifiedCitations, userQuestion, declaredConditions, claimTag, violations);
            }
            if (!verifiedCitations.isEmpty()) {
                Set<NoticePeriod> unmatched = planNoticePeriods(rawClaim.statement());
                if (!unmatched.isEmpty()) {
                    for (VerifiedCitation citation : verifiedCitations) {
                        unmatched.removeAll(planNoticePeriods(citation.verbatimQuote()));
                    }
                    if (!unmatched.isEmpty()) {
                        violations.add(new Violation(ViolationCode.UNSUPPORTED_NOTICE_PERIOD,
                                claimTag + " 公示对象与期限须由同一句引文支撑，请分开陈述计划公布与名单公示。"));
                    }
                }
                // 4) 声明年级跨年级文本污染检查：禁止在结论中夹带未经所引原文支撑的其他年级要求
                if (declaredCohort != null && !declaredCohort.isBlank()) {
                    Matcher cohortMentions = COHORT_YEAR_PATTERN.matcher(rawClaim.statement());
                    while (cohortMentions.find()) {
                        String mentionedCohort = cohortMentions.group(1);
                        if (!mentionedCohort.equals(declaredCohort)) {
                            boolean explicitlyInCitedContent = verifiedCitations.stream()
                                    .anyMatch(vc -> vc.passage().content().contains(mentionedCohort + "级"));
                            if (!explicitlyInCitedContent) {
                                violations.add(new Violation(
                                        ViolationCode.CLAIM_COHORT_CONTAMINATION,
                                        claimTag + " 结论在学生年级=" + declaredCohort + " 下提及未经引文支撑的异年级 "
                                                + mentionedCohort + "级"));
                            }
                        }
                    }
                }

                // 5) 结论中提及的具体条款号必须可回溯至该条主张的已核验引用片段
                String normalizedStatement = AcademicLexicalTokenizer.normalizeText(rawClaim.statement());
                Matcher clauseMentions = CLAUSE_REF_PATTERN.matcher(normalizedStatement);
                Set<String> mentionedClauses = new LinkedHashSet<>();
                while (clauseMentions.find()) {
                    mentionedClauses.add(AcademicLexicalTokenizer.normalizeClauseNo(clauseMentions.group()));
                }
                for (String mentioned : mentionedClauses) {
                    boolean backed = verifiedCitations.stream().anyMatch(vc -> {
                        String pClause = vc.passage().clauseNo();
                        if (pClause != null && !pClause.isBlank()
                                && AcademicLexicalTokenizer.normalizeClauseNo(pClause).equals(mentioned)) {
                            return true;
                        }
                        String normContent = AcademicLexicalTokenizer.normalizeText(vc.passage().content());
                        return containsClauseRef(normContent, mentioned);
                    });
                    if (!backed) {
                        violations.add(new Violation(
                                ViolationCode.UNGROUNDED_CLAUSE_REFERENCE,
                                claimTag + " 提及的条款号 " + mentioned + " 未在本条主张所引用的任何原文片段中出现"));
                    }
                }

                verifiedClaims.add(new VerifiedClaim(rawClaim.statement().strip(), List.copyOf(verifiedCitations),
                        rawClaim.conclusionType(), rawClaim.applicabilityCondition()));
            }
        }

        boolean passed = violations.isEmpty() && !verifiedClaims.isEmpty();
        return finish(passed, parsed, passed ? List.copyOf(verifiedClaims) : List.of(), violations, startedNs);
    }

    private static final Pattern NOTICE_SUBJECT = Pattern.compile("接收计划数?|转入名额|接收名额|复试考核办法|名单");
    private static final String NOTICE_BOUND = "至少|不少于|不低于|不得少于|至多|最多|不超过|不得超过|不多于";
    private static final Pattern NOTICE_PERIOD = Pattern.compile(
            "(?<negative>无需|无须|不必|禁止|不得|不用|不需要|不|未|并非|不是)?(?:进行)?"
                    + "(?:(?<leading>" + NOTICE_BOUND + ")?(?<notice>公示)(?:期限|期|时间)?(?:为|共)?)?"
                    + "(?:(?<bound>" + NOTICE_BOUND + ")(?:为)?)?"
                    + "(?<count>[0-9一二三四五六七八九十]+)个?(?<unit>工作日|天|日)");

    private record NoticePeriod(String subject, String negative, String bound, String count, String unit) {
    }

    private static String noticeBound(String bound) {
        return switch (bound) {
            case null -> "EXACT";
            case "至少", "不少于", "不低于", "不得少于" -> "MIN";
            case "至多", "最多", "不超过", "不得超过", "不多于" -> "MAX";
            default -> bound;
        };
    }

    // 仅转换规范的一至九十九，混写或不规范的数词保留原样，避免把“五六”猜成确定天数。
    private static String noticeCount(String count) {
        String digits = "零一二三四五六七八九";
        if (count.matches("[一二三四五六七八九]")) {
            return Integer.toString(digits.indexOf(count));
        }
        if (count.matches("[二三四五六七八九]?十[一二三四五六七八九]?")) {
            int tens = count.startsWith("十") ? 1 : digits.indexOf(count.charAt(0));
            int ones = count.endsWith("十") ? 0 : digits.indexOf(count.charAt(count.length() - 1));
            return Integer.toString(10 * tens + ones);
        }
        return count;
    }

    // 计划公布和名单公示可能同时被引用。按句就近绑定对象，不能把另一句的期限移给计划。
    private static Set<NoticePeriod> planNoticePeriods(String text) {
        Set<NoticePeriod> periods = new LinkedHashSet<>();
        for (String sentence : text.replaceAll("[\\s\\u3000\\u00A0]+", "").split("[。；！？;!?]")) {
            if (!sentence.contains("公示")) {
                continue;
            }
            Matcher subjects = NOTICE_SUBJECT.matcher(sentence);
            Matcher durations = NOTICE_PERIOD.matcher(sentence);
            String subject = "";
            boolean more = subjects.find();
            while (durations.find()) {
                // 只绑定与公示动作直接相邻的期限，不能把同句的申请期限移给公示。
                if (durations.group("notice") == null && !sentence.startsWith("的公示", durations.end())) {
                    continue;
                }
                while (more && subjects.start() < durations.start()) {
                    subject = subjects.group();
                    more = subjects.find();
                }
                if (!subject.isEmpty() && !"名单".equals(subject)) {
                    String leading = durations.group("leading");
                    String bound = durations.group("bound");
                    // 两处都有限定时保留原组合，不能任选一处而丢掉另一处约束。
                    String limit = leading != null && bound != null ? leading + "/" + bound
                            : noticeBound(leading != null ? leading : bound);
                    periods.add(new NoticePeriod(subject, durations.group("negative"), limit,
                            noticeCount(durations.group("count")), durations.group("unit")));
                }
            }
        }
        return periods;
    }

    private static final String ACTIONS =
            "补考|缓考|重修|免修|结业换证|学位授予|授予学位|转回原专业|退转|转专业|转至(?:其他|其它|别的)专业|休学|复学|退学|毕业|授位|评优";
    private static final Pattern ACTION = Pattern.compile(ACTIONS);
    private static final String ELIGIBILITY_MODIFIERS =
            "(?:再次|再|重新|继续|直接|报名|参加|补办|办理|进行|组织|安排|申请|正常|期初|免费|提前|按规定|自行|以各种方式|该课程的?)*+";
    // “只能重修”可与后续补考禁则共用考核前提，不能把其中的“能重修”单独识别为资格分支。
    private static final Pattern ELIGIBILITY = Pattern.compile(
            "(?<!不会|未|不)取消(?:其|该|的)?[^，。；！？]{0,8}?(?<cancelled>" + ACTIONS + "|辅修专业)资格"
                    + "|(?<deny>(?<!能)不(?:得|能|可(?:以)?|予|组织|安排|办理|允许|授予)|禁止|(?<!不会|未|不)取消)"
                    + ELIGIBILITY_MODIFIERS
                    + "(?<denied>" + ACTIONS + "|学位)"
                    + "|(?<affirm>允许|准予|可以|可|能够|(?<!不)能(?!(?<=只能)重修))"
                    + ELIGIBILITY_MODIFIERS + "(?<allowed>" + ACTIONS + "|另选)"
                    + "|申请(?<required>转专业)(?:须|必须|应当|需|的(?:学生|人员)?必须(?:为|同时符合|满足))"
                    + "|支持[^，。；！？]{0,16}?(?<supported>转专业|转入)"
                    + "|(?<qualification>(?:不具备|具备)[^，。；！？]{0,24}资格)");

    private static final String GRADUATION_IMPACT = "影响毕业";
    private static final Pattern ASSERTION_CUE = Pattern.compile(
            ELIGIBILITY.pattern() + "|(?<onlyRetake>(?<!不能)只能重修)"
                    + "|(?<impact>(?<uncertainImpact>是否|会不会|可能|未必|不一定)?"
                    + "(?<unaffected>不)?(?:会|将)?(?:直接)?影响到?(?:你|您|学生|其)?的?"
                    + "(?:正常|按时|按期|如期|顺利)?毕业)(?!吗|么|论文|设计)");
    private static final Pattern ENUMERATED_ITEM = Pattern.compile(
            "(?:[（(][一二三四五六七八九十0-9]{1,3}[）)]|[一二三四五六七八九十0-9]{1,3}[、.])");
    private static final Pattern STEM_END = Pattern.compile(ENUMERATED_ITEM.pattern() + "|[\\r\\n]");

    // 括注排除的情形不能作为正向考核前提；保留“未办理缓考”等缺考判据。
    private static final Pattern NEGATED_STAGE = Pattern.compile(
            "无(?:无故)?(?:旷课[、及和])?(?:旷课|旷考|缺考|违法违纪|违纪|处分)"
                    + "|未(?:违法违纪|违纪|作弊)"
                    + "|(?:非|不是|不属于|不包括|排除)[^，,。；;！？!?（）()\\r\\n]{1,28}");
    private static final Pattern FAILURE = Pattern.compile("成绩不合格|考核不合格|未获得学分");
    private static final Pattern APPROVAL_STEP = Pattern.compile("经[^。；！？]{0,80}(?:核准|审批|同意)[^。；！？]{0,24}方$");
    private static final Set<Stage> FAILURE_STAGES = Set.of(Stage.MAKEUP_FAIL, Stage.FIRST_FAIL, Stage.ABSENT, Stage.DEFERRED);

    private enum Stage {
        FIRST_FAIL("首次(?:考核|考试)?(?:不及格|不合格|未通过)|首次|第一次(?:没(?:考)?过|挂科)|初考|(?:正考|期末考试|正常考核)(?:不及格|不合格|未通过)"),
        ABSENT("缺考|旷考|无故(?:未参加|不参加)|未(?:在规定时间内)?办理缓考"),
        MAKEUP_FAIL("补考(?:仍|再次)?(?:不及格|不合格|没过|未通过)"),
        DISQUALIFIED("取消[^，。；！？]{0,12}(?:考核|考试)资格|被取消[^，。；！？]{0,16}资格"),
        DEFERRED("缓考"),
        VIOLATION("违纪|作弊");

        private final Pattern pattern;

        Stage(String expression) {
            this.pattern = Pattern.compile(expression);
        }
    }

    private enum CourseType {
        PUBLIC("公共选修|公选"),
        PROFESSIONAL("专业选修|专选"),
        REQUIRED("必修");

        private final Pattern pattern;

        CourseType(String expression) {
            this.pattern = Pattern.compile(expression);
        }
    }

    private static final Pattern EXCEPTION = Pattern.compile("但([^。；！？]{1,100}?)除外");
    private static final Pattern CANONICAL_UPGRADE = Pattern.compile("\\bUPGRADE\\b");
    private static final Pattern CANONICAL_UNDERGRADUATE = Pattern.compile("\\bUNDERGRADUATE\\b");
    private static final Pattern CANONICAL_GRADUATE = Pattern.compile("\\bGRADUATE\\b");

    private enum NegativePrerequisite {
        RETAKE_FAILED("(?<negated>并非|非|不是|未|没有|没|不曾|不)(?:经过?|参加|进行|办理|完成)?重修"
                + "|重修(?:考试|考核)?(?:之?后)?(?:仍然?|依然|依旧|又|还|再次)?(?:不及格|不合格|未通过|没过)"),
        NO_VIOLATION("无(?:违法违纪|违纪|学术不端|作弊)|未(?:违法违纪|违纪|作弊)"
                + "|无(?:无故)?(?:旷课|旷考|缺考)[、及和旷课考缺\\s]*(?:违法违纪|违纪|学术不端)"),
        NO_DISCIPLINARY_SANCTION("未(?:曾)?受(?:过)?(?:任何|纪律)?处分|无(?:任何|纪律)?处分"),
        NO_TRUANCY("无(?:无故)?(?:旷课|旷考|缺考)|未(?:旷课|旷考|缺考)");

        private final Pattern pattern;

        NegativePrerequisite(String expression) {
            this.pattern = Pattern.compile(expression);
        }
    }

    private static Set<NegativePrerequisite> negativePrerequisitesIn(String text) {
        return negativePrerequisitesIn(text, "");
    }

    private static Set<NegativePrerequisite> negativePrerequisitesIn(String text, String action) {
        Set<NegativePrerequisite> prerequisites = new LinkedHashSet<>();
        for (NegativePrerequisite prerequisite : NegativePrerequisite.values()) {
            // 学生只看到正文，取消辅修资格时不能仅在内部条件中保留重修失败前提。
            if (prerequisite == NegativePrerequisite.RETAKE_FAILED && !"辅修专业".equals(action)) {
                continue;
            }
            Matcher match = prerequisite.pattern.matcher(text);
            if (match.find() && (prerequisite != NegativePrerequisite.RETAKE_FAILED || match.group("negated") == null)) {
                prerequisites.add(prerequisite);
            }
        }
        return prerequisites;
    }

    private record EligibilityAssertion(String action, boolean denial, Set<Stage> stages, Set<CourseType> courses,
                                        boolean generalRetakeFailure, boolean procedural,
                                        Set<NegativePrerequisite> prerequisites) {
    }

    private static Set<Stage> stagesIn(String text) {
        Set<Stage> stages = new LinkedHashSet<>();
        if (text == null) {
            return stages;
        }
        text = NEGATED_STAGE.matcher(text).replaceAll("");
        for (Stage stage : Stage.values()) {
            String source = stage == Stage.DEFERRED
                    ? Stage.ABSENT.pattern.matcher(text).replaceAll("") : text;
            if (stage.pattern.matcher(source).find()) {
                stages.add(stage);
            }
        }
        return stages;
    }

    private static Set<CourseType> coursesIn(String text) {
        Set<CourseType> courses = new LinkedHashSet<>();
        for (CourseType course : CourseType.values()) {
            if (course.pattern.matcher(text).find()) {
                courses.add(course);
            }
        }
        return courses;
    }

    private static List<EligibilityAssertion> assertionsIn(String text) {
        List<EligibilityAssertion> assertions = new ArrayList<>();
        for (String sentence : text.split("[。；！？;!?\\r\\n]")) {
            Matcher matcher = ASSERTION_CUE.matcher(sentence);
            int lastBranchEnd = 0;
            while (matcher.find()) {
                if (matcher.group("uncertainImpact") != null) {
                    continue;
                }
                // 同句的课程类别可延续，前一个动作的考核阶段不能带入后一个动作。
                String premise = sentence.substring(0, matcher.start());
                String clauseSlice = sentence.substring(lastBranchEnd, matcher.start());
                int branchStart = Math.max(clauseSlice.lastIndexOf('，'), clauseSlice.lastIndexOf(','));
                Set<Stage> branchStages = stagesIn(clauseSlice.substring(branchStart + 1));
                Set<Stage> stages = branchStages.isEmpty() ? stagesIn(clauseSlice) : branchStages;
                Set<CourseType> courses = coursesIn(clauseSlice);
                if (courses.isEmpty()) {
                    courses = coursesIn(premise);
                }
                if (matcher.group("onlyRetake") != null) {
                    // 重修路径与随后的补考禁则共用考核前提，保留分支边界供禁则读取。
                    assertions.add(new EligibilityAssertion("重修", false, stages, courses, false, true,
                            negativePrerequisitesIn(clauseSlice)));
                    continue;
                }
                lastBranchEnd = matcher.end();
                String action = matcher.group("allowed");
                boolean denial = matcher.group("deny") != null || matcher.group("cancelled") != null;
                String qualification = matcher.group("qualification");
                if (matcher.group("impact") != null) {
                    // 影响与否要有同方向的直接依据，不能拿“修满学分可毕业”替代“挂科不影响毕业”。
                    action = GRADUATION_IMPACT;
                    denial = matcher.group("unaffected") == null;
                } else if (denial) {
                    action = matcher.group("cancelled") != null ? matcher.group("cancelled") : matcher.group("denied");
                } else if (qualification != null) {
                    Matcher qualifiedAction = ACTION.matcher(qualification);
                    action = qualifiedAction.find() ? qualifiedAction.group() : "";
                    denial = qualification.startsWith("不具备");
                } else if (matcher.group("required") != null) {
                    action = matcher.group("required");
                } else if (matcher.group("supported") != null) {
                    action = "转专业";
                }
                action = normalizeAction(action);
                boolean retake = "重修".equals(action);
                // “不安排重修”是资格禁则；只有正向重修路径可以作为流程附项。
                boolean procedural = !denial && qualification == null
                        && ((retake && matcher.group().contains("申请") && !matcher.group().contains("报名"))
                        || "另选".equals(action)
                        || (("复学".equals(action) || "休学".equals(action))
                                && APPROVAL_STEP.matcher(clauseSlice).find()));
                assertions.add(new EligibilityAssertion(action, denial, stages, courses,
                        retake && stages.isEmpty() && FAILURE.matcher(clauseSlice).find(), procedural,
                        negativePrerequisitesIn(clauseSlice, action)));
            }
        }
        return assertions;
    }

    private static String normalizeAction(String action) {
        if ("学位".equals(action) || "授予学位".equals(action) || "授位".equals(action)) {
            return "学位授予";
        }
        if ("转至其他专业".equals(action) || "转至其它专业".equals(action) || "转至别的专业".equals(action)) {
            return "转专业";
        }
        if ("退转".equals(action)) {
            return "转回原专业";
        }
        return action;
    }

    private static void verifyEvidenceGapLabel(RawClaim claim, String tag, List<Violation> violations) {
        if (containsGapEligibility(claim.statement())) {
            violations.add(new Violation(ViolationCode.INVALID_CONCLUSION_TYPE, tag + " 的缺口包含资格决定"));
        }
    }

    private static boolean containsGapEligibility(String gap) {
        // 只屏蔽带出处的转述和缺口问句，括号里的独立资格断言仍须检查。
        String sourceReport = "(?:虽)?P[0-9]+(?:-S[0-9]+)?(?:仅|只|虽)?(?:规定|提及|写明|说明)"
                + "[^，,。；;！？!?（）()\\r\\n]{0,40}";
        String statement = gap.replaceAll(sourceReport + "(?=[，,](?:但)?未)", "")
                .replaceAll("[（(]" + sourceReport + "[）)]", "")
                .replaceAll("(?:是否|能否|能不能)(?:允许|准予|可以|可|能够|能)?"
                        + ELIGIBILITY_MODIFIERS + "(?:" + ACTIONS + "|另选)", "待确认");
        return statement.contains("只能重修") || !assertionsIn(statement).isEmpty();
    }

    private static String extractEvidenceQuoteWithStem(VerifiedCitation citation) {
        String quote = citation.verbatimQuote();
        if (!ENUMERATED_ITEM.matcher(quote.stripLeading()).lookingAt() || citation.startInclusive() == 0) {
            return quote;
        }
        String beforeQuote = citation.passage().content().substring(0, citation.startInclusive());
        Matcher end = STEM_END.matcher(beforeQuote);
        String header = (end.find() ? beforeQuote.substring(0, end.start()) : beforeQuote).strip();
        // 总起句仅用于解释同段子项，已核验的原文及其坐标仍用于引用展示。
        if (!header.isEmpty() && header.length() <= 120 && ELIGIBILITY.matcher(header).find()) {
            return header + "：" + quote.stripLeading();
        }
        return quote;
    }

    private static void verifyEligibility(RawClaim claim, List<VerifiedCitation> citations, String userQuestion,
                                          Map<String, String> conditions, String tag, List<Violation> violations) {
        boolean explicit = claim.conclusionType() == ConclusionType.ELIGIBILITY_AFFIRM
                || claim.conclusionType() == ConclusionType.ELIGIBILITY_DENY;
        boolean processGuide = claim.conclusionType() == ConclusionType.PROCESS_GUIDE;
        if (!explicit && !processGuide && claim.hasExplicitConclusionType()) {
            return;
        }
        List<EligibilityAssertion> targets = assertionsIn(claim.statement());
        if (processGuide) {
            targets = targets.stream().filter(assertion -> !assertion.procedural()).toList();
        }
        if (!explicit && targets.isEmpty()) {
            return;
        }
        List<String> quotes = citations.stream().map(DeterministicCitationVerifier::extractEvidenceQuoteWithStem).toList();
        String condition = claim.applicabilityCondition();
        boolean denies = claim.conclusionType() == ConclusionType.ELIGIBILITY_DENY;
        // 否定标签必须有实际禁则，避免流程建议或回退推断被当作资格否定。
        if (denies && targets.stream().noneMatch(target -> !target.procedural() && target.denial())) {
            violations.add(new Violation(ViolationCode.UNSUPPORTED_ELIGIBILITY_CONCLUSION,
                    tag + " 缺少明确的资格否定"));
            return;
        }
        // 仅陈述考核状态的旧输出可继续校验动作回退，正文没有据此宣布资格。
        String statementWithoutEnding = claim.statement().strip().replaceFirst("[。！？.!?]+$", "");
        boolean statusOnly = targets.isEmpty() && Stage.FIRST_FAIL.pattern.matcher(statementWithoutEnding).matches();
        if (targets.isEmpty()) {
            String action = ACTION.matcher(claim.statement()).results().map(MatchResult::group).findFirst()
                    .or(() -> ACTION.matcher(condition).results().map(MatchResult::group).findFirst())
                    .map(DeterministicCitationVerifier::normalizeAction).orElse("");
            // 问句含多个不同动作时不推断结论指向，避免将一项条件套用到另一项动作。
            if (action.isEmpty() && userQuestion != null) {
                List<String> questionActions = ACTION.matcher(userQuestion).results().map(MatchResult::group)
                        .map(DeterministicCitationVerifier::normalizeAction).distinct().toList();
                if (questionActions.size() == 1) {
                    action = questionActions.getFirst();
                }
            }
            targets.add(new EligibilityAssertion(action, denies,
                    stagesIn(claim.statement()), coursesIn(claim.statement()), false, false,
                    negativePrerequisitesIn(claim.statement())));
        }
        List<EligibilityAssertion> evidence = quotes.stream().flatMap(quote -> assertionsIn(quote).stream()).toList();
        String quotedText = String.join("。", quotes);
        if (explicit && targets.stream().anyMatch(target -> !groundedConditionForTarget(
                condition, quotedText, target, evidence))) {
            violations.add(new Violation(ViolationCode.MISSING_APPLICABILITY_CONDITION,
                    tag + " 缺少引文支撑的适用前提"));
        }
        for (EligibilityAssertion target : targets) {
            Set<Stage> targetStages = new LinkedHashSet<>(target.stages());
            targetStages.addAll(stagesIn(condition));
            // 发布时声明条件会进入 when，内部适用前提不能覆盖未在正文明确限定的声明。
            if (target.stages().isEmpty()) {
                targetStages.addAll(normalizedStages(conditions.getOrDefault("assessmentStatus", "")));
                if (targetStages.isEmpty()) {
                    targetStages.addAll(stagesIn(userQuestion));
                }
            }
            if ("缓考".equals(target.action())) {
                targetStages.remove(Stage.DEFERRED);
            }
            Set<CourseType> targetCourses = new LinkedHashSet<>();
            if (courseSensitive(target.action())) {
                targetCourses.addAll(target.courses());
                targetCourses.addAll(coursesIn(condition));
                if (target.courses().isEmpty()) {
                    targetCourses.addAll(normalizedCourses(conditions.getOrDefault("courseType", "")));
                }
            }

            // 禁止把缺考或补考不及格的禁则代入首次不及格、取消资格等相互独立的情形。
            // 资格依据必须是同一动作的明示决定，单有重修申请窗口或渠道不能外推资格。
            // 禁则可附带处理路径，每项路径仍必须有对应引文。
            boolean supported = (!explicit || target.denial() == denies || (denies && target.procedural()))
                    && (evidence.stream().anyMatch(rule -> supports(rule, target, targetStages, targetCourses)
                            && (statusOnly || target.prerequisites().containsAll(rule.prerequisites())))
                            && (!target.denial() || preservesExceptions(quotes, target, claim.statement()))
                            || (!target.denial() && matchesException(quotes, target, targetStages, targetCourses, condition)));
            if (!supported) {
                if ("辅修专业".equals(target.action()) && target.denial()
                        && !target.prerequisites().contains(NegativePrerequisite.RETAKE_FAILED)
                        && evidence.stream().anyMatch(rule -> rule.prerequisites().contains(NegativePrerequisite.RETAKE_FAILED))) {
                    violations.add(new Violation(ViolationCode.UNSUPPORTED_ELIGIBILITY_CONCLUSION,
                            tag + " 请在取消辅修专业资格的正文中保留引文中的重修失败条件。"));
                    return;
                }
                violations.add(processGuide
                        ? new Violation(ViolationCode.INVALID_CONCLUSION_TYPE,
                                tag + " 的流程包含未获引文直接支撑的资格决定")
                        : new Violation(ViolationCode.UNSUPPORTED_ELIGIBILITY_CONCLUSION,
                                tag + " 缺少动作、结论方向和适用情形相符的资格条款"));
                return;
            }
        }
    }

    private static boolean supports(EligibilityAssertion rule, EligibilityAssertion target,
                                    Set<Stage> targetStages, Set<CourseType> targetCourses) {
        return rule.action().equals(target.action()) && rule.denial() == target.denial()
                && (rule.stages().isEmpty()
                        ? !"重修".equals(rule.action()) || targetStages.isEmpty()
                                || (rule.generalRetakeFailure() && FAILURE_STAGES.containsAll(targetStages))
                        : !targetStages.isEmpty() && rule.stages().containsAll(targetStages))
                && (!courseSensitive(rule.action()) || rule.courses().isEmpty()
                        || (!targetCourses.isEmpty() && rule.courses().containsAll(targetCourses)));
    }

    private static boolean courseSensitive(String action) {
        return switch (action) {
            case "补考", "重修", "缓考", "免修", GRADUATION_IMPACT -> true;
            default -> false;
        };
    }

    private static boolean groundedConditionForTarget(String condition, String evidence, EligibilityAssertion target,
                                                      List<EligibilityAssertion> rules) {
        Set<Stage> conditionStages = stagesIn(condition);
        boolean courseSensitive = courseSensitive(target.action());
        Set<CourseType> conditionCourses = courseSensitive ? coursesIn(condition) : Set.of();
        Set<CourseType> evidenceCourses = courseSensitive ? coursesIn(evidence) : Set.of();
        // 只有同动作、同方向的无阶段重修条款能用通用成绩条件覆盖具体考核情形。
        if (!conditionStages.isEmpty() && FAILURE_STAGES.containsAll(conditionStages)
                && rules.stream().anyMatch(rule -> rule.generalRetakeFailure()
                        && supports(rule, target, conditionStages, conditionCourses))) {
            return groundedCondition(condition, evidence, conditionStages, evidenceCourses);
        }
        return groundedCondition(condition, evidence, stagesIn(evidence), evidenceCourses);
    }

    private static boolean matchesException(List<String> quotes, EligibilityAssertion target,
                                            Set<Stage> targetStages, Set<CourseType> targetCourses,
                                            String condition) {
        for (String quote : quotes) {
            Matcher exception = EXCEPTION.matcher(quote);
            while (exception.find()) {
                String premise = exception.group(1);
                if (!condition.isBlank() && groundedCondition(condition, premise)
                        && stagesIn(premise).containsAll(targetStages) && coursesIn(premise).containsAll(targetCourses)
                        && target.prerequisites().containsAll(negativePrerequisitesIn(premise))
                        && exceptionFollowsDenial(quote, exception.start(), target)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean exceptionFollowsDenial(String quote, int exceptionStart, EligibilityAssertion target) {
        // 但书只修饰紧邻的禁则，不能借用前文其他动作的禁止表述。
        int end = exceptionStart;
        while (end > 0 && Character.isWhitespace(quote.charAt(end - 1))) {
            end--;
        }
        if (end > 0 && "。！？；，、：:;!?,".indexOf(quote.charAt(end - 1)) >= 0) {
            end--;
        }
        int start = end;
        while (start > 0 && "。！？；;!?\r\n".indexOf(quote.charAt(start - 1)) < 0) {
            start--;
        }
        return assertionsIn(quote.substring(start, end)).stream()
                .anyMatch(rule -> rule.denial() && rule.action().equals(target.action()));
    }

    private static boolean preservesExceptions(List<String> quotes, EligibilityAssertion target, String statement) {
        for (String quote : quotes) {
            Matcher exception = EXCEPTION.matcher(quote);
            while (exception.find()) {
                if (!exceptionFollowsDenial(quote, exception.start(), target)) {
                    continue;
                }
                // 只复述“除外”仍会抹掉例外对象，正文必须保留可识别的具体前提。
                String premise = exception.group(1)
                        .replaceAll("情况|情形|条件|规定|相关|人员|学生|除外|[经已的者且或及与和]", " ");
                boolean preserved = statement.matches("(?s).*(?:除|但|未经|非).*")
                        && Pattern.compile("[\\p{L}\\p{N}]{2}")
                                .matcher(premise).results().map(MatchResult::group).anyMatch(statement::contains);
                if (!preserved) {
                    return false;
                }
            }
        }
        return true;
    }

    private static Set<Stage> normalizedStages(String text) {
        Set<Stage> stages = stagesIn(text);
        for (Stage stage : Stage.values()) {
            if (stage.name().equals(text) || (stage == Stage.VIOLATION && "DISCIPLINARY_VIOLATION".equals(text))) {
                stages.add(stage);
            }
        }
        return stages;
    }

    private static Set<CourseType> normalizedCourses(String text) {
        Set<CourseType> courses = coursesIn(text);
        for (CourseType course : CourseType.values()) {
            if (course.name().equals(text)) {
                courses.add(course);
            }
        }
        return courses;
    }

    private static boolean groundedCondition(String condition, String evidence) {
        return groundedCondition(condition, evidence, stagesIn(evidence), coursesIn(evidence));
    }

    private static boolean groundedCondition(String condition, String evidence,
                                             Set<Stage> evStages, Set<CourseType> evCourses) {
        if (condition == null || condition.isBlank()) {
            return false;
        }
        Set<Stage> stages = stagesIn(condition);
        if (!stages.isEmpty() && !evStages.isEmpty() && !evStages.containsAll(stages)) {
            return false;
        }
        Set<CourseType> courses = coursesIn(condition);
        if (!courses.isEmpty() && !evCourses.isEmpty() && !evCourses.containsAll(courses)) {
            return false;
        }
        // 标准考核与课程别名及通用限定词不强求逐字一致，但数字/年级及纯非标准条件必须可在所引正文中找到依据。
        String remaining = NEGATED_STAGE.matcher(condition).replaceAll(" ");
        for (Stage stage : Stage.values()) {
            remaining = stage.pattern.matcher(remaining).replaceAll(" ");
        }
        for (CourseType course : CourseType.values()) {
            remaining = course.pattern.matcher(remaining).replaceAll(" ");
        }
        remaining = remaining.replaceAll("专业|校内|全日制|普通本科|本科|已确认|学生|情形|情况下|条件|适用|课程|课|考试|考核|的|者|时|且|或|与|和|均", " ");
        String compactEvidence = evidence.replaceAll("[\\s\\u3000\\u00A0]+", "");
        String compactCondition = condition.replaceAll("[\\s\\u3000\\u00A0]+", "");
        boolean hasConcreteBasis = evidence.contains(condition) || compactEvidence.contains(compactCondition)
                || (!stages.isEmpty() && !evStages.isEmpty())
                || (!courses.isEmpty() && !evCourses.isEmpty());
        for (String term : remaining.split("[\\p{Punct}\\p{IsPunctuation}\\s]+")) {
            if (term.isBlank()) {
                continue;
            }
            if (term.chars().anyMatch(Character::isDigit) && !compactEvidence.contains(term)) {
                return false;
            }
            if (!hasConcreteBasis && term.length() >= 2 && compactEvidence.contains(term)) {
                hasConcreteBasis = true;
            }
        }
        return hasConcreteBasis;
    }

    private static void verifyClarification(ParsedClarification clarification, Map<String, RulePassage> passages,
                                            Map<String, PassageSpanIndexer.Span> spans, String declaredCohort,
                                            Map<String, String> conditions, List<Violation> violations) {
        if (!SUPPORTED_CLARIFICATION_CONDITIONS.contains(clarification.conditionId())) {
            violations.add(new Violation(ViolationCode.UNSUPPORTED_CLARIFICATION,
                    "不支持的澄清条件维度: " + clarification.conditionId()));
            return;
        }
        if (conditions.containsKey(clarification.conditionId())) {
            violations.add(new Violation(ViolationCode.INVALID_CLARIFICATION, "该澄清条件已经声明"));
        }
        int initialViolations = violations.size();
        List<String> quotes = new ArrayList<>();
        for (String id : clarification.spanIds()) {
            var span = spans.get(id);
            RulePassage passage = span == null ? null : passages.get(span.passageLabel());
            if (passage == null) {
                violations.add(new Violation(ViolationCode.UNKNOWN_SPAN_ID, "澄清引用了未提供的句段 ID"));
            } else if (!isCohortCompatible(passage, declaredCohort)) {
                violations.add(new Violation(ViolationCode.CROSS_COHORT_PASSAGE, "澄清引用了不适用年级的句段"));
            } else {
                String quote = span.text(passage.content());
                if (quote.length() > MAX_QUOTE_CHARS) {
                    violations.add(new Violation(ViolationCode.UNSUPPORTED_CLARIFICATION, "澄清引文超出单段展示上限"));
                } else {
                    quotes.add(quote);
                }
            }
        }
        if (violations.size() != initialViolations) {
            return;
        }
        if (canonicalClarificationOptions(clarification.conditionId(), clarification.allowedValues()).size() < 2) {
            violations.add(new Violation(ViolationCode.UNSUPPORTED_CLARIFICATION,
                    "澄清选项无法映射到受控标准候选值"));
            return;
        }
        if (!hasGroundedClarificationBranches(clarification, quotes)) {
            violations.add(new Violation(ViolationCode.UNSUPPORTED_CLARIFICATION, "所引句段未体现该条件的规则分叉或未覆盖全部选项"));
        }
    }

    /**
     * 将模型返回的自由澄清选项映射并规范化为服务端受控枚举（含固定展示顺序）。
     *
     * <p>为什么要求每个选项精确唯一映射（size==1）且至少 2 个不同规范值：
     * 防止未知自由文本、模糊复合表述或重复同义项通过澄清字段透传给学生，无法映射时一律退回缺口兜底。</p>
     */
    public static List<String> canonicalClarificationOptions(String conditionId, List<String> rawAllowedValues) {
        if (conditionId == null || !SUPPORTED_CLARIFICATION_CONDITIONS.contains(conditionId)
                || rawAllowedValues == null || rawAllowedValues.size() < 2) {
            return List.of();
        }
        Set<String> canonical = new LinkedHashSet<>();
        for (String raw : rawAllowedValues) {
            if (raw == null || raw.isBlank()) {
                return List.of();
            }
            Set<String> mapped = clarificationValues(conditionId, raw.strip());
            if (mapped.size() != 1) {
                return List.of();
            }
            canonical.add(mapped.iterator().next());
        }
        if (canonical.size() < 2) {
            return List.of();
        }
        return switch (conditionId) {
            case "courseType" -> Stream.of("PUBLIC", "PROFESSIONAL", "REQUIRED")
                    .filter(canonical::contains)
                    .toList();
            case "assessmentStatus" -> Stream.of(
                    "FIRST_FAIL", "ABSENT", "MAKEUP_FAIL", "DISQUALIFIED", "DEFERRED", "DISCIPLINARY_VIOLATION")
                    .filter(canonical::contains)
                    .toList();
            case "educationLevel" -> Stream.of("UNDERGRADUATE", "UPGRADE", "GRADUATE")
                    .filter(canonical::contains)
                    .toList();
            case "cohort" -> canonical.stream().sorted().limit(32).toList();
            default -> List.of();
        };
    }

    private record ClarificationBranch(Set<String> values, List<String> consequences) {
    }

    private static boolean hasGroundedClarificationBranches(ParsedClarification clarification, List<String> quotes) {
        String conditionId = clarification.conditionId();
        List<ClarificationBranch> branches = quotes.stream()
                .flatMap(quote -> Pattern.compile("[。；！？;!?\\r\\n]+|" + ENUMERATED_ITEM.pattern()).splitAsStream(quote))
                .map(segment -> new ClarificationBranch(clarificationValues(conditionId, segment),
                        clarificationConsequences(segment)))
                .filter(branch -> !branch.values().isEmpty() && !branch.consequences().isEmpty())
                .distinct().toList();
        Set<String> citedValues = clarificationValues(conditionId, String.join("。", quotes));
        if (citedValues.size() < 2 || clarification.allowedValues().stream().distinct().count() < 2
                || clarification.allowedValues().stream().anyMatch(option ->
                        clarificationValues(conditionId, option.strip()).stream().noneMatch(citedValues::contains))) {
            return false;
        }
        // 同一规则列出多个类别不构成分叉，至少要有不同条件对应不同处理结果。
        return branches.stream().anyMatch(left -> branches.stream().anyMatch(right ->
                !left.values().equals(right.values()) && !left.consequences().equals(right.consequences())));
    }

    private static List<String> clarificationConsequences(String segment) {
        List<String> outcomes = assertionsIn(segment).stream()
                .map(assertion -> (assertion.denial() ? "禁止" : "允许") + assertion.action())
                .distinct().sorted().toList();
        if (!outcomes.isEmpty()) {
            return outcomes;
        }
        // 学籍等规则常以义务或处理结果分流，不一定使用资格许可词。
        Matcher consequence = Pattern.compile("(?:应当|应|须|必须|适用|执行|按照|按|实行|不得|给予|记为|视为)[^，,]+")
                .matcher(segment);
        return consequence.results().map(MatchResult::group).distinct().sorted().toList();
    }

    private static Set<String> clarificationValues(String conditionId, String text) {
        if (text == null || text.isBlank()) {
            return Set.of();
        }
        return switch (conditionId) {
            case "courseType" -> normalizedCourses(text).stream().map(Enum::name)
                    .collect(Collectors.toSet());
            case "assessmentStatus" -> normalizedStages(text).stream()
                    .map(stage -> stage == Stage.VIOLATION ? "DISCIPLINARY_VIOLATION" : stage.name())
                    .collect(Collectors.toSet());
            case "cohort" -> STRICT_COHORT_OPTION.matcher(text).results().map(m -> m.group(1))
                    .collect(Collectors.toSet());
            case "educationLevel" -> normalizedEducationLevels(text);
            default -> Set.of();
        };
    }

    private static Set<String> normalizedEducationLevels(String text) {
        Set<String> levels = new LinkedHashSet<>();
        if (text.contains("专升本") || CANONICAL_UPGRADE.matcher(text).find()) {
            levels.add("UPGRADE");
        }
        if (text.contains("本科") || CANONICAL_UNDERGRADUATE.matcher(text).find()) {
            levels.add("UNDERGRADUATE");
        }
        if (text.contains("研究生") || text.contains("硕士") || CANONICAL_GRADUATE.matcher(text).find()) {
            levels.add("GRADUATE");
        }
        return levels;
    }

    private static boolean isCohortCompatible(RulePassage passage, String cohort) {
        return cohort == null || cohort.isBlank()
                || passage.applicableCohorts().contains("ALL") || passage.applicableCohorts().contains(cohort);
    }

    private static VerificationResult finish(
            boolean passed,
            ParsedModelOutput parsed,
            List<VerifiedClaim> claims,
            List<Violation> violations,
            long startedNs
    ) {
        long elapsedMs = Math.max(0L, (System.nanoTime() - startedNs) / 1_000_000L);
        return new VerificationResult(passed, parsed, claims, List.copyOf(violations), elapsedMs);
    }

    private static ParsedModelOutput parseModelOutput(
            String raw, Map<String, RulePassage> passages, Map<String, PassageSpanIndexer.Span> spans,
            boolean enforceQualificationPublishing, List<Violation> violations
    ) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("模型返回空内容");
        }
        String trimmed = stripMarkdownFences(raw);
        JsonNode root;
        try {
            root = JSON.readTree(trimmed);
        } catch (IOException ex) {
            throw new IllegalArgumentException("模型输出非合法 JSON: " + ex.getMessage(), ex);
        }
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("模型输出根节点必须为 JSON 对象");
        }

        String decisionRaw = root.path("decision").asText("").strip().toUpperCase();
        DecisionKind decision;
        try {
            decision = DecisionKind.valueOf(decisionRaw);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("不支持的 decision 取值: " + decisionRaw);
        }

        List<RawClaim> claims = new ArrayList<>();
        JsonNode claimsNode = root.path("claims");
        if (claimsNode.isArray()) {
            for (JsonNode c : claimsNode) {
                String statement = c.path("statement").asText("");
                List<RawCitation> citations = new ArrayList<>();
                JsonNode citesNode = c.path("citations");
                if (spans != null) {
                    citations = backfillCitations(c, "claim[" + claims.size() + "]", passages, spans, violations);
                } else if (citesNode.isArray()) {
                    for (JsonNode cite : citesNode) {
                        citations.add(new RawCitation(
                                cite.path("passage_id").asText(""),
                                cite.path("clause_no").asText(""),
                                cite.path("quote").asText("")));
                    }
                }
                ConclusionType type = null;
                boolean explicitType = enforceQualificationPublishing && c.has("conclusion_type");
                if (explicitType) {
                    try {
                        type = ConclusionType.valueOf(c.path("conclusion_type").asText("").strip().toUpperCase(Locale.ROOT));
                    } catch (IllegalArgumentException invalid) {
                        violations.add(new Violation(ViolationCode.INVALID_CONCLUSION_TYPE,
                                "claim[" + claims.size() + "] 的 conclusion_type 无效"));
                    }
                }
                claims.add(new RawClaim(statement, citations, type,
                        c.path("applicability_condition").asText("").strip(), explicitType));
            }
        }

        List<String> gaps = new ArrayList<>();
        JsonNode gapsNode = root.path("unaddressed_gaps");
        if (gapsNode.isArray()) {
            for (JsonNode g : gapsNode) {
                String gText = g.asText("").strip();
                if (!gText.isEmpty()) {
                    gaps.add(gText);
                }
            }
        }

        String abstainReason = root.path("abstain_reason").asText("").strip();
        ParsedClarification clarification = null;
        JsonNode clarNode = root.path("clarification");
        if (clarNode.isObject()) {
            List<String> allowed = new ArrayList<>();
            JsonNode valuesNode = clarNode.path("allowed_values");
            if (valuesNode.isArray()) {
                for (JsonNode v : valuesNode) {
                    String s = v.asText("").strip();
                    if (!s.isEmpty()) {
                        allowed.add(s);
                    }
                }
            }
            List<String> spanIds = new ArrayList<>();
            if (clarNode.path("spanIds").isArray()) {
                for (JsonNode id : clarNode.path("spanIds")) {
                    spanIds.add(id.isTextual() ? id.textValue() : "");
                }
            }
            clarification = new ParsedClarification(
                    clarNode.path("condition_id").asText("").strip(),
                    clarNode.path("question").asText("").strip(),
                    allowed, List.copyOf(spanIds));
        }

        return new ParsedModelOutput(decision, claims, gaps, abstainReason, clarification);
    }

    private static List<RawCitation> backfillCitations(
            JsonNode claim, String claimTag, Map<String, RulePassage> passages,
            Map<String, PassageSpanIndexer.Span> spans, List<Violation> violations
    ) {
        JsonNode ids = claim.path("spanIds");
        // 同时出现两种格式时也拒绝，防止误把模型自带的引文当成可信原文。
        if (claim.has("citations") || claim.has("passage_id") || claim.has("clause_no") || claim.has("quote")
                || (!ids.isMissingNode() && !ids.isArray())) {
            violations.add(new Violation(ViolationCode.INVALID_SPAN_CITATIONS, claimTag + " 必须使用 spanIds 数组引用原文"));
            return List.of();
        }
        List<PassageSpanIndexer.Span> selected = new ArrayList<>();
        for (JsonNode id : ids) {
            var span = id.isTextual() ? spans.get(id.textValue()) : null;
            if (span == null) {
                violations.add(new Violation(ViolationCode.UNKNOWN_SPAN_ID, claimTag + " 引用了未提供的句段 ID"));
                return List.of();
            }
            selected.add(span);
        }
        return PassageSpanIndexer.mergeAdjacent(selected).stream().map(span -> {
            RulePassage passage = passages.get(span.passageLabel());
            return new RawCitation(span.passageLabel(), passage.clauseNo(), span.text(passage.content()), span.start());
        }).toList();
    }

    private static Optional<SpanMatch> verifyExactSpan(String content, String quote, int start) {
        // 保留用户实际选中的同文异位区间，禁止用首次子串命中替换该位置。
        if (start < 0 || !content.startsWith(quote, start)) {
            return Optional.empty();
        }
        return Optional.of(new SpanMatch(start, start + quote.length(), quote));
    }

    private static String stripMarkdownFences(String raw) {
        String s = raw.strip();
        if (s.startsWith("```")) {
            int firstNewline = s.indexOf('\n');
            if (firstNewline > 0) {
                s = s.substring(firstNewline + 1);
            }
            if (s.endsWith("```")) {
                s = s.substring(0, s.length() - 3);
            }
        }
        return s.strip();
    }

    /**
     * 先做精确子串匹配；未命中时降级为空白无关序列对齐，确保引号真实取自原文并回推准确 UTF-16 区间。
     */
    static Optional<SpanMatch> findVerbatimSpan(String content, String quote) {
        if (content == null || quote == null || content.isEmpty() || quote.isEmpty()) {
            return Optional.empty();
        }
        int exactIdx = content.indexOf(quote);
        if (exactIdx >= 0) {
            return Optional.of(new SpanMatch(exactIdx, exactIdx + quote.length(), quote));
        }

        StringBuilder compactContent = new StringBuilder(content.length());
        int[] indexMap = new int[content.length()];
        int len = 0;
        for (int i = 0; i < content.length(); i++) {
            char c = content.charAt(i);
            if (!isIgnoredWhitespace(c)) {
                compactContent.append(c);
                indexMap[len++] = i;
            }
        }

        StringBuilder compactQuote = new StringBuilder(quote.length());
        for (int i = 0; i < quote.length(); i++) {
            char c = quote.charAt(i);
            if (!isIgnoredWhitespace(c)) {
                compactQuote.append(c);
            }
        }
        if (compactQuote.isEmpty()) {
            return Optional.empty();
        }

        int matchPos = compactContent.indexOf(compactQuote.toString());
        if (matchPos < 0) {
            return Optional.empty();
        }
        int startOrig = indexMap[matchPos];
        int endOrig = indexMap[matchPos + compactQuote.length() - 1] + 1;
        return Optional.of(new SpanMatch(startOrig, endOrig, content.substring(startOrig, endOrig)));
    }

    private static boolean containsClauseRef(String normalizedText, String targetCanonicalClause) {
        Matcher m = CLAUSE_REF_PATTERN.matcher(normalizedText);
        while (m.find()) {
            if (AcademicLexicalTokenizer.normalizeClauseNo(m.group()).equals(targetCanonicalClause)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isIgnoredWhitespace(char c) {
        return Character.isWhitespace(c) || c == '\u3000' || c == '\u00A0';
    }

    private static int nonWhitespaceLength(String text) {
        if (text == null) {
            return 0;
        }
        return nonWhitespaceLength(text, 0, text.length());
    }

    static int nonWhitespaceLength(String text, int start, int end) {
        int count = 0;
        for (int i = start; i < end; i++) {
            if (!isIgnoredWhitespace(text.charAt(i))) {
                count++;
            }
        }
        return count;
    }

    record SpanMatch(int startInclusive, int endExclusive, String verbatimQuote) {
    }
}
