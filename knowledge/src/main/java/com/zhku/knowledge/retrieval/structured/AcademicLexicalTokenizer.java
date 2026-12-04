package com.zhku.knowledge.retrieval.structured;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 面向教务规章的确定性中文词法分词与条款号归一化工具。
 *
 * <p>为什么在 Java 侧生成并入库规范化词法 token，而不依赖 PG 第三方中文分词扩展：
 * 原生 {@code pgvector/pgvector:0.8.6-pg16-bookworm} 镜像仅自带标准词典与 {@code pg_trgm}；
 * 由应用侧统一完成"第24条 ⇄ 第二十四条"双向归一化、核心教务专有名词切分以及 CJK 二元切分，
 * 写入 {@code lexical_tokens} 并由 PostgreSQL {@code GENERATED ALWAYS AS (to_tsvector('simple', ...))}
 * 建立原生 GIN 索引，即可实现零扩展依赖的高区分度混合词法召回。</p>
 */
public final class AcademicLexicalTokenizer {

    private static final Pattern CLAUSE_PATTERN =
            Pattern.compile("第([0-9]{1,3}|[一二三四五六七八九十百零〇]{1,7})条");

    private static final Pattern DECIMAL_OR_VERSION = Pattern.compile("[0-9]+(?:\\.[0-9]+)+");
    private static final Pattern PROTECTED_TOKEN = Pattern.compile(
            "第[0-9]+(?:[.-][0-9]+)+条"
                    + "|(?<![A-Za-z0-9])(?<![0-9]\\.)[Vv][0-9]+(?:\\.[0-9]+)+(?![A-Za-z0-9]|\\.[0-9])"
                    + "|(?<![A-Za-z0-9])(?<![0-9]\\.)" + DECIMAL_OR_VERSION.pattern() + "(?![A-Za-z0-9]|\\.[0-9])"
                    + "|(?<![A-Za-z0-9])(?<![A-Za-z0-9][._/-])(?=[0-9_/-]*[A-Za-z])[A-Za-z0-9]+(?:[-_/][A-Za-z0-9]+)+(?![A-Za-z0-9_-]|/[A-Za-z0-9]|\\.[0-9])");
    private static final Pattern SPLIT_PATTERN = Pattern.compile("[^\\p{IsHan}A-Za-z0-9]+");

    private static final String[] ZH_DIGITS = {"零", "一", "二", "三", "四", "五", "六", "七", "八", "九"};

    /** 高区分度教务术语词表：既整体保留精确词面以区分重修/补考/缓考/旷考，也配合二元切分保障召回。 */
    private static final List<String> ACADEMIC_TERMS = List.of(
            "平均学分绩点",
            "授予学士学位",
            "取消考试资格",
            "公共选修课",
            "专业选修课",
            "网络公选课",
            "校内公选课",
            "留校察看",
            "学籍预警",
            "保留学籍",
            "毕业论文",
            "毕业设计",
            "毕业资格",
            "课程考核",
            "平时成绩",
            "期末考试",
            "成绩评定",
            "违纪处分",
            "严重警告",
            "严重作弊",
            "考试违纪",
            "考试作弊",
            "开除学籍",
            "学业警示",
            "奖学金",
            "助学金",
            "最高学分",
            "最低学分",
            "学分上限",
            "学分绩点",
            "修业年限",
            "选修课",
            "必修课",
            "通识课",
            "公选课",
            "专选课",
            "转专业",
            "双学位",
            "主修",
            "辅修",
            "重修",
            "补考",
            "缓考",
            "旷考",
            "缺考",
            "评优",
            "免修",
            "免听",
            "免考",
            "退课",
            "退选",
            "改选",
            "补选",
            "选课",
            "退学",
            "休学",
            "复学",
            "降级",
            "试读",
            "记过",
            "警告",
            "结业",
            "肄业",
            "学位",
            "学制",
            "学籍",
            "学分",
            "绩点",
            "成绩",
            "除外"
    );

