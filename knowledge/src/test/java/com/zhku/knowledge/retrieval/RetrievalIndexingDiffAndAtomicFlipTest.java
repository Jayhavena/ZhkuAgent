package com.zhku.knowledge.retrieval;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 增量索引与"先建索引、后原子翻牌"的服务层契约测试（离线层，不依赖数据库）。
 *
 * <p>这里用一个与 {@link JdbcRetrievalIndexRepository} 同语义的内存仓储，把三件容易退化的
 * 行为钉死：① 未变化批次重跑不得再花模型调用；② 跨切分版本只对变化内容补算向量；
 * ③ 失败或内容漂移必须先标 FAILED 且绝不调用激活事务，避免"看不见的半成品"被检索到。</p>
 */
class RetrievalIndexingDiffAndAtomicFlipTest {

    private static final String PROFILE = "diff-profile";
    private static final String MODEL = "diff-model";
    private static final int DIMENSIONS = 3;
    private static final String SCOPE = "PUBLIC_ELECTIVE_CREDIT_LIMIT";
    private static final String SOURCE_VERSION = "学生手册 2026 版";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-09-17T00:00:00Z"), ZoneOffset.UTC);

    @Test
    void unchangedBatchIsFullyReusedOnSecondRun() {
        InMemoryRetrievalIndexRepository repository = new InMemoryRetrievalIndexRepository();
        repository.setChunks(List.of(
                publishedChunk(0, "第一条 每学期公共选修课最高修读四学分。", checksum('a')),
                publishedChunk(1, "第二条 公共选修课不办理缓考，不及格者应当重修。", checksum('b')),
                publishedChunk(2, "第三条 公共选修课成绩计入平均学分绩点。", checksum('c'))));
        StubEmbeddingClient embedding = new StubEmbeddingClient(DIMENSIONS);
        RetrievalIndexingService service = service(repository, embedding);

        IndexRunResult first = service.indexProfile(PROFILE, "v1", SCOPE);
        IndexRunResult second = service.indexProfile(PROFILE, "v1", SCOPE);

        assertThat(first.indexedEntries()).isEqualTo(3);
        assertThat(first.candidateChunks()).isEqualTo(3);
        assertThat(second.indexedEntries()).isZero();
        assertThat(second.candidateChunks()).isEqualTo(3);
        // 第二次运行的 embed 调用数必须保持 3：命中同哈希条目时不能再花一次模型调用。
        assertThat(embedding.calls).hasSize(3);
        assertThat(repository.completedRunCalls).hasSize(2);
    }

    @Test
    void newChunkingVersionOnlyEmbedsTheChangedChunk() {
        InMemoryRetrievalIndexRepository repository = new InMemoryRetrievalIndexRepository();
        repository.setChunks(List.of(
                publishedChunk(0, "第一条 每学期公共选修课最高修读四学分。", checksum('a')),
                publishedChunk(1, "第二条 公共选修课不办理缓考，不及格者应当重修。", checksum('b')),
                publishedChunk(2, "第三条 公共选修课成绩计入平均学分绩点。", checksum('c'))));
        StubEmbeddingClient embedding = new StubEmbeddingClient(DIMENSIONS);
        RetrievalIndexingService service = service(repository, embedding);
        service.indexProfile(PROFILE, "v1", SCOPE);
        embedding.calls.clear();

        String changedContent = "第三条 公共选修课成绩计入平均学分绩点，并纳入学期学业预警核算。";
        repository.setChunks(List.of(
                publishedChunk(0, "第一条 每学期公共选修课最高修读四学分。", checksum('a')),
                publishedChunk(1, "第二条 公共选修课不办理缓考，不及格者应当重修。", checksum('b')),
                publishedChunk(2, changedContent, checksum('d'))));

        IndexRunResult second = service.indexProfile(PROFILE, "v2", SCOPE);

        // 新切分版本下三条都是"新条目"，但 C1/C2 校验和未变，可按 (checksum, model) 复用旧向量。
        assertThat(second.indexedEntries()).isEqualTo(3);
        assertThat(embedding.calls).containsExactly(changedContent);
    }

