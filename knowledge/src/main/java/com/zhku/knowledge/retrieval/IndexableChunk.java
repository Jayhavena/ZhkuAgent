package com.zhku.knowledge.retrieval;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 待索引片段：原知识片段 + 其来源的资格状态快照。
 *
 * <p>把来源状态一并带出，是为了让索引侧与召回侧共用同一个
 * {@link RetrievalEligibilityFilter}，避免"索引时合格、召回时放松"的口径漂移。</p>
 *
 * @param chunkId 原 knowledge_chunk 标识（索引与引用的锚点）
 * @param content 片段正文（切分后含标题行）
 * @param contentChecksum 片段内容哈希，写入索引条目供过期审计比对
 * @param sourceVersion 来源版本（如"学生手册 2026 版"）
 * @param source 来源资格状态快照
 * @param targetVisibilityScope 待索引来源完成后申请的可见范围
 * @param sourceTitle 来源标题，用于向量输入
 * @param applicableCohorts 来源适用年级，用于向量输入
 * @param hierarchyPath 切片章节路径
 * @param sectionTitle 缺少完整路径时使用的节标题
 * @param retrievalText 独立的检索文本，缺省时使用正文
 */
public record IndexableChunk(
        UUID chunkId,
        String content,
        String contentChecksum,
        String sourceVersion,
        SourceEligibilitySnapshot source,
        String targetVisibilityScope,
        String sourceTitle,
        List<String> applicableCohorts,
        String hierarchyPath,
        String sectionTitle,
        String retrievalText
) {

    public IndexableChunk(UUID chunkId, String content, String contentChecksum, String sourceVersion,
                          SourceEligibilitySnapshot source) {
        this(chunkId, content, contentChecksum, sourceVersion, source, "INTERNAL_ONLY");
    }

    public IndexableChunk(UUID chunkId, String content, String contentChecksum, String sourceVersion,
                          SourceEligibilitySnapshot source, String targetVisibilityScope) {
        this(chunkId, content, contentChecksum, sourceVersion, source, targetVisibilityScope, null, null, null, null);
    }

    public IndexableChunk(UUID chunkId, String content, String contentChecksum, String sourceVersion,
                          SourceEligibilitySnapshot source, String targetVisibilityScope, String sourceTitle,
                          List<String> applicableCohorts, String hierarchyPath, String sectionTitle) {
        this(chunkId, content, contentChecksum, sourceVersion, source, targetVisibilityScope, sourceTitle,
                applicableCohorts, hierarchyPath, sectionTitle, null);
    }

    public String effectiveRetrievalText() {
        return retrievalText == null || retrievalText.isBlank() ? content : retrievalText;
    }

    public IndexableChunk {
        Objects.requireNonNull(chunkId, "片段标识不能为空");
        Objects.requireNonNull(content, "片段正文不能为空");
        Objects.requireNonNull(contentChecksum, "片段哈希不能为空");
        Objects.requireNonNull(sourceVersion, "来源版本不能为空");
        Objects.requireNonNull(source, "来源状态快照不能为空");
        Objects.requireNonNull(targetVisibilityScope, "目标可见范围不能为空");
        // 对外暴露的适用年级必须不可变，避免调用方在嵌入前修改快照列表。
        applicableCohorts = applicableCohorts == null
                ? null
                : applicableCohorts.stream().filter(Objects::nonNull).toList();
    }
}
