package com.zhku.knowledge.ruleagent;

import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.ruleagent.PassageSpanIndexer.Span;
import com.zhku.knowledge.ruleagent.SubquestionRetrievalPlanner.SubquestionSpec;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

final class EvidenceContextPacker {
    private static final Pattern APPLICABILITY = Pattern.compile("适用范围|适用对象|适用年级|本办法适用|本规定适用|基本条件");
    private static final Pattern PROVISO = Pattern.compile(
            "但|除外|除非|例外|不适用|不予|不得|禁止|免除|取消|收回|撤销|另行规定|特殊情况|有下列情形之一|下列情形|不受.*限制|不计入|按.*处理");

    private static final Pattern ENUMERATED_ITEM = Pattern.compile(
            "^\\s*(?:[（(][一二三四五六七八九十百0-9]{1,3}[）)]|[一二三四五六七八九十百0-9]{1,3}[、.．])");
    private static final Pattern TABLE_FOOTNOTE = Pattern.compile(
            "^\\s*(?:\\|\\s*)?(?:注|附注|说明|备注)[0-9一二三四五六七八九十]*[：:]");

    record PackedEvidence(Map<String, Span> spans, boolean packingApplied, int rawEvidenceChars,
                          int packedEvidenceChars, int droppedSpanCount, int preservedProvisoSpanCount,
                          int estimatedPromptTokensSaved, boolean provisoBudgetOverflow) {
    }

    private record ScoredSpan(String id, int length, int score, List<Integer> subquestionScores) {
    }

    private EvidenceContextPacker() {
    }

    static PackedEvidence pack(String question, List<SubquestionSpec> subquestions, Map<String, String> conditions,
                               Map<String, RulePassage> labeledPassages, Map<String, Span> allSpans,
                               int maxPackedEvidenceChars, boolean enabled) {
        return pack(question, subquestions, conditions, labeledPassages, allSpans,
                maxPackedEvidenceChars, enabled, Set.of());
    }

    static PackedEvidence pack(String question, List<SubquestionSpec> subquestions, Map<String, String> conditions,
                               Map<String, RulePassage> labeledPassages, Map<String, Span> allSpans,
                               int maxPackedEvidenceChars, boolean enabled, Set<String> protectedLabels) {
        List<Map.Entry<String, Span>> entries = new ArrayList<>(allSpans.entrySet());
        int rawChars = allSpans.values().stream().mapToInt(EvidenceContextPacker::length).sum();
        Set<String> mandatory = new HashSet<>();
        Set<String> provisos = new HashSet<>();
        Set<String> passagesWithTables = new HashSet<>();
        for (var entry : entries) {
            Span span = entry.getValue();
            if (protectedLabels != null && protectedLabels.contains(span.passageLabel())) {
                mandatory.add(entry.getKey());
            }
            if (PassageSpanIndexer.isMarkdownTableHeaderSpan(span.text(labeledPassages.get(span.passageLabel()).content()))) {
                passagesWithTables.add(span.passageLabel());
            }
        }
        for (int i = 0; i < entries.size(); i++) {
            var entry = entries.get(i);
            Span span = entry.getValue();
            String text = span.text(labeledPassages.get(span.passageLabel()).content()).stripTrailing();
            // 表头与表格脚注（即使不含"但/除外"等词）共同解释数值口径，含表片段一律保留。
            if (span.start() == 0 || APPLICABILITY.matcher(text).find()
                    || PassageSpanIndexer.isMarkdownTableHeaderSpan(text)) {
                mandatory.add(entry.getKey());
            } else if (passagesWithTables.contains(span.passageLabel()) && TABLE_FOOTNOTE.matcher(text).find()) {
                mandatory.add(entry.getKey());
                // 多句脚注在同行内继续拆分时，整行其余句段共享同一口径说明，须一并保留。
                String prevRaw = span.text(labeledPassages.get(span.passageLabel()).content());
                for (int j = i + 1; j < entries.size(); j++) {
                    var next = entries.get(j);
                    Span nextSpan = next.getValue();
                    if (!span.passageLabel().equals(nextSpan.passageLabel())) {
                        break;
                    }
                    String nextRaw = nextSpan.text(labeledPassages.get(nextSpan.passageLabel()).content());
                    if (prevRaw.endsWith("\n") || prevRaw.endsWith("\r")
                            || nextRaw.startsWith("\n") || nextRaw.startsWith("\r")
                            || PassageSpanIndexer.isMarkdownTableHeaderSpan(nextRaw)) {
                        break;
                    }
                    mandatory.add(next.getKey());
                    prevRaw = nextRaw;
                }
            }
            if (PROVISO.matcher(text).find()) {
                provisos.add(entry.getKey());
            }
            // 冒号后的条目与引导语共同表达限制，漏掉条目会改变适用结论。
            if (provisos.contains(entry.getKey()) && (text.endsWith("：") || text.endsWith(":"))) {
                boolean previousItemEndedWithSemicolon = false;
                for (int j = i + 1; j < entries.size(); j++) {
                    var next = entries.get(j);
                    Span nextSpan = next.getValue();
                    if (!span.passageLabel().equals(nextSpan.passageLabel())) {
                        break;
                    }
                    String nextText = nextSpan.text(labeledPassages.get(span.passageLabel()).content()).stripTrailing();
                    // 多句编号条目中间可能含无编号补述句，向前看一句编号起始即可避免提前截断后续例外项。
                    boolean nextFollowedByEnumerated = j + 1 < entries.size()
                            && span.passageLabel().equals(entries.get(j + 1).getValue().passageLabel())
                            && ENUMERATED_ITEM.matcher(entries.get(j + 1).getValue()
                                    .text(labeledPassages.get(span.passageLabel()).content()).stripTrailing()).find();
                    if (j > i + 1 && !previousItemEndedWithSemicolon
                            && !ENUMERATED_ITEM.matcher(nextText).find() && !nextFollowedByEnumerated) {
                        break;
                    }
                    provisos.add(next.getKey());
                    previousItemEndedWithSemicolon = nextText.endsWith("；") || nextText.endsWith(";");
                }
            }
        }
        if (!enabled || rawChars <= maxPackedEvidenceChars) {
            return new PackedEvidence(allSpans, false, rawChars, rawChars, 0, provisos.size(), 0, false);
        }
        mandatory.addAll(provisos);
        // 预算冲突时保留适用条件和例外；区间与标签沿用索引结果，保证原文坐标可核验。
        int used = mandatory.stream().mapToInt(id -> length(allSpans.get(id))).sum();
        boolean overflow = used > maxPackedEvidenceChars;
        if (!overflow) {
            used = selectOptional(question, subquestions, conditions, labeledPassages, allSpans,
                    mandatory, used, maxPackedEvidenceChars);
        }
        Map<String, Span> selected = new LinkedHashMap<>();
        allSpans.forEach((id, span) -> {
            if (mandatory.contains(id)) {
                selected.put(id, span);
            }
        });
        return new PackedEvidence(Collections.unmodifiableMap(selected), true, rawChars, used,
                allSpans.size() - selected.size(), provisos.size(),
                Math.max(0, (int) Math.round((rawChars - used) / 1.5)), overflow);
    }

