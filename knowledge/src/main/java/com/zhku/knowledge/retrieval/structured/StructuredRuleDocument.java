package com.zhku.knowledge.retrieval.structured;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * GitOps 离线结构化规则文档与父子切片模型。
 *
 * <p>为什么把元数据、层级路径和父子关联放进可序列化模型：
 * 离线解析产物需要支持人工评审与 {@code git diff} 审阅，入库时无需重新猜测年级或生效状态。</p>
 */
public record StructuredRuleDocument(
        int schemaVersion,
        String docFamilyId,
        String docVersion,
        String title,
        String sourceType,
        String knowledgeScope,
        List<String> applicableCohorts,
        EffectiveStatus effectiveStatus,
        String sourceFileName,
        String sourceSha256,
        String chunkingVersion,
        List<StructuredRuleChunk> chunks
) {

    public static final int CURRENT_SCHEMA_VERSION = 1;

    public enum EffectiveStatus {
        ACTIVE,
        SUPERSEDED,
        DRAFT
    }

    public enum ChunkRole {
        PARENT,
        CHILD
    }

    public record StructuredRuleChunk(
            String chunkKey,
            String parentChunkKey,
            ChunkRole chunkRole,
            int chunkIndex,
            String partTitle,
            String chapterTitle,
            String sectionTitle,
            String clauseNo,
            String hierarchyPath,
            Integer pageStart,
            Integer pageEnd,
            String sourceLocator,
            String content,
            String contentChecksum,
            String lexicalTokens
    ) {
        public StructuredRuleChunk {
            chunkKey = requireText(chunkKey, "chunkKey 不能为空");
            Objects.requireNonNull(chunkRole, "chunkRole 不能为空");
            if (chunkIndex < 0) {
                throw new IllegalArgumentException("chunkIndex 不能为负");
            }
            if (chunkRole == ChunkRole.PARENT && parentChunkKey != null) {
                throw new IllegalArgumentException("PARENT 切片不能设置 parentChunkKey");
            }
            if (chunkRole == ChunkRole.CHILD && (parentChunkKey == null || parentChunkKey.isBlank())) {
                throw new IllegalArgumentException("CHILD 切片必须关联 parentChunkKey");
            }
            if (pageStart != null && pageStart < 1) {
                throw new IllegalArgumentException("pageStart 必须从 1 开始");
            }
            if (pageEnd != null && pageStart != null && pageEnd < pageStart) {
                throw new IllegalArgumentException("pageEnd 不能小于 pageStart");
            }
            sourceLocator = requireText(sourceLocator, "sourceLocator 不能为空");
            content = requireText(content, "content 不能为空");
            contentChecksum = requireText(contentChecksum, "contentChecksum 不能为空");
            lexicalTokens = lexicalTokens == null ? "" : lexicalTokens.strip();
        }
    }

    public StructuredRuleDocument {
        if (schemaVersion != CURRENT_SCHEMA_VERSION) {
            throw new IllegalArgumentException("不支持的 schemaVersion: " + schemaVersion);
        }
        docFamilyId = requireText(docFamilyId, "docFamilyId 不能为空");
        docVersion = requireText(docVersion, "docVersion 不能为空");
        title = requireText(title, "title 不能为空");
        sourceType = requireText(sourceType, "sourceType 不能为空");
        knowledgeScope = requireText(knowledgeScope, "knowledgeScope 不能为空");
        applicableCohorts = normalizeCohorts(applicableCohorts);
        Objects.requireNonNull(effectiveStatus, "effectiveStatus 不能为空");
        sourceFileName = requireText(sourceFileName, "sourceFileName 不能为空");
        sourceSha256 = requireText(sourceSha256, "sourceSha256 不能为空").toLowerCase(Locale.ROOT);
        chunkingVersion = requireText(chunkingVersion, "chunkingVersion 不能为空");
        Objects.requireNonNull(chunks, "chunks 不能为空");
        chunks = List.copyOf(chunks);
    }

    /** 统一归一化适用年级集合：去空、去重、稳定排序，保证数组比较和 Git diff 确定性。 */
    public static List<String> normalizeCohorts(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of("ALL");
        }
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        for (String item : raw) {
            if (item == null) {
                continue;
            }
            String trimmed = item.strip();
            if (!trimmed.isEmpty()) {
                normalized.add("ALL".equalsIgnoreCase(trimmed) ? "ALL" : trimmed);
            }
        }
        if (normalized.isEmpty()) {
            return List.of("ALL");
        }
        List<String> sorted = new ArrayList<>(normalized);
        sorted.sort(String::compareTo);
        return List.copyOf(sorted);
    }

    private static String requireText(String value, String message) {
        Objects.requireNonNull(value, message);
        String trimmed = value.strip();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException(message);
        }
        return trimmed;
    }
}
