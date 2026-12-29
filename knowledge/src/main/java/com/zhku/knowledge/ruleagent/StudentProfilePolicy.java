package com.zhku.knowledge.ruleagent;

import java.text.Normalizer;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 区分本题适用对象、允许继承的资料和可请学生确认的自述。只读原题，不读写账号。 */
public final class StudentProfilePolicy {
    private static final String COHORT = "cohort";
    private static final String LEVEL = "educationLevel";
    private static final Pattern SPACE = Pattern.compile("(?U)\\s+");
    // 和 StudentMemory 采用同一入学年范围。届别是毕业年份，不能按学制倒推入学年份。
    private static final String ENTRY_SUFFIX = "(?:级|年(?:春季|秋季)?入学)";
    private static final String ENTRY = "(?<![0-9])((?:20)?[1-3][0-9])" + ENTRY_SUFFIX;
    private static final String EDUCATION = "专升本|(?:全日制)?(?:普通)?本科(?:生|阶段)?|(?:硕士|博士)(?:研究生)?|研究生";
    private static final Pattern ENTRY_YEAR = Pattern.compile(ENTRY);
    private static final Pattern EDUCATION_LEVEL = Pattern.compile(EDUCATION);
    private static final String YEAR_HINT = "20[0-9]{2}|[0-9]{2}(?:" + ENTRY_SUFFIX + "|届)|年级|哪届|入学年";
    private static final String LEVEL_HINT = "本科|研究生|硕士|博士|专科|专升本|培养层次";
    private static final Pattern MENTIONS_YEAR = Pattern.compile(YEAR_HINT);
    private static final Pattern MENTIONS_LEVEL = Pattern.compile(LEVEL_HINT);

    private static final Pattern COURSE_TITLE = Pattern.compile("《[\\p{L}0-9Ⅰ-Ⅻ·]{1,40}》");
    private static final Pattern OTHER_PERSON = Pattern.compile(
            "(?:帮|替|代).{0,12}(?:问|咨询)|代人|同学|朋友|室友|舍友|学[长姐弟妹]|别人|他人|"
                    + "亲戚|家人|家长|哥哥|弟弟|姐姐|妹妹|儿子|女儿|孩子|我(?:的)?[哥弟姐妹]|(?<!其)[他她]");
    private static final Pattern COHORT_FOLLOWUP = Pattern.compile("([,。!?;])不同年级(?=是否|是|都|统一)");

    static boolean asksAcrossCohorts(String question) {
        String text = SPACE.matcher(Normalizer.normalize(question, Normalizer.Form.NFKC)).replaceAll("");
        return COHORT_FOLLOWUP.matcher(COURSE_TITLE.matcher(text).replaceAll("课程")).find();
    }

    private static final Pattern COMPARISON = Pattern.compile(
            "对比|比较|区别|差别|差异|相比|分别|各自|不同|各年级|各届|还是|(?:级|入学|本科生?|专升本|研究生)或(?:者)?(?:20)?[0-9]{2}|"
                    + "(?:和|与|跟).{0,16}(?:一样|相同)|[0-9]{2}[-~至到、和与/][0-9]{2,4}级|级(?:及|以)(?:前|后|上|下)");
    private static final Pattern HYPOTHETICAL = Pattern.compile("假设|假如|假使|如果|要是|倘若|比如|例如|举例|为例");
    private static final Pattern UNRELIABLE = Pattern.compile(
            "可能|好像|不确定|不清楚|不知道|大概|也许|或许|似乎|应该是|估计|听说|据说|传言|"
                    + "老师说|辅导员说|有人说|引用|转述|(?:说|写道|提到|表示|留言|声称)[,:]|[“”‘’「」『』《》\"']|"
                    + "(?:不是|非|不再是|不属于|不算|是否|算不算|除了?|不含|不包括|没有|[不没未]在|[不没未]读)"
                    + "[^,。!?;]{0,12}(?:" + YEAR_HINT + "|" + LEVEL_HINT + "|入学)|"
                    + "(?:不是|并非|不再是)(?:我本人|本人|我的情况|(?:本校|在校|在读)?学生)|"
                    + "(?:级|入学|本科生?|专升本|研究生|硕士|博士)(?:的)?(?:之外|以外|除外|吗|吧|么|嘛|\\?)");

