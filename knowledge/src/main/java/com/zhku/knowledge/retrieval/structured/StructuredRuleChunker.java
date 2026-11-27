package com.zhku.knowledge.retrieval.structured;

import com.zhku.knowledge.ingestion.ExtractedPdfPage;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.ChunkRole;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.EffectiveStatus;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.StructuredRuleChunk;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 按"编 / 章 / 节 / 条"确定性解析规章正文并构造保护"但书/例外"的父子切片。
 *
 * <p>为什么不按固定字数机械滑动切分：
 * 教务规则的关键例外通常出现在条文末尾（如"但……除外"或"有下列情形之一……"），
 * 机械滑窗会把但书和主句拆散，导致向量召回缺失约束条件。本切分器以完整条款作父切片，
 * 仅在超长时拆分子切片检索单元，并强制把但书、除外条款与前置条文绑定在同一个子切片内。</p>
 */
public final class StructuredRuleChunker {

    public static final int DEFAULT_MAX_CHILD_CHARS = 450;

    private static final Pattern PART_HEADING =
            Pattern.compile("^第[0-9一二三四五六七八九十百零〇]+编(?:[\\s\\u3000：:]+.*)?$");
    private static final Pattern CHAPTER_HEADING =
            Pattern.compile("^第[0-9一二三四五六七八九十百零〇]+章(?:[\\s\\u3000：:]+.*)?$");
    private static final Pattern SECTION_HEADING =
            Pattern.compile("^第[0-9一二三四五六七八九十百零〇]+节(?:[\\s\\u3000：:]+.*)?$");
    /** 条款号后要求空白、冒号或行尾，防止正文中的"按照第二十四条规定……"跨行误切成新条款。 */
    private static final Pattern CLAUSE_HEADING =
            Pattern.compile("^(第(?:[0-9]{1,3}|[一二三四五六七八九十百零〇]{1,7})条)(?:[\\s\\u3000：:]+(.*)|$)");
    private static final Pattern NUMERIC_FOOTER = Pattern.compile("^[-—\\s]*\\d{1,4}[-—\\s]*$");
    private static final Pattern NUMBERED_TOP_HEADING = Pattern.compile("^[一二三四五六七八九十]+、.+");

    private static final Pattern PROVISO_OR_CONTINUATION = Pattern.compile(
            "^[\\s\"“]*(?:但|但是|其中|除外|前款|本款|本条|上述|特殊情况|特别规定|有下列情形|下列情形之一|符合下列).*");
    private static final Pattern ENUMERATION_ITEM = Pattern.compile(
            "^[\\s]*(?:（[一二三四五六七八九十百]+）|\\([一二三四五六七八九十百0-9]+\\)|[0-9]{1,2}[、\\.]|[a-zA-Z][\\)\\.]).*");

    private final int maxChildChars;

    public record Metadata(
            String docFamilyId,
            String docVersion,
            String title,
            String sourceType,
            String knowledgeScope,
            List<String> applicableCohorts,
            EffectiveStatus effectiveStatus,
            String sourceFileName,
            String sourceSha256,
            String chunkingVersion
    ) {
        public Metadata {
            Objects.requireNonNull(docFamilyId, "docFamilyId 不能为空");
            Objects.requireNonNull(docVersion, "docVersion 不能为空");
            Objects.requireNonNull(title, "title 不能为空");
            Objects.requireNonNull(sourceType, "sourceType 不能为空");
            Objects.requireNonNull(knowledgeScope, "knowledgeScope 不能为空");
            applicableCohorts = StructuredRuleDocument.normalizeCohorts(applicableCohorts);
            Objects.requireNonNull(effectiveStatus, "effectiveStatus 不能为空");
            Objects.requireNonNull(sourceFileName, "sourceFileName 不能为空");
            Objects.requireNonNull(sourceSha256, "sourceSha256 不能为空");
            Objects.requireNonNull(chunkingVersion, "chunkingVersion 不能为空");
        }
    }

    public StructuredRuleChunker() {
        this(DEFAULT_MAX_CHILD_CHARS);
    }

    public StructuredRuleChunker(int maxChildChars) {
        if (maxChildChars < 120) {
            throw new IllegalArgumentException("maxChildChars 不能小于 120: " + maxChildChars);
        }
        this.maxChildChars = maxChildChars;
    }

