package com.zhku.knowledge.retrieval.structured;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhku.knowledge.retrieval.EmbeddingClient;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 生产入库专用的磁盘向量缓存包装器。
 *
 * <p>为什么只用于离线/一次性入库而不用于在线查询：
 * 全量 2025 手册含 1,200+ 叶子切片，按 {@code sha256(text.strip())} 落盘并每 20 批原子增量刷盘，
 * 可避免容器重建、网络抖动或重复入库时反复消耗 Embedding Token；在线问答检索仍直连实时客户端，
 * 不复用入库磁盘缓存。</p>
 */
public final class DiskEmbeddingCacheClient implements EmbeddingClient {

    private static final int FLUSH_INTERVAL_BATCHES = 20;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, float[]>> CACHE_MAP_TYPE = new TypeReference<>() { };

    public record Stats(
            String model,
            int dimensions,
            int batchSize,
            int totalRequested,
            int cacheHits,
            int cacheMisses,
            int apiBatches,
            int cachedVectorCount,
            String cacheFileName
    ) {
    }

    private final EmbeddingClient delegate;
    private final String modelName;
    private final Path cacheDir;
    private final Path cacheFile;
    private final int batchSize;
    private final long interBatchDelayMs;
    private final Map<String, float[]> vectorsByHash = new LinkedHashMap<>();

    private int totalRequested;
    private int cacheHits;
    private int cacheMisses;
    private int apiBatches;

    public DiskEmbeddingCacheClient(
            EmbeddingClient delegate,
            String modelName,
            Path cacheDir,
            int batchSize,
            long interBatchDelayMs
    ) throws IOException {
        this.delegate = Objects.requireNonNull(delegate, "delegate 不能为空");
        if (modelName == null || modelName.isBlank()) {
            throw new IllegalArgumentException("modelName 不能为空");
        }
        this.modelName = modelName.strip();
        this.cacheDir = Objects.requireNonNull(cacheDir, "cacheDir 不能为空").toAbsolutePath().normalize();
        if (batchSize < 1 || batchSize > 64) {
            throw new IllegalArgumentException("batchSize 必须位于 1..64: " + batchSize);
        }
        if (interBatchDelayMs < 0L) {
            throw new IllegalArgumentException("interBatchDelayMs 不能为负");
        }
        this.batchSize = batchSize;
        this.interBatchDelayMs = interBatchDelayMs;

        String safeModel = this.modelName.replaceAll("[^A-Za-z0-9._-]", "_");
        String fileName = "embeddings-" + safeModel + "-" + delegate.dimensions() + ".json";
        this.cacheFile = this.cacheDir.resolve(fileName);
        loadExisting();
    }

    public Path cacheFile() {
        return cacheFile;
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

        List<String> hashes = new ArrayList<>(texts.size());
        Map<String, String> missingByHash = new LinkedHashMap<>();
        Set<String> seenInRequest = new LinkedHashSet<>();

        for (String raw : texts) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("待向量化文本不能为空");
            }
            String clean = raw.strip();
            String hash = sha256(clean);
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

                List<float[]> batchVectors = delegate.embedAll(batchTexts);
                apiBatches++;
                batchesSinceFlush++;

                if (batchVectors == null || batchVectors.size() != slice.size()) {
                    throw new IllegalStateException("向量返回数量不匹配: expected=" + slice.size()
                            + ", actual=" + (batchVectors == null ? "null" : batchVectors.size()));
                }
                for (int i = 0; i < slice.size(); i++) {
                    float[] vec = batchVectors.get(i);
                    if (vec == null || vec.length != dimensions()) {
                        throw new IllegalStateException("向量维度不匹配: expected=" + dimensions());
                    }
                    vectorsByHash.put(slice.get(i).getKey(), vec.clone());
                }

                // 每 20 批原子增量落盘，防止外部网络中断导致前序向量丢失而重复计费。
                if (batchesSinceFlush >= FLUSH_INTERVAL_BATCHES) {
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
        }

        List<float[]> result = new ArrayList<>(hashes.size());
        for (String h : hashes) {
            result.add(vectorsByHash.get(h).clone());
        }
        return result;
    }

    public synchronized Stats stats() {
        return new Stats(
                modelName,
                dimensions(),
                batchSize,
                totalRequested,
                cacheHits,
                cacheMisses,
                apiBatches,
                vectorsByHash.size(),
                cacheFile.getFileName().toString()
        );
    }

    private void loadExisting() throws IOException {
        Files.createDirectories(cacheDir);
        if (!Files.isRegularFile(cacheFile)) {
            return;
        }
        Map<String, float[]> loaded;
        try {
            loaded = JSON.readValue(cacheFile.toFile(), CACHE_MAP_TYPE);
        } catch (IOException corrupt) {
            // 损坏的缓存文件显式失败，避免静默覆写掩盖磁盘或拷贝错误。
            throw new IllegalStateException("读取向量缓存文件失败（JSON 格式损坏）: " + cacheFile.getFileName(), corrupt);
        }
        if (loaded != null) {
            for (Map.Entry<String, float[]> entry : loaded.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null && entry.getValue().length == dimensions()) {
                    vectorsByHash.put(entry.getKey(), entry.getValue().clone());
                }
            }
        }
    }

    private void persistSafe() {
        try {
            Files.createDirectories(cacheDir);
            atomicWrite(cacheFile, JSON.writeValueAsBytes(vectorsByHash));
        } catch (IOException ex) {
            throw new IllegalStateException("写入向量缓存失败: " + cacheFile.getFileName(), ex);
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

    static String sha256(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("缺少 SHA-256 算法", ex);
        }
    }
}
