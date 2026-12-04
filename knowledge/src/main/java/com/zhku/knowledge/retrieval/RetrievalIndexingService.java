package com.zhku.knowledge.retrieval;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 索引任务：把"通过资格过滤的在册片段"向量化并写入指定 profile 的索引。
 *
 * <p>三条硬约束：① 资格过滤与召回共用 {@link RetrievalEligibilityFilter}；
 * ② embedding 维度与 profile 声明不符时整轮失败并留痕，禁止混用维度；
 * ③ 任何失败都必须把运行标成 FAILED，不允许留下"看不见的半成品重建"。</p>
 */
public final class RetrievalIndexingService {

    private final RetrievalIndexRepository repository;
    private final EmbeddingClient embeddingClient;
    private final RetrievalEligibilityFilter eligibilityFilter;

    public RetrievalIndexingService(
            RetrievalIndexRepository repository,
            EmbeddingClient embeddingClient,
            RetrievalEligibilityFilter eligibilityFilter
    ) {
        this.repository = Objects.requireNonNull(repository, "索引仓储不能为空");
        this.embeddingClient = Objects.requireNonNull(embeddingClient, "embedding 客户端不能为空");
        this.eligibilityFilter = Objects.requireNonNull(eligibilityFilter, "资格过滤器不能为空");
    }

    /**
     * 为指定 profile 增量索引已发布资料。
     *
     * @param profileId 目标 profile（必须已在册）
     * @param chunkingVersion 切分版本；变更切分方式时必须递增，否则条目唯一约束会拒绝重写
     * @param requiredScope 限定知识范围；null 表示不限定
     */
    public IndexRunResult indexProfile(String profileId, String chunkingVersion, String requiredScope) {
        return index(profileId, chunkingVersion, requiredScope, false, false);
    }

    public IndexRunResult indexAndActivatePendingSources(
            String profileId, String chunkingVersion, String requiredScope, boolean archivePreviousInScope) {
        return index(profileId, chunkingVersion, requiredScope, true, archivePreviousInScope);
    }

    private IndexRunResult index(String profileId, String chunkingVersion, String requiredScope,
                                 boolean activatePending, boolean archivePreviousInScope) {
        Objects.requireNonNull(profileId, "profile 标识不能为空");
        Objects.requireNonNull(chunkingVersion, "切分版本不能为空");
        if (embeddingClient.dimensions() <= 0) {
            throw new IllegalStateException("embedding 客户端维度非法：" + embeddingClient.dimensions());
        }

        UUID runId = repository.startRun(profileId, chunkingVersion);
        try {
            EmbeddingProfile profile = repository.findProfile(profileId)
                    .orElseThrow(() -> new IllegalStateException("profile 未在册：" + profileId));
            if (embeddingClient.dimensions() != profile.dimensions()) {
                // 禁止混用维度：同一 profile 下的向量必须同维，否则向量空间不可比。
                throw new IllegalStateException(
                        "embedding 维度与 profile 声明不符：profile " + profile.dimensions()
                                + "，客户端 " + embeddingClient.dimensions());
            }
            List<IndexableChunk> candidates = repository.listChunksWithSourceState().stream()
                    .filter(chunk -> (activatePending
                            ? eligibilityFilter.evaluateForStagingIndex(
                                    chunk.source(), requiredScope, chunk.targetVisibilityScope())
                            : eligibilityFilter.evaluate(chunk.source(), requiredScope)).eligible())
                    .toList();
            List<IndexableChunk> missing = findMissingChunks(profileId, chunkingVersion, candidates);
            int indexed = indexMissingChunks(runId, profile, chunkingVersion, missing);
            if (activatePending) {
                List<UUID> indexingSourceIds = candidates.stream()
                        .map(IndexableChunk::source)
                        .filter(source -> "INDEXING".equals(source.publicationStatus()))
                        .map(SourceEligibilitySnapshot::sourceId)
                        .distinct()
                        .toList();
                repository.completeRunAndActivateSources(
                        runId, profileId, chunkingVersion, indexingSourceIds, archivePreviousInScope, indexed);
            } else {
                repository.completeRun(runId, indexed);
            }
            return new IndexRunResult(runId, candidates.size(), indexed);
        } catch (RuntimeException exception) {
            try {
                repository.failRun(runId);
            } catch (RuntimeException cleanupFailure) {
                exception.addSuppressed(cleanupFailure);
            }
            throw exception;
        }
    }

    private List<IndexableChunk> findMissingChunks(
            String profileId, String chunkingVersion, List<IndexableChunk> candidates) {
        var existing = repository.findExistingEntriesForProfile(
                profileId, chunkingVersion, candidates.stream().map(IndexableChunk::chunkId).toList());
        List<IndexableChunk> missing = new ArrayList<>();
        // 先检查全批是否漂移，避免发现不一致前已经花费模型调用并写入部分条目。
        for (IndexableChunk chunk : candidates) {
            var fingerprint = existing.get(chunk.chunkId());
            if (fingerprint == null) {
                missing.add(chunk);
            } else if (!chunk.sourceVersion().equals(fingerprint.sourceVersion())
                    || !chunk.contentChecksum().equals(fingerprint.contentChecksum())) {
                throw new IllegalStateException("同一 profile/切分版本的片段内容已变化，请新建切分版本");
            }
        }
        return missing;
    }

    private int indexMissingChunks(
            UUID runId, EmbeddingProfile profile, String chunkingVersion, List<IndexableChunk> missing) {
        Set<String> checksums = new LinkedHashSet<>();
        missing.forEach(chunk -> checksums.add(chunk.contentChecksum()));
        Map<String, float[]> vectors = new HashMap<>(
                repository.findReusableVectorsByChecksumAndModel(
                        profile.provider(), profile.model(), profile.dimensions(), checksums));
        int indexed = 0;
        // 仓储读写各自结束后才调用模型，且同一批内相同内容只需向量化一次。
        for (IndexableChunk chunk : missing) {
            float[] embedding = vectors.computeIfAbsent(chunk.contentChecksum(),
                    ignored -> embeddingClient.embed(chunk.content()));
            if (embedding == null || embedding.length != profile.dimensions()) {
                throw new IllegalStateException(
                        "embedding 实际长度与 profile 声明不符：声明 " + profile.dimensions()
                                + "，实际 " + (embedding == null ? "空向量" : embedding.length));
            }
            if (repository.appendEntry(runId, profile.profileId(), chunk, chunkingVersion, embedding)) {
                indexed++;
            }
        }
        return indexed;
    }
}
