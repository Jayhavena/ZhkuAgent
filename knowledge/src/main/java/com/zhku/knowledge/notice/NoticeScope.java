package com.zhku.knowledge.notice;

import java.util.List;
import java.util.UUID;

/** 一条事实只绑定一份审核摘录；共享规则也要明确列出适用年级。 */
public record NoticeScope(UUID candidateId, Category category, List<String> cohorts) {
    public enum Category { MAJOR_ELECTIVE, PUBLIC_ELECTIVE, COMMON }

    public NoticeScope {
        if (candidateId == null || category == null || cohorts == null || cohorts.isEmpty()
                || cohorts.size() > 12 || cohorts.stream().anyMatch(y -> y == null || !y.matches("20[0-9]{2}"))
                || cohorts.stream().distinct().count() != cohorts.size()) {
            throw new IllegalArgumentException("须选择唯一审核片段、课程类别和不重复的适用年级");
        }
        cohorts = cohorts.stream().sorted().toList();
    }

    public boolean intersects(NoticeScope other) {
        return (category == other.category || category == Category.COMMON || other.category == Category.COMMON)
                && cohorts.stream().anyMatch(other.cohorts::contains);
    }
}
