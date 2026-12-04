package com.zhku.knowledge.ruleagent;

import java.util.List;

/** 按已经渲染的 Prompt 区块估算输入预算，输出预留单独扣除。 */
record PromptTokenBudget(int maxTotalPromptTokens, int reservedOutputTokens) {

    PromptTokenBudget {
        if (maxTotalPromptTokens < 1 || reservedOutputTokens < 0 || reservedOutputTokens >= maxTotalPromptTokens) {
            throw new IllegalArgumentException("Prompt 总预算须为正数，且输出预留须小于总预算");
        }
    }

    record Ledger(
            int systemTokens,
            int queryAndConditionsTokens,
            int retainedHistoryTurns,
            int retainedEvidencePassages,
            int evictedHistoryTurns,
            int evictedPassages,
            long estimatedTokens,
            boolean overBudgetAfterEviction
    ) {}

    Ledger fit(int systemTokens, int queryAndConditionsTokens, int historyEnvelopeTokens,
               List<Integer> historyTurns, List<Integer> evidencePassages) {
        return fitUnits(systemTokens, queryAndConditionsTokens * 4L, historyEnvelopeTokens * 4L,
                historyTurns.stream().map(t -> t * 4L).toList(),
                evidencePassages.stream().map(p -> p * 4L).toList());
    }

    /** 以未舍入的 1/4 token 单位累加单条用户消息，避免逐块向上取整导致临界预算误拒。 */
    Ledger fitUnits(int systemTokens, long queryAndConditionsUnits, long historyEnvelopeUnits,
                    List<Long> historyTurnUnits, List<Long> evidencePassageUnits) {
        long userUnits = queryAndConditionsUnits;
        if (!historyTurnUnits.isEmpty()) {
            userUnits += historyEnvelopeUnits;
        }
        userUnits += historyTurnUnits.stream().mapToLong(Long::longValue).sum();
        userUnits += evidencePassageUnits.stream().mapToLong(Long::longValue).sum();

        int inputLimit = maxTotalPromptTokens - reservedOutputTokens;
        int oldest = 0;
        int retainedPassages = evidencePassageUnits.size();
        // 先丢最早整轮历史，再丢最弱整段证据。即使超限也保留 P1，由调用方决定安全降级。
        while (systemTokens + roundUpTokens(userUnits) > inputLimit && oldest < historyTurnUnits.size()) {
            userUnits -= historyTurnUnits.get(oldest++);
            if (oldest == historyTurnUnits.size()) {
                userUnits -= historyEnvelopeUnits;
            }
        }
        while (systemTokens + roundUpTokens(userUnits) > inputLimit && retainedPassages > 1) {
            userUnits -= evidencePassageUnits.get(--retainedPassages);
        }

        long estimated = systemTokens + roundUpTokens(userUnits);
        return new Ledger(systemTokens, (int) roundUpTokens(queryAndConditionsUnits),
                historyTurnUnits.size() - oldest, retainedPassages,
                oldest, evidencePassageUnits.size() - retainedPassages, estimated, estimated > inputLimit);
    }

    private static long roundUpTokens(long units) {
        return units <= 0 ? 0L : (units + 3L) / 4L;
    }

    static long estimateUnits(String renderedText) {
        // 本地估算预留模型输出空间。中日韩文字和标点的密度高于 ASCII 单词，不能统一按英文折算。
        long units = 0;
        for (int offset = 0; offset < renderedText.length();) {
            int codePoint = renderedText.codePointAt(offset);
            if (codePoint > Character.MAX_VALUE) {
                units += 8;
            } else if (codePoint > 127) {
                units += 4;
            } else if (Character.isLetterOrDigit(codePoint) || Character.isWhitespace(codePoint)) {
                units++;
            } else {
                units += 4;
            }
            offset += Character.charCount(codePoint);
        }
        return units;
    }

    static int estimateTokens(String renderedText) {
        return (int) roundUpTokens(estimateUnits(renderedText));
    }
}