    public StructuredRuleDocument chunkText(String rawText, Metadata metadata) {
        Objects.requireNonNull(rawText, "正文不能为空");
        Objects.requireNonNull(metadata, "metadata 不能为空");
        return chunkLines(splitPlainLines(rawText), metadata);
    }

    public StructuredRuleDocument chunkPages(List<ExtractedPdfPage> pages, Metadata metadata) {
        Objects.requireNonNull(pages, "pages 不能为空");
        Objects.requireNonNull(metadata, "metadata 不能为空");
        List<PageLine> lines = new ArrayList<>();
        for (ExtractedPdfPage page : pages) {
            for (String line : page.text().split("\\R")) {
                String cleaned = cleanLine(line);
                if (!cleaned.isEmpty() && !NUMERIC_FOOTER.matcher(cleaned).matches()) {
                    lines.add(new PageLine(page.pdfPageNumber(), cleaned));
                }
            }
        }
        return chunkLines(lines, metadata);
    }

    private StructuredRuleDocument chunkLines(List<PageLine> lines, Metadata metadata) {
        List<ParsedClause> clauses = parseClauses(lines);
        if (clauses.isEmpty()) {
            throw new IllegalStateException("未能从输入正文中切分出任何结构化条款");
        }

        List<StructuredRuleChunk> chunks = new ArrayList<>();
        int parentSeq = 0;
        for (ParsedClause clause : clauses) {
            parentSeq++;
            String parentKey = String.format("clause-%04d", parentSeq);
            String parentContent = clause.content();
            String hierarchyPath = buildHierarchyPath(
                    clause.partTitle(), clause.chapterTitle(), clause.sectionTitle(), clause.clauseNo());
            String locator = buildLocator(clause.pageStart(), clause.pageEnd(), clause.clauseNo(), hierarchyPath);
            String sectionTitleForChunk = firstNonBlank(clause.sectionTitle(), clause.chapterTitle(), clause.partTitle());

            chunks.add(new StructuredRuleChunk(
                    parentKey,
                    null,
                    ChunkRole.PARENT,
                    chunks.size(),
                    clause.partTitle(),
                    clause.chapterTitle(),
                    sectionTitleForChunk,
                    clause.clauseNo(),
                    hierarchyPath,
                    clause.pageStart(),
                    clause.pageEnd(),
                    locator,
                    parentContent,
                    sha256(parentContent),
                    AcademicLexicalTokenizer.toIndexableTokens(hierarchyPath + "\n" + parentContent)
            ));

            if (parentContent.length() > maxChildChars) {
                List<String> children = splitIntoProtectedChildren(parentContent, hierarchyPath, clause.clauseNo());
                if (children.size() >= 2) {
                    for (int i = 0; i < children.size(); i++) {
                        String childText = children.get(i);
                        String childKey = String.format("%s-child-%02d", parentKey, i + 1);
                        chunks.add(new StructuredRuleChunk(
                                childKey,
                                parentKey,
                                ChunkRole.CHILD,
                                chunks.size(),
                                clause.partTitle(),
                                clause.chapterTitle(),
                                sectionTitleForChunk,
                                clause.clauseNo(),
                                hierarchyPath,
                                clause.pageStart(),
                                clause.pageEnd(),
                                locator,
                                childText,
                                sha256(childText),
                                AcademicLexicalTokenizer.toIndexableTokens(hierarchyPath + "\n" + childText)
                        ));
                    }
                }
            }
        }

        return new StructuredRuleDocument(
                StructuredRuleDocument.CURRENT_SCHEMA_VERSION,
                metadata.docFamilyId(),
                metadata.docVersion(),
                metadata.title(),
                metadata.sourceType(),
                metadata.knowledgeScope(),
                metadata.applicableCohorts(),
                metadata.effectiveStatus(),
                metadata.sourceFileName(),
                metadata.sourceSha256(),
                metadata.chunkingVersion(),
                chunks
        );
    }

