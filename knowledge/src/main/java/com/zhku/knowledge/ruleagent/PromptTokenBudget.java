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
        return fitUnitsGrouped(systemTokens, queryAndConditionsUnits, historyEnvelopeUnits,
                historyTurnUnits, evidencePassageUnits, List.of());
    }

    /**
     * 支持按分组原子淘汰证据：同一跨页组的全部片段要么整组保留，要么整组淘汰。
     * {@code passageGroups} 为空时退化为原有单段淘汰语义，不影响历史测试与单页条款。
     */
    Ledger fitUnitsGrouped(int systemTokens, long queryAndConditionsUnits, long historyEnvelopeUnits,
                           List<Long> historyTurnUnits, List<Long> evidencePassageUnits,
                           List<String> passageGroups) {
        long userUnits = queryAndConditionsUnits;
        if (!historyTurnUnits.isEmpty()) {
            userUnits += historyEnvelopeUnits;
        }
        userUnits += historyTurnUnits.stream().mapToLong(Long::longValue).sum();
        userUnits += evidencePassageUnits.stream().mapToLong(Long::longValue).sum();

        int inputLimit = maxTotalPromptTokens - reservedOutputTokens;
        int oldest = 0;
        int retainedPassages = evidencePassageUnits.size();
        // 先丢最早整轮历史，再从尾部按整组（无组时按单段）丢弃。
        while (systemTokens + roundUpTokens(userUnits) > inputLimit && oldest < historyTurnUnits.size()) {
            userUnits -= historyTurnUnits.get(oldest++);
            if (oldest == historyTurnUnits.size()) {
                userUnits -= historyEnvelopeUnits;
            }
        }
        boolean grouped = !passageGroups.isEmpty() && passageGroups.size() == evidencePassageUnits.size();
        while (systemTokens + roundUpTokens(userUnits) > inputLimit && retainedPassages > 0) {
            if (!grouped) {
                if (retainedPassages <= 1) {
                    break;
                }
                userUnits -= evidencePassageUnits.get(--retainedPassages);
                continue;
            }
            String tailGroup = passageGroups.get(retainedPassages - 1);
            if (tailGroup == null) {
                if (retainedPassages <= 1) {
                    break;
                }
                userUnits -= evidencePassageUnits.get(--retainedPassages);
                continue;
            }
            // 找到该跨页组的全部下标，即使预算只够一页也必须整组淘汰，避免半组进入 ChatRequest。
            int groupMembers = 0;
            long groupUnits = 0L;
            for (int i = 0; i < retainedPassages; i++) {
                if (tailGroup.equals(passageGroups.get(i))) {
                    groupMembers++;
                    groupUnits += evidencePassageUnits.get(i);
                }
            }
            if (retainedPassages - groupMembers == 0) {
                userUnits -= groupUnits;
                retainedPassages = 0;
                break;
            }
            // 仅当该组位于尾部连续段时直接收缩前缀；调用方还会做整组完整性复核。
            int nextRetained = retainedPassages;
            while (nextRetained > 0 && tailGroup.equals(passageGroups.get(nextRetained - 1))) {
                userUnits -= evidencePassageUnits.get(--nextRetained);
            }
            retainedPassages = nextRetained;
        }

        long estimated = systemTokens + roundUpTokens(userUnits);
        boolean over = estimated > inputLimit || (grouped && evidencePassageUnits.size() > 0 && retainedPassages == 0);
        return new Ledger(systemTokens, (int) roundUpTokens(queryAndConditionsUnits),
                historyTurnUnits.size() - oldest, retainedPassages,
                oldest, evidencePassageUnits.size() - retainedPassages, estimated, over);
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
