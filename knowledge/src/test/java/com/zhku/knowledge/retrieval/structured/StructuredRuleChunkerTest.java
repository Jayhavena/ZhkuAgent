package com.zhku.knowledge.retrieval.structured;

import com.zhku.knowledge.ingestion.ExtractedPdfPage;
import com.zhku.knowledge.retrieval.structured.StructuredRuleChunker.Metadata;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.ChunkRole;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.EffectiveStatus;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.StructuredRuleChunk;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;

/**
 * 结构化父子切分器、教务词法分词器及 GitOps 离线 CLI 单元测试。
 */
class StructuredRuleChunkerTest {

    private static final String SAMPLE_SHA = "a".repeat(64);

    @Test
    void parsesHierarchyDeterministicallyAndNormalizesClauseNumbers() {
        String text = """
                第一编　学籍与课程管理
                第二章　课程修读与考核
                第三节　选修课程
                第24条　全日制本科学生每学期应按人才培养方案要求修读公共选修课与专业选修课。
                第二十五条　公共选修课考核不合格者应按规定重修。
                """;
        var chunker = new StructuredRuleChunker();
        var metadata = new Metadata(
                "student_handbook_academic",
                "2025.9.2",
                "本科生学生手册（2025版）",
                "学生手册",
                "STUDENT_HANDBOOK_RULES",
                List.of("2024", "2025"),
                EffectiveStatus.ACTIVE,
                "sample.txt",
                SAMPLE_SHA,
                "structured-parent-child-v1");

        StructuredRuleDocument first = chunker.chunkText(text, metadata);
        StructuredRuleDocument second = chunker.chunkText(text, metadata);

        assertThat(first).isEqualTo(second);
        assertThat(first.applicableCohorts()).containsExactly("2024", "2025");
        assertThat(first.chunks()).hasSize(2);
        assertThat(first.chunks()).allSatisfy(chunk -> assertThat(chunk.chunkRole()).isEqualTo(ChunkRole.PARENT));

        StructuredRuleChunk clause24 = first.chunks().getFirst();
        assertThat(clause24.clauseNo()).isEqualTo("第二十四条");
        assertThat(clause24.hierarchyPath())
                .isEqualTo("第一编 学籍与课程管理 > 第二章 课程修读与考核 > 第三节 选修课程 > 第二十四条");
        assertThat(clause24.partTitle()).isEqualTo("第一编 学籍与课程管理");
        assertThat(clause24.chapterTitle()).isEqualTo("第二章 课程修读与考核");
        assertThat(clause24.sectionTitle()).isEqualTo("第三节 选修课程");
        assertThat(clause24.lexicalTokens()).contains("第二十四条", "第24条", "公共选修课", "专业选修课");
    }

    @Test
    void preservesProvisosAndEnumerationsInsideChildChunksWithoutDetaching() {
        String longClause = """
                第一编　教学管理
                第二章　选修与重修
                第二十六条　全日制普通本科学生修读公共选修课时，每学期所选学分应不超过学校公布的学分上限标准，并在教学系统规定时间内完成选课、退选与改选确认手续，逾期未确认者视为放弃本轮选课资格且不予补报。
                学生如因教学计划调整或培养方案跨年级衔接导致课程学分出现差异的，应当以所在年级对应的人才培养方案作为核算依据，不得擅自混用高年级或低年级的选修学分上限规定。
                但有下列情形之一的除外：
                （一）经教务处审批同意参与辅修专业或微专业学习的；
                （二）毕业班最后一学年因学分缺口申请跨学期重修并获学院审核备案的。
                """;
        var chunker = new StructuredRuleChunker(180);
        var metadata = new Metadata(
                "student_handbook_academic",
                "2024.9.1",
                "学生手册测试",
                "学生手册",
                "STUDENT_HANDBOOK_RULES",
                List.of("2024"),
                EffectiveStatus.ACTIVE,
                "long.txt",
                SAMPLE_SHA,
                "structured-parent-child-v1");

        StructuredRuleDocument doc = chunker.chunkText(longClause, metadata);
        List<StructuredRuleChunk> parents = doc.chunks().stream()
                .filter(c -> c.chunkRole() == ChunkRole.PARENT)
                .toList();
        List<StructuredRuleChunk> children = doc.chunks().stream()
                .filter(c -> c.chunkRole() == ChunkRole.CHILD)
                .toList();

        assertThat(parents).hasSize(1);
        assertThat(children).hasSizeGreaterThanOrEqualTo(2);
        String parentKey = parents.getFirst().chunkKey();
        assertThat(children).allSatisfy(child -> {
            assertThat(child.parentChunkKey()).isEqualTo(parentKey);
            assertThat(child.clauseNo()).isEqualTo("第二十六条");
            assertThat(child.content()).startsWith("[第一编 教学管理 > 第二章 选修与重修 > 第二十六条]");
        });

        // 但书与全部列举项必须落在同一子切片内，绝不允许把“（一）”或“但……除外”与主体切散。
        StructuredRuleChunk provisoChild = children.stream()
                .filter(c -> c.content().contains("但有下列情形之一的除外"))
                .findFirst()
                .orElseThrow();
        assertThat(provisoChild.content())
                .contains("不得擅自混用高年级或低年级的选修学分上限规定")
                .contains("但有下列情形之一的除外")
                .contains("（一）经教务处审批同意参与辅修专业或微专业学习的")
                .contains("（二）毕业班最后一学年因学分缺口申请跨学期重修并获学院审核备案的");
    }

