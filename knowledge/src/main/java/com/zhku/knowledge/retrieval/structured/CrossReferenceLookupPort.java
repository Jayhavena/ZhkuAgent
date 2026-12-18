package com.zhku.knowledge.retrieval.structured;

import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 受控交叉引用定位与父条款拉取端口。
 *
 * <p>将 JDBC 查询隔离在 {@code retrieval.structured} 与组装层之外，确保规则查证核心管线
 * 不直接依赖 {@code javax.sql} 或 Spring JDBC（满足 {@code ArchitectureBoundaryTest} 约束）。</p>
 */
public interface CrossReferenceLookupPort {

    CrossReferenceLookupPort NOOP = new CrossReferenceLookupPort() {
        @Override
        public List<ClauseTarget> resolveTargets(ClauseLookupRequest request) {
            return List.of();
        }

        @Override
        public List<RulePassage> fetchClause(ClauseFetchRequest request) {
            return List.of();
        }
    };

    List<ClauseTarget> resolveTargets(ClauseLookupRequest request);

    List<RulePassage> fetchClause(ClauseFetchRequest request);

    default Set<String> listKnownRegulationRoots(String docFamilyId) {
        return Set.of();
    }

    record ClauseLookupRequest(
            String docFamilyId,
            String regulationRoot,
            String clauseNo,
            String cohort
    ) {
        public ClauseLookupRequest {
            docFamilyId = requireText(docFamilyId, "docFamilyId 不能为空");
            regulationRoot = requireText(regulationRoot, "regulationRoot 不能为空");
            clauseNo = requireText(clauseNo, "clauseNo 不能为空");
            cohort = normalizeOptionalText(cohort);
        }
    }

    record ClauseTarget(
            UUID chunkId,
            String sourceTitle,
            String docFamilyId,
            String docVersion,
            String clauseNo,
            String hierarchyPath
    ) {
        public ClauseTarget {
            Objects.requireNonNull(chunkId, "chunkId 不能为空");
            sourceTitle = requireText(sourceTitle, "sourceTitle 不能为空");
            docFamilyId = requireText(docFamilyId, "docFamilyId 不能为空");
            docVersion = requireText(docVersion, "docVersion 不能为空");
            clauseNo = requireText(clauseNo, "clauseNo 不能为空");
            hierarchyPath = normalizeOptionalText(hierarchyPath);
        }
    }

    record ClauseFetchRequest(
            String docFamilyId,
            String docVersion,
            String clauseNo,
            String hierarchyPath,
            String cohort
    ) {
        public ClauseFetchRequest {
            docFamilyId = requireText(docFamilyId, "docFamilyId 不能为空");
            docVersion = requireText(docVersion, "docVersion 不能为空");
            clauseNo = requireText(clauseNo, "clauseNo 不能为空");
            hierarchyPath = requireText(hierarchyPath, "hierarchyPath 不能为空");
            cohort = normalizeOptionalText(cohort);
        }
    }

    private static String requireText(String raw, String message) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(message);
        }
        return raw.strip();
    }

    private static String normalizeOptionalText(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return raw.strip();
    }
}
