package com.zhku.knowledge.ruleagent;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.assertThat;

class NoticeIdentityTest {
    @ParameterizedTest
    @ValueSource(strings={"我是2025级，公选课《美术》何时开始？", "2025级本科生，专业选修课何时选？不同年级是否统一？"})
    void explicitScopeOnlyForThisRequest(String question) {
        assertThat(HybridSlotGapAnalyzer.extract(question).declaredConditions()).containsEntry("cohort","2025");
        assertThat(StudentProfilePolicy.suggestions(question)).isEmpty();
        assertThat(StudentProfilePolicy.defaultsFor(question,"2024","UNDERGRADUATE")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings={"《我是2025级》能选公选课吗", "我不是2025级，公选课《画》", "2025级和2024级的公选课《画》",
            "我是2025级，替朋友问公选课《画》", "听说我是2025级，公选课《画》", "我是2025级，公选课《大一》与2026级有区别吗",
            "老师说：“我是2025级”，公选课《画》", "假如我是2025级，公选课《画》", "2025级不同年级的要求？",
            "我是2025级，公选课《2026级》", "2025级，专业选修课《我是本科生》"})
    void neverInferIdentityFromTitleOrUnreliableSpeaker(String question) {
        assertThat(HybridSlotGapAnalyzer.extract(question).declaredConditions()).doesNotContainKey("cohort");
        assertThat(StudentProfilePolicy.suggestions(question)).isEmpty();
    }
}
