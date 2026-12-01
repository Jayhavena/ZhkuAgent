package com.zhku.knowledge.retrieval.structured;

import com.zhku.knowledge.ruleagent.RuleAgentTraceContext;
import java.util.Objects;

/**
 * 混合规则检索请求参数（不可变）。
 *
 * @param query 学生或代理发出的规则检索问题
 * @param cohort 显式声明的适用年级（如 {@code 2022}、{@code 2024}）；为 {@code null} 时触发跨版本冲突检测
 * @param docFamilyId 可选文档族前置硬过滤；为 {@code null} 时不限定文档族
 * @param candidateLimit 向量路与词法路各自拉取及融合保留的候选深度
 * @param topK 最终经重排或 RRF 返回给下游的父条款上限
 * @param traceId 请求链路追踪标识，透传给重排 HTTP 适配器与日志
 * @param deferRerankedConflicts 由应用逐条过滤后检测重排版本冲突，避免被剔除的候选触发追问
 */
public record RuleRetrievalRequest(
        String query,
        String cohort,
        String docFamilyId,
        int candidateLimit,
        int topK,
        String traceId,
        boolean deferRerankedConflicts
) {

    public static final int DEFAULT_CANDIDATE_LIMIT = 20;
    public static final int DEFAULT_TOP_K = 5;

    public RuleRetrievalRequest(String query, String cohort, String docFamilyId, int candidateLimit, int topK, String traceId) {
        this(query, cohort, docFamilyId, candidateLimit, topK, traceId, false);
    }

    public RuleRetrievalRequest {
        Objects.requireNonNull(query, "query 不能为空");
        query = query.strip();
        if (query.isEmpty()) {
            throw new IllegalArgumentException("query 不能为空");
        }
        cohort = normalizeBlank(cohort);
        docFamilyId = normalizeBlank(docFamilyId);
        if (topK < 1) {
            throw new IllegalArgumentException("topK 必须大于 0: " + topK);
        }
        if (candidateLimit < topK) {
            throw new IllegalArgumentException(
                    "candidateLimit (" + candidateLimit + ") 不能小于 topK (" + topK + ")");
        }
        traceId = RuleAgentTraceContext.resolveOrGenerate(traceId);
    }

    public static RuleRetrievalRequest of(String query) {
        return new RuleRetrievalRequest(query, null, null, DEFAULT_CANDIDATE_LIMIT, DEFAULT_TOP_K, null);
    }

    public static RuleRetrievalRequest withCohort(String query, String cohort) {
        return new RuleRetrievalRequest(query, cohort, null, DEFAULT_CANDIDATE_LIMIT, DEFAULT_TOP_K, null);
    }

    private static String normalizeBlank(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.strip();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
