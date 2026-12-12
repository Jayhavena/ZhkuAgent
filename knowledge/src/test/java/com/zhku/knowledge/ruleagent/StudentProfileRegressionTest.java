package com.zhku.knowledge.ruleagent;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 固定相同的已勾选资料，对照最终会进入年级硬过滤与培养层次条件的值。 */
class StudentProfileRegressionTest {
    record Case(String question, String cohort, String level) {}

    @Test
    void finalFiltersReflectTheSubjectOfThisQuestion() {
        var options = new TaskOptions("2025", "UPGRADE", "off");
        var cases = List.of(
                new Case("我不是2025级，重修要交钱吗？", "", ""),
                new Case("我弟弟挂科怎么处理？", "", ""),
                new Case("我是2025级，替我弟弟问重修", "", ""),
                new Case("24级能参加补考吗？", "2024", "UPGRADE"),
                new Case("2024年入学能补考吗？", "2024", "UPGRADE"),
                new Case("我是24级本科生，公选课挂科能申请重修吗？", "2024", "UNDERGRADUATE"),
                new Case("我不是本科生，怎么补考？", "", ""),
                new Case("2024届怎么补考？", "", "UPGRADE"),
                new Case("2024级和2025级有什么区别？", "", ""),
                new Case("替同学问，2024级研究生怎么重修？", "2024", "GRADUATE"),
                new Case("我是2024级专升本学生，能补考吗？", "2024", "UPGRADE"),
                new Case("公选课毕业要多少学分？", "2025", "UPGRADE"));
        var failures = new ArrayList<String>();
        for (Case test : cases) {
            Map<String, String> stored = new LinkedHashMap<>();
            options.freeze(test.question(), stored);
            var effective = new LinkedHashMap<>(TaskOptions.Frozen.from(stored).defaults());
            effective.putAll(HybridSlotGapAnalyzer.extract(test.question()).declaredConditions());
            if (!test.cohort().equals(effective.getOrDefault("cohort", ""))
                    || !test.level().equals(effective.getOrDefault("educationLevel", ""))) {
                failures.add(test.question() + " 实际条件 " + effective);
            }
        }
        System.out.printf("PROFILE_FILTER cases=%d correct=%d%n", cases.size(), cases.size() - failures.size());
        assertThat(failures).isEmpty();
    }
}
