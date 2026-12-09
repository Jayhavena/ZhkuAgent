package com.zhku.knowledge.ruleagent;

import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 混合条件缺口分析器：标准教务槽位词典 + 基于实际检索片段的分叉证据判定。
 *
 * <p>为什么采用"标准教务槽位词典 + 检索结果驱动"而非硬编码规则树：
 * <ul>
 *   <li>若对未进入核心候选的边角规定强制追问，会导致大量正常提问被误拦（Over-clarification）；</li>
 *   <li>仅当用户问题尚未声明某关键适用维度，且实际召回的核心条款文本确实围绕该维度出现相互排斥的分叉规则
 *       （如 {@code 公共选修课} 不组织补考 vs {@code 必修课/专选课} 可期初免费补考）时，才发起精准追问。</li>
 * </ul>
 */
public final class HybridSlotGapAnalyzer {

    public static final String MULTI_VALUE_MARKER = "__MULTI__";

    private static final Pattern COHORT_MENTION_PATTERN =
            Pattern.compile("(?:^|[^0-9])(20[1-3][0-9])\\s*级");
    private static final Pattern COMPARISON_PATTERN =
            Pattern.compile("区别|差别|差异|不同|比较|相比|分别|各自|和.*有什么不同|还是");
    private static final Pattern FAILURE_OR_MAKEUP_QUERY =
            Pattern.compile("挂科|不及格|没过|考砸|重修|补考|缓考|退选");
    private static final Pattern AMBIGUOUS_COURSE_PHRASE =
            Pattern.compile("选修课|这门课|一门课|挂科|考砸|没及格|没通过|不合格|课程没过");
    private static final Pattern MISSED_EXAM_QUERY =
            Pattern.compile("没去考|没参加期末考|没去参加.*考试|缺考|考试没去|漏考");
    private static final Pattern EXPLICIT_MISS_REASON =
            Pattern.compile("无故|旷考|睡过头|故意不去|迟到|缓考|急病|住院|三甲医院|申请了缓考|补办缓考|首次考核|第一次没过|正常考试");
    private static final Pattern UNSAFE_SINGLE_COURSE_DECLARATION = Pattern.compile(
            "不是|并非|不属于|不算作|不算|除了|除|排除|不含|不包括|以外|之外|除外|"
                    + "听说|据说|传言|好像|可能|也许|或许|不确定|不清楚|同学说|室友|网上说|老师说|辅导员说|"
                    + "例如|比如|举例|“|”|\"|《|》|「|」|"
                    + "体育课|体育|高数|数学|英语|物理|化学|计算机|实验课|实践课|专业课");

    public enum AcademicSlot {
        COHORT("cohort", "入学年级"),
        COURSE_TYPE("courseType", "课程性质"),
        EDUCATION_LEVEL("educationLevel", "培养层次"),
        ASSESSMENT_STATUS("assessmentStatus", "考核状态");

        private final String conditionId;
        private final String displayName;

        AcademicSlot(String conditionId, String displayName) {
            this.conditionId = conditionId;
            this.displayName = displayName;
        }

        public String conditionId() {
            return conditionId;
        }

        public String displayName() {
            return displayName;
        }
    }

    public record SlotExtraction(Map<String, String> declaredConditions, Set<String> comparativeSlots) {
    }

    public record SlotClarificationPrompt(
            String conditionId,
            String question,
            List<String> allowedValues,
            List<RulePassage> supportingPassages,
            String rationaleTag
    ) {
        public SlotClarificationPrompt {
            Objects.requireNonNull(conditionId, "conditionId 不能为空");
            Objects.requireNonNull(question, "question 不能为空");
            allowedValues = List.copyOf(Objects.requireNonNull(allowedValues));
            supportingPassages = List.copyOf(Objects.requireNonNull(supportingPassages));
            Objects.requireNonNull(rationaleTag, "rationaleTag 不能为空");
        }
    }

    private HybridSlotGapAnalyzer() {
    }

