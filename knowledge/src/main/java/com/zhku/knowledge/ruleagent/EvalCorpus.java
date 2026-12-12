package com.zhku.knowledge.ruleagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.zhku.knowledge.retrieval.structured.AcademicLexicalTokenizer;
import com.zhku.knowledge.retrieval.structured.StructuredHandbookIngestCli;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Evidence;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;

/** 在调用模型前把离线锚点绑定到已发布的手册切片。题库标识不进入推理输入。 */
final class EvalCorpus {
    // 两套题目都引用同一份已核验原件；仅凭版本名无法识别换过原文的同名手册。
    static final String HANDBOOK_SHA = "dd036279ca21beea40351815d21d6d49f1037448a4df45c95e1eb2f8b199f653";

    // 召回按叶子建索引，引用则指向回溯后的父条款。只要求父条款本身有向量会误报缺失。
    private static final String CHUNKS = """
            WITH leaves AS (
                SELECT leaf.id, leaf.parent_chunk_id, leaf.source_id
                FROM retrieval_index_entry e
                JOIN retrieval_index_run r ON r.id = e.run_id AND r.profile_id = e.profile_id
                     AND r.chunking_version = e.chunking_version AND r.status = 'COMPLETED'
                JOIN knowledge_chunk leaf ON leaf.id = e.chunk_id AND leaf.effective_status = 'ACTIVE'
                     AND leaf.content_checksum = e.content_checksum
                WHERE e.profile_id = ? AND e.effective_status = 'ACTIVE'
                  AND CASE WHEN ? = 1024 THEN e.embedding_1024 IS NOT NULL ELSE e.embedding IS NOT NULL END
            ), indexed AS (
                SELECT id, source_id FROM leaves
                UNION SELECT parent_chunk_id, source_id FROM leaves WHERE parent_chunk_id IS NOT NULL
            )
            SELECT c.id, c.parent_chunk_id, c.source_id, s.content_checksum AS source_hash, c.doc_version,
                   c.source_locator, c.hierarchy_path, c.content_checksum, c.chunk_index,
                   COALESCE(c.generation_content, c.content) AS body, i.id IS NOT NULL AS indexed,
                   c.doc_family_id, c.applicable_cohorts::text AS cohorts, c.retrieval_text, c.chunk_role
            FROM knowledge_chunk c
            JOIN knowledge_source s ON s.id = c.source_id AND s.doc_version = c.doc_version
            LEFT JOIN indexed i ON i.id = c.id AND i.source_id = c.source_id
            WHERE c.effective_status = 'ACTIVE' AND s.effective_status = 'ACTIVE'
              AND s.publication_status = 'PUBLISHED' AND s.visibility_scope = 'STUDENT_VISIBLE'
              AND s.sharing_rights_confirmed = TRUE
            ORDER BY s.content_checksum, c.chunk_index, c.id
            """;

    record Chunk(UUID id, UUID source, String sourceHash, String version, String locator, String path,
                 String checksum, String body, boolean indexed, UUID parentId) {
        boolean handbook() {
            return HANDBOOK_SHA.equals(sourceHash) && StructuredHandbookIngestCli.DEFAULT_DOC_VERSION.equals(version);
        }
    }

    private record Child(String key, int start, int end) {}
    private final Map<UUID, List<Child>> childAnchors = new HashMap<>();
    private final Map<UUID, Chunk> chunks = new HashMap<>();
    private final Map<UUID, String> keys = new HashMap<>();
    private final List<Map<String, String>> errors = new ArrayList<>();
    private final String corpusHash;

