package com.zhku.knowledge.ruleagent;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** 有界追问摘要，来源限定为上题提问及主动澄清，绝不转抄自由文本、旧答案、证据或账号默认值。 */
record StudentFollowUp(String topic, Map<String, String> conditions, boolean skipProfile) {
    static final StudentFollowUp EMPTY = new StudentFollowUp("", Map.of(), false);
    private static final List<String> TOPICS = List.of("重修", "补考", "缓考", "缺考", "挂科", "不及格", "再考一次",
            "学分", "毕业", "学位", "选课", "退课", "转专业", "奖学金", "休学", "复学", "请假", "处分");
    private static final Pattern COURSE_MENTION = Pattern.compile("选修|必修|公选|专选|课型|课程性质|另一门|换门课");
    private static final Pattern STATUS_MENTION = Pattern.compile("缺考|旷考|作弊|违纪|已办缓考|没过|挂科|不及格|取消.*资格");
    private static final Pattern NEW_SUBJECT = Pattern.compile("换个问题|改问|另外问|转专业|奖学金|休学|复学|请假|处分|宿舍|图书馆");

    private static List<String> topics(String question) {
        // “公选课”“专选课”指课程性质，不能把后两个字当成办理选课的独立意图。
        String text = question.replace("公选课", "公共选修课").replace("专选课", "专业选修课");
        return TOPICS.stream().filter(text::contains).limit(3).toList();
    }

    static StudentFollowUp from(String parentQuestion, Map<String, String> stored, String question) {
        boolean skip = StudentProfilePolicy.suppressContext(parentQuestion)
                || "true".equals(stored.get("@skipProfile")) || StudentProfilePolicy.suppressContext(question);
        if (NEW_SUBJECT.matcher(question).find() || StudentSkills.route(question).ambiguous()) {
            return new StudentFollowUp("", Map.of(), skip);
        }

        // 只继承直接上题明确声明的条件。上题沿用的资料和专题也带 @，在这里一并丢弃。
        var previous = new LinkedHashMap<>(HybridSlotGapAnalyzer.extract(parentQuestion).declaredConditions());
        previous.putAll(TaskOptions.conditions(stored));
        var inherited = new LinkedHashMap<String, String>();
        if (!skip) {
            inherited.putAll(StudentProfilePolicy.defaultsFor(question, previous.get("cohort"), previous.get("educationLevel")));
            if (!COURSE_MENTION.matcher(question).find()) {
                if (previous.containsKey("courseType")) inherited.put("courseType", previous.get("courseType"));
                if (previous.containsKey("assessmentStatus") && !STATUS_MENTION.matcher(question).find()) {
                    inherited.put("assessmentStatus", previous.get("assessmentStatus"));
                }
            }
        }

        // 固定词表只补足省略的主题。例如“要交钱吗”可保留“重修”，本题明确换为“补考”时不拼接旧意图。
        String topic = "";
        if (topics(question).isEmpty()) {
            var terms = topics(parentQuestion);
            topic = String.join(" ", terms);
            if (terms.contains("学分") && "PUBLIC".equals(inherited.get("courseType"))) topic = "公选课 " + topic;
        }
        return new StudentFollowUp(topic, Map.copyOf(inherited), skip);
    }
}