    @Test
    void identicalChecksumsInsideOneBatchAreEmbeddedOnlyOnce() {
        InMemoryRetrievalIndexRepository repository = new InMemoryRetrievalIndexRepository();
        String content = "第一条 每学期公共选修课最高修读四学分。";
        repository.setChunks(List.of(
                publishedChunk(0, content, checksum('a')),
                publishedChunk(1, content, checksum('a'))));
        StubEmbeddingClient embedding = new StubEmbeddingClient(DIMENSIONS);
        RetrievalIndexingService service = service(repository, embedding);

        IndexRunResult result = service.indexProfile(PROFILE, "v1", SCOPE);

        assertThat(result.indexedEntries()).isEqualTo(2);
        assertThat(embedding.calls).containsExactly(content);
    }

    @Test
    void contentDriftOnSameChunkingVersionFailsBeforeAnyEmbeddingCall() {
        InMemoryRetrievalIndexRepository repository = new InMemoryRetrievalIndexRepository();
        UUID chunkId = publishedChunk(0, "旧内容", checksum('a')).chunkId();
        repository.setChunks(List.of(publishedChunk(chunkId, 0, "旧内容", checksum('a'))));
        StubEmbeddingClient embedding = new StubEmbeddingClient(DIMENSIONS);
        RetrievalIndexingService service = service(repository, embedding);
        service.indexProfile(PROFILE, "v1", SCOPE);
        embedding.calls.clear();
        repository.clearCallLog();

        // 同一 (profileId, chunkId, chunkingVersion) 内容变化必须新建切分版本，不能静默覆盖旧向量。
        repository.setChunks(List.of(publishedChunk(chunkId, 0, "新内容", checksum('b'))));

        assertThatIllegalStateException()
                .isThrownBy(() -> service.indexProfile(PROFILE, "v1", SCOPE))
                .withMessageContaining("片段内容已变化");

        // 漂移应在预检查阶段拦下：既没有新 embed 调用，也没有留下本轮条目。
        assertThat(embedding.calls).isEmpty();
        assertThat(repository.failedRunCalls).hasSize(1);
        assertThat(repository.completedRunCalls).isEmpty();
        assertThat(repository.entryCount()).isEqualTo(1);
    }

    @Test
    void eligibilityFilterRejectsIndexingExceptForStagingWithStudentVisibilityAndRights() {
        RetrievalEligibilityFilter filter = new RetrievalEligibilityFilter(CLOCK);
        SourceEligibilitySnapshot indexing = new SourceEligibilitySnapshot(
                UUID.randomUUID(), "INDEXING", "INTERNAL_ONLY", true, false, SCOPE, null, null);
        SourceEligibilitySnapshot indexingWithoutRights = new SourceEligibilitySnapshot(
                UUID.randomUUID(), "INDEXING", "INTERNAL_ONLY", false, false, SCOPE, null, null);

        // 正式召回口径：INDEXING 一律不可见，避免待发布资料被线上检索提前读到。
        assertThat(filter.evaluate(indexing, SCOPE).eligible()).isFalse();

        // 索引准入口径：只有目标可见范围为学生可见且分享权利已确认时才允许暂存索引。
        assertThat(filter.evaluateForStagingIndex(indexing, SCOPE, "STUDENT_VISIBLE").eligible()).isTrue();
        assertThat(filter.evaluateForStagingIndex(indexing, SCOPE, "INTERNAL_ONLY").eligible()).isFalse();
        assertThat(filter.evaluateForStagingIndex(indexingWithoutRights, SCOPE, "STUDENT_VISIBLE").eligible())
                .isFalse();
    }

    @Test
    void cliOnlyAcceptsExplicitActivateIndexingFlagAsFourthArgument() {
        IndexPublishedKnowledgeCli.Options legacy = IndexPublishedKnowledgeCli.parseArguments(new String[]{
                "--live", "--scope=PUBLIC_ELECTIVE_CREDIT_LIMIT", "--chunking-version=fact-aware-v1"});
        IndexPublishedKnowledgeCli.Options activating = IndexPublishedKnowledgeCli.parseArguments(new String[]{
                "--live", "--scope=PUBLIC_ELECTIVE_CREDIT_LIMIT", "--chunking-version=fact-aware-v1",
                "--activate-indexing"});

        assertThat(legacy.activateIndexing()).isFalse();
        assertThat(legacy.scope()).isEqualTo("PUBLIC_ELECTIVE_CREDIT_LIMIT");
        assertThat(legacy.chunkingVersion()).isEqualTo("fact-aware-v1");
        assertThat(activating.activateIndexing()).isTrue();

        assertThatIllegalArgumentException().isThrownBy(() -> IndexPublishedKnowledgeCli.parseArguments(new String[]{
                "--live", "--scope=PUBLIC_ELECTIVE_CREDIT_LIMIT", "--chunking-version=fact-aware-v1",
                "--activate"}));
    }

