package com.zhku.knowledge.ruleagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhku.knowledge.retrieval.structured.AcademicLexicalTokenizer;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern CLAUSE_REF_PATTERN =
            Pattern.compile("第([0-9]{1,3}|[一二三四五六七八九十百零〇]{1,7})条");
    private static final Pattern COHORT_YEAR_PATTERN =
            Pattern.compile("(20[1-3][0-9])级");

    public enum DecisionKind {
        ANSWER,
        ABSTAIN,
        NEED_CLARIFICATION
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
        INVALID_CLARIFICATION
    }

    public record RawCitation(String passageId, String clauseNo, String quote, Integer sourceStart) {
        public RawCitation(String passageId, String clauseNo, String quote) {
            this(passageId, clauseNo, quote, null);
        }
    }

    public record RawClaim(String statement, List<RawCitation> citations) {
    }

    public record ParsedClarification(String conditionId, String question, List<String> allowedValues) {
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

    public record VerifiedClaim(String statement, List<VerifiedCitation> citations) {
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
            }
            if (spanMode) {
                sb.append("每条结论必须用 spanIds 选择原文正文标出的句段 ID，禁止输出旧 citations 字段。");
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
        return verify(rawModelJson, passagesByLabel, null, declaredCohort);
    }

    static VerificationResult verifyWithSpans(
            String rawModelJson,
            Map<String, RulePassage> passagesByLabel,
            Map<String, PassageSpanIndexer.Span> spans,
            String declaredCohort
    ) {
        return verify(rawModelJson, passagesByLabel, Objects.requireNonNull(spans), declaredCohort);
    }

    private static VerificationResult verify(
            String rawModelJson,
            Map<String, RulePassage> passagesByLabel,
            Map<String, PassageSpanIndexer.Span> spans,
            String declaredCohort
    ) {
        long startedNs = System.nanoTime();
        Objects.requireNonNull(passagesByLabel, "passagesByLabel 不能为空");
        List<Violation> violations = new ArrayList<>();

        ParsedModelOutput parsed;
        try {
            parsed = parseModelOutput(rawModelJson, passagesByLabel, spans, violations);
        } catch (IllegalArgumentException invalid) {
            violations.add(new Violation(ViolationCode.INVALID_JSON, invalid.getMessage()));
            return finish(false, null, List.of(), violations, startedNs);
        }

        if (!violations.isEmpty()) {
            return finish(false, parsed, List.of(), violations, startedNs);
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
            return finish(true, parsed, List.of(), List.of(), startedNs);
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
            if (rawClaim.citations().isEmpty()) {
                violations.add(new Violation(ViolationCode.MISSING_CITATIONS, claimTag + " 至少需要一条原文引用"));
                continue;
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
                if (declaredCohort != null && !declaredCohort.isBlank()
                        && !passage.applicableCohorts().contains("ALL")
                        && !passage.applicableCohorts().contains(declaredCohort)) {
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

            if (!verifiedCitations.isEmpty()) {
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

                verifiedClaims.add(new VerifiedClaim(rawClaim.statement().strip(), List.copyOf(verifiedCitations)));
            }
        }

        boolean passed = violations.isEmpty() && !verifiedClaims.isEmpty();
        return finish(passed, parsed, passed ? List.copyOf(verifiedClaims) : List.of(), violations, startedNs);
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
            List<Violation> violations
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
        if (!root.isObject()) {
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
                claims.add(new RawClaim(statement, citations));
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
            clarification = new ParsedClarification(
                    clarNode.path("condition_id").asText("").strip(),
                    clarNode.path("question").asText("").strip(),
                    allowed);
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
