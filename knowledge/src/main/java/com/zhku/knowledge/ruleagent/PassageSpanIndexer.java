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

    record Span(String passageLabel, int start, int end) {
        String text(String content) {
            return content.substring(start, end);
        }
    }

    private PassageSpanIndexer() {
    }

    static Map<String, Span> index(String label, String content) {
        Map<String, Span> spans = new LinkedHashMap<>();
        var boundaries = BOUNDARY.matcher(content);
        int start = 0;
        while (boundaries.find()) {
            int end = boundaries.end();
            // 条款标题、标点和短项留在相邻区间，避免生成后被最小引文长度拦截。
            if (DeterministicCitationVerifier.nonWhitespaceLength(content, start, end)
                    >= DeterministicCitationVerifier.MIN_QUOTE_CHARS) {
                spans.put(label + "-S" + (spans.size() + 1), new Span(label, start, end));
                start = end;
            }
        }
        if (start < content.length()) {
            int ordinal = spans.size() + 1;
            if (!spans.isEmpty() && DeterministicCitationVerifier.nonWhitespaceLength(content, start, content.length())
                    < DeterministicCitationVerifier.MIN_QUOTE_CHARS) {
                ordinal--;
                start = spans.get(label + "-S" + ordinal).start();
            }
            spans.put(label + "-S" + ordinal, new Span(label, start, content.length()));
        }
        return Collections.unmodifiableMap(spans);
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