    /** 仅用于查询侧同义扩展，覆盖学生简称与手册正文的等价表述（如 公选课/公共选修课、缺考/旷考、留校察看/留校查看）。 */
    private static final Map<String, List<String>> QUERY_SYNONYMS = Map.ofEntries(
            Map.entry("公选课", List.of("公共选修课")),
            Map.entry("公共选修课", List.of("公选课")),
            Map.entry("专选课", List.of("专业选修课")),
            Map.entry("专业选修课", List.of("专选课")),
            Map.entry("缺考", List.of("旷考")),
            Map.entry("旷考", List.of("缺考")),
            Map.entry("学业警示", List.of("学籍预警")),
            Map.entry("学籍预警", List.of("学业警示")),
            Map.entry("留校察看", List.of("留校查看")),
            Map.entry("留校查看", List.of("留校察看")),
            Map.entry("gpa", List.of("平均学分绩点", "学分绩点", "绩点")),
            Map.entry("平均学分绩点", List.of("gpa", "学分绩点")),
            Map.entry("学分绩点", List.of("gpa", "平均学分绩点"))
    );

    private static final Set<String> QUERY_FILLER_BIGRAMS = Set.of(
            "请问", "什么", "怎么", "如何", "能否", "是否", "可以", "应该",
            "哪些", "多少", "一下", "有关", "关于", "还是", "或者"
    );

    private AcademicLexicalTokenizer() {
    }

