package com.zhku.knowledge.ruleagent;

import com.zhku.knowledge.retrieval.structured.AcademicLexicalTokenizer;
import com.zhku.knowledge.retrieval.structured.CrossReferenceLookupPort;
import com.zhku.knowledge.retrieval.structured.CrossReferenceLookupPort.ClauseLookupRequest;
import com.zhku.knowledge.retrieval.structured.CrossReferenceLookupPort.ClauseTarget;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 服务端交叉引用抽取与消解器（对应 P1 {@code audit_cross_references.py} 同口径规则）。
 *
 * <p>为什么不在模型侧抽取或传参：同一手册 {@code doc_family_id} 下包含 50 部规章且存在大量
 * {@code 第十条}/{@code 第四条} 同号条款以及库外法规；必须由服务端严格绑定当前证据所属规章根目录与
 * {@code docVersion}，只给调度模型暴露受控候选 ID（{@code ref-1..ref-k}），防止跨版本串用与自由查询。</p>
 */
final class CrossReferenceCatalog {

    private static final int MAX_CANDIDATES = 6;
    private static final int MAX_DIAGNOSTICS = 2;
    private static final String CLAUSE_CHARS = "一二三四五六七八九十百零〇\\d";

    static final Pattern CLAUSE_LABEL_PATTERN = Pattern.compile("^第[" + CLAUSE_CHARS + "]{1,8}条$");

    private static final Pattern LEADING_CLAUSE_HEADER_RE = Pattern.compile(
            "^\\s*第\\s*[" + CLAUSE_CHARS + "]{1,8}\\s*条");
    private static final Pattern CHARTER_CHAPTER_ROOT_RE = Pattern.compile(
            "^第[" + CLAUSE_CHARS + "]+章(?:\\s|$|.*)");
    private static final Pattern WHITESPACE_RE = Pattern.compile("\\s+");
    private static final Pattern PARENTHETICAL_RE = Pattern.compile("（[^）]*）|\\([^)]*\\)");

    private static final Pattern BOOK_AND_CLAUSE_RE = Pattern.compile(
            "(?:(?:按(?:照)?|参照|依据|根据|依照|见|参见|详见|符合|违反|属于|对应)[^。\\n；;《”’\"“、，,（）()]{0,12})?"
                    + "《([^》]{2,80})》\\s*(?:(?:相关|有关)?规定|中)?\\s*(第\\s*[" + CLAUSE_CHARS + "]{1,8}\\s*条)");
    private static final Pattern CHAPTER_REF_RE = Pattern.compile(
            "(?:按(?:照)?|参照|依据|根据|依照|见|参见|详见)[^。\\n；;，,]{0,10}(第\\s*[" + CLAUSE_CHARS + "]{1,8}\\s*章)");
    private static final Pattern MULTI_ITEM_CLAUSE_RE = Pattern.compile(
            "(?:按(?:照)?|以上|已经获得过)\\s*(第\\s*\\d+(?:\\s*[、,，]\\s*\\d+)+\\s*条)");
    private static final Pattern SELF_CLAUSE_RE = Pattern.compile(
            "(?:按(?:照)?|参照|依据|根据|依照|见|参见|详见|符合|违反|达到|属于|视为|具备|存在|出现|证明|上述|以)"
                    + "\\s*(?:本\\s*《?(?:办法|规定|细则|章程|条例|制度|实施方案)》?\\s*)?"
                    + "(第\\s*[" + CLAUSE_CHARS + "]{1,8}\\s*条)");
    private static final Pattern BOOK_ONLY_RE = Pattern.compile(
            "(?:(?:按(?:照)?|参照|依据|根据|依照|见|参见|详见|遵守|结合|以及|及|和|与)\\s*|(?<=》)\\s*)"
                    + "《([^》]{2,80})》"
                    + "(?:\\s*(?:有关规定|相关规定|的规定|规定|办法|细则|执行|处理|办理|认定|管理))?");

