package com.zhku.knowledge.ruleagent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StudentSkillToolsTest {
    private static final String VERSION = "2.0.0";
    @TempDir Path root;

    @Test
    void returnsOnlyTheSelectedPacksFixedQueriesInManifestOrder() {
        var info = StudentSkills.resolve("auto", "我公选课挂科了会影响毕业吗？").orElseThrow();
        assertThat(info.name()).isEqualTo("exam-retake");
        assertThat(info.version()).isEqualTo(VERSION);
        var retake = StudentSkills.tools(info.name(), VERSION, StudentSkills.digest(info.name(), VERSION));
        var elective = StudentSkills.tools("elective-credit", VERSION, StudentSkills.digest("elective-credit", VERSION));
        assertThat(retake).extracting(SkillTool::name).containsExactly("retake-rules", "graduation-credits");
        assertThat(retake).extracting(SkillTool::query).containsExactly("课程成绩不合格 补考 重修 条件", "毕业要求 毕业资格 总学分 未达到毕业要求 结业");
        assertThat(elective).extracting(SkillTool::name).containsExactly("elective-credits", "graduation-credits");
        assertThat(elective.getFirst().query()).isEqualTo("公共选修课 学分要求 每学期 修读上限");
        assertThat(elective.getLast()).isEqualTo(retake.getLast());
        assertThatThrownBy(retake::clear).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void requiresMatchingNameVersionAndNonemptyDigestEvenForLegacyTasks() {
        String name = "exam-retake";
        var digest = StudentSkills.digest(name, VERSION);
        assertThat(StudentSkills.instructions(name, VERSION, "")).isNotBlank();
        assertThat(StudentSkills.tools(name, VERSION, "")).isEmpty();
        assertThat(StudentSkills.tools(name, VERSION, null)).isEmpty();
        assertThat(StudentSkills.tools(name, VERSION, "0".repeat(64))).isEmpty();
        assertThat(StudentSkills.tools(name, "1.0.0", digest)).isEmpty();
        assertThat(StudentSkills.tools("elective-credit", VERSION, digest)).isEmpty();
        assertThat(StudentSkills.tools("unknown", VERSION, digest)).isEmpty();
        assertThat(StudentSkills.tools(null, VERSION, digest)).isEmpty();
    }

    @Test
    void compatibilityFieldsNeitherGrantToolsNorOverrideQueries() throws IOException {
        String allowed = "allowed-tools: 'retake-rules'\n";
        assertThat(StudentSkillPack.parse(manifest(allowed)).load().tools()).isEmpty();
        var pack = StudentSkillPack.parse(manifest(allowed + """
                metadata:
                  zhku-tools: "graduation-credits"
                  query: "外部自定义查询"
                """));
        var content = pack.load();
        assertThat(content.tools()).extracting(SkillTool::query).containsExactly("毕业要求 毕业资格 总学分 未达到毕业要求 结业");
        assertThat(content.instructions()).doesNotContain("外部自定义查询", "retake-rules", "graduation-credits");
        manifest(allowed);
        assertThatThrownBy(pack::load).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsWholeManifestForUnknownDuplicateOrMalformedToolLists() throws IOException {
        for (var value : List.of("''", "[retake-rules]", "'retake-rules, retake-rules'", "'retake-rules,'",
                "'retake-rules,unknown'", "'RETAKE-RULES'", "'retake- rules'", "'../tools/check.md'",
                "'scripts/run.sh'", "'https://example.org/query'", "'SELECT 1'", "'毕业要求 毕业资格 总学分 未达到毕业要求 结业'")) {
            var invalid = manifest("metadata:\n  zhku-tools: " + value + "\n");
            assertThat(StudentSkills.index(invalid)).as(value).isEmpty();
        }
        assertThat(StudentSkills.index(manifest("zhku-tools: 'retake-rules'\n"))).isEmpty();
    }

    private Resource manifest(String fields) throws IOException {
        var folder = Files.createDirectories(root.resolve("skills/demo"));
        var text = "---\nname: demo\ndescription: 技能\n" + fields + "---\n正文\n";
        return new FileSystemResource(Files.writeString(folder.resolve("SKILL.md"), text));
    }
}
