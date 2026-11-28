package com.zhku.knowledge.ruleagent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zhku.knowledge.retrieval.EmbeddingClient;
import com.zhku.knowledge.retrieval.structured.DashScopeHttpEmbeddingClient;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 仅用于全量压测与 HTTP 联调入库阶段的磁盘向量缓存包装器（绝不纳入生产包、绝不提交进 Git）。
 *
 * <p>为什么只包裹入库而不包裹查询：
 * <ul>
 *   <li>1,233 条叶子切片在首次真实调用百炼 {@code qwen3.7-text-embedding-flash} 后，
 *       将向量按 {@code sha256(text.strip())} 落盘至 {@code /tmp/pr4-full-handbook-vectors/}，
 *       避免调优重跑或紧接着的 HTTP 联调重复烧 Embedding Token；</li>
 *   <li>检索侧仍直接持有未缓存的原始 {@link DashScopeHttpEmbeddingClient}，
 *       确保所有查询延迟与 Token 消耗均为 100% 真实公网在线实测。</li>
 * </ul>
 */
public final class FullHandbookVectorCacheEmbeddingClient implements EmbeddingClient {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ObjectMapper PRETTY_JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final TypeReference<Map<String, float[]>> CACHE_MAP_TYPE = new TypeReference<>() { };

    public record Stats(
            String model,
            int dimensions,
            int batchSize,
            int totalRequested,
            int cacheHits,
            int cacheMisses,
            int apiBatches,
            int totalEmbeddingTokens,
            long embeddingElapsedMs,
            int cachedVectorCount,
            boolean cacheReused,
            String cacheFileName,
            String generatedAt
    ) {
    }

    private final DashScopeHttpEmbeddingClient delegate;
    private final Path cacheDir;
    private final Path cacheFile;
    private final Path statsFile;
    private final int batchSize;
    private final long interBatchDelayMs;
    private final Map<String, float[]> vectorsByHash = new LinkedHashMap<>();

    private int totalRequested;
    private int cacheHits;
    private int cacheMisses;
    private int apiBatches;
    private long embeddingElapsedMs;
    private int sessionTokens;
    private Stats previousRecordedStats;

    public FullHandbookVectorCacheEmbeddingClient(
            DashScopeHttpEmbeddingClient delegate,
            Path cacheDir,
            int batchSize,
            long interBatchDelayMs
    ) throws IOException {
        this.delegate = Objects.requireNonNull(delegate, "delegate 不能为空");
        this.cacheDir = Objects.requireNonNull(cacheDir, "cacheDir 不能为空").toAbsolutePath().normalize();
        if (batchSize < 1 || batchSize > 64) {
            throw new IllegalArgumentException("batchSize 必须位于 1..64: " + batchSize);
        }
        this.batchSize = batchSize;
        this.interBatchDelayMs = Math.max(0L, interBatchDelayMs);

        String safeModel = delegate.model().replaceAll("[^A-Za-z0-9._-]", "_");
        String fileName = "embeddings-" + safeModel + "-" + delegate.dimensions() + ".json";
        this.cacheFile = this.cacheDir.resolve(fileName);
        this.statsFile = this.cacheDir.resolve("ingest-stats-" + safeModel + "-" + delegate.dimensions() + ".json");
        loadExisting();
    }

    public static Path resolveDefaultCacheDir() {
        String configured = System.getProperty("zhku.vector.cacheDir", "/tmp/pr4-full-handbook-vectors");
        return Path.of(configured).toAbsolutePath().normalize();
    }

    @Override
    public int dimensions() {
        return delegate.dimensions();
    }

    @Override
    public float[] embed(String text) {
        return embedAll(List.of(text)).getFirst();
    }