    @Test
    void differentProvidersWithSameModelNameNeverCrossReuseVectors() {
        InMemoryRetrievalIndexRepository repository = new InMemoryRetrievalIndexRepository();
        repository.registerProfile(new EmbeddingProfile(
                "provider-a-profile", "provider-a", MODEL, DIMENSIONS, ProfileStatus.ACTIVE));
        repository.registerProfile(new EmbeddingProfile(
                "provider-b-profile", "provider-b", MODEL, DIMENSIONS, ProfileStatus.BUILDING));
        String text = "第一条 不同供应商同名模型向量空间不可混用。";
        repository.setChunks(List.of(publishedChunk(0, text, checksum('e'))));

        StubEmbeddingClient embeddingA = new StubEmbeddingClient(DIMENSIONS);
        new RetrievalIndexingService(repository, embeddingA, new RetrievalEligibilityFilter(CLOCK))
                .indexProfile("provider-a-profile", "v1", SCOPE);
        assertThat(embeddingA.calls).containsExactly(text);

        StubEmbeddingClient embeddingB = new StubEmbeddingClient(DIMENSIONS);
        IndexRunResult resultB = new RetrievalIndexingService(repository, embeddingB, new RetrievalEligibilityFilter(CLOCK))
                .indexProfile("provider-b-profile", "v1", SCOPE);
        assertThat(resultB.indexedEntries()).isEqualTo(1);
        assertThat(embeddingB.calls).containsExactly(text);
    }

