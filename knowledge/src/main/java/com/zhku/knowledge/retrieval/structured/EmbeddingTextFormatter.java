package com.zhku.knowledge.retrieval.structured;

import com.zhku.knowledge.retrieval.IndexableChunk;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.StructuredRuleChunk;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/** 两条入库路径共用向量输入格式，引用正文和校验和仍使用原切片。 */
public final class EmbeddingTextFormatter {

    private EmbeddingTextFormatter() {
    }

    public static String format(StructuredRuleDocument document, StructuredRuleChunk chunk) {
        return format(chunk.effectiveRetrievalText(), document.title(), document.docVersion(), document.applicableCohorts(),
                chunk.hierarchyPath(), chunk.sectionTitle());
    }

    public static List<String> formatAll(StructuredRuleDocument document, List<StructuredRuleChunk> chunks) {
        return chunks.stream().map(chunk -> format(document, chunk)).toList();
    }

    public static String format(IndexableChunk chunk) {
        // 旧调用方只带来源版本做索引审计，单独的版本不改变其向量输入。
        if (contextReuseKey(chunk).isEmpty()) {
            return chunk.effectiveRetrievalText();
        }
        return format(chunk.effectiveRetrievalText(), chunk.sourceTitle(), chunk.sourceVersion(), chunk.applicableCohorts(),
                chunk.hierarchyPath(), chunk.sectionTitle());
    }

    /** 提取不依赖修订版本号的稳定上下文键，防止不同文档或章节间误复用同一正文向量。 */
    public static String contextReuseKey(IndexableChunk chunk) {
        return contextReuseKey(chunk.sourceTitle(), chunk.applicableCohorts(),
                chunk.hierarchyPath(), chunk.sectionTitle(), chunk.content(), chunk.retrievalText());
    }

    public static String contextReuseKey(String title, List<String> applicableCohorts,
                                         String hierarchyPath, String sectionTitle, String content,
                                         String retrievalText) {
        return contextReuseKeyWithRetrievalSha(
                title, applicableCohorts, hierarchyPath, sectionTitle,
                retrievalTextSha256(content, retrievalText));
    }

    /** 基于已落库的摘要 SHA-256 构造复用键，防止切片正文旁改摘要后误命中旧向量。 */
    public static String contextReuseKeyWithRetrievalSha(String title, List<String> applicableCohorts,
                                                        String hierarchyPath, String sectionTitle,
                                                        String retrievalTextSha256) {
        String base = contextReuseKey(title, applicableCohorts, hierarchyPath, sectionTitle);
        if (retrievalTextSha256 == null || retrievalTextSha256.isBlank()) {
            return base;
        }
        return base + "\nretrieval-sha256=" + retrievalTextSha256.strip();
    }

    /** 仅当存在不同于正文原文的检索摘要时返回 SHA-256，供索引条目漂移检测与复用隔离。 */
    public static String retrievalTextSha256(String content, String retrievalText) {
        if (retrievalText == null || retrievalText.isBlank() || retrievalText.equals(content)) {
            return null;
        }
        return StructuredRuleChunker.sha256(retrievalText);
    }

    /** 按文档标题、适用年级与章节位置构造向量复用上下文键。 */
    public static String contextReuseKey(String title, List<String> applicableCohorts,
                                         String hierarchyPath, String sectionTitle) {
        String cohorts = joinCohorts(applicableCohorts);
        String location = (hierarchyPath != null && !hierarchyPath.isBlank()) ? hierarchyPath : sectionTitle;
        return joinNonBlank(" | ", title, cohorts, location);
    }

    private static String format(String content, String title, String version, List<String> applicableCohorts,
                                 String hierarchyPath, String sectionTitle) {
        boolean hasHierarchy = hierarchyPath != null && !hierarchyPath.isBlank();
        String location = hasHierarchy ? hierarchyPath : sectionTitle;
        String edition = joinNonBlank(" / ", version, joinCohorts(applicableCohorts));
        String header = joinNonBlank(" | ", title, edition, location);
        if (header.isEmpty()) {
            return content;
        }
        if (hasHierarchy) {
            // 长条款子切片自带相同路径前缀；只在传给模型的字符串里去重，以保留正文坐标。
            String prefix = "[" + hierarchyPath.strip() + "] ";
            if (content.startsWith(prefix)) {
                content = content.substring(prefix.length());
            }
        }
        return "[" + header + "]\n" + content;
    }

    private static String joinCohorts(List<String> applicableCohorts) {
        return applicableCohorts == null ? "" : joinNonBlank(",", applicableCohorts.toArray(String[]::new));
    }

    private static String joinNonBlank(String delimiter, String... parts) {
        return Arrays.stream(parts)
                .filter(Objects::nonNull)
                .map(String::strip)
                .filter(part -> !part.isEmpty())
                .collect(Collectors.joining(delimiter));
    }
}
