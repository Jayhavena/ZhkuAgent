package com.zhku.knowledge.retrieval.structured;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zhku.knowledge.ingestion.ExtractedPdfPage;
import com.zhku.knowledge.ingestion.PdfPageTextExtractor;
import com.zhku.knowledge.retrieval.structured.StructuredRuleChunker.Metadata;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.EffectiveStatus;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.StructuredRuleChunk;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.stream.IntStream;

/**
 * GitOps 离线结构化切片 CLI：将本地学生手册 PDF / 文本确定性解析为可读的 JSON 与 Markdown 产物。
 *
 * <p>为什么采用离线 CLI + 审阅产物而非在线后台上传：
 * 校规正文必须经过静态差异核对（{@code git diff}）与原件 SHA-256 指纹锁死，才能进入数据库索引，
 * 避免未审阅或错误 OCR 文本直接进入学生问答。</p>
 */
public final class RuleHandbookChunkerCli {

    private static final ObjectMapper JSON = new ObjectMapper()
            .findAndRegisterModules()
            .enable(SerializationFeature.INDENT_OUTPUT);

    private RuleHandbookChunkerCli() {
    }

    public static void main(String[] args) throws Exception {
        StructuredRuleDocument document = run(args);
        System.out.printf(
                "已生成结构化切片：docFamily=%s, version=%s, cohorts=%s, chunks=%d, sha256=%s%n",
                document.docFamilyId(),
                document.docVersion(),
                document.applicableCohorts(),
                document.chunks().size(),
                document.sourceSha256());
    }

    public static StructuredRuleDocument run(String[] args) throws IOException {
        Map<String, String> options = parseArgs(args);
        Path inputPath = Path.of(requireOption(options, "--input")).toAbsolutePath().normalize();
        if (!Files.isRegularFile(inputPath)) {
            throw new IllegalArgumentException("输入文件不存在: " + inputPath);
        }

        String docFamilyId = requireOption(options, "--doc-family");
        String docVersion = requireOption(options, "--doc-version");
        String title = options.getOrDefault("--title", inputPath.getFileName().toString());
        String sourceType = options.getOrDefault("--source-type", "学生手册");
        String knowledgeScope = options.getOrDefault("--knowledge-scope", "STUDENT_HANDBOOK_RULES");
        String chunkingVersion = options.getOrDefault("--chunking-version", "structured-parent-child-v1");
        EffectiveStatus effectiveStatus = EffectiveStatus.valueOf(
                options.getOrDefault("--effective-status", "ACTIVE").toUpperCase(Locale.ROOT));
        List<String> cohorts = Arrays.stream(options.getOrDefault("--cohorts", "ALL").split(","))
                .map(String::strip)
                .filter(s -> !s.isEmpty())
                .toList();
        int maxChildChars = Integer.parseInt(
                options.getOrDefault("--max-child-chars", String.valueOf(StructuredRuleChunker.DEFAULT_MAX_CHILD_CHARS)));

        byte[] rawBytes = Files.readAllBytes(inputPath);
        String sourceSha256 = sha256Hex(rawBytes);
        Metadata metadata = new Metadata(
                docFamilyId,
                docVersion,
                title,
                sourceType,
                knowledgeScope,
                cohorts,
                effectiveStatus,
                inputPath.getFileName().toString(),
                sourceSha256,
                chunkingVersion
        );

        StructuredRuleChunker chunker = new StructuredRuleChunker(maxChildChars);
        StructuredRuleDocument document;
        if (inputPath.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".pdf")) {
            PdfPageTextExtractor extractor = new PdfPageTextExtractor();
            List<ExtractedPdfPage> pages = options.containsKey("--pages")
                    ? extractor.extract(inputPath, parsePageRange(options.get("--pages")))
                    : extractor.extractAll(inputPath);
            document = chunker.chunkPages(pages, metadata);
        } else {
            String rawText = Files.readString(inputPath, StandardCharsets.UTF_8);
            document = chunker.chunkText(rawText, metadata);
        }

