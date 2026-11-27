package com.zhku.knowledge.retrieval.structured;

import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import java.util.List;
import java.util.Objects;

/**
 * 规则条款重排器抽象：在混合召回 RRF 之后、进入模型生成之前对候选父条款做语义重排。
 *
 * <p>设计约束：重排实现绝不能运行在数据库事务内，且任何远程调用失败必须支持安全降级回 RRF 排序。</p>
 */
public interface RulePassageReranker {

    RerankOutcome rerank(String query, List<RulePassage> candidates, int topN, String traceId);

    record RerankOutcome(
            List<RulePassage> passages,
            boolean applied,
            boolean degraded,
            String fallbackReason
    ) {
        public RerankOutcome {
            passages = List.copyOf(Objects.requireNonNull(passages, "passages 不能为空"));
        }
    }

    /** 确定性离线空操作实现：按 RRF 原序截断返回，零外部网络依赖。 */
    final class NoOpRulePassageReranker implements RulePassageReranker {

        @Override
        public RerankOutcome rerank(String query, List<RulePassage> candidates, int topN, String traceId) {
            Objects.requireNonNull(query, "query 不能为空");
            Objects.requireNonNull(candidates, "candidates 不能为空");
            if (topN < 1) {
                throw new IllegalArgumentException("topN 必须大于 0: " + topN);
            }
            return new RerankOutcome(candidates.stream().limit(topN).toList(), false, false, null);
        }
    }
}
