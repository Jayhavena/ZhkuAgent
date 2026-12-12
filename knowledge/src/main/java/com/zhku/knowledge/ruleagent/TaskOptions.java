package com.zhku.knowledge.ruleagent;

import com.zhku.knowledge.security.StudentMemory;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/** 来自提问框中保留的本题声明。账号资料不授予权限，也不直接构成查证证据。 */
public record TaskOptions(String cohort, String educationLevel, String skill) {
    public static final TaskOptions NONE = new TaskOptions(null, null, "off");
    private static final Pattern OTHER_OR_COMPARISON = Pattern.compile(
            "帮.{0,12}问|替.{0,12}问|代问|同学|朋友|室友|学长|学姐|学弟|学妹|别人|对比|比较|区别|差别|差异|分别|各自|不同年级|各年级");

    public TaskOptions {
        new StudentMemory(cohort, educationLevel, "BRIEF");
        if (skill == null || !skill.matches("[a-z][a-z0-9-]{0,47}")) throw new IllegalArgumentException();
    }

    // 保留命名空间使旧任务仍按原合同读取，执行前拆出，避免技能元数据进入 Claim.when。
    void freeze(String question, Map<String, String> stored) {
        if (!OTHER_OR_COMPARISON.matcher(question).find()) {
            var slots = HybridSlotGapAnalyzer.extract(question);
            if (cohort != null && !mentioned(slots, "cohort") && !question.matches("(?s).*(?:20[0-9]{2}|[0-9]{2}\\s*级|年级|哪届).*"))
                stored.put("@cohort", cohort);
            if (educationLevel != null && !mentioned(slots, "educationLevel")
                    && !question.matches("(?s).*(本科|研究生|硕士|博士|专科|专升本|培养层次).*"))
                stored.put("@educationLevel", educationLevel);
        }
        StudentSkills.resolve(skill, question).ifPresent(info -> {
            stored.put("@skill", info.name());
            stored.put("@version", info.version());
        });
    }

    private static boolean mentioned(HybridSlotGapAnalyzer.SlotExtraction slots, String key) {
        return slots.declaredConditions().containsKey(key) || slots.comparativeSlots().contains(key);
    }

    public record Frozen(Map<String, String> defaults, String skill, String version) {
        static Frozen from(Map<String, String> stored) {
            var defaults = new LinkedHashMap<String, String>();
            for (var key : new String[]{"cohort", "educationLevel"}) {
                if (stored.containsKey("@" + key)) defaults.put(key, stored.get("@" + key));
            }
            return new Frozen(Map.copyOf(defaults), stored.getOrDefault("@skill", ""), stored.getOrDefault("@version", ""));
        }
    }

    static Map<String, String> conditions(Map<String, String> stored) {
        var conditions = new LinkedHashMap<>(stored);
        conditions.keySet().removeIf(key -> key.startsWith("@"));
        return conditions;
    }
}
