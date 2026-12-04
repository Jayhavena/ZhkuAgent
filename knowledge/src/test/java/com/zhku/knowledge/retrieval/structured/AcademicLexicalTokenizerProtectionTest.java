package com.zhku.knowledge.retrieval.structured;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 离线参数化测试：小数/版本号、带小数点或连字符的条款号、字母数字课程代码
 * 在查询词法侧必须作为完整词元保留，不能被拆成 `cs`/`101` 之类的碎片。
 *
 * <p>为什么单独锁定"受保护词元"：PG {@code simple} 配置会把 {@code CS-101}
 * 解析成短语、把 {@code GB/T-1234} 看成单个词形，若索引与查询两侧词形不一致，
 * 混合召回会静默漏掉最关键的课程代码与精确条款号。</p>
 */
class AcademicLexicalTokenizerProtectionTest {

    private static final Set<String> FORBIDDEN_RAW = Set.of("/", "?", "!", "（", "）");

    @ParameterizedTest
    @ValueSource(strings = {
            "3.5", "2.0", "0.75", "1.2.3",
            "第24条", "第二十四条", "第3.2条", "第24-1条",
            "CS-101", "ERR_404", "GB/T-1234", "ZK-2025-01"
    })
    void protectedTokenIsRetainedAndEveryBuilderEmitsPgSafeLexemes(String token) {
        List<String> terms = AcademicLexicalTokenizer.extractQueryTerms(token);
        String indexable = AcademicLexicalTokenizer.toIndexableTokens(token);
        String broadOr = AcademicLexicalTokenizer.toTsQueryOrExpression(token).orElseThrow();
        String focusOr = AcademicLexicalTokenizer.toFocusTsQueryOrExpression(token).orElseThrow();
        String focusAnd = AcademicLexicalTokenizer.toFocusTsQueryAndExpression(token + " 重修").orElseThrow();

        assertThat(terms)
                .as("查询词表必须保留原始受保护词形（大小写归一）")
                .contains(token.toLowerCase(Locale.ROOT));

        assertPgSafe(indexable);
        assertPgSafe(broadOr);
        assertPgSafe(focusOr);
        assertPgSafe(focusAnd);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "3.5", "2.0", "0.75", "1.2.3", "v1.2.3", "V2.0",
            "第3.2条", "第24-1条"
    })
    void numericVersionAndClauseLexemesStaySingleAlignedUnitOnIndexAndQuerySides(String token) {
        String indexable = AcademicLexicalTokenizer.toIndexableTokens(token);
        String queryOr = AcademicLexicalTokenizer.toTsQueryOrExpression(token).orElseThrow();

        // 索引侧与查询侧必须落到同一个完整词形，否则 to_tsvector/@@ to_tsquery 无法互相命中。
        assertThat(indexable).isEqualTo(queryOr);
        assertThat(indexable).doesNotContain(" ");
        assertThat(AcademicLexicalTokenizer.extractQueryTerms(token)).containsExactly(token.toLowerCase(Locale.ROOT));
    }

    @Test
    void alphanumericCodesStaySingleUnitOnIndexSideAndAddLegacyFallbackOnQuerySide() {
        Map<String, String> expectedLegacy = Map.of(
                "CS-101", "cs & 101",
                "ERR_404", "err & 404",
                "GB/T-1234", "gb & 1234",
                "ZK-2025-01", "zk & 2025 & 01");
        for (Map.Entry<String, String> entry : expectedLegacy.entrySet()) {
            String token = entry.getKey();
            String indexable = AcademicLexicalTokenizer.toIndexableTokens(token);
            String queryOr = AcademicLexicalTokenizer.toTsQueryOrExpression(token).orElseThrow();

            assertThat(indexable).doesNotContain(" ").startsWith("zhkucode");
            assertThat(queryOr).isEqualTo("(" + indexable + " | (" + entry.getValue() + "))");
            assertThat(AcademicLexicalTokenizer.extractQueryTerms(token))
                    .containsExactly(token.toLowerCase(Locale.ROOT));
        }
    }

    @Test
    void prefixedVersionsTrailingPunctuationAndAdjacentDecimalsDoNotSplitIncorrectly() {
        assertThat(AcademicLexicalTokenizer.extractQueryTerms("GPA-3.50"))
                .contains("3.50", "gpa")
                .doesNotContain("gpa-3", "50", "3", "5");
        assertThat(AcademicLexicalTokenizer.toIndexableTokens("GPA-3.50").split("\\s+"))
                .contains("3.50", "gpa")
                .doesNotContain("gpa-3", "50");

        assertThat(AcademicLexicalTokenizer.extractQueryTerms("v1.2.3"))
                .containsExactly("v1.2.3");
        assertThat(AcademicLexicalTokenizer.extractQueryTerms("V2.0"))
                .containsExactly("v2.0");
        assertThat(AcademicLexicalTokenizer.toIndexableTokens("V2.0"))
                .isEqualTo(AcademicLexicalTokenizer.toIndexableTokens("v2.0"));

        assertThat(AcademicLexicalTokenizer.extractQueryTerms("3.5."))
                .containsExactly("3.5");
        assertThat(AcademicLexicalTokenizer.extractQueryTerms("CS-101."))
                .containsExactly("cs-101");
    }

    @Test
    void decimalDoesNotLeakStandaloneIntegerFragments() {
        assertThat(AcademicLexicalTokenizer.extractQueryTerms("3.5")).doesNotContain("3", "5");
        assertThat(AcademicLexicalTokenizer.extractQueryTerms("0.75")).doesNotContain("0", "75");
        assertThat(AcademicLexicalTokenizer.extractQueryTerms("1.2.3")).doesNotContain("1", "2", "3", "1.2", "2.3");
    }

    @Test
    void courseCodeDoesNotLeakStandaloneFragments() {
        assertThat(AcademicLexicalTokenizer.extractQueryTerms("CS-101")).doesNotContain("cs", "101");
        assertThat(AcademicLexicalTokenizer.extractQueryTerms("ERR_404")).doesNotContain("err", "404");
        assertThat(AcademicLexicalTokenizer.extractQueryTerms("GB/T-1234")).doesNotContain("gb", "t", "1234");
        assertThat(AcademicLexicalTokenizer.extractQueryTerms("ZK-2025-01"))
                .doesNotContain("zk", "2025", "01");
    }

    @Test
    void protectedTokenComparisonIsCaseInsensitive() {
        assertThat(AcademicLexicalTokenizer.extractQueryTerms("cs-101")).contains("cs-101");
        assertThat(AcademicLexicalTokenizer.toIndexableTokens("cs-101"))
                .isEqualTo(AcademicLexicalTokenizer.toIndexableTokens("CS-101"));
        assertThat(AcademicLexicalTokenizer.toTsQueryOrExpression("cs-101"))
                .isEqualTo(AcademicLexicalTokenizer.toTsQueryOrExpression("CS-101"));
        assertThat(AcademicLexicalTokenizer.toFocusTsQueryOrExpression("gb/t-1234"))
                .isEqualTo(AcademicLexicalTokenizer.toFocusTsQueryOrExpression("GB/T-1234"));
        assertThat(AcademicLexicalTokenizer.toIndexableTokens("gb/t-1234"))
                .isEqualTo(AcademicLexicalTokenizer.toIndexableTokens("GB/T-1234"));
    }

    @Test
    void existingClauseNormalizationSynonymsAndAcademicTermsArePreserved() {
        assertThat(AcademicLexicalTokenizer.extractQueryTerms("第24条"))
                .contains("第24条", "第二十四条");
        assertThat(AcademicLexicalTokenizer.extractQueryTerms("第二十四条"))
                .contains("第24条", "第二十四条");
        assertThat(AcademicLexicalTokenizer.extractQueryTerms("公选课"))
                .contains("公选课", "公共选修课");
        assertThat(AcademicLexicalTokenizer.extractQueryTerms("公共选修课"))
                .contains("公选课", "公共选修课");
        assertThat(AcademicLexicalTokenizer.extractQueryTerms("GPA"))
                .contains("gpa", "平均学分绩点", "学分绩点", "绩点");

        String punctuationQuery = "第二十四条（重修/缓考）?!";
        assertThat(AcademicLexicalTokenizer.toIndexableTokens(punctuationQuery))
                .doesNotContain("/", "?", "!", "（", "）");
        assertThat(AcademicLexicalTokenizer.toTsQueryOrExpression(punctuationQuery).orElseThrow())
                .doesNotContain("/", "?", "!", "（", "）");
        assertThat(AcademicLexicalTokenizer.toFocusTsQueryAndExpression(punctuationQuery).orElseThrow())
                .doesNotContain("/", "?", "!", "（", "）");
    }

    private static void assertPgSafe(String expression) {
        assertThat(expression).isNotBlank();
        for (String raw : FORBIDDEN_RAW) {
            assertThat(expression).as("PG 词法表达式不能包含原始标点 %s", raw).doesNotContain(raw);
        }
    }
}
