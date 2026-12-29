package com.zhku.knowledge.ruleagent;

import com.zhku.knowledge.publication.StudentSourceVisibility;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Evidence;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Owner;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskSnapshot;
import com.zhku.knowledge.ruleagent.StudentRuleSessionRepository.SessionTaskRow;
import com.zhku.knowledge.rulecheck.RuleCheckOriginalEvidenceService;
import com.zhku.knowledge.rulecheck.RuleCheckVerifiedExcerpt;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 持久化历史回答的实时证据与版本重验器。
 *
 * <p>为什么每次打开历史会话与原文引用都必须实时复核：
 * <ul>
 *   <li>资料可能已被撤回、归档、变更学生可见性、替换正文或升级版本；</li>
 *   <li>跨页通知任一兄弟片段失效时整组证据均不得继续展示；</li>
 *   <li>验证失败或知识库暂不可用时一律按失败封闭（fail-closed）处理，绝不把旧回答继续当作有效证据展示。</li>
 * </ul>
 */
public final class RuleAgentSessionEvidenceValidator {

    public enum EvidenceState {
        NOT_APPLICABLE,
        VALID,
        INVALIDATED,
        UNAVAILABLE
    }

    public record EvidenceCheck(EvidenceState state, String reasonCode) {
        public static final EvidenceCheck NOT_APPLICABLE = new EvidenceCheck(EvidenceState.NOT_APPLICABLE, null);
        public static final EvidenceCheck VALID = new EvidenceCheck(EvidenceState.VALID, null);
    }

    public record LiveEvidence(RuleCheckVerifiedExcerpt excerpt, String sourceDocVersion, String chunkDocVersion) {
    }

    @FunctionalInterface
    public interface LiveEvidenceReader {
        Optional<LiveEvidence> read(Owner owner, UUID taskId, Evidence proof);
    }

    private final LiveEvidenceReader reader;
    private final RuleCheckOriginalEvidenceService locator;
    private final String defaultRevision;

    public RuleAgentSessionEvidenceValidator(
            LiveEvidenceReader reader,
            RuleCheckOriginalEvidenceService locator,
            String defaultRevision) {
        this.reader = Objects.requireNonNull(reader, "reader 不能为空");
        this.locator = Objects.requireNonNull(locator, "locator 不能为空");
        this.defaultRevision = (defaultRevision == null || defaultRevision.isBlank())
                ? HybridOnlinePipelineConfig.DEFAULT_REFERENCE_REVISION
                : defaultRevision;
    }

    /**
     * 面向真实 PostgreSQL 知识库的证据重验读取器：
     * 不依赖 {@code rule_agent_task} 的运行期 sessionNonce，因此同账号跨浏览器登录仍可校验历史引用；
     * 同时强制核对 ACTIVE、学生可见性、跨页通知完整性、内容摘要、版本与 UTF-16 跨度。
     */
    public static LiveEvidenceReader jdbcReader(DataSource dataSource) {
        Objects.requireNonNull(dataSource, "dataSource 不能为空");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        return (owner, taskId, proof) -> {
            if (proof == null) {
                return Optional.empty();
            }
            List<Map<String, Object>> rows = jdbc.queryForList(
                    """
                    SELECT COALESCE(chunk.generation_content, chunk.content) AS content,
                           chunk.content_checksum AS content_checksum,
                           chunk.doc_version AS chunk_doc_version,
                           source.doc_version AS source_doc_version
                    FROM knowledge_chunk chunk
                    JOIN knowledge_source source ON source.id = chunk.source_id
                    WHERE chunk.id = ?
                      AND chunk.source_id = ?
                      AND chunk.effective_status = 'ACTIVE'
                      AND source.effective_status = 'ACTIVE'
                      AND %s
                      AND %s
                    """.formatted(StudentSourceVisibility.SQL, RuleAgentOnlineSupport.COMPLETE_NOTICE_GROUP_SQL),
                    proof.chunkId(), proof.sourceId());
            if (rows.isEmpty()) {
                return Optional.empty();
            }
            Map<String, Object> row = rows.getFirst();
            String content = String.valueOf(row.get("content"));
            String checksum = String.valueOf(row.get("content_checksum"));
            String chunkVersion = String.valueOf(row.get("chunk_doc_version"));
            String sourceVersion = String.valueOf(row.get("source_doc_version"));
            int start = (int) proof.startInclusive();
            int end = (int) proof.endExclusive();
            if (!checksum.equalsIgnoreCase(proof.checksum())
                    || !chunkVersion.equals(sourceVersion)
                    || start < 0
                    || end > content.length()
                    || start >= end
                    || !proof.quote().equals(content.substring(start, end))) {
                return Optional.empty();
            }
            var excerpt = new RuleCheckVerifiedExcerpt(
                    proof.id(),
                    proof.sourceId(),
                    proof.chunkId(),
                    proof.revision(),
                    checksum,
                    start,
                    end,
                    proof.quote());
            return Optional.of(new LiveEvidence(excerpt, sourceVersion, chunkVersion));
        };
    }

    public EvidenceCheck check(SessionTaskRow row) {
        if (row == null) {
            return EvidenceCheck.NOT_APPLICABLE;
        }
        return checkSnapshot(row.owner(), row.taskId(), row.snapshot());
    }