    /** 将全角数字、字母和全角空格规整为半角格式，便于稳定抽取条款号与分词。 */
    public static String normalizeText(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch == '\u3000' || ch == '\u00A0') {
                out.append(' ');
            } else if ((ch >= '\uFF10' && ch <= '\uFF19')
                    || (ch >= '\uFF21' && ch <= '\uFF3A')
                    || (ch >= '\uFF41' && ch <= '\uFF5A')) {
                // 只把全角数字/字母转为半角，保留中文全角标点（，：；（））确保引用正文原貌不失真。
                out.append((char) (ch - 0xFEE0));
            } else {
                out.append(ch);
            }
        }
        return out.toString();
    }

    /** 提取文本中首个条款号并归一化为标准中文条款号（如 {@code 第24条} -> {@code 第二十四条}）。 */
    public static Optional<String> extractClauseNo(String text) {
        if (text == null || text.isBlank()) {
            return Optional.empty();
        }
        String normalized = normalizeText(text);
        Matcher matcher = CLAUSE_PATTERN.matcher(normalized);
        while (matcher.find()) {
            int number = parseClauseNumber(matcher.group(1));
            if (number >= 1 && number <= 999) {
                return Optional.of("第" + toChineseNumber(number) + "条");
            }
        }
        return Optional.empty();
    }

    /** 将单个条款号归一化为规范中文格式；无法解析时返回去空白后的原文。 */
    public static String normalizeClauseNo(String rawClauseNo) {
        Objects.requireNonNull(rawClauseNo, "条款号不能为空");
        return extractClauseNo(rawClauseNo).orElse(normalizeText(rawClauseNo).strip());
    }

    /** 为片段生成写入 {@code knowledge_chunk.lexical_tokens} 的规范化词条串。 */
    public static String toIndexableTokens(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String normalized = normalizeText(text);
        Set<String> tokens = new LinkedHashSet<>();
        addClauseVariants(normalized, tokens);
        protectedTokens(normalized).stream().map(AcademicLexicalTokenizer::sanitizeTsLexeme).forEach(tokens::add);
        addAcademicTerms(normalized, tokens);
        addSegments(normalized, tokens, false);
        return String.join(" ", tokens);
    }

    /** 提取查询词法词条列表（含条款号双向变体、教务术语与降噪 CJK 二元词）。 */
    public static List<String> extractQueryTerms(String query) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        String normalized = normalizeText(query);
        Set<String> nonFillers = new LinkedHashSet<>();
        addClauseVariants(normalized, nonFillers);
        nonFillers.addAll(protectedTokens(normalized));
        addAcademicTerms(normalized, nonFillers);

        Set<String> segmentTokens = new LinkedHashSet<>();
        addSegments(normalized, segmentTokens, true);

        Set<String> all = new LinkedHashSet<>(nonFillers);
        for (String token : segmentTokens) {
            if (!QUERY_FILLER_BIGRAMS.contains(token)) {
                all.add(token);
            }
        }
        if (all.isEmpty()) {
            all.addAll(segmentTokens);
        }
        return List.copyOf(all).stream().limit(48).toList();
    }

    /** 构造供 PG16 {@code to_tsquery('simple', ?)} 消费的 OR 查询表达式。 */
    public static Optional<String> toTsQueryOrExpression(String query) {
        List<String> terms = extractQueryTerms(query);
        if (terms.isEmpty()) {
            return Optional.empty();
        }
        List<String> safe = new ArrayList<>();
        for (String term : terms) {
            String clause = toTsQueryClause(term);
            if (!clause.isEmpty() && !safe.contains(clause)) {
                safe.add(clause);
            }
        }
        return safe.isEmpty() ? Optional.empty() : Optional.of(String.join(" | ", safe));
    }

    /**
     * 构造高精度焦点词的 OR 表达式（条款号 + 教务术语 + 年级/数值关键词）。
     *
     * <p>为什么将焦点词与泛化二元词拆开评分：仅用全二元 OR 会让大量包含"选修"二字的泛条款
     * 在频率累计下压过精确命中"重修/补考/第二十四条"的条款。</p>
     */
    public static Optional<String> toFocusTsQueryOrExpression(String query) {
        List<String> focusGroups = extractFocusGroups(query);
        if (focusGroups.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(String.join(" | ", focusGroups));
    }

    /** 构造核心语义词组的全连接 AND 表达式，用于同时命中多核心概念时额外加权。 */
    public static Optional<String> toFocusTsQueryAndExpression(String query) {
        List<String> focusGroups = extractFocusGroups(query);
        if (focusGroups.size() < 2 || focusGroups.size() > 5) {
            return Optional.empty();
        }
        return Optional.of(String.join(" & ", focusGroups));
    }

    private static List<String> extractFocusGroups(String query) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        String normalized = normalizeText(query);
        List<String> groups = new ArrayList<>();

        Matcher clauseMatcher = CLAUSE_PATTERN.matcher(normalized);
        while (clauseMatcher.find()) {
            int n = parseClauseNumber(clauseMatcher.group(1));
            if (n >= 1 && n <= 999) {
                String zh = sanitizeTsLexeme("第" + toChineseNumber(n) + "条");
                String ar = sanitizeTsLexeme("第" + n + "条");
                groups.add("(" + zh + " | " + ar + ")");
            }
        }

        protectedTokens(normalized).stream()
                .map(AcademicLexicalTokenizer::toTsQueryClause)
                .filter(clause -> !clause.isEmpty())
                .forEach(groups::add);

        String lower = normalized.toLowerCase(Locale.ROOT);
        List<String> matchedTerms = new ArrayList<>();
        for (String term : ACADEMIC_TERMS) {
            // 仅保留未被更长已命中术语完整包含的术语，避免 "公共选修课" 与 "选修课" 重复计算核心词组。
            if (lower.contains(term.toLowerCase(Locale.ROOT)) && !isCoveredByLongerTerm(term, matchedTerms)) {
                matchedTerms.add(term);
                String safeTerm = sanitizeTsLexeme(term);
                List<String> synonyms = QUERY_SYNONYMS.getOrDefault(term.toLowerCase(Locale.ROOT), List.of());
                if (synonyms.isEmpty()) {
                    groups.add(safeTerm);
                } else {
                    List<String> opts = new ArrayList<>();
                    opts.add(safeTerm);
                    for (String syn : synonyms) {
                        String s = sanitizeTsLexeme(syn);
                        if (!s.isEmpty() && !opts.contains(s)) {
                            opts.add(s);
                        }
                    }
                    groups.add("(" + String.join(" | ", opts) + ")");
                }
            }
        }

        if (lower.contains("gpa") && matchedTerms.stream().noneMatch(t -> t.contains("绩点"))) {
            groups.add("(gpa | 平均学分绩点 | 学分绩点)");
        }
        return groups;
    }

    private static boolean isCoveredByLongerTerm(String candidate, List<String> alreadyMatched) {
        for (String existing : alreadyMatched) {
            if (existing.length() > candidate.length() && existing.contains(candidate)) {
                return true;
            }
        }
        return false;
    }

    private static void addClauseVariants(String normalized, Set<String> out) {
        Matcher matcher = CLAUSE_PATTERN.matcher(normalized);
        while (matcher.find()) {
            int n = parseClauseNumber(matcher.group(1));
            if (n >= 1 && n <= 999) {
                out.add("第" + toChineseNumber(n) + "条");
                out.add("第" + n + "条");
            }
        }
    }

    private static void addAcademicTerms(String normalized, Set<String> out) {
        String lower = normalized.toLowerCase(Locale.ROOT);
        for (String term : ACADEMIC_TERMS) {
            if (lower.contains(term.toLowerCase(Locale.ROOT))) {
                out.add(term);
                List<String> synonyms = QUERY_SYNONYMS.get(term.toLowerCase(Locale.ROOT));
                if (synonyms != null) {
                    out.addAll(synonyms);
                }
            }
        }
        if (lower.contains("gpa")) {
            out.add("gpa");
            out.addAll(QUERY_SYNONYMS.get("gpa"));
        }
    }

    private static Set<String> protectedTokens(String normalized) {
        Set<String> tokens = new LinkedHashSet<>();
        Matcher matcher = PROTECTED_TOKEN.matcher(normalized);
        while (matcher.find()) {
            tokens.add(matcher.group().toLowerCase(Locale.ROOT));
        }
        return tokens;
    }

    private static void addSegments(String normalized, Set<String> out, boolean filterStopBigrams) {
        // 跳过已完整收录的词形，避免 OR 召回把课程代码或小数的任意一段当成精确命中。
        normalized = PROTECTED_TOKEN.matcher(normalized).replaceAll(" ");
        for (String segment : SPLIT_PATTERN.split(normalized)) {
            if (segment.isEmpty()) {
                continue;
            }
            int[] codePoints = segment.codePoints().toArray();
            int start = 0;
            while (start < codePoints.length) {
                boolean isHan = Character.UnicodeScript.of(codePoints[start]) == Character.UnicodeScript.HAN;
                int end = start + 1;
                while (end < codePoints.length
                        && (Character.UnicodeScript.of(codePoints[end]) == Character.UnicodeScript.HAN) == isHan) {
                    end++;
                }
                if (isHan) {
                    for (int i = start; i + 1 < end; i++) {
                        String bigram = new String(codePoints, i, 2);
                        if (!filterStopBigrams || !QUERY_FILLER_BIGRAMS.contains(bigram)) {
                            out.add(bigram);
                        }
                    }
                } else {
                    String alphaNum = new String(codePoints, start, end - start).toLowerCase(Locale.ROOT);
                    if (alphaNum.length() >= 2) {
                        out.add(alphaNum);
                    }
                }
                start = end;
            }
        }
    }

    private static String toTsQueryClause(String token) {
        String lexeme = sanitizeTsLexeme(token);
        if (lexeme.isEmpty()) {
            return "";
        }
        if (!DECIMAL_OR_VERSION.matcher(token).matches()
                && PROTECTED_TOKEN.matcher(token).matches()) {
            // 兼容 Step 2 前已入库的旧 lexical_tokens：旧分词把 CS-101/ERR_404/GB/T-1234 拆为 >=2 字符的 ASCII 段。
            // 新数据不再写入拆分段，因此新数据 CS-102 仍严格不命中，同时旧数据 CS-101 不静默丢召回。
            List<String> legacyParts = extractLegacyAsciiCodeParts(token);
            if (legacyParts.size() >= 2) {
                return "(" + lexeme + " | (" + String.join(" & ", legacyParts) + "))";
            }
        }
        return lexeme;
    }

    private static List<String> extractLegacyAsciiCodeParts(String token) {
        List<String> parts = new ArrayList<>();
        for (String part : SPLIT_PATTERN.split(token.toLowerCase(Locale.ROOT))) {
            if (part.length() >= 2
                    && part.chars().allMatch(c -> (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9'))) {
                if (!parts.contains(part)) {
                    parts.add(part);
                }
            }
        }
        return parts;
    }

    private static String sanitizeTsLexeme(String token) {
        if (DECIMAL_OR_VERSION.matcher(token).matches()) {
            return token;
        }
        if (PROTECTED_TOKEN.matcher(token).matches()) {
            // PG simple 会拆开代码的连接符，斜杠还会干扰 tsquery 解析；索引和查询须使用同一个完整词形。
            return "zhkucode" + HexFormat.of().formatHex(token.toLowerCase(Locale.ROOT)
                    .getBytes(StandardCharsets.UTF_8));
        }
        StringBuilder cleaned = new StringBuilder(token.length());
        token.codePoints().forEach(cp -> {
            if (Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN
                    || (cp >= 'a' && cp <= 'z')
                    || (cp >= 'A' && cp <= 'Z')
                    || (cp >= '0' && cp <= '9')) {
                cleaned.appendCodePoint(Character.toLowerCase(cp));
            }
        });
        return cleaned.toString();
    }

    static int parseClauseNumber(String token) {
        if (token == null || token.isEmpty()) {
            return -1;
        }
        boolean allDigits = true;
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (c < '0' || c > '9') {
                allDigits = false;
                break;
            }
        }
        if (allDigits) {
            try {
                return Integer.parseInt(token);
            } catch (NumberFormatException ignored) {
                return -1;
            }
        }
        int total = 0;
        int current = 0;
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            int digit = zhDigit(c);
            if (digit >= 0) {
                current = digit;
            } else if (c == '十') {
                total += (current == 0 ? 1 : current) * 10;
                current = 0;
            } else if (c == '百') {
                if (current == 0) {
                    return -1;
                }
                total += current * 100;
                current = 0;
            } else {
                return -1;
            }
        }
        total += current;
        return total > 0 ? total : -1;
    }

    static String toChineseNumber(int number) {
        if (number <= 0 || number > 999) {
            throw new IllegalArgumentException("仅支持 1-999 条款号转换: " + number);
        }
        int hundreds = number / 100;
        int remainder = number % 100;
        int tens = remainder / 10;
        int ones = remainder % 10;

        StringBuilder sb = new StringBuilder();
        if (hundreds > 0) {
            sb.append(ZH_DIGITS[hundreds]).append('百');
            if (remainder > 0 && remainder < 10) {
                sb.append('零');
            }
        }
        if (tens > 0) {
            if (hundreds == 0 && tens == 1) {
                sb.append('十');
            } else {
                sb.append(ZH_DIGITS[tens]).append('十');
            }
        }
        if (ones > 0) {
            sb.append(ZH_DIGITS[ones]);
        }
        return sb.toString();
    }

    private static int zhDigit(char c) {
        return switch (c) {
            case '零', '〇' -> 0;
            case '一' -> 1;
            case '二' -> 2;
            case '三' -> 3;
            case '四' -> 4;
            case '五' -> 5;
            case '六' -> 6;
            case '七' -> 7;
            case '八' -> 8;
            case '九' -> 9;
            default -> -1;
        };
    }
}
