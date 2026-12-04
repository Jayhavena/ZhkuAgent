package com.zhku.knowledge.retrieval.structured;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 混合规则检索结果（含父子回溯条款、版本冲突信号及降级状态）。
 */
public record RuleRetrievalResult(
        List<RulePassage> passages,
        List<VersionConflict> versionConflicts,
        boolean vectorAvailable,
        boolean lexicalAvailable,
        boolean rerankApplied,
        boolean rerankDegraded,
        String rerankFallbackReason,
        String vectorFallbackReason,
        String lexicalFallbackReason
) {

    public RuleRetrievalResult {
        passages = List.copyOf(Objects.requireNonNull(passages, "passages 不能为空"));
        versionConflicts = List.copyOf(Objects.requireNonNull(versionConflicts, "versionConflicts 不能为空"));
    }

    public RuleRetrievalResult(List<RulePassage> passages, List<VersionConflict> versionConflicts,
                               boolean vectorAvailable, boolean lexicalAvailable, boolean rerankApplied,
                               boolean rerankDegraded, String rerankFallbackReason) {
        this(passages, versionConflicts, vectorAvailable, lexicalAvailable, rerankApplied,
                rerankDegraded, rerankFallbackReason, null, null);
    }

    public RuleRetrievalResult(List<RulePassage> passages, List<VersionConflict> versionConflicts,
                               boolean vectorAvailable, boolean lexicalAvailable, boolean rerankApplied,
                               boolean rerankDegraded, String rerankFallbackReason,
                               String vectorFallbackReason) {
        this(passages, versionConflicts, vectorAvailable, lexicalAvailable, rerankApplied,
                rerankDegraded, rerankFallbackReason, vectorFallbackReason, null);
    }

    public boolean hasVersionConflict() {
        return !versionConflicts.isEmpty();
    }

    public boolean fullyDegraded() {
        return !vectorAvailable && !lexicalAvailable;
    }

    /**
     * 经过父子上下文回溯后的完整规则条款视图。
     *
     * <p>{@code chunkId} 始终指向完整父条款（独立父切片即自身；子切片命中则回溯到其父条款），
     * 确保喂给重排器与生成模型的文本包含完整前提条件与"但……除外"约束。</p>
     */
    public record RulePassage(
            UUID chunkId,
            UUID matchedChunkId,
            UUID sourceId,
            String sourceTitle,
            String docFamilyId,
            String docVersion,
            List<String> applicableCohorts,
            String clauseNo,
            String hierarchyPath,
            String sourceLocator,
            Integer pageNumber,
            String content,
            String matchedSnippet,
            String contentChecksum,
            double rrfScore,
            Double rerankScore,
            Integer vectorRank,
            Integer lexicalRank
    ) {
        public RulePassage {
            Objects.requireNonNull(chunkId, "chunkId 不能为空");
            Objects.requireNonNull(matchedChunkId, "matchedChunkId 不能为空");
            Objects.requireNonNull(sourceId, "sourceId 不能为空");
            Objects.requireNonNull(sourceTitle, "sourceTitle 不能为空");
            Objects.requireNonNull(docFamilyId, "docFamilyId 不能为空");
            Objects.requireNonNull(docVersion, "docVersion 不能为空");
            applicableCohorts = StructuredRuleDocument.normalizeCohorts(applicableCohorts);
            Objects.requireNonNull(sourceLocator, "sourceLocator 不能为空");
            Objects.requireNonNull(content, "content 不能为空");
            Objects.requireNonNull(matchedSnippet, "matchedSnippet 不能为空");
            Objects.requireNonNull(contentChecksum, "contentChecksum 不能为空");
        }

        public RulePassage withRerankScore(Double score) {
            return new RulePassage(
                    chunkId,
                    matchedChunkId,
                    sourceId,
                    sourceTitle,
                    docFamilyId,
                    docVersion,
                    applicableCohorts,
                    clauseNo,
                    hierarchyPath,
                    sourceLocator,
                    pageNumber,
                    content,
                    matchedSnippet,
                    contentChecksum,
                    rrfScore,
                    score,
                    vectorRank,
                    lexicalRank
            );
        }
    }

    /** 同一文档族在未声明年级时命中多个不同版本/适用年级，需由上层状态机追问澄清。 */
    public record VersionConflict(
            String docFamilyId,
            List<String> conflictingVersions,
            List<String> candidateCohorts
    ) {
        public VersionConflict {
            Objects.requireNonNull(docFamilyId, "docFamilyId 不能为空");
            conflictingVersions = List.copyOf(Objects.requireNonNull(conflictingVersions));
            candidateCohorts = List.copyOf(Objects.requireNonNull(candidateCohorts));
        }
    }
}
