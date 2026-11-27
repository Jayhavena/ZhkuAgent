package com.zhku.knowledge.retrieval.structured;

import com.zhku.knowledge.retrieval.HybridCandidateFuser;
import com.zhku.knowledge.retrieval.RankedCandidate;
import com.zhku.knowledge.retrieval.ScoredCandidate;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.VersionConflict;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static org.assertj.core.api.Assertions.*;

/**
 * RRF 融合稳定性、多版本/适用年级冲突检测与事务隔离边界单元测试。
 */
class RuleHybridFusionAndConflictTest {

    @Test
    void detectsVersionConflictOnlyWhenCohortIsOmittedAndDistinctCohortVersionsCoexist() {
        RulePassage cohort2022 = passage(
                "student_handbook_academic", "2022.9.1", List.of("2022"), "2022级每学期最高修读20学分");
        RulePassage cohort2024 = passage(
                "student_handbook_academic", "2024.9.1", List.of("2024"), "2024级每学期最高修读24学分");
        RulePassage universal = passage(
                "campus_library_guide", "2025.1.0", List.of("ALL"), "图书馆借阅规则");

        List<VersionConflict> withoutCohort = RuleVersionConflictDetector.detect(
                RuleRetrievalRequest.of("选修课学分上限是多少"),
                List.of(cohort2022, cohort2024, universal));

        assertThat(withoutCohort).containsExactly(new VersionConflict(
                "student_handbook_academic",
                List.of("2022.9.1", "2024.9.1"),
                List.of("2022", "2024")));

        List<VersionConflict> withCohort2024 = RuleVersionConflictDetector.detect(
                RuleRetrievalRequest.withCohort("选修课学分上限是多少", "2024"),
                List.of(cohort2022, cohort2024));
        assertThat(withCohort2024).isEmpty();

        List<VersionConflict> singleVersionOnly = RuleVersionConflictDetector.detect(
                RuleRetrievalRequest.of("图书馆借阅规则"),
                List.of(universal));
        assertThat(singleVersionOnly).isEmpty();
    }

    @Test
    void rrfK60RewardsDualPathConsensusAndIsOrderDeterministic() {
        var fuser = new HybridCandidateFuser();
        UUID a = UUID.fromString("00000000-0000-4000-8000-000000000001");
        UUID b = UUID.fromString("00000000-0000-4000-8000-000000000002");
        UUID c = UUID.fromString("00000000-0000-4000-8000-000000000003");

        // c 在双路均居第 2，理论 RRF=2/(60+2)=0.032258，应反超仅在单路居第 1（1/(60+1)=0.016393）的 a/b。
        List<ScoredCandidate> fused = fuser.fuse(
                List.of(new RankedCandidate(a.toString(), 1), new RankedCandidate(c.toString(), 2)),
                List.of(new RankedCandidate(b.toString(), 1), new RankedCandidate(c.toString(), 2)));

        assertThat(fused).extracting(ScoredCandidate::candidateId)
                .containsExactly(c.toString(), a.toString(), b.toString());
        assertThat(fused.getFirst().score()).isCloseTo(2.0 / 62.0, within(1e-9));
    }

    @Test
    void rejectsRerankAndHybridRetrievalInsideActiveDatabaseTransaction() {
        DataSource unused = new DriverManagerDataSource("jdbc:h2:mem:unused", "sa", "");
        var retriever = new PgHybridRuleRetriever(
                unused, "profile-1", null, new RulePassageReranker.NoOpRulePassageReranker());
        var reranker = new DashScopeHttpRulePassageReranker(DashScopeRerankConfig.defaults(true), k -> "sk-stub");
        RulePassage sample = passage(
                "student_handbook_academic", "2024.9.1", List.of("2024"), "第二十四条 内容");

        boolean prevActive = TransactionSynchronizationManager.isActualTransactionActive();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThatThrownBy(() -> retriever.retrieve(RuleRetrievalRequest.of("重修规定")))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("事务");
            assertThatThrownBy(() -> reranker.rerank("重修规定", List.of(sample), 1, "trace-tx-guard"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("事务");
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(prevActive);
        }
    }

    private static RulePassage passage(
            String docFamily, String docVersion, List<String> cohorts, String content) {
        UUID id = UUID.randomUUID();
        return new RulePassage(
                id,
                id,
                UUID.randomUUID(),
                "测试来源-" + docVersion,
                docFamily,
                docVersion,
                cohorts,
                "第二十五条",
                "第一章 > 第二十五条",
                "结构化原文，第二十五条",
                1,
                content,
                content,
                "b".repeat(64),
                0.03,
                null,
                1,
                1);
    }
}