    private List<ParsedClause> parseClauses(List<PageLine> lines) {
        boolean hasClauseHeading = lines.stream()
                .anyMatch(l -> CLAUSE_HEADING.matcher(l.text()).matches());

        List<ParsedClause> result = new ArrayList<>();
        String partTitle = null;
        String chapterTitle = null;
        String sectionTitle = null;

        ClauseBuilder active = null;
        for (PageLine line : lines) {
            String text = line.text();
            if (PART_HEADING.matcher(text).matches()) {
                flushClause(active, result);
                active = null;
                partTitle = text;
                chapterTitle = null;
                sectionTitle = null;
                continue;
            }
            if (CHAPTER_HEADING.matcher(text).matches()) {
                flushClause(active, result);
                active = null;
                chapterTitle = text;
                sectionTitle = null;
                continue;
            }
            if (SECTION_HEADING.matcher(text).matches()) {
                flushClause(active, result);
                active = null;
                sectionTitle = text;
                continue;
            }

            Matcher clauseMatcher = CLAUSE_HEADING.matcher(text);
            if (clauseMatcher.matches()) {
                flushClause(active, result);
                String canonicalClauseNo = AcademicLexicalTokenizer.normalizeClauseNo(clauseMatcher.group(1));
                active = new ClauseBuilder(partTitle, chapterTitle, sectionTitle, canonicalClauseNo, line.page(), text);
                continue;
            }

            if (!hasClauseHeading && NUMBERED_TOP_HEADING.matcher(text).matches()) {
                flushClause(active, result);
                sectionTitle = text;
                active = new ClauseBuilder(partTitle, chapterTitle, sectionTitle, null, line.page(), text);
                continue;
            }

            if (active != null) {
                active.append(line.page(), text);
            } else if (!hasClauseHeading) {
                active = new ClauseBuilder(partTitle, chapterTitle, sectionTitle, null, line.page(), text);
            }
        }
        flushClause(active, result);
        return result;
    }

    /**
     * 在保持"但书 / 除外 / 列举项"绝不被切离前置主句的前提下，将超长父条款拆为多个可检索子切片。
     */
    private List<String> splitIntoProtectedChildren(String parentContent, String hierarchyPath, String clauseNo) {
        String prefixLabel = (hierarchyPath != null && !hierarchyPath.isBlank())
                ? hierarchyPath
                : (clauseNo == null ? "" : clauseNo);
        String headerPrefix = prefixLabel.isEmpty() ? "" : "[" + prefixLabel + "] ";

        List<String> rawSentences = extractSentencesAndLines(parentContent);
        List<String> atomicUnits = mergeProvisosAndEnumerations(rawSentences);
        if (atomicUnits.size() < 2) {
            return List.of();
        }

        List<String> packed = new ArrayList<>();
        StringBuilder buffer = new StringBuilder();
        for (String unit : atomicUnits) {
            if (buffer.isEmpty()) {
                buffer.append(unit);
                continue;
            }
            int projectedLen = headerPrefix.length() + buffer.length() + 1 + unit.length();
            if (projectedLen > maxChildChars && !isProvisoOrEnumeration(unit)) {
                packed.add(ensurePrefix(headerPrefix, buffer.toString()));
                buffer.setLength(0);
                buffer.append(unit);
            } else {
                buffer.append('\n').append(unit);
            }
        }
        if (!buffer.isEmpty()) {
            packed.add(ensurePrefix(headerPrefix, buffer.toString()));
        }
        return packed;
    }

    private static List<String> extractSentencesAndLines(String text) {
        List<String> units = new ArrayList<>();
        for (String line : text.split("\\R")) {
            String trimmed = line.strip();
            if (trimmed.isEmpty()) {
                continue;
            }
            int start = 0;
            for (int i = 0; i < trimmed.length(); i++) {
                char c = trimmed.charAt(i);
                if (c == '。' || c == '！' || c == '？') {
                    String piece = trimmed.substring(start, i + 1).strip();
                    if (!piece.isEmpty()) {
                        units.add(piece);
                    }
                    start = i + 1;
                }
            }
            if (start < trimmed.length()) {
                String tail = trimmed.substring(start).strip();
                if (!tail.isEmpty()) {
                    units.add(tail);
                }
            }
        }
        return units;
    }

