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

    @Test void asksOnlyMissingConditionsBackedByActiveScope() {
        String q = "明天可以选课吗";
        var first = NoticeScopePrompt.ask(q, Map.of(), ACTIVE).orElseThrow();
        assertThat(first.conditionId()).isEqualTo("cohort");
        assertThat(first.allowedValues()).containsExactly("2022", "2023");
        var second = NoticeScopePrompt.ask(q, Map.of("cohort","2023"), ACTIVE).orElseThrow();
        assertThat(second.conditionId()).isEqualTo("courseType");
        assertThat(second.allowedValues()).containsExactlyInAnyOrder("PUBLIC","PROFESSIONAL");
        assertThat(NoticeScopePrompt.ask(q, Map.of("cohort","2023","courseType","PUBLIC"), ACTIVE)).isEmpty();
        assertThat(NoticeScopePrompt.ask(q, Map.of(), NoticeEvidenceGroupPort.PASSTHROUGH)).isEmpty();
    }

    @Test void refusesUnsupportedAudienceResultsAndAbsentMaterial() {
        for (var q : List.of("我选课成功了吗","研究生选课时间","2022级和2023级选课时间","不是22级的选课时间",
                "2024-2025学年第一学期选课时间","必修课选课时间","选课系统密码","选课结果怎么看","公选课补选时间"))
            assertThat(NoticeScopePrompt.ask(q, Map.of(), ACTIVE)).as(q).isEmpty();
    }
}
