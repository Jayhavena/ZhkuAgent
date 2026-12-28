package com.zhku.knowledge.notice;

import java.util.regex.Pattern;

/** 仅选择已明确的事实类型。检索前与模型前复核同一约束，防止补查绕过原问题的范围。 */
public record NoticeQuery(String term, String category, String type) {
    public static final String PREFIX = "course_notice:";
    private static final Pattern TERM = Pattern.compile("(20[0-9]{2})[-—](20[0-9]{2})学年第([一二三123])学期");
    private static final Pattern YEAR = Pattern.compile("(20[0-9]{2})级");

    public static NoticeQuery resolve(String question, String cohort) {
        if (question == null || cohort == null || !cohort.matches("20[0-9]{2}")) return null;
        var q = question.replaceAll("\\s+", "");
        if (q.matches(".*(研究生|博士|硕士|非全日制|专科|成功|选中|选上|报上|报名结果|选课结果|我的名额|我有资格|我能否参加补选).*")) return null;
        var years = YEAR.matcher(q);
        while (years.find()) if (!cohort.equals(years.group(1))) return null;
        if (q.matches(".*20[0-9]{2}[、和与及/].*20[0-9]{2}级.*")) return null;
        var terms = TERM.matcher(q);
        String term = null;
        if (terms.find()) {
            String n = terms.group(3).replace('一','1').replace('二','2').replace('三','3');
            term = terms.group(1) + "-" + terms.group(2) + "-" + n;
            if (terms.find()) return null;
        } else if (q.contains("学年") || q.matches(".*第[一二三123]学期.*")) return null;
        boolean major = q.contains("专业选修");
        boolean general = q.contains("公选") || q.contains("公共选修") || q.contains("通识选修");
        if (major && general) return null;
        if (q.contains("补选")) return new NoticeQuery(term, "COMMON", "SUPPLEMENT_RULE");
        if (q.contains("退选限制")) return new NoticeQuery(term, "COMMON", "GENERAL_RULE");
        if (q.contains("退选")) return null;
        if ((general && q.contains("成绩") && q.matches(".*(同一门|重复|再选|又选).*"))
                || q.matches(".*(选完课|选课后|选定课程|公选课|专业选修课).*(不去|没去|不参加|未参加|缺席)(上课|考试).*"))
            return new NoticeQuery(term, "COMMON", "GENERAL_RULE");
        if (q.contains("学分")) {
            if (major || (!general && !q.contains("网课") && !q.contains("网络课"))) return null;
            return new NoticeQuery(term, "PUBLIC_ELECTIVE", "CREDIT_RULE");
        }
        if (q.matches(".*(冲突|停开|课表|缺考|缺课|纪律|退课|改选).*"))
            return new NoticeQuery(term, "COMMON", "GENERAL_RULE");
        if (!major && !general) return null;
        return new NoticeQuery(term, major ? "MAJOR_ELECTIVE" : "PUBLIC_ELECTIVE", "COURSE_SELECTION");
    }

    public String sqlPattern() {
        return PREFIX + (term == null ? "%" : term) + ":" + category + ":" + type;
    }

    public boolean allows(String family) {
        var parts = family.split(":", -1);
        return parts.length == 4 && family.startsWith(PREFIX) && (term == null || term.equals(parts[1]))
                && category.equals(parts[2]) && type.equals(parts[3]);
    }
}