    /**
     * 从用户首问中提取已明确声明的标准教务槽位（年级、课程性质、培养层次、考核状态）。
     *
     * <p>课程性质沿用 {@link RuleAgentQuestionConditions} 的保守否定/引用/比较防线，并补充"必修课"声明提取；
     * 若提问显式在对比多个值（例如"公选课和必修课有什么区别"），记入 {@code comparativeSlots} 防止追问。</p>
     */
    public static SlotExtraction extract(String question) {
        if (question == null || question.isBlank()) {
            return new SlotExtraction(Map.of(), Set.of());
        }
        String text = question.strip();
        Map<String, String> declared = new LinkedHashMap<>();
        Set<String> comparative = new LinkedHashSet<>();

        // 1. 入学年级
        Set<String> cohorts = new LinkedHashSet<>();
        Matcher cohortMatcher = COHORT_MENTION_PATTERN.matcher(text);
        while (cohortMatcher.find()) {
            cohorts.add(cohortMatcher.group(1));
        }
        if (cohorts.size() == 1 && !COMPARISON_PATTERN.matcher(text).find()) {
            declared.put(AcademicSlot.COHORT.conditionId(), cohorts.iterator().next());
        } else if (cohorts.size() > 1) {
            comparative.add(AcademicSlot.COHORT.conditionId());
        }

        // 2. 课程性质（优先复用 PR 1 保守规则提取公选/专选；对逗号分隔但单一主体清晰的口语单问补充安全兜底提取）
        List<RuleAgentRunner.Question> split = RuleAgentTaskStore.splitQuestions(text);
        List<RuleAgentQuestionConditions.Declared> legacyCourseTypes =
                RuleAgentQuestionConditions.extract(text, split);
        if (!legacyCourseTypes.isEmpty()) {
            declared.put(AcademicSlot.COURSE_TYPE.conditionId(), legacyCourseTypes.getFirst().value());
        } else {
            boolean hasPublic = containsAny(text, "公共选修课", "公共选修", "公选课", "网络公选课", "网课公选");
            boolean hasProf = containsAny(text, "专业选修课", "专业选修", "专选课");
            boolean hasRequired = containsAny(text, "必修课", "专业必修课", "公共必修课");
            int kindCount = (hasPublic ? 1 : 0) + (hasProf ? 1 : 0) + (hasRequired ? 1 : 0);
            if (kindCount > 1 || (kindCount >= 1 && COMPARISON_PATTERN.matcher(text).find())) {
                comparative.add(AcademicSlot.COURSE_TYPE.conditionId());
            } else if (kindCount == 1 && split.size() == 1 && isSafeSingleCourseDeclaration(text)) {
                String inferredCourseType = hasPublic ? "PUBLIC" : (hasProf ? "PROFESSIONAL" : "REQUIRED");
                declared.put(AcademicSlot.COURSE_TYPE.conditionId(), inferredCourseType);
            }
        }

        // 3. 考核状态：仅匹配已明确发生的事实或澄清答复，不能把“能不能办理缓考”这类政策可行性询问误当成“已办缓考”状态，
        //    否则会掩盖同句“选修课”造成的公共选修 vs 专业选修规定分叉并漏掉澄清门控。
        boolean hasFirstFail = containsAny(text, "首次考核", "首次考砸", "第一次挂科", "第一次没过", "正常考试没过", "初考不及格");
        boolean hasAbsent = containsAny(text, "旷考", "无故不参加", "无故缺考", "睡过头", "无故没去");
        boolean hasDeferred = "缓考".equals(text) || "已缓考".equals(text)
                || containsAny(text, "已办缓考", "已申请缓考", "已批缓考", "拟补办缓考", "申请了缓考", "办理了缓考",
                        "急病住院", "突发疾病", "突发重大疾病", "考后三日", "三甲医院");
        boolean hasViolation = containsAny(text, "作弊", "违纪", "带小抄");
        int statusCount = (hasFirstFail ? 1 : 0) + (hasAbsent ? 1 : 0) + (hasDeferred ? 1 : 0) + (hasViolation ? 1 : 0);
        if (statusCount > 1 || (statusCount >= 1 && COMPARISON_PATTERN.matcher(text).find())) {
            comparative.add(AcademicSlot.ASSESSMENT_STATUS.conditionId());
        } else if (statusCount == 1) {
            if (hasFirstFail) {
                declared.put(AcademicSlot.ASSESSMENT_STATUS.conditionId(), "FIRST_FAIL");
            } else if (hasAbsent) {
                declared.put(AcademicSlot.ASSESSMENT_STATUS.conditionId(), "ABSENT");
            } else if (hasDeferred) {
                declared.put(AcademicSlot.ASSESSMENT_STATUS.conditionId(), "DEFERRED");
            } else {
                declared.put(AcademicSlot.ASSESSMENT_STATUS.conditionId(), "DISCIPLINARY_VIOLATION");
            }
        }

        // 4. 培养层次
        boolean hasUg = containsAny(text, "本科生", "普通本科", "全日制本科", "本科阶段");
        boolean hasUpgrade = containsAny(text, "专升本");
        boolean hasGrad = containsAny(text, "研究生", "硕士");
        int levelCount = (hasUg ? 1 : 0) + (hasUpgrade ? 1 : 0) + (hasGrad ? 1 : 0);
        if (levelCount > 1) {
            comparative.add(AcademicSlot.EDUCATION_LEVEL.conditionId());
        } else if (levelCount == 1) {
            if (hasUg) {
                declared.put(AcademicSlot.EDUCATION_LEVEL.conditionId(), "UNDERGRADUATE");
            } else if (hasUpgrade) {
                declared.put(AcademicSlot.EDUCATION_LEVEL.conditionId(), "UPGRADE");
            } else {
                declared.put(AcademicSlot.EDUCATION_LEVEL.conditionId(), "GRADUATE");
            }
        }

        return new SlotExtraction(Map.copyOf(declared), Set.copyOf(comparative));
    }

