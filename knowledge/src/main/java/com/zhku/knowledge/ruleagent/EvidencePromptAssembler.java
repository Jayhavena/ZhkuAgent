package com.zhku.knowledge.ruleagent;

import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.ruleagent.PassageSpanIndexer.Span;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

final class EvidencePromptAssembler {
    private static final String HISTORY_START = "<conversation_history>\n";
    private static final String HISTORY_END = "</conversation_history>\n";
    private static final String EVIDENCE_START = "<rule_evidence>\n【检索得到的权威规章原文片段】\n";
    private static final String EVIDENCE_END = "</rule_evidence>\n";

    record AssembledPrompt(
            String systemPrompt,
            String userPrompt,
            Map<String, RulePassage> labeledPassages,
            Map<String, Span> spans,
            List<String> evidencePromptOrder,
            PromptTokenBudget.Ledger ledger
    ) {}

    private EvidencePromptAssembler() {}

    static AssembledPrompt assemble(
            PromptTokenBudget budget, String systemPrompt, String question, Map<String, String> conditions,
            List<String> historyTurns, Map<String, RulePassage> labeledPassages, Map<String, Span> spans,
            String retryFeedback) {
        return assemble(budget, systemPrompt, question, conditions, historyTurns, labeledPassages, spans,
                retryFeedback, Map.of());
    }

    static AssembledPrompt assemble(
            PromptTokenBudget budget, String systemPrompt, String question, Map<String, String> conditions,
            List<String> historyTurns, Map<String, RulePassage> labeledPassages, Map<String, Span> spans,
            String retryFeedback, Map<String, String> labelGroups) {
        String queryAndConditions = renderQueryAndConditions(question, conditions);
        String feedback = retryFeedback.isEmpty() ? ""
                : "\n请根据以下核验反馈修正 JSON。\n<verification_feedback>\n"
                        + escapeText(retryFeedback) + "\n</verification_feedback>\n";
        List<String> renderedHistory = historyTurns.stream()
                .map(turn -> "<turn>\n" + escapeText(turn) + "\n</turn>\n").toList();
        Map<String, String> renderedEvidence = new LinkedHashMap<>();
        labeledPassages.forEach((label, passage) ->
                renderedEvidence.put(label, renderPassage(label, passage, spans)));

        List<String> allLabels = List.copyOf(labeledPassages.keySet());
        List<String> groupKeys = labelGroups == null || labelGroups.isEmpty()
                ? List.of()
                : allLabels.stream().map(labelGroups::get).toList();

        // 固定围栏和重写反馈随问题一起计入不可淘汰的输入，按未舍入单位合并后取整以对齐渲染结果。
        var ledger = budget.fitUnitsGrouped(PromptTokenBudget.estimateTokens(systemPrompt),
                PromptTokenBudget.estimateUnits(queryAndConditions + EVIDENCE_START + EVIDENCE_END + feedback),
                PromptTokenBudget.estimateUnits(HISTORY_START + HISTORY_END),
                renderedHistory.stream().map(PromptTokenBudget::estimateUnits).toList(),
                renderedEvidence.values().stream().map(PromptTokenBudget::estimateUnits).toList(),
                groupKeys);

        List<String> keptLabels = new ArrayList<>(allLabels.subList(0, ledger.retainedEvidencePassages()));
        // 兜底复核：若跨页组因非连续排列导致只剩部分成员，整组剔除，绝不把半组送入模型。
        if (!groupKeys.isEmpty()) {
            Map<String, Integer> expectedCounts = new LinkedHashMap<>();
            Map<String, Integer> keptCounts = new LinkedHashMap<>();
            for (String label : allLabels) {
                String g = labelGroups.get(label);
                if (g != null) expectedCounts.merge(g, 1, Integer::sum);
            }
            for (String label : keptLabels) {
                String g = labelGroups.get(label);
                if (g != null) keptCounts.merge(g, 1, Integer::sum);
            }
            keptLabels.removeIf(label -> {
                String g = labelGroups.get(label);
                return g != null && !expectedCounts.get(g).equals(keptCounts.getOrDefault(g, 0));
            });
            if (keptLabels.isEmpty() && !allLabels.isEmpty()) {
                ledger = new PromptTokenBudget.Ledger(
                        ledger.systemTokens(), ledger.queryAndConditionsTokens(),
                        ledger.retainedHistoryTurns(), 0,
                        ledger.evictedHistoryTurns(), allLabels.size(),
                        ledger.estimatedTokens(), true);
            } else if (keptLabels.size() != ledger.retainedEvidencePassages()) {
                ledger = new PromptTokenBudget.Ledger(
                        ledger.systemTokens(), ledger.queryAndConditionsTokens(),
                        ledger.retainedHistoryTurns(), keptLabels.size(),
                        ledger.evictedHistoryTurns(), allLabels.size() - keptLabels.size(),
                        ledger.estimatedTokens(), ledger.overBudgetAfterEviction());
            }
        }
        Map<String, RulePassage> keptPassages = new LinkedHashMap<>();
        keptLabels.forEach(label -> keptPassages.put(label, labeledPassages.get(label)));
        Map<String, Span> keptSpans = new LinkedHashMap<>();
        spans.forEach((id, span) -> {
            if (keptPassages.containsKey(span.passageLabel())) {
                keptSpans.put(id, span);
            }
        });

        var promptOrder = reorderLostInTheMiddle(keptLabels);
        StringBuilder prompt = new StringBuilder(queryAndConditions);
        if (ledger.retainedHistoryTurns() > 0) {
            prompt.append(HISTORY_START);
            renderedHistory.subList(ledger.evictedHistoryTurns(), renderedHistory.size()).forEach(prompt::append);
            prompt.append(HISTORY_END);
        }
        prompt.append(EVIDENCE_START);
        promptOrder.forEach(label -> prompt.append(renderedEvidence.get(label)));
        prompt.append(EVIDENCE_END).append(feedback);
        return new AssembledPrompt(systemPrompt, prompt.toString(), Collections.unmodifiableMap(keptPassages),
                Collections.unmodifiableMap(keptSpans), promptOrder, ledger);
    }

