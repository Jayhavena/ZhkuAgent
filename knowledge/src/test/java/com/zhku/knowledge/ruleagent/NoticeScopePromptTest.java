package com.zhku.knowledge.ruleagent;

import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;

class NoticeScopePromptTest {
    private static final NoticeEvidenceGroupPort ACTIVE = new NoticeEvidenceGroupPort() {
        public List<com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage> requireCompleteGroups(
                List<com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage> passages) { return passages; }
        public List<Scope> scopes() {
            return List.of(new Scope("2022", "course_notice:2025-2026-1:PUBLIC_ELECTIVE:COURSE_SELECTION"),
                    new Scope("2023", "course_notice:2025-2026-1:PUBLIC_ELECTIVE:COURSE_SELECTION"),
                    new Scope("2023", "course_notice:2025-2026-1:MAJOR_ELECTIVE:COURSE_SELECTION"));
        }
    };

    @Test void knownCourseRestrictsTheCohortChoicesWithoutRefillingOtherSlots() {
        String question = "明天可以选课吗";
        var prompt = NoticeScopePrompt.ask(question, Map.of("courseType", "PUBLIC"), ACTIVE).orElseThrow();
        assertThat(prompt.conditionId()).isEqualTo("cohort");
        assertThat(prompt.allowedValues()).containsExactly("2022", "2023");
        for (String type : List.of("PROFESSIONAL", "REQUIRED", "UNKNOWN")) {
            assertThat(NoticeScopePrompt.ask(question, Map.of("courseType", type), ACTIVE)).isEmpty();
        }
        assertThat(NoticeScopePrompt.ask("专业选修课明天可以选课吗", Map.of("courseType", "PUBLIC"), ACTIVE)).isEmpty();
        assertThat(NoticeScopePrompt.ask("明天选课成功了吗", Map.of("courseType", "PUBLIC"), ACTIVE)).isEmpty();
    }

    @Test void asksOnlyMissingConditionsBackedByActiveScope() {
        String q = "明天可以选课吗";
        assertThat(NoticeScopePrompt.ask("公选课是不是明天选课", Map.of(), ACTIVE)).isPresent();
        assertThat(NoticeScopePrompt.ask("我是不是2022级能选课", Map.of(), ACTIVE)).isEmpty();
        var first = NoticeScopePrompt.ask(q, Map.of(), ACTIVE).orElseThrow();
        assertThat(first.conditionId()).isEqualTo("cohort");
        assertThat(first.allowedValues()).containsExactly("2022", "2023");
        var second = NoticeScopePrompt.ask(q, Map.of("cohort","2023"), ACTIVE).orElseThrow();
        assertThat(second.conditionId()).isEqualTo("courseType");
        assertThat(second.allowedValues()).containsExactlyInAnyOrder("PUBLIC","PROFESSIONAL");
        assertThat(NoticeScopePrompt.ask(q, Map.of("cohort","2023","courseType","PUBLIC"), ACTIVE)).isEmpty();
        assertThat(NoticeScopePrompt.ask(q, Map.of(), NoticeEvidenceGroupPort.PASSTHROUGH)).isEmpty();
        assertThat(NoticeScopePrompt.ask("今天能选课或退课吗", Map.of("cohort", "2023"), ACTIVE)
                .orElseThrow().conditionId()).isEqualTo("courseType");
        assertThat(NoticeScopePrompt.ask(q, Map.of("cohort", "2022"), ACTIVE)).isEmpty();
    }

    @Test void refusesUnsupportedAudienceResultsAndAbsentMaterial() {
        for (var q : List.of("我选课成功了吗","研究生选课时间","2022级和2023级选课时间","不是22级的选课时间",
                "2024-2025学年第一学期选课时间","必修课选课时间","选课系统密码","选课结果怎么看","公选课补选时间"))
            assertThat(NoticeScopePrompt.ask(q, Map.of(), ACTIVE)).as(q).isEmpty();
    }
}