    /**
     * 基于实际检索结果检验是否存在尚未声明且触发结论分叉的关键条件。
     */
    public static Optional<SlotClarificationPrompt> analyze(
            String query,
            Map<String, String> knownConditions,
            Set<String> comparativeSlots,
            RuleRetrievalResult retrieval,
            int currentClarifications,
            int maxClarifications
    ) {
        if (currentClarifications >= maxClarifications || retrieval == null || retrieval.passages().isEmpty()) {
            return Optional.empty();
        }
        String text = query == null ? "" : query.strip();
        Map<String, String> known = knownConditions == null ? Map.of() : knownConditions;
        Set<String> comparative = comparativeSlots == null ? Set.of() : comparativeSlots;
        List<RulePassage> window = retrieval.passages().stream().limit(4).toList();

        // 1. 课程性质分叉：询问挂科/补考/重修/缓考处理但未指明选修/必修类型且尚未明确具体考核例外情形（如旷考/住院缓考）
        if (!known.containsKey(AcademicSlot.COURSE_TYPE.conditionId())
                && !comparative.contains(AcademicSlot.COURSE_TYPE.conditionId())
                && !known.containsKey(AcademicSlot.ASSESSMENT_STATUS.conditionId())
                && !comparative.contains(AcademicSlot.ASSESSMENT_STATUS.conditionId())
                && FAILURE_OR_MAKEUP_QUERY.matcher(text).find()
                && AMBIGUOUS_COURSE_PHRASE.matcher(text).find()
                && !COMPARISON_PATTERN.matcher(text).find()) {
            List<RulePassage> publicRules = window.stream()
                    .filter(p -> p.content().contains("公共选修课"))
                    .toList();
            List<RulePassage> nonPublicRules = window.stream()
                    .filter(p -> p.content().contains("必修课") || p.content().contains("专业选修课"))
                    .toList();
            if (!publicRules.isEmpty() && !nonPublicRules.isEmpty()) {
                List<String> values = text.contains("选修")
                        ? List.of("PUBLIC", "PROFESSIONAL")
                        : List.of("PUBLIC", "PROFESSIONAL", "REQUIRED");
                String promptQuestion = text.contains("选修")
                        ? "公共选修课与专业选修课在重修、补考和缓考上的规定不同。请问您咨询的是公共选修课还是专业选修课？"
                        : "公共选修课、专业选修课与必修课在补考、重修和缓考上的适用规定不同。请问您咨询的是哪一类课程（公共选修课 / 专业选修课 / 必修课）？";
                List<RulePassage> support = new ArrayList<>();
                support.add(publicRules.getFirst());
                if (!nonPublicRules.getFirst().chunkId().equals(publicRules.getFirst().chunkId())) {
                    support.add(nonPublicRules.getFirst());
                }
                return Optional.of(new SlotClarificationPrompt(
                        AcademicSlot.COURSE_TYPE.conditionId(),
                        promptQuestion,
                        values,
                        support,
                        "SLOT_GAP_COURSE_TYPE_BRANCH"));
            }
        }

        // 2. 考核状态分叉：询问"没去考试/缺考会怎样"但未说明是否无故（旷考）或已有正当原因（缓考）
        // 校规正文常使用"按缺考处理""不参加课程学习和考核"而非字面"旷考"，故需同步覆盖这些规范表述。
        if (!known.containsKey(AcademicSlot.ASSESSMENT_STATUS.conditionId())
                && !comparative.contains(AcademicSlot.ASSESSMENT_STATUS.conditionId())
                && MISSED_EXAM_QUERY.matcher(text).find()
                && !EXPLICIT_MISS_REASON.matcher(text).find()
                && !COMPARISON_PATTERN.matcher(text).find()) {
            List<RulePassage> absentRules = window.stream()
                    .filter(p -> containsAny(p.content(), "旷考", "缺考", "不参加课程学习和考核"))
                    .toList();
            List<RulePassage> deferOrMakeupRules = window.stream()
                    .filter(p -> p.content().contains("缓考") || p.content().contains("补考"))
                    .toList();
            if (!absentRules.isEmpty() && !deferOrMakeupRules.isEmpty()) {
                List<RulePassage> support = new ArrayList<>();
                support.add(absentRules.getFirst());
                if (!deferOrMakeupRules.getFirst().chunkId().equals(absentRules.getFirst().chunkId())) {
                    support.add(deferOrMakeupRules.getFirst());
                }
                return Optional.of(new SlotClarificationPrompt(
                        AcademicSlot.ASSESSMENT_STATUS.conditionId(),
                        "未参加考试的后果取决于是否已获批缓考或属于无故旷考。请问您属于哪种情况：无故缺考/未办手续（旷考）、已办或拟补办缓考，还是正常参加考试但首次未通过？",
                        List.of("ABSENT", "DEFERRED", "FIRST_FAIL"),
                        support,
                        "SLOT_GAP_ASSESSMENT_STATUS_BRANCH"));
            }
        }

        return Optional.empty();
    }