    @Test
    void embeddingFailureMarksRunFailedAndNeverActivatesSources() {
        InMemoryRetrievalIndexRepository repository = new InMemoryRetrievalIndexRepository();
        repository.setChunks(List.of(
                stagingChunk(0, "内容一", checksum('c')),
                stagingChunk(1, "内容二", checksum('d'))));
        StubEmbeddingClient embedding = new StubEmbeddingClient(DIMENSIONS);
        embedding.failOn("内容二");
        RetrievalIndexingService service = service(repository, embedding);

        assertThatThrownBy(() -> service.indexAndActivatePendingSources(PROFILE, "v1", SCOPE, true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("simulated embed failure");

        // 失败必须留痕并清理本轮半成品；激活事务一次都不能被调用。
        assertThat(repository.failedRunCalls).hasSize(1);
        assertThat(repository.failedRunCalls.get(0)).isEqualTo(repository.startedRuns.get(0));
        assertThat(repository.activatedRunCalls).isEmpty();
        assertThat(repository.completedRunCalls).isEmpty();
        assertThat(repository.entryCount()).isZero();
    }

    private static RetrievalIndexingService service(
            InMemoryRetrievalIndexRepository repository, EmbeddingClient embedding) {
        repository.registerProfile(new EmbeddingProfile(
                PROFILE, "stub-provider", MODEL, DIMENSIONS, ProfileStatus.BUILDING));
        return new RetrievalIndexingService(repository, embedding, new RetrievalEligibilityFilter(CLOCK));
    }

    private static IndexableChunk publishedChunk(int index, String content, String checksum) {
        return publishedChunk(UUID.nameUUIDFromBytes(("chunk-" + index).getBytes()), index, content, checksum);
    }

    private static IndexableChunk publishedChunk(UUID chunkId, int index, String content, String checksum) {
        return new IndexableChunk(chunkId, content, checksum, SOURCE_VERSION,
                new SourceEligibilitySnapshot(UUID.nameUUIDFromBytes("source".getBytes()),
                        "PUBLISHED", "STUDENT_VISIBLE", true, false, SCOPE, null, null));
    }

    private static IndexableChunk stagingChunk(int index, String content, String checksum) {
        return new IndexableChunk(UUID.nameUUIDFromBytes(("staging-" + index).getBytes()), content, checksum,
                SOURCE_VERSION,
                new SourceEligibilitySnapshot(UUID.nameUUIDFromBytes("staging-source".getBytes()),
                        "INDEXING", "INTERNAL_ONLY", true, false, SCOPE, null, null),
                "STUDENT_VISIBLE");
    }

    private static String checksum(char value) {
        return String.valueOf(value).repeat(64);
    }

    /** 只记录调用次数的确定性 embedding：断言的是"花了几次模型调用"，不是向量质量。 */
    private static final class StubEmbeddingClient implements EmbeddingClient {

        private final int dimensions;
        private final List<String> calls = new ArrayList<>();
        private final Set<String> failingTexts = new HashSet<>();

        private StubEmbeddingClient(int dimensions) {
            this.dimensions = dimensions;
        }

        private void failOn(String text) {
            failingTexts.add(text);
        }

        @Override
        public float[] embed(String text) {
            calls.add(text);
            if (failingTexts.contains(text)) {
                throw new IllegalStateException("simulated embed failure");
            }
            float[] vector = new float[dimensions];
            for (int i = 0; i < dimensions; i++) {
                vector[i] = text.hashCode() + i + 1;
            }
            return vector;
        }

        @Override
        public int dimensions() {
            return dimensions;
        }
    }

    /**
     * 与 JDBC 仓储语义对齐的内存实现：条目按 (profile, chunk, chunkingVersion) 唯一；
     * 只有 COMPLETED 运行的条目可被复用/视为已存在；失败运行按 run 清理。
     */
    private static final class InMemoryRetrievalIndexRepository implements RetrievalIndexRepository {

        private final Map<String, EmbeddingProfile> profiles = new LinkedHashMap<>();
        private final Map<UUID, String> runStatus = new LinkedHashMap<>();
        private final Map<UUID, List<EntryKey>> entriesByRun = new LinkedHashMap<>();
        private final Map<EntryKey, StoredEntry> entries = new LinkedHashMap<>();
        private final List<UUID> startedRuns = new ArrayList<>();
        private final List<UUID> failedRunCalls = new ArrayList<>();
        private final List<UUID> completedRunCalls = new ArrayList<>();
        private final List<UUID> activatedRunCalls = new ArrayList<>();
        private List<IndexableChunk> chunks = List.of();

        private void setChunks(List<IndexableChunk> chunks) {
            this.chunks = List.copyOf(chunks);
        }

        private void clearCallLog() {
            failedRunCalls.clear();
            completedRunCalls.clear();
            activatedRunCalls.clear();
        }

        private int entryCount() {
            return entries.size();
        }

        @Override
        public void registerProfile(EmbeddingProfile profile) {
            profiles.putIfAbsent(profile.profileId(), profile);
        }

        @Override
        public Optional<EmbeddingProfile> findProfile(String profileId) {
            return Optional.ofNullable(profiles.get(profileId));
        }

        @Override
        public UUID startRun(String profileId, String chunkingVersion) {
            UUID runId = UUID.randomUUID();
            runStatus.put(runId, "RUNNING");
            entriesByRun.put(runId, new ArrayList<>());
            startedRuns.add(runId);
            return runId;
        }

        @Override
        public boolean appendEntry(UUID runId, String profileId, IndexableChunk chunk,
                                   String chunkingVersion, float[] embedding) {
            EntryKey key = new EntryKey(profileId, chunk.chunkId(), chunkingVersion);
            StoredEntry existing = entries.get(key);
            if (existing == null) {
                entries.put(key, new StoredEntry(profileId, runId, chunk.sourceVersion(),
                        chunk.contentChecksum(), embedding.clone()));
                entriesByRun.computeIfAbsent(runId, ignored -> new ArrayList<>()).add(key);
                return true;
            }
            if (existing.sourceVersion().equals(chunk.sourceVersion())
                    && existing.contentChecksum().equals(chunk.contentChecksum())) {
                // 与 JDBC 一致：已完成运行的完全相同条目直接跳过；仍在运行的他人条目不能视为本轮完成。
                if ("COMPLETED".equals(runStatus.get(existing.runId()))
                        || existing.runId().equals(runId)) {
                    return false;
                }
                throw new IllegalStateException("片段正在由另一轮索引写入，请待其结束后重试");
            }
            throw new IllegalStateException("同一 profile/切分版本的片段内容已变化，请新建切分版本");
        }

        @Override
        public Map<UUID, ExistingEntryFingerprint> findExistingEntriesForProfile(
                String profileId, String chunkingVersion, Collection<UUID> chunkIds) {
            Map<UUID, ExistingEntryFingerprint> fingerprints = new LinkedHashMap<>();
            for (UUID chunkId : new LinkedHashSet<>(chunkIds)) {
                StoredEntry entry = entries.get(new EntryKey(profileId, chunkId, chunkingVersion));
                if (entry != null && "COMPLETED".equals(runStatus.get(entry.runId()))) {
                    fingerprints.put(chunkId,
                            new ExistingEntryFingerprint(entry.sourceVersion(), entry.contentChecksum()));
                }
            }
            return fingerprints;
        }

        @Override
        public Map<String, float[]> findReusableVectorsByChecksumAndModel(
                String provider, String embeddingModel, int dimensions, Collection<String> contentChecksums) {
            Set<String> wanted = new HashSet<>(contentChecksums);
            Map<String, float[]> vectors = new HashMap<>();
            for (StoredEntry entry : entries.values()) {
                if (!"COMPLETED".equals(runStatus.get(entry.runId()))
                        || !wanted.contains(entry.contentChecksum())) {
                    continue;
                }
                EmbeddingProfile profile = profiles.get(entry.profileId());
                if (profile == null || !profile.provider().equals(provider)
                        || !profile.model().equals(embeddingModel)
                        || profile.dimensions() != dimensions) {
                    continue;
                }
                vectors.putIfAbsent(entry.contentChecksum(), entry.embedding().clone());
            }
            return vectors;
        }

        @Override
        public void completeRun(UUID runId, int indexedEntries) {
            runStatus.put(runId, "COMPLETED");
            completedRunCalls.add(runId);
        }

        @Override
        public void completeRunAndActivateSources(UUID runId, String profileId, String chunkingVersion,
                                                  Collection<UUID> indexingSourceIds,
                                                  boolean archivePreviousInScope, int indexedEntries) {
            runStatus.put(runId, "COMPLETED");
            completedRunCalls.add(runId);
            activatedRunCalls.add(runId);
            applyAtomicFlip(Set.copyOf(indexingSourceIds), archivePreviousInScope);
        }

        /** 复刻 JDBC 原子翻牌：归档同范围旧版本，并把本轮来源切到目标可见范围。 */
        private void applyAtomicFlip(Set<UUID> indexingSourceIds, boolean archivePreviousInScope) {
            Set<String> targetScopes = new HashSet<>();
            for (IndexableChunk chunk : chunks) {
                if (indexingSourceIds.contains(chunk.source().sourceId())) {
                    targetScopes.add(chunk.source().knowledgeScope());
                }
            }
            List<IndexableChunk> updated = new ArrayList<>(chunks.size());
            for (IndexableChunk chunk : chunks) {
                SourceEligibilitySnapshot source = chunk.source();
                SourceEligibilitySnapshot replacement = source;
                if (indexingSourceIds.contains(source.sourceId())) {
                    String visibility = "STUDENT_VISIBLE".equals(chunk.targetVisibilityScope())
                            ? "STUDENT_VISIBLE" : "INTERNAL_ONLY";
                    replacement = new SourceEligibilitySnapshot(source.sourceId(), "PUBLISHED", visibility,
                            source.sharingRightsConfirmed(), false, source.knowledgeScope(),
                            source.validFrom(), source.validUntil());
                } else if (archivePreviousInScope && "PUBLISHED".equals(source.publicationStatus())
                        && targetScopes.contains(source.knowledgeScope())) {
                    replacement = new SourceEligibilitySnapshot(source.sourceId(), "ARCHIVED", "INTERNAL_ONLY",
                            source.sharingRightsConfirmed(), true, source.knowledgeScope(),
                            source.validFrom(), source.validUntil());
                }
                updated.add(new IndexableChunk(chunk.chunkId(), chunk.content(), chunk.contentChecksum(),
                        chunk.sourceVersion(), replacement, chunk.targetVisibilityScope()));
            }
            chunks = List.copyOf(updated);
        }

        @Override
        public void failRun(UUID runId) {
            failedRunCalls.add(runId);
            if (!"RUNNING".equals(runStatus.get(runId))) {
                return;
            }
            runStatus.put(runId, "FAILED");
            for (EntryKey key : entriesByRun.getOrDefault(runId, List.of())) {
                entries.remove(key);
            }
            entriesByRun.put(runId, List.of());
        }

        @Override
        public List<IndexableChunk> listChunksWithSourceState() {
            return List.copyOf(chunks);
        }

        private record EntryKey(String profileId, UUID chunkId, String chunkingVersion) {
        }

        private record StoredEntry(String profileId, UUID runId, String sourceVersion,
                                   String contentChecksum, float[] embedding) {
        }
    }
}
