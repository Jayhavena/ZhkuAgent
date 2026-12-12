package com.zhku.knowledge.security;

import java.util.Set;

public record StudentMemory(String cohort, String educationLevel, String detail) {
    public static final StudentMemory EMPTY = new StudentMemory(null, null, "BRIEF");

    public StudentMemory {
        if ((cohort != null && !cohort.matches("20[1-3][0-9]"))
                || (educationLevel != null && !Set.of("UNDERGRADUATE", "UPGRADE", "GRADUATE").contains(educationLevel))
                || !("BRIEF".equals(detail) || "DETAILED".equals(detail))) {
            throw new IllegalArgumentException("无效的记忆选项");
        }
    }
}