    /** 将已知澄清条件拼接为明确中文检索后缀，供 RE_RETRIEVE 强化向量/词法二次召回。 */
    public static String toChineseConditionDescription(Map<String, String> conditions) {
        if (conditions == null || conditions.isEmpty()) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        String cohort = conditions.get(AcademicSlot.COHORT.conditionId());
        if (cohort != null && !cohort.isBlank()) {
            parts.add(cohort.endsWith("级") ? cohort : cohort + "级");
        }
        String courseType = conditions.get(AcademicSlot.COURSE_TYPE.conditionId());
        if ("PUBLIC".equals(courseType)) {
            parts.add("公共选修课");
        } else if ("PROFESSIONAL".equals(courseType)) {
            parts.add("专业选修课");
        } else if ("REQUIRED".equals(courseType)) {
            parts.add("必修课");
        }
        String status = conditions.get(AcademicSlot.ASSESSMENT_STATUS.conditionId());
        if ("ABSENT".equals(status)) {
            parts.add("旷考 缺考 无故不参加期末考试");
        } else if ("DEFERRED".equals(status)) {
            parts.add("缓考");
        } else if ("FIRST_FAIL".equals(status)) {
            parts.add("首次考核不合格 补考 重修");
        } else if ("MAKEUP_FAIL".equals(status)) {
            parts.add("补考不及格 重修");
        } else if ("DISQUALIFIED".equals(status)) {
            parts.add("取消考核资格 取消考试资格");
        } else if ("DISCIPLINARY_VIOLATION".equals(status)) {
            parts.add("考试违纪 作弊");
        }
        String level = conditions.get(AcademicSlot.EDUCATION_LEVEL.conditionId());
        if ("UNDERGRADUATE".equals(level)) {
            parts.add("全日制本科");
        } else if ("UPGRADE".equals(level)) {
            parts.add("专升本");
        } else if ("GRADUATE".equals(level)) {
            parts.add("研究生");
        }
        return String.join(" ", parts);
    }

    private static boolean isSafeSingleCourseDeclaration(String text) {
        return !UNSAFE_SINGLE_COURSE_DECLARATION.matcher(text).find();
    }

    private static boolean containsAny(String text, String... candidates) {
        for (String c : candidates) {
            if (text.contains(c)) {
                return true;
            }
        }
        return false;
    }
}