    static EvalCorpus load(DataSource dataSource, RuleAgentTraceInspectCli.Settings settings, List<JsonNode> cases)
            throws SQLException {
        List<Chunk> rows = new ArrayList<>();
        var digest = new StringBuilder();
        try (var db = dataSource.getConnection()) {
            checkProfile(db, settings);
            try (var ps = db.prepareStatement(CHUNKS)) {
                ps.setString(1, settings.profileId());
                ps.setInt(2, settings.embedding().dimensions());
                ps.setQueryTimeout(15);
                try (var rs = ps.executeQuery()) {
                    while (rs.next()) {
                        var chunk = new Chunk(rs.getObject("id", UUID.class), rs.getObject("source_id", UUID.class),
                                rs.getString("source_hash"), rs.getString("doc_version"), rs.getString("source_locator"),
                                rs.getString("hierarchy_path"), rs.getString("content_checksum"),
                                rs.getString("body"), rs.getBoolean("indexed"),
                                rs.getObject("parent_chunk_id", UUID.class));
                        rows.add(chunk);
                        // 叶子及未命中的可见资料也会影响召回，语料指纹不得只覆盖题目的目标条款。
                        digest.append(String.join("\0", chunk.sourceHash(), chunk.version(), chunk.path(),
                                chunk.checksum(), chunk.locator(), Boolean.toString(chunk.indexed()),
                                rs.getString("chunk_index"), rs.getString("doc_family_id"), rs.getString("cohorts"),
                                rs.getString("chunk_role"), sha(rs.getString("retrieval_text") == null
                                        ? "" : rs.getString("retrieval_text")))).append('\n');
                    }
                }
            }
        }
        return new EvalCorpus(rows, cases, sha(digest.toString()));
    }

    private static void checkProfile(Connection db, RuleAgentTraceInspectCli.Settings settings) throws SQLException {
        try (var ps = db.prepareStatement("""
                SELECT current_setting('transaction_read_only') AS read_only, model, dimensions
                FROM embedding_profile WHERE profile_id = ? AND status = 'ACTIVE'
                """)) {
            ps.setString(1, settings.profileId());
            ps.setQueryTimeout(5);
            try (var rs = ps.executeQuery()) {
                if (!rs.next() || !settings.embedding().model().equals(rs.getString("model"))
                        || settings.embedding().dimensions() != rs.getInt("dimensions")) {
                    throw new IllegalArgumentException("EMBEDDING_PROFILE_MISMATCH");
                }
                if (!db.isReadOnly() || !"on".equals(rs.getString("read_only"))) {
                    throw new IllegalArgumentException("DB_NOT_READ_ONLY");
                }
            }
        }
    }

    EvalCorpus(List<Chunk> rows, List<JsonNode> cases, String corpusHash) {
        this.corpusHash = corpusHash;
        for (var row : rows) {
            if (!sha(row.body()).equals(row.checksum())) {
                throw new IllegalArgumentException("CORPUS_CHECKSUM_MISMATCH");
            }
            chunks.put(row.id(), row);
        }
        if (rows.stream().noneMatch(c -> c.handbook() && c.indexed())) {
            throw new IllegalArgumentException("HANDBOOK_INDEX_UNAVAILABLE");
        }
        Map<String, UUID> bindings = new HashMap<>();
        for (var item : cases) {
            for (var anchor : item.path("anchors")) {
                String key = anchor.path("key").asText("");
                String error = bind(anchor, key, bindings);
                if (error != null) {
                    errors.add(Map.of("caseId", item.path("caseId").asText(), "key", key, "code", error));
                }
            }
        }
    }

