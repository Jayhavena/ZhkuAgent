package com.zhku.knowledge.notice;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class NoticeIntentTest {
    @Test void repeatGradingIsNotACreditCap() {
        assertThat(NoticeQuery.resolve("公选课重复修读的学分和成绩怎么算", "2022").type()).isEqualTo("GENERAL_RULE");
    }

    @Test void attendanceRequiresCourseSelectionContext() {
        assertThat(NoticeQuery.resolve("选完课不去考试会怎样", "2022")).isNotNull();
        assertThat(NoticeQuery.resolve("英语考试时间", "2022")).isNull();
    }

    @Test void neverInferWhichStudentOrPersonalOutcome() {
        for (var q : java.util.List.of("2022级和2023级公选课正选和补选","公选课选中没有","专业选修和公选课补选"))
            assertThat(NoticeQuery.resolve(q,"2022")).as(q).isNull();
    }

    @Test void boundedFollowUpsPreserveSemesterAndRequireCitedRestrictions() {
        var plan = NoticePlan.from("2025-2026学年第一学期2022级公选课错过正选，何时补选", "2022");
        assertThat(plan.searches()).hasSize(2);
        for (String search : plan.searches()) {
            var query = NoticeQuery.resolve(search, "2022");
            assertThat(plan.required()).contains(query);
            assertThat(query.term()).isEqualTo("2025-2026-1");
        }
        String prefix = "course_notice:2025-2026-1:";
        assertThat(plan.allows(prefix+"MAJOR_ELECTIVE:COURSE_SELECTION","正选")).isFalse();
        assertThat(plan.allows(prefix+"COMMON:GENERAL_RULE","考试纪律")).isFalse();
        assertThat(plan.coveredBy(java.util.Map.of(prefix+"COMMON:SUPPLEMENT_RULE","补选另行公布"))).isFalse();
        assertThat(plan.coveredBy(java.util.Map.of(prefix+"COMMON:SUPPLEMENT_RULE","补选另行公布",
                prefix+"PUBLIC_ELECTIVE:COURSE_SELECTION","正选",prefix+"COMMON:GENERAL_RULE","改选限制"))).isTrue();
    }

    @Test void retainsExceptionAndRejectsOutOfScopeSearch() {
        var plan = NoticePlan.from("补选期间可以退选吗","2022");
        assertThat(plan.searches()).hasSize(1);
        assertThat(plan.allows("course_notice:2025-2026-1:COMMON:GENERAL_RULE","补选退选例外")).isTrue();
        assertThat(NoticePlan.from("补选能否退选",null).required()).isEmpty();
        var changes = NoticePlan.from("公选课各阶段都能退课吗", "2022");
        String family = "course_notice:2025-2026-1:COMMON:GENERAL_RULE";
        assertThat(changes.coveredBy(java.util.Map.of(family,"正选可退课"))).isFalse();
        assertThat(changes.coveredBy(java.util.Map.of(family,"正选可退课，补选退选另有限制"))).isTrue();
        assertThat(NoticePlan.from("2022级与2023级公选课错过正选后补选","2022").searches()).isEmpty();
    }
}
