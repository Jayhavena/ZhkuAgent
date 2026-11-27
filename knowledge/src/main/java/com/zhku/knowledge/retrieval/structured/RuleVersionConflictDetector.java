package com.zhku.knowledge.retrieval.structured;

import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.VersionConflict;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * 规章多版本与适用年级冲突检测器（反串台护栏）。
 *
 * <p>为什么在检索融合层产出结构化冲突信号，而不是静默取高分一条：
 * 不同年级适用的培养方案与学分上限条款可能高度相似（例如 2022 级上限 20 学分 vs 2024 级上限 24 学分）；
 * 若用户未声明年级且同时命中不同版本的生效条款，强行择一会产生高置信度错误答案，
 * 必须由上层状态机拦截并触发 {@code WAITING_USER} 追问年级。</p>
 */
public final class RuleVersionConflictDetector {

    private RuleVersionConflictDetector() {
    }

    public static List<VersionConflict> detect(RuleRetrievalRequest request, List<RulePassage> passages) {
        Objects.requireNonNull(request, "request 不能为空");
        Objects.requireNonNull(passages, "passages 不能为空");

        if (request.cohort() != null || passages.isEmpty()) {
            return List.of();
        }

        Map<String, List<RulePassage>> byFamily = new LinkedHashMap<>();
        for (RulePassage passage : passages) {
            byFamily.computeIfAbsent(passage.docFamilyId(), ignored -> new ArrayList<>()).add(passage);
        }

        List<VersionConflict> conflicts = new ArrayList<>();
        for (Map.Entry<String, List<RulePassage>> entry : byFamily.entrySet()) {
            Set<String> versions = new TreeSet<>();
            Set<List<String>> cohortSignatures = new java.util.HashSet<>();
            Set<String> concreteCohorts = new TreeSet<>();

            for (RulePassage p : entry.getValue()) {
                versions.add(p.docVersion());
                List<String> cohorts = p.applicableCohorts();
                cohortSignatures.add(cohorts);
                for (String cohort : cohorts) {
                    if (!"ALL".equals(cohort)) {
                        concreteCohorts.add(cohort);
                    }
                }
            }

            if (versions.size() >= 2 && cohortSignatures.size() >= 2) {
                conflicts.add(new VersionConflict(
                        entry.getKey(),
                        List.copyOf(versions),
                        List.copyOf(concreteCohorts)));
            }
        }

        conflicts.sort((a, b) -> a.docFamilyId().compareTo(b.docFamilyId()));
        return List.copyOf(conflicts);
    }
}