    private String bind(JsonNode anchor, String key, Map<String, UUID> bindings) {
        String text = anchor.path("text").asText("");
        String checksum = anchor.path("checksum").asText("");
        String path = anchor.path("hierarchyPath").asText("");
        boolean dev = key.matches("handbook-2025-article-[0-9]+");
        if (dev) {
            if (!checksum.matches("[0-9a-f]{64}") || !text.isBlank() && !sha(text).equals(checksum)) {
                return "ANCHOR_CHECKSUM_MISMATCH";
            }
        } else if (!key.matches("clause-[0-9]+(-child-[0-9]+)?") || text.isBlank() || path.isBlank()
                || !validSentences(anchor, text)) {
            return "ANCHOR_SENTENCE_MISMATCH";
        }
        String expected = compact(text);
        var matches = chunks.values().stream().filter(Chunk::handbook).filter(c -> {
            if (!dev) {
                return path.equals(c.path()) && text.equals(c.body())
                        && key.contains("-child-") == (c.parentId() != null);
            }
            // B03 的 PDF 断行、全角空白和结构化切片不同，先校验 B03 原始摘要才允许消除排版差异。
            return c.parentId() == null && c.path() != null
                    && c.path().startsWith("仲恺农业工程学院选修课程管理办法 > ")
                    && (path.isBlank() || path.startsWith("仲恺农业工程学院选修课程管理办法 > "))
                    && (checksum.equals(c.checksum()) || !expected.isEmpty() && expected.equals(compact(c.body())));
        }).toList();
        if (matches.isEmpty()) return "ANCHOR_NOT_FOUND";
        if (matches.size() != 1) return "ANCHOR_AMBIGUOUS";
        Chunk chunk = matches.getFirst();
        if (!chunk.indexed()) return "ANCHOR_NOT_INDEXED";
        if (!key.equals(keys.getOrDefault(chunk.id(), key))
                || !chunk.id().equals(bindings.getOrDefault(key, chunk.id()))) return "ANCHOR_KEY_CONFLICT";
        if (chunk.parentId() != null && !keys.containsKey(chunk.id())) {
            var parent = chunks.get(chunk.parentId());
            if (parent == null || !parent.indexed() || !parent.source().equals(chunk.source())
                    || !chunk.path().equals(parent.path())) return "ANCHOR_PARENT_MISMATCH";
            // 子块由分句重组而来，前缀并非父条款原文。去除前缀、排版差异后再定位唯一跨度。
            String prefix = "[" + chunk.path() + "] ";
            String childText = compact(text.startsWith(prefix) ? text.substring(prefix.length()) : text);
            String full = compact(parent.body());
            int start = full.indexOf(childText);
            if (childText.isEmpty() || start < 0 || start != full.lastIndexOf(childText)) {
                return "ANCHOR_PARENT_MISMATCH";
            }
            childAnchors.computeIfAbsent(parent.id(), ignored -> new ArrayList<>())
                    .add(new Child(key, start, start + childText.length()));
        }
        keys.put(chunk.id(), key);
        bindings.put(key, chunk.id());
        return null;
    }

    private static boolean validSentences(JsonNode anchor, String text) {
        var sentences = anchor.path("sentences");
        var indices = anchor.path("sentenceIndices");
        if (!sentences.isArray() || !indices.isArray() || indices.isEmpty()) return false;
        List<String> split = Arrays.stream(text.split("\\R|(?<=[。！？])"))
                .map(String::strip).filter(s -> !s.isEmpty()).toList();
        if (split.size() != sentences.size()) return false;
        for (int i = 0; i < split.size(); i++) {
            if (!split.get(i).equals(sentences.get(i).textValue())) return false;
        }
        for (var index : indices) {
            if (!index.isIntegralNumber() || !index.canConvertToInt()
                    || index.intValue() < 0 || index.intValue() >= split.size()) return false;
        }
        return true;
    }

    String corpusHash() { return corpusHash; }
    List<Map<String, String>> unmapped() { return List.copyOf(errors); }
    String key(UUID chunkId) { return keys.getOrDefault(chunkId, chunkId.toString()); }
    List<String> keys(UUID chunkId) {
        var children = childAnchors.get(chunkId);
        if (children == null) return List.of(key(chunkId));
        var result = new ArrayList<String>();
        if (keys.containsKey(chunkId)) result.add(keys.get(chunkId));
        children.stream().sorted(java.util.Comparator.comparingInt(Child::start)).map(Child::key).forEach(result::add);
        return List.copyOf(result);
    }

    String citationKey(Evidence proof) {
        var id = proof.chunkId();
        var children = childAnchors.get(id);
        if (children == null || !valid(proof)) return key(id);
        int start = compact(chunks.get(id).body().substring(0, (int) proof.startInclusive())).length();
        int end = start + compact(proof.quote()).length();
        return children.stream().filter(c -> c.start() < end && c.end() > start)
                .min(java.util.Comparator.comparingInt(Child::start)).map(Child::key).orElse(key(id));
    }

    String locator(UUID chunkId) {
        Chunk chunk = chunks.get(chunkId);
        return chunk == null ? "" : chunk.locator();
    }

    boolean valid(Evidence proof) {
        var chunk = chunks.get(proof.chunkId());
        return chunk != null && chunk.indexed() && chunk.handbook() && chunk.source().equals(proof.sourceId())
                && chunk.checksum().equals(proof.checksum()) && chunk.version().equals(proof.revision())
                && proof.endExclusive() <= chunk.body().length()
                && chunk.body().substring((int) proof.startInclusive(), (int) proof.endExclusive()).equals(proof.quote());
    }

    private static String compact(String text) {
        return AcademicLexicalTokenizer.normalizeText(text).replaceAll("(?U)\\s+", "");
    }

    private static String sha(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