    private static int selectOptional(String question, List<SubquestionSpec> subquestions,
                                      Map<String, String> conditions, Map<String, RulePassage> passages,
                                      Map<String, Span> spans, Set<String> selected, int used, int budget) {
        List<String> queryTerms = SubquestionRetrievalPlanner.decompose(
                question + " " + HybridSlotGapAnalyzer.toChineseConditionDescription(conditions), List.of())
                .stream().flatMap(spec -> spec.allTerms().stream()).distinct().toList();
        List<List<String>> academicTerms = subquestions.stream().map(spec ->
                SubquestionRetrievalPlanner.distinctiveTerms(spec, subquestions, true)).toList();
        List<List<String>> distinctiveTerms = subquestions.stream().map(spec ->
                SubquestionRetrievalPlanner.distinctiveTerms(spec, subquestions, false)).toList();
        Map<String, Integer> rankBonus = new HashMap<>();
        int rank = passages.size();
        for (String label : passages.keySet()) {
            rankBonus.put(label, rank--);
        }
        List<ScoredSpan> scored = new ArrayList<>();
        for (var entry : spans.entrySet()) {
            Span span = entry.getValue();
            String text = SubquestionRetrievalPlanner.normalize(span.text(passages.get(span.passageLabel()).content()));
            List<Integer> scores = new ArrayList<>();
            for (int i = 0; i < subquestions.size(); i++) {
                scores.add(4 * SubquestionRetrievalPlanner.hits(text, academicTerms.get(i))
                        + SubquestionRetrievalPlanner.hits(text, distinctiveTerms.get(i)));
            }
            int relevance = SubquestionRetrievalPlanner.hits(text, queryTerms)
                    + scores.stream().mapToInt(Integer::intValue).sum();
            int score = relevance == 0 ? 0 : relevance * (passages.size() + 1) + rankBonus.get(span.passageLabel());
            scored.add(new ScoredSpan(entry.getKey(), length(span), score, scores));
        }
        scored.sort(Comparator.comparingInt(ScoredSpan::score).reversed());
        for (int i = 0; i < subquestions.size(); i++) {
            int index = i;
            int remaining = budget - used;
            ScoredSpan best = scored.stream().filter(s -> s.subquestionScores().get(index) > 0)
                    .filter(s -> selected.contains(s.id()) || s.length() <= remaining)
                    .max(Comparator.comparingInt(s -> s.subquestionScores().get(index))).orElse(null);
            if (best != null && selected.add(best.id())) {
                used += best.length();
            }
        }
        for (ScoredSpan span : scored) {
            if (span.length() <= budget - used && selected.add(span.id())) {
                used += span.length();
            }
        }
        return used;
    }

    private static int length(Span span) {
        return span.end() - span.start();
    }
}