    private static List<String> mergeProvisosAndEnumerations(List<String> rawUnits) {
        List<String> merged = new ArrayList<>();
        for (String unit : rawUnits) {
            if (!merged.isEmpty()) {
                String prev = merged.getLast();
                boolean prevIntroducesList = prev.endsWith("：") || prev.endsWith(":");
                boolean provisoException = isProvisoOrEnumeration(unit)
                        || (unit.contains("除外") && unit.length() <= 140);
                // 条文首句单独一行且仅含条文标题时，也与首句正文绑定，避免产出一个只有 "第二十四条" 的空壳切片。
                boolean loneClauseHeader = CLAUSE_HEADING.matcher(prev).matches() && prev.length() <= 16;
                if (prevIntroducesList || provisoException || loneClauseHeader) {
                    merged.set(merged.size() - 1, prev + "\n" + unit);
                    continue;
                }
            }
            merged.add(unit);
        }
        return merged;
    }

    private static boolean isProvisoOrEnumeration(String unit) {
        return PROVISO_OR_CONTINUATION.matcher(unit).matches()
                || ENUMERATION_ITEM.matcher(unit).matches();
    }

    private static String ensurePrefix(String prefix, String body) {
        if (prefix.isEmpty() || body.startsWith(prefix)) {
            return body;
        }
        return prefix + body;
    }

    private static void flushClause(ClauseBuilder builder, List<ParsedClause> out) {
        if (builder != null && !builder.content().isBlank()) {
            out.add(builder.build());
        }
    }

    private static List<PageLine> splitPlainLines(String rawText) {
        List<PageLine> lines = new ArrayList<>();
        for (String line : rawText.split("\\R")) {
            String cleaned = cleanLine(line);
            if (!cleaned.isEmpty()) {
                lines.add(new PageLine(null, cleaned));
            }
        }
        return lines;
    }

    private static String cleanLine(String raw) {
        return AcademicLexicalTokenizer.normalizeText(raw).strip();
    }

    private static String buildHierarchyPath(String part, String chapter, String section, String clauseNo) {
        List<String> segments = new ArrayList<>();
        if (part != null && !part.isBlank()) {
            segments.add(part);
        }
        if (chapter != null && !chapter.isBlank()) {
            segments.add(chapter);
        }
        if (section != null && !section.isBlank()) {
            segments.add(section);
        }
        if (clauseNo != null && !clauseNo.isBlank()) {
            segments.add(clauseNo);
        }
        return String.join(" > ", segments);
    }

    private static String buildLocator(Integer pageStart, Integer pageEnd, String clauseNo, String hierarchyPath) {
        StringBuilder sb = new StringBuilder();
        if (pageStart != null) {
            if (pageEnd != null && !pageEnd.equals(pageStart)) {
                sb.append("PDF第").append(pageStart).append('-').append(pageEnd).append("页");
            } else {
                sb.append("PDF第").append(pageStart).append("页");
            }
        } else {
            sb.append("结构化规章原文");
        }
        if (clauseNo != null && !clauseNo.isBlank()) {
            sb.append("，").append(clauseNo);
        } else if (hierarchyPath != null && !hierarchyPath.isBlank()) {
            sb.append("，").append(hierarchyPath);
        }
        return sb.toString();
    }

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c;
            }
        }
        return null;
    }

    static String sha256(String content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(content.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("运行环境缺少 SHA-256 算法", e);
        }
    }

    private record PageLine(Integer page, String text) {
    }

    private static final class ClauseBuilder {
        private final String partTitle;
        private final String chapterTitle;
        private final String sectionTitle;
        private final String clauseNo;
        private final Integer pageStart;
        private Integer pageEnd;
        private final StringBuilder body = new StringBuilder();

        ClauseBuilder(String partTitle, String chapterTitle, String sectionTitle,
                      String clauseNo, Integer pageStart, String firstLine) {
            this.partTitle = partTitle;
            this.chapterTitle = chapterTitle;
            this.sectionTitle = sectionTitle;
            this.clauseNo = clauseNo;
            this.pageStart = pageStart;
            this.pageEnd = pageStart;
            this.body.append(firstLine);
        }

        void append(Integer page, String line) {
            if (page != null) {
                this.pageEnd = page;
            }
            if (!body.isEmpty()) {
                body.append('\n');
            }
            body.append(line);
        }

        String content() {
            return body.toString();
        }

        ParsedClause build() {
            return new ParsedClause(
                    partTitle, chapterTitle, sectionTitle, clauseNo, pageStart, pageEnd, body.toString());
        }
    }

    private record ParsedClause(
            String partTitle,
            String chapterTitle,
            String sectionTitle,
            String clauseNo,
            Integer pageStart,
            Integer pageEnd,
            String content
    ) {
    }
}
