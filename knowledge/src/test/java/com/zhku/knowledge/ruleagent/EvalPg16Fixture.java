package com.zhku.knowledge.ruleagent;

import static com.zhku.knowledge.retrieval.structured.StructuredHandbookIngestCli.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.zaxxer.hikari.HikariDataSource;
import com.zhku.knowledge.retrieval.EmbeddingClient;
import com.zhku.knowledge.retrieval.structured.AcademicLexicalTokenizer;
import com.zhku.knowledge.retrieval.structured.DashScopeEmbeddingConfig;
import com.zhku.knowledge.retrieval.structured.JdbcStructuredRuleIngestor;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.ChunkRole;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.StructuredRuleChunk;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.flywaydb.core.Flyway;

/** 仅由 eval_pg16_smoke.py 在新建随机库中调用，离线向量不会接触共享库。 */
public final class EvalPg16Fixture {
    private static String field(JsonNode node, String name) {
        return node.path(name).asText(null);
    }

    public static void main(String[] args) throws Exception {
        String url = System.getenv("ZHKU_DB_URL");
        if (!url.matches("jdbc:postgresql://127[.]0[.]0[.]1:[0-9]{5}/eval_s1_[0-9a-f]{16}")
                || url.contains(":54329/")) throw new IllegalArgumentException("仅限隔离库");
        var chunks = new ArrayList<StructuredRuleChunk>();
        for (String line : Files.readAllLines(Path.of(args[0]))) {
            var n = RuleAgentEvalBatchCli.JSON.readTree(line);
            String text = n.get("text").asText();
            String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
            if (!sha.equals(field(n, "contentChecksum"))) throw new IllegalArgumentException("切片摘要错误");
            chunks.add(new StructuredRuleChunk(field(n, "chunkId"), field(n, "parentChunkId"),
                    ChunkRole.valueOf(field(n, "chunkRole")), n.get("chunkIndex").asInt(),
                    field(n, "partTitle"), field(n, "chapterTitle"), field(n, "sectionTitle"),
                    field(n, "clauseId"), field(n, "hierarchyPath"),
                    n.path("pageStart").isNumber() ? n.get("pageStart").asInt() : null,
                    n.path("pageEnd").isNumber() ? n.get("pageEnd").asInt() : null,
                    field(n, "sourceLocator"), text, sha, AcademicLexicalTokenizer.toIndexableTokens(text)));
        }
        var doc = new StructuredRuleDocument(1, DEFAULT_DOC_FAMILY, DEFAULT_DOC_VERSION, DEFAULT_TITLE,
                DEFAULT_SOURCE_TYPE, DEFAULT_KNOWLEDGE_SCOPE, List.of("ALL"), StructuredRuleDocument.EffectiveStatus.ACTIVE,
                "2025版学生手册2025.9.2.pdf", EvalCorpus.HANDBOOK_SHA, DEFAULT_CHUNKING_VERSION, chunks);
        var offline = new EmbeddingClient() {
            public int dimensions() { return 1024; }
            public float[] embed(String text) {
                float[] vector = new float[1024];
                for (byte b : text.strip().getBytes(StandardCharsets.UTF_8)) vector[Byte.toUnsignedInt(b)]++;
                return vector;
            }
        };
        try (var source = new HikariDataSource()) {
            source.setJdbcUrl(url);
            source.setUsername(System.getenv("ZHKU_DB_USER"));
            source.setPassword(System.getenv("ZHKU_DB_PASSWORD"));
            try (var db = source.getConnection(); var statement = db.createStatement();
                 var rs = statement.executeQuery("SELECT current_setting('server_version_num')::int / 10000, "
                         + "(SELECT count(*) FROM pg_tables WHERE schemaname='public')")) {
                if (!rs.next() || rs.getInt(1) != 16 || rs.getInt(2) != 0) throw new IllegalStateException("必须为空库 PG16");
            }
            var migration = Flyway.configure().dataSource(source).locations("classpath:db/migration").load().migrate();
            if (!"34".equals(migration.targetSchemaVersion)) throw new IllegalStateException("迁移版本不匹配");
            var result = new JdbcStructuredRuleIngestor(source).ingest(doc, DEFAULT_PROFILE_ID, "offline",
                    DashScopeEmbeddingConfig.DEFAULT_MODEL, offline, JdbcStructuredRuleIngestor.VersionMode.COEXIST_BY_COHORT);
            System.out.printf("PG16 Flyway=%s chunks=%d indexed=%d%n", migration.targetSchemaVersion,
                    chunks.size(), result.indexedEntries());
        }
    }
}