        if (options.containsKey("--output-json")) {
            Path jsonOut = Path.of(options.get("--output-json")).toAbsolutePath().normalize();
            ensureParentDirectory(jsonOut);
            String formattedJson = JSON.writeValueAsString(document).replace("\r\n", "\n") + "\n";
            Files.writeString(jsonOut, formattedJson, StandardCharsets.UTF_8);
        }
        if (options.containsKey("--output-md")) {
            Path mdOut = Path.of(options.get("--output-md")).toAbsolutePath().normalize();
            ensureParentDirectory(mdOut);
            Files.writeString(mdOut, renderMarkdown(document), StandardCharsets.UTF_8);
        }
        return document;
    }

    static String renderMarkdown(StructuredRuleDocument document) {
        StringBuilder md = new StringBuilder();
        md.append("# ").append(document.title()).append("\n\n");
        md.append("- `docFamilyId`: `").append(document.docFamilyId()).append("`\n");
        md.append("- `docVersion`: `").append(document.docVersion()).append("`\n");
        md.append("- `applicableCohorts`: `").append(String.join(", ", document.applicableCohorts())).append("`\n");
        md.append("- `effectiveStatus`: `").append(document.effectiveStatus()).append("`\n");
        md.append("- `chunkingVersion`: `").append(document.chunkingVersion()).append("`\n");
        md.append("- `sourceFileName`: `").append(document.sourceFileName()).append("`\n");
        md.append("- `sourceSha256`: `").append(document.sourceSha256()).append("`\n\n");

        for (StructuredRuleChunk chunk : document.chunks()) {
            md.append("## [").append(chunk.chunkRole()).append("] `").append(chunk.chunkKey()).append("`");
            if (chunk.clauseNo() != null) {
                md.append(' ').append(chunk.clauseNo());
            }
            md.append("\n");
            md.append("- 定位：").append(chunk.sourceLocator()).append("\n");
            if (chunk.parentChunkKey() != null) {
                md.append("- 父条款：`").append(chunk.parentChunkKey()).append("`\n");
            }
            if (chunk.hierarchyPath() != null && !chunk.hierarchyPath().isBlank()) {
                md.append("- 层级：").append(chunk.hierarchyPath()).append("\n");
            }
            md.append("- 正文哈希：`").append(chunk.contentChecksum()).append("`\n\n");
            md.append(chunk.content()).append("\n\n");
        }
        return md.toString();
    }

    private static List<Integer> parsePageRange(String spec) {
        String trimmed = Objects.requireNonNull(spec, "页码范围不能为空").strip();
        int dash = trimmed.indexOf('-');
        if (dash <= 0) {
            return List.of(Integer.parseInt(trimmed));
        }
        int start = Integer.parseInt(trimmed.substring(0, dash).strip());
        int end = Integer.parseInt(trimmed.substring(dash + 1).strip());
        if (start < 1 || end < start) {
            throw new IllegalArgumentException("无效页码范围: " + spec);
        }
        return IntStream.rangeClosed(start, end).boxed().toList();
    }

    private static Map<String, String> parseArgs(String[] args) {
        Map<String, String> options = new LinkedHashMap<>();
        for (int i = 0; i < args.length; i++) {
            String key = args[i];
            if (!key.startsWith("--")) {
                throw new IllegalArgumentException("未知位置参数: " + key);
            }
            if (i + 1 >= args.length) {
                throw new IllegalArgumentException("参数缺少值: " + key);
            }
            options.put(key, args[++i]);
        }
        return options;
    }

    private static String requireOption(Map<String, String> options, String name) {
        String value = options.get(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("缺少必填参数: " + name);
        }
        return value.strip();
    }

    private static void ensureParentDirectory(Path path) throws IOException {
        Path parent = path.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("缺少 SHA-256 算法", e);
        }
    }
}
