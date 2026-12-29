package com.zhku.knowledge.notice;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class NoticeQueryTest {
    @Test void selectsExactlyOneTermCategoryAndOperation() {
        var q = NoticeQuery.resolve("2026-2027学年第二学期，2025级公选课选课时间？", "2025");
        assertThat(q.allows("course_notice:2026-2027-2:PUBLIC_ELECTIVE:COURSE_SELECTION")).isTrue();
        assertThat(q.allows("course_notice:2026-2027-1:PUBLIC_ELECTIVE:COURSE_SELECTION")).isFalse();
        assertThat(q.allows("course_notice:2026-2027-2:MAJOR_ELECTIVE:COURSE_SELECTION")).isFalse();
        assertThat(q.allows("course_notice:2026-2027-2:PUBLIC_ELECTIVE:CREDIT_RULE")).isFalse();
        assertThat(NoticeQuery.resolve("2025级公选课学分？", "2025").type()).isEqualTo("CREDIT_RULE");
        assertThat(NoticeQuery.resolve("2025级公选课补选时间？", "2025").type()).isEqualTo("SUPPLEMENT_RULE");
        var schedule = NoticeQuery.resolve("我现在打印出来的课表就是最终版吗？什么时候打印最稳妥？", "2025");
        assertThat(schedule).isNotNull();
        assertThat(schedule.category()).isEqualTo("COMMON");
        assertThat(schedule.type()).isEqualTo("GENERAL_RULE");
        assertThat(NoticeQuery.resolve("我现在打印出来的课表就是最终版吗？什么时候打印最稳妥？", null)).isNull();
    }

    @Test void refusesUnknownOrConflictingConditionsAndIndividualResults() {
        assertThat(NoticeQuery.resolve("公选课什么时候开始", null)).isNull();
        for (String q : new String[]{"2026级公选课时间", "2024、2025级公选课时间", "2025级硕士公选课时间",
                "2025级公选课和专业选修课什么时候开始", "2025级公选课报名成功了吗", "2025级专业选修网课学分",
                "2025级选课时间", "2025级第一学期公选课时间", "2025级公选课何时退选"}) {
            assertThat(NoticeQuery.resolve(q, "2025")).as(q).isNull();
        }
    }
}