    // 肯定的第一人称分句才可提议保存。限制右边界，避免将“我是2024级学生的家长”截成学生自述。
    private static final String SPEAKER = "(?:我本人|本人|我)(?:现在|目前)?(?:是|为|属于|来自|在读|就读|读|于|在)?(?:一名|一个)?"
            + "(?:" + ENTRY + "(?:的?(?:" + EDUCATION + "))?|" + EDUCATION + ")";
    private static final Pattern SELF_MENTION = Pattern.compile(SPEAKER);
    private static final Pattern SELF = Pattern.compile("(?:^|[,。!;?])" + SPEAKER
            + "(?:学生|新生|在读|的)?(?=$|[,。!;]|请问|想问|挂科|补考|重修|能否|可以|能不能)");

    private final String text;
    private final Set<String> cohorts = new LinkedHashSet<>();
    private final Set<String> levels = new LinkedHashSet<>();

    private StudentProfilePolicy(String question) {
        text = question == null ? "" : SPACE.matcher(Normalizer.normalize(question, Normalizer.Form.NFKC)).replaceAll("");
        var years = ENTRY_YEAR.matcher(text);
        while (years.find()) {
            String year = years.group(1);
            cohorts.add(year.length() == 2 ? "20" + year : year);
        }
        var education = EDUCATION_LEVEL.matcher(text);
        while (education.find()) {
            String name = education.group();
            levels.add(name.equals("专升本") ? "UPGRADE" : name.contains("本科") ? "UNDERGRADUATE" : "GRADUATE");
        }
    }

    public static boolean suppressContext(String question) {
        return new StudentProfilePolicy(question).suppressed();
    }

    public static Map<String, String> defaultsFor(String question, String cohort, String educationLevel) {
        var profile = new StudentProfilePolicy(question);
        if (profile.suppressed()) return Map.of();
        var defaults = new LinkedHashMap<String, String>();
        // 无法归一化的身份提示同样遮蔽相应默认值，避免把“2024届”悄悄替换成账号年级。
        if (cohort != null && !MENTIONS_YEAR.matcher(profile.text).find()) defaults.put(COHORT, cohort);
        if (educationLevel != null && !MENTIONS_LEVEL.matcher(profile.text).find()) defaults.put(LEVEL, educationLevel);
        return Map.copyOf(defaults);
    }

    public static Map<String, String> suggestions(String question) {
        var profile = new StudentProfilePolicy(question);
        if (profile.suppressed()) return Map.of();
        var suggestions = new LinkedHashMap<String, String>();
        var self = SELF.matcher(profile.text);
        while (self.find()) {
            new StudentProfilePolicy(self.group()).addSingleValues(suggestions);
        }
        return Map.copyOf(suggestions);
    }

    static void extractConditions(String question, Map<String, String> declared, Set<String> comparative) {
        var profile = new StudentProfilePolicy(question);
        if (profile.cohorts.size() > 1) comparative.add(COHORT);
        if (profile.levels.size() > 1) comparative.add(LEVEL);
        // “替弟弟问24级能补考吗”指定了查询年级，“我是24级，替弟弟问”只说明了提问者的年级。
        if (OTHER_PERSON.matcher(profile.text).find() && SELF_MENTION.matcher(profile.text).find()) return;
        String scope = profile.text;
        // 只在当前检索提取条件时区分课程标题和身份引语。记忆读写仍对原句执行完整保护。
        if (profile.cohorts.size() == 1 && profile.levels.size() <= 1
                && scope.matches(".*(公选课|专业选修|公共选修|通识选修).*")
                && !HYPOTHETICAL.matcher(scope).find() && !OTHER_PERSON.matcher(scope).find()) {
            scope = COURSE_TITLE.matcher(scope).replaceAll(match -> {
                String title = match.group();
                return MENTIONS_YEAR.matcher(title).find() || MENTIONS_LEVEL.matcher(title).find()
                        || title.contains("入学") ? title : "课程";
            });
            // 独立分句询问各年级是否共用时段，不将其解释为多个已声明的年级。
            scope = COHORT_FOLLOWUP.matcher(scope).replaceAll("$1年级");
        }
        if (!UNRELIABLE.matcher(scope).find() && !COMPARISON.matcher(scope).find()) {
            profile.addSingleValues(declared);
        }
    }

    private boolean suppressed() {
        return text.isBlank() || cohorts.size() > 1 || levels.size() > 1
                || OTHER_PERSON.matcher(text).find() || COMPARISON.matcher(text).find()
                || HYPOTHETICAL.matcher(text).find() || UNRELIABLE.matcher(text).find();
    }

    private void addSingleValues(Map<String, String> target) {
        if (cohorts.size() == 1) target.put(COHORT, cohorts.iterator().next());
        if (levels.size() == 1) target.put(LEVEL, levels.iterator().next());
    }
}
