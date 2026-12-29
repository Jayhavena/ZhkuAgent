package com.zhku.knowledge.notice;

import java.util.ArrayList;
import java.util.List;

/** 只从已通过单一对象校验的原问派生补查，不从补查反推权限。 */
public record NoticePlan(List<NoticeQuery> required, List<String> searches, List<String> topics) {
    public NoticePlan {
        required = List.copyOf(required);
        searches = List.copyOf(searches);
        topics = List.copyOf(topics);
    }

    public static NoticePlan from(String question, String cohort) {
        var primary = NoticeQuery.resolve(question, cohort);
        if (primary == null) return new NoticePlan(List.of(), List.of(), List.of());
        var required = new ArrayList<>(List.of(primary));
        var searches = new ArrayList<String>();
        var topics = new ArrayList<String>();
        String q = question.replaceAll("\\s+", "");
        boolean supplement = q.contains("补选");
        boolean changes = q.matches(".*(退选|退课|改选|换课|换一门).*");
        boolean missed = q.matches(".*(漏选|错过).*");
        boolean time = q.matches(".*(能选课|可以选课|正选和补选|正选与补选|正选时间|正选时段|正选窗口|正选日期|何时正选).*") || missed;
        boolean major = q.contains("专业选修");
        boolean general = q.matches(".*(公选|公共选修|通识选修).*");
        if (time && (major || general)) {
            var window = new NoticeQuery(primary.term(), major ? "MAJOR_ELECTIVE" : "PUBLIC_ELECTIVE", "COURSE_SELECTION");
            if (!window.equals(primary)) {
                required.add(window);
                searches.add(major ? "专业选修课正选时间" : "公共选修课正选时间");
            }
        }
        if (changes || missed && supplement) {
            if (q.contains("开放") && q.contains("改选")) topics.add("开放.*改选");
            else if (missed || !supplement && !q.contains("退选限制")) topics.add("退课|改选");
            if (changes && (supplement || q.matches(".*(所有阶段|各阶段|退课|退选).*"))) topics.add("退选");
            var restrictions = new NoticeQuery(primary.term(), "COMMON", "GENERAL_RULE");
            if (!restrictions.equals(primary)) {
                required.add(restrictions);
                searches.add(missed ? "选课开放期间改选限制" : "退选限制");
            }
        }
        if (q.contains("成绩") && q.matches(".*(同一门|重复|再选|又选).*")) topics.add("重复");
        if (q.matches(".*(缺课|缺考|不去考试|没去考试|不参加考试|未参加考试|缺席考试|没去上课|不去上课).*"))
            topics.add("缺课|缺考|旷课|旷考");
        if (q.contains("冲突")) topics.add("冲突");
        if (q.contains("停开")) topics.add("停开");
        String prefix = cohort + "级";
        if (primary.term() != null) {
            var parts = primary.term().split("-");
            prefix += parts[0] + "-" + parts[1] + "学年第" + parts[2] + "学期";
        }
        String scope = prefix;
        return new NoticePlan(required, searches.stream().map(text -> scope + text).toList(), topics);
    }

    /** 只用服务端定义的事项模式，绝不把用户文本用作正则。 */
    public String generalTopicPattern() {
        if (required.isEmpty() || !"GENERAL_RULE".equals(required.getFirst().type()) || topics.isEmpty()) return null;
        return String.join("|", topics);
    }

    public boolean allows(String family, String body) {
        if (required.stream().noneMatch(query -> query.allows(family))) return false;
        return !family.endsWith(":GENERAL_RULE") || topics.isEmpty()
                || topics.stream().anyMatch(topic -> matches(body, topic));
    }

    private static boolean matches(String body, String topic) {
        return java.util.regex.Pattern.compile(topic).matcher(body.replaceAll("\\s+", "")).find();
    }

    public boolean coveredBy(java.util.Map<String, String> cited) {
        return required.stream().allMatch(query -> cited.keySet().stream().anyMatch(query::allows))
                && topics.stream().allMatch(topic -> cited.entrySet().stream().anyMatch(e ->
                        e.getKey().endsWith(":GENERAL_RULE") && matches(e.getValue(), topic)));
    }
}
