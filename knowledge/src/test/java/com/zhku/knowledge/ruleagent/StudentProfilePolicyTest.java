package com.zhku.knowledge.ruleagent;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class StudentProfilePolicyTest {
    private static final Map<String, String> SAVED = Map.of("cohort", "2025", "educationLevel", "UPGRADE");

    private static Map<String, String> defaults(String question) {
        return StudentProfilePolicy.defaultsFor(question, "2025", "UPGRADE");
    }

    @Test
    void defaultsFillOnlyUnmentionedFields() {
        assertThat(defaults("重修要交钱吗？")).isEqualTo(SAVED);
        assertThat(defaults("我不是公选课，能补考吗？")).isEqualTo(SAVED);
        assertThat(defaults("研究生可以补考吗")).containsOnlyKeys("cohort");
        assertThat(defaults("我是哪届？")).containsOnlyKeys("educationLevel");
        assertThat(defaults("我是2024级本科生，挂科怎么办")).isEmpty();
        assertThat(StudentProfilePolicy.defaultsFor("重修要交钱吗？", null, null)).isEmpty();
        assertThat(StudentProfilePolicy.defaultsFor("重修要交钱吗？", null, "GRADUATE"))
                .isEqualTo(Map.of("educationLevel", "GRADUATE"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"24级能参加补考吗？", "2024年入学能参加补考吗？", "２０２４ 级如何重修？",
            "24年秋季入学能参加补考吗？", "24级也就是2024级，重修要交钱吗？"})
    void normalizesOnlyUnambiguousAdmissionYears(String question) {
        assertThat(HybridSlotGapAnalyzer.extract(question).declaredConditions()).containsEntry("cohort", "2024");
        assertThat(defaults(question)).containsOnlyKeys("educationLevel");
        assertThat(StudentProfilePolicy.suggestions(question)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"我是2024届，毕业学分多少？", "24届有要求吗？", "2024年补考安排？",
            "2009级能参加补考吗？", "2040级能补考吗？", "学号12345624级别怎么看？"})
    void doesNotUseAnUnrelatedYearOrDigitsAsAdmissionYear(String question) {
        assertThat(HybridSlotGapAnalyzer.extract(question).declaredConditions()).doesNotContainKey("cohort");
        assertThat(defaults(question)).doesNotContainKey("cohort");
        assertThat(StudentProfilePolicy.suggestions(question)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"我不是2025级，重修要交钱吗？", "我并非本科生，可以申请吗？", "不是 24 级，能参加补考吗？",
            "我不在2025级，能重修吗？", "我不是本校学生，可以申请吗？", "我没读本科，怎么办？",
            "我不属于专升本，怎么处理？", "2024级以外的能补考吗？", "我可能是2024级研究生，挂科怎么办？",
            "我是不是本科生？", "我是24级吗？", "听说我是2025级，能重修吗？", "老师说：“我是24级本科生”，是什么意思？",
            "小王说，我是24级本科生，怎么申请重修？",
            "我是2025级，替我弟弟问重修", "我是2025级，帮同学问", "我是本科生，我的妹妹挂科了怎么办？"})
    void neverTreatsNegatedUncertainReportedOrWrongPersonsIdentityAsAFilter(String question) {
        assertThat(StudentProfilePolicy.suppressContext(question)).isTrue();
        assertThat(defaults(question)).isEmpty();
        assertThat(HybridSlotGapAnalyzer.extract(question).declaredConditions())
                .doesNotContainKeys("cohort", "educationLevel");
        assertThat(StudentProfilePolicy.suggestions(question)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"我弟弟挂科怎么处理？", "帮舍友问补考", "假设我是2024级，能重修吗？",
            "如果我是本科生，能申请吗？", "重修和补考的区别？", "24级和25级能补考吗？", "2024、2025级可以补考吗？",
            "我是24级，我是2025级", "我是研究生，本科生能补考吗？"})
    void excludesOtherSubjectsComparisonsAndHypotheticalsFromMemory(String question) {
        assertThat(StudentProfilePolicy.suppressContext(question)).isTrue();
        assertThat(defaults(question)).isEmpty();
        assertThat(StudentProfilePolicy.suggestions(question)).isEmpty();
    }

    @Test
    void explicitProxySubjectCanGuideTheQueryButNeverUpdatesOrInheritsMemory() {
        String question = "替我弟弟问，24级本科生能重修吗？";
        assertThat(HybridSlotGapAnalyzer.extract(question).declaredConditions())
                .containsEntry("cohort", "2024").containsEntry("educationLevel", "UNDERGRADUATE");
        assertThat(defaults(question)).isEmpty();
        assertThat(StudentProfilePolicy.suggestions(question)).isEmpty();
    }

    @Test
    void marksConflictsForTheClarificationGate() {
        var slots = HybridSlotGapAnalyzer.extract("24级本科生和2025级研究生的要求有什么差别？");
        assertThat(slots.declaredConditions()).doesNotContainKeys("cohort", "educationLevel");
        assertThat(slots.comparativeSlots()).contains("cohort", "educationLevel");
    }

    @Test
    void suggestsOnlyWhitelistedFactsDirectlyDeclaredByTheSpeaker() {
        String question = "我是24级本科生，公选课挂科能申请重修吗？";
        assertThat(HybridSlotGapAnalyzer.extract(question).declaredConditions())
                .containsEntry("cohort", "2024").containsEntry("educationLevel", "UNDERGRADUATE");
        assertThat(StudentProfilePolicy.suggestions(question))
                .isEqualTo(Map.of("cohort", "2024", "educationLevel", "UNDERGRADUATE"));
        assertThat(StudentProfilePolicy.suggestions("我是 24 级全日制本科生，挂科了怎么处理？"))
                .isEqualTo(Map.of("cohort", "2024", "educationLevel", "UNDERGRADUATE"));
        assertThat(StudentProfilePolicy.suggestions("本人是2025级专升本学生。")).isEqualTo(SAVED);
        assertThat(StudentProfilePolicy.suggestions("我于2024年入学，我是硕士研究生，能补考吗？"))
                .isEqualTo(Map.of("cohort", "2024", "educationLevel", "GRADUATE"));
        assertThat(StudentProfilePolicy.suggestions("我是2024级。想问本科生能补考吗？"))
                .isEqualTo(Map.of("cohort", "2024"));
        assertThat(StudentProfilePolicy.suggestions("我是本科生，我的学号是20241234，公共选修课没过怎么办？"))
                .isEqualTo(Map.of("educationLevel", "UNDERGRADUATE"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"2024级本科生能参加补考吗？", "我想问2024级本科生的规定", "我是2024级学生的家长",
            "我在咨询24级学生的政策", "我的问题是专升本怎么补考", "我是2024级？", "我本科毕业后怎么申请？"})
    void doesNotGuessProfileFromGeneralQuestionsOrPartialPhrases(String question) {
        assertThat(StudentProfilePolicy.suggestions(question)).isEmpty();
    }

    @Test
    void doesNotTreatShiBuShiQuestionPhraseAsNegationForCourseType() {
        assertThat(HybridSlotGapAnalyzer.extract("我这学期有一门专业选修课挂科了，是不是一定能直接参加补考而不用重修？")
                .declaredConditions()).containsEntry("courseType", "PROFESSIONAL");
        assertThat(HybridSlotGapAnalyzer.extract("这不是专业选修课，能补考吗？")
                .declaredConditions()).doesNotContainKey("courseType");
    }
}
