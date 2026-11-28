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
 * RRF 融合稳定性、多版本/适用年级冲突检测门控与事务隔离边界单元测试。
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
    void ignoresTailVersionNoiseOutsideCoreCompetitiveWindow() {
        RulePassage primary1 = passage(
                "student_handbook_academic", "2025.9.2", List.of("ALL"), "第二十四条",
                "第二十四条 必修课考核不合格者应当参加重修。", 0.0328, null);
        RulePassage primary2 = passage(
                "student_handbook_academic", "2025.9.2", List.of("ALL"), "第二十六条",
                "第二十六条 缺课超过三分之一取消考试资格。", 0.0315, null);
        RulePassage primary3 = passage(
                "student_handbook_public_elective", "2025.9.2", List.of("ALL"), "第十八条",
                "第十八条 公共选修课不得办理缓考。", 0.0309, null);
        RulePassage tail2022 = passage(
                "cohort_credit_policy", "2022.9.1", List.of("2022"), "第三十二条",
                "第三十二条 2022级转专业须必修课考核合格且绩点前25%。", 0.0298, null);
        RulePassage tail2024 = passage(
                "cohort_credit_policy", "2024.9.1", List.of("2024"), "第三十二条",
                "第三十二条 2024级转专业须无未通过必修课挂科记录且绩点前30%。", 0.0295, null);
        RulePassage outsideWindow = passage(
                "cohort_credit_policy", "2021.9.1", List.of("2021"), "第三十二条",
                "第三十二条 2021级转专业旧规。", 0.0289, null);

        List<VersionConflict> conflicts = RuleVersionConflictDetector.detect(
                RuleRetrievalRequest.of("第24条关于必修课重修缓考的规定"),
                List.of(primary1, primary2, primary3, tail2022, tail2024, outsideWindow));

        assertThat(conflicts).isEmpty();
    }

    @Test
    void ignoresUncompetitiveLowScoreRivalInRrfAndRerankModes() {
        // 1. RRF 模式：#1 双路高分领跑（0.0328），#2 为单路低分异版本（0.0156 < 0.0328 * 0.85），不应误报。
        RulePassage rrfLeader = passage(
                "student_handbook_academic", "2025.9.2", List.of("ALL"), "第二十四条",
                "第二十四条 必修课考核不合格者应当参加重修。", 0.0328, null);
        RulePassage rrfWeakRival = passage(
                "student_handbook_academic", "2024.9.1", List.of("2024"), "第二十四条",
                "第二十四条 2024级必修课考核不合格者应当参加重修。", 0.0156, null);

        assertThat(RuleVersionConflictDetector.detect(
                RuleRetrievalRequest.of("必修课挂科怎么重修"),
                List.of(rrfLeader, rrfWeakRival))).isEmpty();

        // 2. Rerank 模式：#1 高分（0.92）与 #2 远落后者（0.35）不应误报。
        RulePassage rerankLeader = passage(
                "student_handbook_academic", "2025.9.2", List.of("ALL"), "第二十四条",
                "第二十四条 必修课考核不合格者应当参加重修。", 0.0164, 0.92);
        RulePassage rerankWeakRival = passage(
                "student_handbook_academic", "2024.9.1", List.of("2024"), "第二十四条",
                "第二十四条 2024级必修课考核不合格者应当参加重修。", 0.0161, 0.35);

        assertThat(RuleVersionConflictDetector.detect(
                RuleRetrievalRequest.of("必修课挂科怎么重修"),
                List.of(rerankLeader, rerankWeakRival))).isEmpty();

        // 3. Rerank 模式近分真竞争：#1=0.92 与 #2=0.85（ratio >= 0.75 且同条款）应准确报警。
        RulePassage rerankStrongRival = passage(
                "student_handbook_academic", "2024.9.1", List.of("2024"), "第二十四条",
                "第二十四条 2024级必修课考核不合格者应当参加重修。", 0.0161, 0.85);

        assertThat(RuleVersionConflictDetector.detect(
                RuleRetrievalRequest.of("必修课挂科怎么重修"),
                List.of(rerankLeader, rerankStrongRival)))
                .containsExactly(new VersionConflict(
                        "student_handbook_academic",
                        List.of("2024.9.1", "2025.9.2"),
                        List.of("2024")));
    }

    @Test
    void distinguishesUnrelatedClausesFromRenumberedCompetingClausesInSameFamily() {
        // 1. 同族不同条款且主题无关（入学报到 vs 成绩复查）：不报冲突。
        RulePassage registration2025 = passage(
                "student_handbook_academic", "2025.9.2", List.of("ALL"), "第三条",
                "第三条 新生入学报到须持录取通知书按期办理学籍注册手续，逾期两周未报到视为放弃入学资格。",
                0.0328, null);
        RulePassage gradeReview2022 = passage(
                "student_handbook_academic", "2022.9.1", List.of("2022"), "第十五条",
                "第十五条 学生对课程考试成绩有异议的，可在成绩公布后五个工作日内向开课学院提交成绩复查申请。",
                0.0315, null);

        assertThat(RuleVersionConflictDetector.detect(
                RuleRetrievalRequest.of("新生入学报到注册怎么办理"),
                List.of(registration2025, gradeReview2022))).isEmpty();

        // 2. 同族因修订重编号（第三十一条 vs 第三十三条）但核心主题高度一致：准确报警。
        RulePassage credit2022 = passage(
                "cohort_credit_policy", "2022.9.1", List.of("2022"), "第三十一条",
                "第三十一条 2022级全日制本科生每学期总修读学分上限为20学分，毕业总学分要求160学分。",
                0.0328, null);
        RulePassage credit2024Renumbered = passage(
                "cohort_credit_policy", "2024.9.1", List.of("2024"), "第三十三条",
                "第三十三条 2024级全日制本科生每学期总修读学分上限为24学分，毕业总学分要求155学分。",
                0.0320, null);

        assertThat(RuleVersionConflictDetector.detect(
                RuleRetrievalRequest.of("本科生每学期总修读学分上限是多少"),
                List.of(credit2022, credit2024Renumbered)))
                .containsExactly(new VersionConflict(
                        "cohort_credit_policy",
                        List.of("2022.9.1", "2024.9.1"),
                        List.of("2022", "2024")));
    }

    @Test
    void detectsConflictWhenLeadingUniversalOverviewEdgesIntoRankOneAndCompetingVersionsHoldRankTwoAndThree() {
        RulePassage overview = passage(
                "student_handbook_public_elective", "2025.9.2", List.of("ALL"), "第二条",
                "第二条 全日制普通本科学生应当按培养方案修读课程。", 0.0328, null);
        RulePassage cap2022 = passage(
                "cohort_credit_policy", "2022.9.1", List.of("2022"), "第三十一条",
                "第三十一条 2022级每学期总修读学分上限为20学分。", 0.0323, null);
        RulePassage cap2024 = passage(
                "cohort_credit_policy", "2024.9.1", List.of("2024"), "第三十一条",
                "第三十一条 2024级每学期总修读学分上限为24学分。", 0.0317, null);

        assertThat(RuleVersionConflictDetector.detect(
                RuleRetrievalRequest.of("每学期总修读学分上限是多少"),
                List.of(overview, cap2022, cap2024)))
                .containsExactly(new VersionConflict(
                        "cohort_credit_policy",
                        List.of("2022.9.1", "2024.9.1"),
                        List.of("2022", "2024")));
    }

    @Test
    void doesNotHijackDominantForeignTop1WhenSecondaryCohortFamilyTrailsByClearRerankMargin() {
        RulePassage dominantForeign = passage(
                "zhku_student_handbook_2025", "2025.9.2", List.of("ALL"), "第十七条",
                "第十七条 学生转专业经批准转入新专业并报到注册后不得退回原专业。", 0.0328, 0.97);
        RulePassage secondary2024 = passage(
                "cohort_credit_policy", "2024.9.1", List.of("2024"), "第三十二条",
                "第三十二条 2024级本科生申请转专业须平均学分绩点位于原专业前30%。", 0.0287, 0.81);
        RulePassage secondary2022 = passage(
                "cohort_credit_policy", "2022.9.1", List.of("2022"), "第三十二条",
                "第三十二条 2022级本科生申请转专业须平均学分绩点位于原专业前25%。", 0.0286, 0.77);

        assertThat(RuleVersionConflictDetector.detect(
                RuleRetrievalRequest.of("本科生转专业后不适应还能退回原专业吗？"),
                List.of(dominantForeign, secondary2024, secondary2022))).isEmpty();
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
        return passage(docFamily, docVersion, cohorts, "第二十五条", content, 0.03, null);
    }

    private static RulePassage passage(
            String docFamily,
            String docVersion,
            List<String> cohorts,
            String clauseNo,
            String content,
            double rrfScore,
            Double rerankScore) {
        UUID id = UUID.randomUUID();
        return new RulePassage(
                id,
                id,
                UUID.randomUUID(),
                "测试来源-" + docVersion,
                docFamily,
                docVersion,
                cohorts,
                clauseNo,
                "第一章 > " + clauseNo,
                "结构化原文，" + clauseNo,
                1,
                content,
                content,
                "b".repeat(64),
                rrfScore,
                rerankScore,
                1,
                1);
    }
}
