package com.zhku.knowledge.retrieval.structured;

import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.TimedRetrievalResult;

/**
 * 结构化混合规则检索端口，便于在线管线在离线单测与真实 PG16 之间零摩擦切换。
 */
@FunctionalInterface
public interface RuleRetrievalPort {

    TimedRetrievalResult retrieveWithTelemetry(RuleRetrievalRequest request);
}