    public EvidenceCheck checkSnapshot(Owner owner, UUID taskId, TaskSnapshot snapshot) {
        if (snapshot == null || snapshot.result() == null || snapshot.result().evidence().isEmpty()) {
            return EvidenceCheck.NOT_APPLICABLE;
        }
        List<Evidence> evidenceList = snapshot.result().evidence();
        Set<String> observedVersions = new LinkedHashSet<>();
        List<RuleCheckVerifiedExcerpt> excerpts = new ArrayList<>(evidenceList.size());
        try {
            for (Evidence proof : evidenceList) {
                Optional<LiveEvidence> liveOpt = reader.read(owner, taskId, proof);
                if (liveOpt.isEmpty()) {
                    return new EvidenceCheck(EvidenceState.INVALIDATED, "EVIDENCE_CHANGED_OR_RETRACTED");
                }
                LiveEvidence live = liveOpt.get();
                RuleCheckVerifiedExcerpt quote = live.excerpt();
                if (!matchesProof(proof, quote)) {
                    return new EvidenceCheck(EvidenceState.INVALIDATED, "EVIDENCE_CHANGED");
                }
                if (live.sourceDocVersion() == null || live.chunkDocVersion() == null
                        || !live.sourceDocVersion().equals(live.chunkDocVersion())) {
                    return new EvidenceCheck(EvidenceState.INVALIDATED, "EVIDENCE_VERSION_CHANGED");
                }
                observedVersions.add(live.sourceDocVersion());
                excerpts.add(quote);
            }
            // 单版本答案严格比对源文档版本（捕获摘要未变但版本号已升级的情形）；
            // 多版本混合答案（如 2025 手册 + 当期选课通知）按管线规则须匹配默认修订号。
            if (observedVersions.size() == 1) {
                String currentVersion = observedVersions.iterator().next();
                for (Evidence proof : evidenceList) {
                    if (!currentVersion.equals(proof.revision())) {
                        return new EvidenceCheck(EvidenceState.INVALIDATED, "EVIDENCE_VERSION_CHANGED");
                    }
                }
            } else {
                for (Evidence proof : evidenceList) {
                    if (!defaultRevision.equals(proof.revision())) {
                        return new EvidenceCheck(EvidenceState.INVALIDATED, "EVIDENCE_VERSION_CHANGED");
                    }
                }
            }
            for (RuleCheckVerifiedExcerpt quote : excerpts) {
                var located = locator.locate(quote);
                if (located.code() == RuleCheckOriginalEvidenceService.Code.UNAVAILABLE) {
                    return new EvidenceCheck(EvidenceState.UNAVAILABLE, "EVIDENCE_UNAVAILABLE");
                }
                if (located.code() != RuleCheckOriginalEvidenceService.Code.FOUND) {
                    return new EvidenceCheck(EvidenceState.INVALIDATED, "EVIDENCE_RETRACTED");
                }
            }
            return EvidenceCheck.VALID;
        } catch (RuntimeException unavailable) {
            return new EvidenceCheck(EvidenceState.UNAVAILABLE, "EVIDENCE_UNAVAILABLE");
        }
    }

    public RuleCheckOriginalEvidenceService.Result locateIfValid(
            Owner owner,
            UUID taskId,
            TaskSnapshot snapshot,
            UUID originalToken) {
        if (snapshot == null || snapshot.result() == null) {
            throw new RuleAgentTaskStore.Failure(RuleAgentTaskStore.Code.NOT_AVAILABLE);
        }
        Evidence target = snapshot.result().evidence().stream()
                .filter(e -> e.originalToken().equals(originalToken))
                .findFirst()
                .orElseThrow(() -> new RuleAgentTaskStore.Failure(RuleAgentTaskStore.Code.NOT_AVAILABLE));
        EvidenceCheck result = checkSnapshot(owner, taskId, snapshot);
        if (result.state() == EvidenceState.UNAVAILABLE) {
            throw new IllegalStateException("EVIDENCE_UNAVAILABLE");
        }
        if (result.state() != EvidenceState.VALID) {
            throw new RuleAgentTaskStore.Failure(RuleAgentTaskStore.Code.EXPIRED);
        }
        LiveEvidence live = reader.read(owner, taskId, target)
                .orElseThrow(() -> new RuleAgentTaskStore.Failure(RuleAgentTaskStore.Code.EXPIRED));
        if (!matchesProof(target, live.excerpt())) {
            throw new RuleAgentTaskStore.Failure(RuleAgentTaskStore.Code.EXPIRED);
        }
        var located = locator.locate(live.excerpt());
        if (located.code() == RuleCheckOriginalEvidenceService.Code.UNAVAILABLE) {
            throw new IllegalStateException("EVIDENCE_UNAVAILABLE");
        }
        if (located.code() != RuleCheckOriginalEvidenceService.Code.FOUND) {
            throw new RuleAgentTaskStore.Failure(RuleAgentTaskStore.Code.EXPIRED);
        }
        return located;
    }

    private static boolean matchesProof(Evidence proof, RuleCheckVerifiedExcerpt quote) {
        return proof.sourceId().equals(quote.sourceId())
                && proof.chunkId().equals(quote.chunkId())
                && proof.revision().equals(quote.revision())
                && proof.checksum().equalsIgnoreCase(quote.checksum())
                && proof.startInclusive() == quote.startInclusive()
                && proof.endExclusive() == quote.endExclusive()
                && proof.quote().equals(quote.text());
    }
}
