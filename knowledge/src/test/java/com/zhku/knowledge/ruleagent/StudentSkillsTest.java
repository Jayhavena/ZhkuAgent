package com.zhku.knowledge.ruleagent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.UrlResource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StudentSkillsTest {
    @TempDir Path root;

    @Test
    void autoDistinguishesAmbiguityFromNoMatchAndRespectsExplicitChoices() {
        String question = "公选课有多少学分，挂科了怎么补考？";
        assertThat(StudentSkills.route(question).ambiguous()).isTrue();
        assertThat(StudentSkills.route(question).match()).isEmpty();
        assertThat(StudentSkills.route("怎么转专业").ambiguous()).isFalse();
        assertThat(StudentSkills.resolve("exam-retake", question).orElseThrow().name()).isEqualTo("exam-retake");
        assertThat(StudentSkills.resolve("off", "补考")).isEmpty();
        assertThat(StudentSkills.resolve("made-up", "重修")).isEmpty();
    }

    @Test
    void discoversAllSixCampusSkillPacksAndResolvesCoupledDualIntentsWithCombinationCap() {
        assertThat(StudentSkills.catalogue()).extracting(StudentSkills.Info::name).containsExactly(
                "attendance-leave-exam", "discipline-sanction", "elective-credit",
                "exam-retake", "graduation-degree", "major-transfer-status");
        for (var info : StudentSkills.catalogue()) {
            String digest = StudentSkills.digest(info.name(), info.version());
            assertThat(digest).as(info.name()).matches("[0-9a-f]{64}");
            assertThat(StudentSkills.instructions(info.name(), info.version(), digest)).as(info.name()).isNotBlank();
        }

        // 双技能耦合按优先级选定主技能并关联备查工具。
        var degreeSanction = StudentSkills.route("处分未解除影响拿学位吗？");
        assertThat(degreeSanction.ambiguous()).isFalse();
        assertThat(degreeSanction.match().orElseThrow().name()).isEqualTo("graduation-degree");
        var degreeInfo = degreeSanction.match().orElseThrow();
        assertThat(StudentSkills.tools(degreeInfo.name(), degreeInfo.version(),
                StudentSkills.digest(degreeInfo.name(), degreeInfo.version())))
                .extracting(SkillTool::name).containsExactly("graduation-credits");

        assertThat(StudentSkills.resolve("auto", "受过警告处分还能申请转专业吗？").orElseThrow().name())
                .isEqualTo("major-transfer-status");
        assertThat(StudentSkills.resolve("auto", "对退学处理决定不服怎么申诉？").orElseThrow().name())
                .isEqualTo("discipline-sanction");
        assertThat(StudentSkills.resolve("auto", "无故旷课累计达到20学时会受到什么纪律处分？").orElseThrow().name())
                .isEqualTo("discipline-sanction");
        assertThat(StudentSkills.resolve("auto", "一学期请假超过总学时三分之一必须休学吗？").orElseThrow().name())
                .isEqualTo("major-transfer-status");
        assertThat(StudentSkills.resolve("auto", "缺课超过三分之一取消考核资格后还能重修吗？").orElseThrow().name())
                .isEqualTo("exam-retake");
        assertThat(StudentSkills.resolve("auto", "期末生病来不及考，缓考怎么申请？").orElseThrow().name())
                .isEqualTo("attendance-leave-exam");
        assertThat(StudentSkills.resolve("auto", "考试作弊受记过处分解除前还能重修吗？").orElseThrow().name())
                .isEqualTo("exam-retake");

        // 无关联双问与超出 2 个技能组合上限时安全回退。
        for (String fallback : List.of(
                "公选课要修多少学分，受到记过处分怎么申诉？",
                "高数挂科怎么补考，休学怎么办理？",
                "请假旷课被处分还能转专业或拿学位吗？",
                "公选课学分不够、又被记过处分，还能转专业吗？")) {
            var route = StudentSkills.route(fallback);
            assertThat(route.ambiguous()).as(fallback).isTrue();
            assertThat(route.match()).as(fallback).isEmpty();
        }
    }

    @Test
    void onlyTheFrozenPackAndItsOwnReferencesCanReachThePrompt() {
        var info = StudentSkills.resolve("auto", "公选课要修多少学分？").orElseThrow();
        String digest = StudentSkills.digest(info.name(), info.version());
        assertThat(digest).matches("[0-9a-f]{64}");
        assertThat(StudentSkills.instructions(info.name(), info.version(), digest))
                .contains("核对公选课学分", "检查数字的单位和统计周期")
                .doesNotContain("metadata", "references/", "补考", "自动获准");
        assertThat(StudentSkills.instructions(info.name(), info.version(), "0".repeat(64))).isEmpty();
        assertThat(StudentSkills.instructions(info.name(), "stale", digest)).isEmpty();
        assertThat(StudentSkills.digest(info.name(), "stale")).isEmpty();
        assertThat(StudentSkills.instructions(info.name(), info.version())).isNotEmpty();
    }

    @Test
    void discoversStandardAndLegacyManifestsAndDropsDuplicates() throws IOException {
        var standard = manifest("demo", "");
        var legacy = manifest("legacy", "version: 1.2.3\nkeywords: [课程, 选课]\n");
        var custom = manifest("custom", """
                license: MIT
                compatibility: "Java 21"
                allowed-tools: "Example"
                metadata:
                  author: "校园查证"
                  version: "1.0"
                  keywords: "Quiz,课堂"
                  requires: "报名,选课"
                  excludes: "退课"
                """);
        var index = StudentSkills.index(legacy, custom, standard);
        assertThat(index.keySet()).containsExactly("custom", "demo", "legacy");
        assertThat(index.get("demo").info()).isEqualTo(new StudentSkills.Info("demo", "技能", "1.0.0"));
        assertThat(index.get("demo").matches("技能")).isFalse();
        assertThat(index.get("legacy").matches("选课")).isTrue();
        assertThat(index.get("custom").info().version()).isEqualTo("1.0");
        assertThat(index.get("custom").matches("quiz报名")).isTrue();
        assertThat(index.get("custom").matches("课堂")).isFalse();
        assertThat(index.get("custom").matches("课堂报名后退课")).isFalse();
        assertThat(index.get("custom").load().instructions()).doesNotContain("Example", "author");
        assertThat(StudentSkills.index(standard, legacy, legacy)).containsOnlyKeys("demo");
    }

    @Test
    void rejectsAmbiguousOrUnsafeManifestsWithoutDisablingOtherSkills() throws IOException {
        var valid = manifest("valid", "");
        for (String fields : List.of("name: demo", "metadata: {author: 123}", "metadata: {version: 2}",
                "scripts: [run.sh]", "metadata: {references: 'references/../../other.md'}",
                "metadata: {references: 'references/run.sh'}", "metadata: {references: 'https://example.org/a.md'}",
                "metadata: {references: 'references/a.md,references/b.md,references/c.md,references/d.md'}",
                "metadata: {keywords: 'x,,y'}", "metadata: {keywords: 'a', keywords: 'b'}")) {
            assertThat(StudentSkills.index(valid, manifest("demo", fields + "\n"))).as(fields).containsOnlyKeys("valid");
        }
        assertThat(StudentSkills.index(valid, manifest("off", ""), manifest("auto", ""), manifest("two--words", ""),
                manifest("huge", "x".repeat(8193)), new UrlResource("https://example.org/skills/demo/SKILL.md")))
                .containsOnlyKeys("valid");
    }

    @Test
    void lazilyLoadsBoundedReferencesAndHashesTheEntireNormalizedPackage() throws IOException {
        var resource = manifest("demo", "metadata: {references: 'references/check.md'}\n");
        var pack = StudentSkills.index(resource).get("demo");
        assertThat(pack).isNotNull();
        assertThatThrownBy(pack::load).isInstanceOf(IOException.class);
        var reference = resource.getFile().toPath().resolveSibling("references/check.md");
        Files.createDirectories(reference.getParent());
        Files.writeString(reference, "参考\r\n");
        var first = pack.load();
        assertThat(first.instructions()).contains("正文", "参考");
        Files.writeString(reference, "参考\n");
        assertThat(pack.load().digest()).isEqualTo(first.digest());
        Files.writeString(reference, "修改\n");
        assertThat(pack.load().digest()).isNotEqualTo(first.digest());
        Files.writeString(reference, "一".repeat(683));
        assertThatThrownBy(pack::load).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void refusesSymbolicLinksOutsideThePack() throws IOException {
        var resource = manifest("demo", "metadata: {references: 'references/check.md'}\n");
        var pack = StudentSkillPack.parse(resource);
        var outside = Files.writeString(root.resolve("outside.md"), "不应读取");
        var reference = resource.getFile().toPath().resolveSibling("references/check.md");
        Files.createDirectories(reference.getParent());
        Files.createSymbolicLink(reference, outside);
        assertThatThrownBy(pack::load).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void loadsReferencesRelativeToTheSameLocalJar() throws IOException {
        var resource = manifest("demo", "metadata: {references: 'references/check.md'}\n");
        var jar = root.resolve("skills.jar");
        try (var stream = new JarOutputStream(Files.newOutputStream(jar))) {
            stream.putNextEntry(new JarEntry("skills/demo/SKILL.md"));
            Files.copy(resource.getFile().toPath(), stream);
            stream.putNextEntry(new JarEntry("skills/demo/references/check.md"));
            stream.write("包内参考".getBytes(StandardCharsets.UTF_8));
        }
        var packed = new UrlResource("jar:" + jar.toUri().toURL() + "!/skills/demo/SKILL.md");
        assertThat(StudentSkillPack.parse(packed).load().instructions()).contains("正文", "包内参考");
    }

    private Resource manifest(String name, String extra) throws IOException {
        var folder = root.resolve("skills").resolve(name);
        Files.createDirectories(folder);
        String main = "---\nname: " + name + "\ndescription: 技能\n" + extra + "---\n正文\n";
        return new FileSystemResource(Files.writeString(folder.resolve("SKILL.md"), main));
    }
}