    @Test
    void academicLexicalTokenizerNormalizesClausesSynonymsAndTsQueries() {
        assertThat(AcademicLexicalTokenizer.extractClauseNo("请问第24条关于重修怎么写"))
                .contains("第二十四条");
        assertThat(AcademicLexicalTokenizer.extractClauseNo("参见第一百零五条"))
                .contains("第一百零五条");

        String tokens = AcademicLexicalTokenizer.toIndexableTokens("第24条 公共选修课重修不组织补考。");
        assertThat(tokens).contains("第24条", "第二十四条", "公共选修课", "公选课", "重修", "补考");

        String focusAnd = AcademicLexicalTokenizer.toFocusTsQueryAndExpression("公选课能不能重修")
                .orElseThrow();
        assertThat(focusAnd).contains("(公选课 | 公共选修课)").contains("& 重修");
        assertThat(AcademicLexicalTokenizer.toTsQueryOrExpression("第二十四条（重修/缓考）?!"))
                .isPresent()
                .get()
                .satisfies(expr -> assertThat(expr).doesNotContain("（", "）", "?", "!", "/"));
    }

    @Test
    void cliProducesDeterministicJsonAndMarkdownWithSha256(@TempDir Path tempDir) throws Exception {
        Path input = tempDir.resolve("handbook-excerpt.txt");
        Files.writeString(input, """
                第一章 总则
                第二条 全日制本科生均应参加选修课学习。
                第三条 公共选修课不及格按重修处理。
                """, StandardCharsets.UTF_8);

        Path json1 = tempDir.resolve("out/doc1.json");
        Path md1 = tempDir.resolve("out/doc1.md");
        Path json2 = tempDir.resolve("out/doc2.json");
        Path md2 = tempDir.resolve("out/doc2.md");

        StructuredRuleDocument first = RuleHandbookChunkerCli.run(new String[]{
                "--input", input.toString(),
                "--doc-family", "student_handbook_academic",
                "--doc-version", "2025.9.2",
                "--title", "学生手册节选",
                "--cohorts", "2024, 2025",
                "--output-json", json1.toString(),
                "--output-md", md1.toString()
        });
        RuleHandbookChunkerCli.run(new String[]{
                "--input", input.toString(),
                "--doc-family", "student_handbook_academic",
                "--doc-version", "2025.9.2",
                "--title", "学生手册节选",
                "--cohorts", "2025,2024",
                "--output-json", json2.toString(),
                "--output-md", md2.toString()
        });

        assertThat(first.sourceSha256()).matches("[0-9a-f]{64}");
        assertThat(Files.readString(json1)).isEqualTo(Files.readString(json2));
        assertThat(Files.readString(md1)).isEqualTo(Files.readString(md2));
        assertThat(Files.readString(md1)).contains(first.sourceSha256()).contains("第二条");
    }

    @Test
    void chunkPagesStripsTocRunningHeadersAndRejoinsPdfSoftWrapsWithoutSwallowingAppendix() {
        List<ExtractedPdfPage> pages = List.of(
                new ExtractedPdfPage(9, """
                        目　录
                        1. 仲恺农业工程学院章程………………………………………………1
                        2. 普通高等学校学生管理规定…………………………………………22
                        3. 本科生课程考核管理规定……………………………………………60
                        """),
                new ExtractedPdfPage(10, """
                        ◎2025版学生手册◎
                        2025版页眉测试
                        仲恺农业工程学院本科课程考核管理规定
                        第一章 总则
                        第一条 全日制普通本科生应当按照教学计
                        划规定参加课程考
                        10
                        """),
                new ExtractedPdfPage(11, """
                        2025版页眉测试
                        核，按时完成作业与实验。
                        第二条 课程考核分为考试和考查两种。
                        但有下列情形之一的除外：
                        （一）经教务处批准办理免听的；
                        （二）因公请假获准缓考的。
                        11
                        """),
                new ExtractedPdfPage(12, """
                        ◎2025版学生手册◎
                        2025版页眉测试
                        第三条 本规定由教务处负责解释。
                        附件1
                        课程考核登记申请表
                        姓名 学号 学院 备注
                        12
                        """)
        );

        var metadata = new Metadata(
                "handbook_pdf_cleanup_test",
                "2025.9.2",
                "学生手册测试",
                "学生手册",
                "STUDENT_HANDBOOK_RULES",
                List.of("ALL"),
                EffectiveStatus.ACTIVE,
                "handbook.pdf",
                SAMPLE_SHA,
                "structured-parent-child-v1");

        StructuredRuleDocument doc = new StructuredRuleChunker().chunkPages(pages, metadata);
        List<StructuredRuleChunk> parents = doc.chunks().stream()
                .filter(c -> c.chunkRole() == ChunkRole.PARENT)
                .toList();

        assertThat(parents).hasSize(3);
        assertThat(parents).noneSatisfy(c -> assertThat(c.content())
                .contains("◎2025版学生手册◎")
                .contains("2025版页眉测试")
                .contains("…………")
                .contains("课程考核登记申请表"));

        StructuredRuleChunk clause1 = parents.getFirst();
        assertThat(clause1.clauseNo()).isEqualTo("第一条");
        assertThat(clause1.content()).contains("按照教学计划规定参加课程考核，按时完成作业与实验。");

        StructuredRuleChunk clause3 = parents.get(2);
        assertThat(clause3.clauseNo()).isEqualTo("第三条");
        assertThat(clause3.content()).doesNotContain("附件1").doesNotContain("姓名 学号");
    }
}
