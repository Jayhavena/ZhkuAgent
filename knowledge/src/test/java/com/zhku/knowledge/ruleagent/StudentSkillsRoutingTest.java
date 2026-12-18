package com.zhku.knowledge.ruleagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import static org.assertj.core.api.Assertions.assertThat;

class StudentSkillsRoutingTest {
    @Test
    void checkPerSkillRoutingCases() throws Exception {
        var files = new PathMatchingResourcePatternResolver().getResources("classpath*:skills/*/evals/routing.json");
        assertThat(files).hasSizeGreaterThanOrEqualTo(6);
        var mapper = new ObjectMapper();
        var failures = new ArrayList<String>();
        int total = 0;
        for (var resource : files) {
            try (var stream = resource.getInputStream()) {
                var cases = mapper.readTree(stream);
                assertThat(cases.isArray() && cases.size() >= 10).as(resource.getDescription()).isTrue();
                int negatives = 0;
                for (var item : cases) {
                    String question = item.required("question").textValue();
                    String expected = item.required("expected").textValue();
                    assertThat(question).isNotBlank();
                    if (expected.isEmpty()) negatives++;
                    String actual = StudentSkills.resolve("auto", question).map(StudentSkills.Info::name).orElse("");
                    if (!actual.equals(expected)) failures.add(question + " 期望 [" + expected + "] 实际 [" + actual + "]");
                    total++;
                }
                assertThat(negatives).as(resource.getDescription() + " negatives").isGreaterThanOrEqualTo(3);
            }
        }
        System.out.printf("SKILL_ROUTE packs=%d cases=%d correct=%d%n", files.length, total, total - failures.size());
        assertThat(failures).isEmpty();
    }
}