    @Override
    public synchronized List<float[]> embedAll(List<String> texts) {
        Objects.requireNonNull(texts, "texts 不能为空");
        if (texts.isEmpty()) {
            return List.of();
        }

        List<String> normalized = new ArrayList<>(texts.size());
        List<String> hashes = new ArrayList<>(texts.size());
        Map<String, String> missingByHash = new LinkedHashMap<>();
        Set<String> seenInRequest = new LinkedHashSet<>();

        for (String raw : texts) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("待向量化文本不能为空");
            }
            String clean = raw.strip();
            String hash = sha256(clean);
            normalized.add(clean);
            hashes.add(hash);
            totalRequested++;
            if (vectorsByHash.containsKey(hash)) {
                cacheHits++;
            } else {
                cacheMisses++;
                if (seenInRequest.add(hash)) {
                    missingByHash.put(hash, clean);
                }
            }
        }

        if (!missingByHash.isEmpty()) {
            List<Map.Entry<String, String>> missingEntries = new ArrayList<>(missingByHash.entrySet());
            int batchesSinceFlush = 0;
            for (int from = 0; from < missingEntries.size(); from += batchSize) {
                int to = Math.min(missingEntries.size(), from + batchSize);
                List<Map.Entry<String, String>> slice = missingEntries.subList(from, to);
                List<String> batchTexts = slice.stream().map(Map.Entry::getValue).toList();

                int tokensBefore = delegate.cumulativeTotalTokens();
                long startedNs = System.nanoTime();
                List<float[]> batchVectors = delegate.embedAll(batchTexts);
                embeddingElapsedMs += Math.max(0L, (System.nanoTime() - startedNs) / 1_000_000L);
                sessionTokens += Math.max(0, delegate.cumulativeTotalTokens() - tokensBefore);
                apiBatches++;
                batchesSinceFlush++;

                if (batchVectors.size() != slice.size()) {
                    throw new IllegalStateException("向量返回数量不匹配: expected=" + slice.size()
                            + ", actual=" + batchVectors.size());
                }
                for (int i = 0; i < slice.size(); i++) {
                    float[] vec = batchVectors.get(i);
                    if (vec == null || vec.length != dimensions()) {
                        throw new IllegalStateException("向量维度不匹配: expected=" + dimensions());
                    }
                    vectorsByHash.put(slice.get(i).getKey(), vec);
                }

                // 每 20 批（200 条）做一次增量落盘，防止网络抖动中断导致重复烧 Token。
                if (batchesSinceFlush >= 20) {
                    persistSafe();
                    batchesSinceFlush = 0;
                }
                if (interBatchDelayMs > 0L && to < missingEntries.size()) {
                    try {
                        Thread.sleep(interBatchDelayMs);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("向量化批间节流等待被中断", interrupted);
                    }
                }
            }
            persistSafe();
        } else {
            persistStatsSafe();
        }

        List<float[]> result = new ArrayList<>(hashes.size());
        for (String h : hashes) {
            result.add(vectorsByHash.get(h).clone());
        }
        return result;
    }

    public synchronized Stats stats() {
        boolean reused = apiBatches == 0 && cacheHits > 0 && previousRecordedStats != null;
        int effectiveTokens = sessionTokens > 0
                ? sessionTokens
                : (previousRecordedStats != null ? previousRecordedStats.totalEmbeddingTokens() : 0);
        int effectiveBatches = apiBatches > 0
                ? apiBatches
                : (previousRecordedStats != null ? previousRecordedStats.apiBatches() : 0);
        long effectiveElapsed = embeddingElapsedMs > 0L
                ? embeddingElapsedMs
                : (previousRecordedStats != null ? previousRecordedStats.embeddingElapsedMs() : 0L);

        return new Stats(
                delegate.model(),
                delegate.dimensions(),
                batchSize,
                totalRequested,
                cacheHits,
                cacheMisses,
                effectiveBatches,
                effectiveTokens,
                effectiveElapsed,
                vectorsByHash.size(),
                reused,
                cacheFile.getFileName().toString(),
                Instant.now().toString()
        );
    }

    private void loadExisting() throws IOException {
        Files.createDirectories(cacheDir);
        if (Files.isRegularFile(cacheFile)) {
            Map<String, float[]> loaded = JSON.readValue(cacheFile.toFile(), CACHE_MAP_TYPE);
            if (loaded != null) {
                for (Map.Entry<String, float[]> e : loaded.entrySet()) {
                    if (e.getValue() != null && e.getValue().length == dimensions()) {
                        vectorsByHash.put(e.getKey(), e.getValue());
                    }
                }
            }
        }
        if (Files.isRegularFile(statsFile)) {
            try {
                previousRecordedStats = JSON.readValue(statsFile.toFile(), Stats.class);
            } catch (IOException ignored) {
                previousRecordedStats = null;
            }
        }
    }

    private void persistSafe() {
        try {
            Files.createDirectories(cacheDir);
            atomicWrite(cacheFile, JSON.writeValueAsBytes(vectorsByHash));
            persistStatsSafe();
        } catch (IOException ex) {
            throw new IllegalStateException("写入向量缓存失败: " + cacheFile, ex);
        }
    }

    private void persistStatsSafe() {
        try {
            Files.createDirectories(cacheDir);
            Stats current = stats();
            byte[] bytes = (PRETTY_JSON.writeValueAsString(current).replace("\r\n", "\n") + "\n")
                    .getBytes(StandardCharsets.UTF_8);
            atomicWrite(statsFile, bytes);
        } catch (IOException ex) {
            throw new IllegalStateException("写入向量缓存统计失败: " + statsFile, ex);
        }
    }

    private static void atomicWrite(Path target, byte[] bytes) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.write(tmp, bytes);
        try {
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException fallback) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String sha256(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("缺少 SHA-256", ex);
        }
    }
}
