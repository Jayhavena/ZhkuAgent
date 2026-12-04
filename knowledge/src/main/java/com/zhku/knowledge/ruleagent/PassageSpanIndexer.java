package com.zhku.knowledge.ruleagent;

import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** 为当轮候选生成可逆的原文区间，仅用于生成上下文。 */
final class PassageSpanIndexer {
    private static final Pattern BOUNDARY = Pattern.compile(
            "[。！？；!?;]+[”’」』）》】]*|(?<!\\S)(?=[（(][一二三四五六七八九十百0-9]{1,4}[）)]|[一二三四五六七八九十百0-9]{1,4}、)");

    private static final String TABLE_ROW = "\\h*\\|[^\\r\\n]*\\|\\h*";
    private static final String TABLE_SEPARATOR = "\\h*\\|(?:\\h*:?-+:?\\h*\\|)+\\h*";
    private static final Pattern TABLE_HEADER = Pattern.compile(
            "(?m)^" + TABLE_ROW + "\\R" + TABLE_SEPARATOR + "$");
    private static final Pattern TABLE_DATA_LINE = Pattern.compile(TABLE_ROW);
    private static final Pattern LINE = Pattern.compile("([^\\r\\n]*)(?:\\r\\n|\\r|\\n|\\z)");
    private static final Pattern PROSE_END = Pattern.compile("[。！？；.!?;][”’」』）》】]*$");

    record Span(String passageLabel, int start, int end) {
        String text(String content) {
            return content.substring(start, end);
        }
    }

    private PassageSpanIndexer() {
    }

    static Map<String, Span> index(String label, String content) {
        List<Span> intervals = new ArrayList<>();
        if (isMarkdownTableHeaderSpan(content)) {
            appendWithTables(intervals, label, content);
        } else {
            appendProse(intervals, label, content, 0, content.length());
        }
        Map<String, Span> spans = new LinkedHashMap<>();
        for (Span span : intervals) {
            spans.put(label + "-S" + (spans.size() + 1), span);
        }
        return Collections.unmodifiableMap(spans);
    }

    static boolean isMarkdownTableHeaderSpan(String spanText) {
        return TABLE_HEADER.matcher(spanText).find();
    }

    private static void appendWithTables(List<Span> spans, String label, String content) {
        var table = TABLE_HEADER.matcher(content);
        int cursor = 0;
        while (table.find(cursor)) {
            int start = captionStart(content, cursor, table.start());
            appendProse(spans, label, content, cursor, start);
            var line = LINE.matcher(content).region(table.end(), content.length());
            // 分隔行末尾的换行归入表头，后续每个区间都直接指向原始 UTF-16 文本。
            line.lookingAt();
            int headerEnd = line.end();
            List<Integer> rowEnds = new ArrayList<>();
            var nextHeader = TABLE_HEADER.matcher(content);
            int nextHeaderStart = nextHeader.find(headerEnd) ? nextHeader.start() : content.length();
            while (line.find() && line.start() < nextHeaderStart
                    && TABLE_DATA_LINE.matcher(line.group(1)).matches()) {
                rowEnds.add(line.end());
            }
            if (!rowEnds.isEmpty() && isShort(content, start, headerEnd)) {
                headerEnd = rowEnds.removeFirst();
            }
            cursor = headerEnd;
            int spanStart = start;
            if (rowEnds.isEmpty()) {
                while (isShort(content, spanStart, headerEnd) && !spans.isEmpty()) {
                    // 无数据行的退化短表若低于最小引文阈值，连续并入相邻前缀区间（含空行）以免生成后被核验器拒引。
                    spanStart = spans.removeLast().start();
                }
            }
            spans.add(new Span(label, spanStart, headerEnd));
            int rowStart = headerEnd;
            for (int rowEnd : rowEnds) {
                cursor = rowEnd;
                if (!isShort(content, rowStart, rowEnd)) {
                    spans.add(new Span(label, rowStart, rowEnd));
                    rowStart = rowEnd;
                }
            }
            if (rowStart < cursor) {
                // 末尾不足最小引文长度时并入相邻表格区间，且不拆开任一行。
                Span previous = spans.removeLast();
                spans.add(new Span(label, previous.start(), cursor));
            }
        }
        appendProse(spans, label, content, cursor, content.length());
        while (spans.size() >= 2 && isShort(content, spans.getFirst().start(), spans.getFirst().end())) {
            Span first = spans.removeFirst();
            Span second = spans.removeFirst();
            spans.addFirst(new Span(label, first.start(), second.end()));
        }
    }

    private static int captionStart(String content, int lowerBound, int headerStart) {
        int end = headerStart;
        if (end > lowerBound && content.charAt(end - 1) == '\n') {
            end--;
        }
        if (end > lowerBound && content.charAt(end - 1) == '\r') {
            end--;
        }
        int start = end;
        while (start > lowerBound && content.charAt(start - 1) != '\n' && content.charAt(start - 1) != '\r') {
            start--;
        }
        String previousLine = content.substring(start, end).strip();
        return previousLine.isEmpty() || TABLE_DATA_LINE.matcher(previousLine).matches()
                || PROSE_END.matcher(previousLine).find() ? headerStart : start;
    }

    private static void appendProse(List<Span> spans, String label, String content, int from, int to) {
        var boundaries = BOUNDARY.matcher(content).region(from, to);
        int firstProseSpan = spans.size();
        int start = from;
        while (boundaries.find()) {
            int end = boundaries.end();
            // 条款标题、标点和短项留在相邻区间，避免生成后被最小引文长度拦截。
            if (!isShort(content, start, end)) {
                spans.add(new Span(label, start, end));
                start = end;
            }
        }
        if (start < to) {
            if (spans.size() > firstProseSpan && isShort(content, start, to)) {
                start = spans.removeLast().start();
            }
            spans.add(new Span(label, start, to));
        }
    }

    private static boolean isShort(String content, int start, int end) {
        return DeterministicCitationVerifier.nonWhitespaceLength(content, start, end)
                < DeterministicCitationVerifier.MIN_QUOTE_CHARS;
    }

    static Map<String, Span> index(Map<String, RulePassage> passages) {
        Map<String, Span> spans = new LinkedHashMap<>();
        passages.forEach((label, passage) -> spans.putAll(index(label, passage.content())));
        return Collections.unmodifiableMap(spans);
    }

    static List<Span> mergeAdjacent(List<Span> selected) {
        Map<String, List<Span>> byPassage = new LinkedHashMap<>();
        for (Span span : selected) {
            byPassage.computeIfAbsent(span.passageLabel(), ignored -> new ArrayList<>()).add(span);
        }
        List<Span> merged = new ArrayList<>();
        for (List<Span> spans : byPassage.values()) {
            Span current = null;
            for (Span next : spans.stream().distinct().sorted(Comparator.comparingInt(Span::start)).toList()) {
                // 只合并原文相邻的区间。保留间隔与候选边界，避免把拼接文本当成原文。
                if (current != null && current.end() == next.start()
                        && next.end() - current.start() <= DeterministicCitationVerifier.MAX_QUOTE_CHARS) {
                    current = new Span(current.passageLabel(), current.start(), next.end());
                } else {
                    if (current != null) {
                        merged.add(current);
                    }
                    current = next;
                }
            }
            merged.add(current);
        }
        return merged;
    }
}