    private static final List<String> SENTENCE_REF_CUES = List.of(
            "按", "照", "参照", "依据", "根据", "依照", "见", "参见", "详见", "遵守", "结合");
    private static final Set<String> SELF_BOOK_ALIASES = Set.of(
            "规定", "办法", "细则", "章程", "条例", "制度", "实施方案");
    private static final List<String> REGULATION_TITLE_KEYWORDS = List.of(
            "规定", "办法", "细则", "条例", "章程", "准则", "规则", "制度", "方案", "意见", "法");
    private static final List<String> FORM_ENDINGS = List.of(
            "表", "书", "单", "证", "证明", "名单", "汇总表", "审批表", "申请表", "登记表");

    private CrossReferenceCatalog() {
    }

    enum MatchKind {
        BOOK_AND_CLAUSE(5),
        CHAPTER_REF(4),
        MULTI_ITEM_CLAUSE(4),
        SELF_CLAUSE(3),
        BOOK_ONLY(2);

        final int priority;

        MatchKind(int priority) {
            this.priority = priority;
        }
    }

    record RawMatch(
            int start,
            int end,
            MatchKind kind,
            String refText,
            String bookTitle,
            String clauseNo,
            String excerpt
    ) {
    }

    record Candidate(
            String refId,
            UUID sourceChunkId,
            String sourceClauseNo,
            String sourceDocVersion,
            String targetDocFamilyId,
            String targetRegulationRoot,
            String targetHierarchyPath,
            String targetClauseNo,
            String expectedDocVersion,
            String refText,
            String context
    ) {
        Map<String, Object> toPromptMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("ref", refId);
            map.put("sourceClause", sourceClauseNo);
            map.put("targetClause", targetClauseNo);
            map.put("refText", refText);
            map.put("context", context);
            return map;
        }
    }

    record Resolution(
            List<Candidate> candidates,
            List<SkillToolLoop.Check> diagnostics,
            int prunedCount
    ) {
        static final Resolution EMPTY = new Resolution(List.of(), List.of(), 0);
    }

    private enum DocScope { SELF, IN_CORPUS, EXTERNAL, AMBIGUOUS }

    private record DocMatch(DocScope scope, String docFamilyId, String regulationRoot) {
    }

    static Resolution resolve(List<RulePassage> passages, String cohort, CrossReferenceLookupPort lookup) {
        if (passages == null || passages.isEmpty() || lookup == null || lookup == CrossReferenceLookupPort.NOOP) {
            return Resolution.EMPTY;
        }

        List<Candidate> candidates = new ArrayList<>();
        List<SkillToolLoop.Check> diagnostics = new ArrayList<>();
        Set<String> seenCandidateTargets = new LinkedHashSet<>();
        Set<String> seenDiagnosticKeys = new LinkedHashSet<>();
        Map<String, Set<String>> rootsByFamily = new HashMap<>();
        Map<String, Map<String, Set<String>>> normTitleMapByFamily = new HashMap<>();
        int prunedCount = 0;

        for (RulePassage source : passages) {
            List<RawMatch> matches = extractRawMatches(source.content(), source.clauseNo());
            if (matches.isEmpty()) {
                continue;
            }
            String sourceClause = deriveSourceClauseLabel(source);
            String sourceRoot = deriveRegulationRoot(source);

            for (RawMatch match : matches) {
                if (match.kind() == MatchKind.CHAPTER_REF || match.kind() == MatchKind.MULTI_ITEM_CLAUSE) {
                    addDiagnostic(diagnostics, seenDiagnosticKeys,
                            SkillToolLoop.Status.AMBIGUOUS, sourceClause, formatTargetLabel(match.clauseNo()));
                    continue;
                }

                if (match.bookTitle() != null) {
                    Map<String, Set<String>> normTitleMap = normTitleMapFor(
                            source.docFamilyId(), passages, lookup, rootsByFamily, normTitleMapByFamily);
                    DocMatch docMatch = matchInCorpusDoc(match.bookTitle(), source.docFamilyId(), sourceRoot, normTitleMap);
                    if (docMatch.scope() == DocScope.EXTERNAL) {
                        addDiagnostic(diagnostics, seenDiagnosticKeys,
                                SkillToolLoop.Status.UNRESOLVED_EXTERNAL,
                                sourceClause, formatExternalBookLabel(match.bookTitle()));
                        continue;
                    }
                    if (docMatch.scope() == DocScope.AMBIGUOUS || match.kind() == MatchKind.BOOK_ONLY) {
                        String targetLabel = match.clauseNo() != null
                                ? formatTargetLabel(match.clauseNo())
                                : formatExternalBookLabel(match.bookTitle());
                        addDiagnostic(diagnostics, seenDiagnosticKeys,
                                SkillToolLoop.Status.AMBIGUOUS, sourceClause, targetLabel);
                        continue;
                    }
                    // SELF 或 IN_CORPUS 的《书名》+ 第X条
                    String targetClause = normalizeClauseNo(match.clauseNo());
                    Outcome outcome = resolveConcreteTarget(
                            source, sourceClause, docMatch.docFamilyId(), docMatch.regulationRoot(), targetClause,
                            match, cohort, passages, lookup, candidates, diagnostics,
                            seenCandidateTargets, seenDiagnosticKeys);
                    if (outcome == Outcome.PRUNED) {
                        prunedCount++;
                    }
                    continue;
                }

                if (match.kind() == MatchKind.SELF_CLAUSE && match.clauseNo() != null) {
                    String targetClause = normalizeClauseNo(match.clauseNo());
                    Outcome outcome = resolveConcreteTarget(
                            source, sourceClause, source.docFamilyId(), sourceRoot, targetClause,
                            match, cohort, passages, lookup, candidates, diagnostics,
                            seenCandidateTargets, seenDiagnosticKeys);
                    if (outcome == Outcome.PRUNED) {
                        prunedCount++;
                    }
                }
            }
        }

        return new Resolution(List.copyOf(candidates), List.copyOf(diagnostics), prunedCount);
    }

    private enum Outcome { ADDED_CANDIDATE, PRUNED, SKIPPED }

    private static Outcome resolveConcreteTarget(
            RulePassage source,
            String sourceClause,
            String targetDocFamilyId,
            String targetRoot,
            String targetClauseNo,
            RawMatch match,
            String cohort,
            List<RulePassage> passages,
            CrossReferenceLookupPort lookup,
            List<Candidate> candidates,
            List<SkillToolLoop.Check> diagnostics,
            Set<String> seenCandidateTargets,
            Set<String> seenDiagnosticKeys
    ) {
        if (!CLAUSE_LABEL_PATTERN.matcher(targetClauseNo).matches()) {
            addDiagnostic(diagnostics, seenDiagnosticKeys,
                    SkillToolLoop.Status.AMBIGUOUS, sourceClause, formatTargetLabel(targetClauseNo));
            return Outcome.SKIPPED;
        }
        String srcNormClause = normalizeClauseNo(source.clauseNo());
        String srcRoot = deriveRegulationRoot(source);
        if (targetDocFamilyId.equals(source.docFamilyId())
                && targetRoot.equals(srcRoot)
                && !srcNormClause.isEmpty()
                && targetClauseNo.equals(srcNormClause)) {
            return Outcome.SKIPPED;
        }
        if (isClauseAlreadyInPassages(passages, targetDocFamilyId, source.docVersion(), targetRoot, targetClauseNo)) {
            return Outcome.PRUNED;
        }
        String targetKey = targetDocFamilyId + "|" + source.docVersion() + "|" + targetRoot + "|" + targetClauseNo;
        if (seenCandidateTargets.contains(targetKey)) {
            return Outcome.SKIPPED;
        }
        if (candidates.size() >= MAX_CANDIDATES) {
            return Outcome.SKIPPED;
        }

        List<ClauseTarget> resolved;
        try {
            resolved = lookup.resolveTargets(new ClauseLookupRequest(
                    targetDocFamilyId, targetRoot, targetClauseNo, cohort));
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (RuntimeException unavailable) {
            return Outcome.SKIPPED;
        }

        List<ClauseTarget> matchingSameVersion = new ArrayList<>();
        List<ClauseTarget> matchingOtherVersion = new ArrayList<>();
        for (ClauseTarget target : resolved) {
            if (!targetDocFamilyId.equals(target.docFamilyId())) {
                continue;
            }
            if (!targetClauseNo.equals(normalizeClauseNo(target.clauseNo()))) {
                continue;
            }
            String resolvedRoot = deriveRegulationRoot(
                    target.hierarchyPath(), target.sourceTitle(), target.docFamilyId());
            if (!targetRoot.equals(resolvedRoot)) {
                continue;
            }
            if (source.docVersion().equals(target.docVersion())) {
                matchingSameVersion.add(target);
            } else {
                matchingOtherVersion.add(target);
            }
        }

        if (matchingSameVersion.isEmpty() && !matchingOtherVersion.isEmpty()) {
            addDiagnostic(diagnostics, seenDiagnosticKeys,
                    SkillToolLoop.Status.REF_CROSS_VERSION, sourceClause, targetClauseNo);
            return Outcome.SKIPPED;
        }
        if (matchingSameVersion.isEmpty()) {
            addDiagnostic(diagnostics, seenDiagnosticKeys,
                    SkillToolLoop.Status.AMBIGUOUS, sourceClause, targetClauseNo);
            return Outcome.SKIPPED;
        }

        Set<String> distinctPaths = new LinkedHashSet<>();
        for (ClauseTarget target : matchingSameVersion) {
            String path = target.hierarchyPath();
            distinctPaths.add(path == null || path.isBlank() ? target.chunkId().toString() : path);
        }
        if (distinctPaths.size() > 1) {
            addDiagnostic(diagnostics, seenDiagnosticKeys,
                    SkillToolLoop.Status.AMBIGUOUS, sourceClause, targetClauseNo);
            return Outcome.SKIPPED;
        }

        String uniqueHierarchyPath = matchingSameVersion.getFirst().hierarchyPath();
        if (uniqueHierarchyPath == null || uniqueHierarchyPath.isBlank()) {
            addDiagnostic(diagnostics, seenDiagnosticKeys,
                    SkillToolLoop.Status.AMBIGUOUS, sourceClause, targetClauseNo);
            return Outcome.SKIPPED;
        }

        seenCandidateTargets.add(targetKey);
        String refId = "ref-" + (candidates.size() + 1);
        candidates.add(new Candidate(
                refId,
                source.chunkId(),
                sourceClause,
                source.docVersion(),
                targetDocFamilyId,
                targetRoot,
                uniqueHierarchyPath,
                targetClauseNo,
                source.docVersion(),
                match.refText(),
                match.excerpt()));
        return Outcome.ADDED_CANDIDATE;
    }

    private static boolean isClauseAlreadyInPassages(
            List<RulePassage> passages,
            String targetDocFamilyId,
            String expectedVersion,
            String targetRoot,
            String targetClauseNo
    ) {
        for (RulePassage p : passages) {
            if (!targetDocFamilyId.equals(p.docFamilyId())) {
                continue;
            }
            if (!expectedVersion.equals(p.docVersion())) {
                continue;
            }
            if (!targetRoot.equals(deriveRegulationRoot(p))) {
                continue;
            }
            if (targetClauseNo.equals(normalizeClauseNo(p.clauseNo()))) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, Set<String>> normTitleMapFor(
            String docFamilyId,
            List<RulePassage> passages,
            CrossReferenceLookupPort lookup,
            Map<String, Set<String>> rootsByFamily,
            Map<String, Map<String, Set<String>>> normTitleMapByFamily
    ) {
        return normTitleMapByFamily.computeIfAbsent(docFamilyId, family -> {
            Set<String> roots = rootsByFamily.computeIfAbsent(family, key -> {
                Set<String> merged = new LinkedHashSet<>();
                for (RulePassage p : passages) {
                    if (key.equals(p.docFamilyId())) {
                        String root = deriveRegulationRoot(p);
                        if (!root.isBlank()) {
                            merged.add(root);
                        }
                    }
                }
                Set<String> fromPort = lookup.listKnownRegulationRoots(key);
                if (fromPort != null) {
                    merged.addAll(fromPort);
                }
                return merged;
            });
            Map<String, Set<String>> index = new LinkedHashMap<>();
            for (String root : roots) {
                String norm = normalizeDocTitle(root);
                if (!norm.isEmpty()) {
                    index.computeIfAbsent(norm, k -> new TreeSet<>()).add(root);
                }
            }
            return index;
        });
    }

    private static DocMatch matchInCorpusDoc(
            String bookTitle,
            String sourceDocFamilyId,
            String sourceRoot,
            Map<String, Set<String>> normTitleMap
    ) {
        String raw = bookTitle == null ? "" : bookTitle.strip();
        if (SELF_BOOK_ALIASES.contains(raw)) {
            return new DocMatch(DocScope.SELF, sourceDocFamilyId, sourceRoot);
        }
        String normRef = normalizeDocTitle(raw);
        if (normRef.isEmpty()) {
            return new DocMatch(DocScope.EXTERNAL, null, null);
        }
        String normSrc = normalizeDocTitle(sourceRoot);
        if (normRef.equals(normSrc)
                || (normRef.length() >= 8 && (normSrc.contains(normRef) || normRef.contains(normSrc)))) {
            return new DocMatch(DocScope.SELF, sourceDocFamilyId, sourceRoot);
        }
        Set<String> exact = normTitleMap.get(normRef);
        if (exact != null && !exact.isEmpty()) {
            if (exact.size() == 1) {
                return new DocMatch(DocScope.IN_CORPUS, sourceDocFamilyId, exact.iterator().next());
            }
            return new DocMatch(DocScope.AMBIGUOUS, null, null);
        }
        Set<String> fuzzy = new TreeSet<>();
        if (normRef.length() >= 8) {
            for (Map.Entry<String, Set<String>> entry : normTitleMap.entrySet()) {
                String candNorm = entry.getKey();
                if (candNorm.contains(normRef) || normRef.contains(candNorm)) {
                    fuzzy.addAll(entry.getValue());
                }
            }
        }
        if (fuzzy.size() == 1) {
            String target = fuzzy.iterator().next();
            DocScope scope = target.equals(sourceRoot) ? DocScope.SELF : DocScope.IN_CORPUS;
            return new DocMatch(scope, sourceDocFamilyId, target);
        }
        if (fuzzy.size() > 1) {
            return new DocMatch(DocScope.AMBIGUOUS, null, null);
        }
        return new DocMatch(DocScope.EXTERNAL, null, null);
    }

    static List<RawMatch> extractRawMatches(String content, String rawClauseNo) {
        if (content == null || content.isBlank()) {
            return List.of();
        }
        String ownClause = normalizeClauseNo(rawClauseNo);
        int bodyOffset = leadingClauseHeaderEnd(content, ownClause);
        String body = content.substring(bodyOffset);

        List<RawCandidate> candidates = new ArrayList<>();

        Matcher m = BOOK_AND_CLAUSE_RE.matcher(body);
        while (m.find()) {
            if (!isRepealNotice(body, m.start(), m.end())) {
                candidates.add(new RawCandidate(
                        m.start(), m.end(), MatchKind.BOOK_AND_CLAUSE,
                        m.group(0), m.group(1), normalizeClauseNo(m.group(2))));
            }
        }

        m = CHAPTER_REF_RE.matcher(body);
        while (m.find()) {
            candidates.add(new RawCandidate(
                    m.start(), m.end(), MatchKind.CHAPTER_REF,
                    m.group(0), null, compactWhitespace(m.group(1))));
        }

        m = MULTI_ITEM_CLAUSE_RE.matcher(body);
        while (m.find()) {
            candidates.add(new RawCandidate(
                    m.start(), m.end(), MatchKind.MULTI_ITEM_CLAUSE,
                    m.group(0), null, compactWhitespace(m.group(1))));
        }

        m = SELF_CLAUSE_RE.matcher(body);
        while (m.find()) {
            candidates.add(new RawCandidate(
                    m.start(), m.end(), MatchKind.SELF_CLAUSE,
                    m.group(0), null, normalizeClauseNo(m.group(1))));
        }

        m = BOOK_ONLY_RE.matcher(body);
        while (m.find()) {
            if (isRepealNotice(body, m.start(), m.end())) {
                continue;
            }
            int sentStart = sentenceStart(body, m.start());
            String cueWindow = body.substring(sentStart, Math.min(body.length(), m.start() + 4));
            boolean hasCue = false;
            for (String cue : SENTENCE_REF_CUES) {
                if (cueWindow.contains(cue)) {
                    hasCue = true;
                    break;
                }
            }
            if (!hasCue) {
                continue;
            }
            String title = m.group(1).strip();
            if (!looksLikeRegulationTitle(title)) {
                continue;
            }
            candidates.add(new RawCandidate(
                    m.start(), m.end(), MatchKind.BOOK_ONLY,
                    m.group(0), title, null));
        }

        if (candidates.isEmpty()) {
            return List.of();
        }

        candidates.sort(Comparator.<RawCandidate>comparingInt(c -> -(c.end() - c.start()))
                .thenComparingInt(c -> -c.kind().priority)
                .thenComparingInt(RawCandidate::start));

        List<RawCandidate> accepted = new ArrayList<>();
        for (RawCandidate cand : candidates) {
            boolean overlaps = false;
            for (RawCandidate chosen : accepted) {
                if (!(cand.end() <= chosen.start() || cand.start() >= chosen.end())) {
                    overlaps = true;
                    break;
                }
            }
            if (!overlaps) {
                accepted.add(cand);
            }
        }
        accepted.sort(Comparator.comparingInt(RawCandidate::start));

        List<RawMatch> results = new ArrayList<>(accepted.size());
        for (RawCandidate cand : accepted) {
            int start = Math.max(0, bodyOffset + cand.start() - 12);
            int end = Math.min(content.length(), bodyOffset + cand.end() + 24);
            String excerpt = trimCodePoints(WHITESPACE_RE.matcher(content.substring(start, end)).replaceAll(" ").strip(), 80);
            String refText = WHITESPACE_RE.matcher(cand.refText()).replaceAll(" ").strip();
            results.add(new RawMatch(cand.start(), cand.end(), cand.kind(), refText, cand.bookTitle(), cand.clauseNo(), excerpt));
        }
        return List.copyOf(results);
    }

    static String deriveRegulationRoot(RulePassage passage) {
        Objects.requireNonNull(passage);
        return deriveRegulationRoot(passage.hierarchyPath(), passage.sourceTitle(), passage.docFamilyId());
    }

    static String deriveRegulationRoot(String hierarchyPath, String sourceTitle, String docFamilyId) {
        if (hierarchyPath != null && !hierarchyPath.isBlank()) {
            String trimmed = hierarchyPath.strip();
            int sep = trimmed.indexOf(" > ");
            String root = (sep >= 0 ? trimmed.substring(0, sep) : trimmed).strip();
            if (CHARTER_CHAPTER_ROOT_RE.matcher(root).matches()) {
                return "仲恺农业工程学院章程";
            }
            if (!root.isEmpty()) {
                return root;
            }
        }
        if (sourceTitle != null && !sourceTitle.isBlank()) {
            return sourceTitle.strip();
        }
        return docFamilyId == null ? "" : docFamilyId.strip();
    }

    static String normalizeClauseNo(String rawClauseNo) {
        if (rawClauseNo == null || rawClauseNo.isBlank()) {
            return "";
        }
        String compact = compactWhitespace(rawClauseNo).replace('〇', '零');
        return AcademicLexicalTokenizer.normalizeClauseNo(compact);
    }

    static String normalizeDocTitle(String title) {
        if (title == null || title.isBlank()) {
            return "";
        }
        String cleaned = WHITESPACE_RE.matcher(title).replaceAll("");
        cleaned = PARENTHETICAL_RE.matcher(cleaned).replaceAll("");
        cleaned = cleaned.replace("“", "").replace("”", "").replace("\"", "");
        return cleaned;
    }

    static boolean looksLikeRegulationTitle(String title) {
        String stripped = title == null ? "" : title.strip();
        if (stripped.isEmpty() || SELF_BOOK_ALIASES.contains(stripped)) {
            return false;
        }
        boolean endsLikeForm = FORM_ENDINGS.stream().anyMatch(stripped::endsWith);
        boolean hasCoreKeyword = List.of("规定", "办法", "细则", "条例", "章程").stream().anyMatch(stripped::contains);
        if (endsLikeForm && !hasCoreKeyword) {
            return false;
        }
        return REGULATION_TITLE_KEYWORDS.stream().anyMatch(stripped::contains);
    }

    private static int leadingClauseHeaderEnd(String content, String ownClause) {
        if (ownClause == null || ownClause.isEmpty()) {
            return 0;
        }
        int offset = 0;
        while (offset < content.length() && Character.isWhitespace(content.charAt(offset))) {
            offset++;
        }
        if (content.startsWith(ownClause, offset)) {
            return offset + ownClause.length();
        }
        Matcher m = LEADING_CLAUSE_HEADER_RE.matcher(content);
        if (m.find() && normalizeClauseNo(m.group(0)).equals(ownClause)) {
            return m.end();
        }
        return 0;
    }

    private static int sentenceStart(String body, int beforeIndex) {
        int period = body.lastIndexOf('。', beforeIndex);
        int semi = body.lastIndexOf('；', beforeIndex);
        int newline = body.lastIndexOf('\n', beforeIndex);
        return Math.max(period, Math.max(semi, newline)) + 1;
    }

    private static boolean isRepealNotice(String body, int start, int end) {
        String before = body.substring(Math.max(0, start - 6), start);
        String after = body.substring(end, Math.min(body.length(), end + 35));
        return before.contains("原") && after.contains("废止");
    }

    private static String deriveSourceClauseLabel(RulePassage source) {
        String direct = normalizeClauseNo(source.clauseNo());
        if (CLAUSE_LABEL_PATTERN.matcher(direct).matches()) {
            return direct;
        }
        if (source.content() != null) {
            Matcher m = LEADING_CLAUSE_HEADER_RE.matcher(source.content());
            if (m.find()) {
                String extracted = normalizeClauseNo(m.group(0));
                if (CLAUSE_LABEL_PATTERN.matcher(extracted).matches()) {
                    return extracted;
                }
            }
        }
        return "正文片段";
    }

    private static void addDiagnostic(
            List<SkillToolLoop.Check> diagnostics,
            Set<String> seenKeys,
            SkillToolLoop.Status status,
            String sourceClause,
            String targetClause
    ) {
        if (diagnostics.size() >= MAX_DIAGNOSTICS || targetClause == null || targetClause.isEmpty()) {
            return;
        }
        String key = status.name() + "|" + sourceClause + "|" + targetClause;
        if (seenKeys.add(key)) {
            diagnostics.add(new SkillToolLoop.Check(SkillToolLoop.CROSS_REF_TOOL, status, sourceClause, targetClause));
        }
    }

    private static String formatTargetLabel(String raw) {
        String clean = compactWhitespace(raw);
        if (clean.length() > 18) {
            clean = clean.substring(0, 18);
        }
        return clean;
    }

    private static String formatExternalBookLabel(String rawTitle) {
        String cleaned = rawTitle == null ? "" : WHITESPACE_RE.matcher(rawTitle).replaceAll("").strip();
        cleaned = cleaned.replace("《", "").replace("》", "");
        String safe = StudentCheckProjection.sanitizeExternalBookLabel(cleaned);
        return "《" + safe + "》";
    }

    private static String compactWhitespace(String raw) {
        return raw == null ? "" : WHITESPACE_RE.matcher(raw).replaceAll("");
    }

    private static String trimCodePoints(String text, int maxCodePoints) {
        if (text == null || text.codePointCount(0, text.length()) <= maxCodePoints) {
            return text == null ? "" : text;
        }
        return text.substring(0, text.offsetByCodePoints(0, maxCodePoints));
    }

    private record RawCandidate(
            int start,
            int end,
            MatchKind kind,
            String refText,
            String bookTitle,
            String clauseNo
    ) {
    }
}