    static List<String> reorderLostInTheMiddle(List<String> labels) {
        // 只移动展示位置，原始 Pn 标签、引用区间和审计排名仍沿用检索顺序。
        List<String> order = new ArrayList<>(labels.size());
        for (int i = 0; i < labels.size(); i += 2) {
            order.add(labels.get(i));
        }
        for (int i = (labels.size() / 2) * 2 - 1; i >= 1; i -= 2) {
            order.add(labels.get(i));
        }
        return List.copyOf(order);
    }

    private static String renderQueryAndConditions(String question, Map<String, String> conditions) {
        StringBuilder prompt = new StringBuilder("<student_question>\n【用户问题】\n");
        prompt.append(escapeText(question)).append("\n</student_question>\n<declared_conditions>\n");
        if (!conditions.isEmpty()) {
            prompt.append("【已确认适用条件】\n");
            conditions.forEach((key, value) -> prompt.append("- ").append(escapeText(key))
                    .append(" = ").append(escapeText(value)).append('\n'));
            String description = HybridSlotGapAnalyzer.toChineseConditionDescription(conditions);
            if (!description.isBlank()) {
                prompt.append("条件含义：").append(escapeText(description)).append('\n');
            }
        }
        return prompt.append("</declared_conditions>\n").toString();
    }

    private static String renderPassage(String label, RulePassage passage, Map<String, Span> spans) {
        StringBuilder block = new StringBuilder("<passage id=\"");
        block.append(escapeText(label).replace("\"", "&quot;")).append("\">\n")
                .append("### ").append(escapeText(label)).append(" ###\n");
        block.append("doc_family=").append(escapeText(passage.docFamilyId()))
                .append(" | doc_version=").append(escapeText(passage.docVersion()))
                .append(" | applicable_cohorts=").append(escapeText(passage.applicableCohorts().toString()))
                .append(" | clause_no=").append(escapeText(passage.clauseNo()))
                .append(" | hierarchy=").append(escapeText(passage.hierarchyPath()));
        if (passage.rerankScore() != null) {
            block.append(" | rerank_score=").append(String.format(Locale.ROOT, "%.4f", passage.rerankScore()));
        }
        block.append("\n正文原文：\n");
        Span previous = null;
        for (var entry : spans.entrySet()) {
            Span span = entry.getValue();
            if (!span.passageLabel().equals(label)) {
                continue;
            }
            if (previous != null && previous.end() < span.start()) {
                // 省略标记独立于引用标签，避免被误作原文。
                block.append("（……已省略非关键子项……）\n");
            }
            // 仅转义展示副本，核验继续用原文和索引的 UTF-16 区间回填。
            block.append('[').append(escapeText(entry.getKey())).append("] ")
                    .append(escapeText(span.text(passage.content()))).append('\n');
            previous = span;
        }
        return block.append("</passage>\n").toString();
    }

    private static String escapeText(String value) {
        return value == null ? "" : value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
