package com.zhku.knowledge.ruleagent;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.zhku.knowledge.security.StudentMemory;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 选项来自提问框，账号资料和上题主题不能授予权限或成为查证证据。 */
public record TaskOptions(String cohort, String educationLevel, String skill,
                          @JsonInclude(JsonInclude.Include.NON_NULL) UUID parentTaskId) {
    public static final TaskOptions NONE = new TaskOptions(null, null, "off");

    public TaskOptions(String cohort, String educationLevel, String skill) {
        this(cohort, educationLevel, skill, null);
    }

    public TaskOptions {
        new StudentMemory(cohort, educationLevel, "BRIEF");
        if (skill == null || skill.length() > 64 || !skill.matches("[a-z0-9]+(?:-[a-z0-9]+)*")) {
            throw new IllegalArgumentException();
        }
    }

    void freeze(String question, Map<String, String> stored) {
        freeze(question, stored, StudentFollowUp.EMPTY);
    }

    // 仅在首次提交时解析。续答、重试和租约恢复不重新读取账号、父任务或技能路由表。
    void freeze(String question, Map<String, String> stored, StudentFollowUp previous) {
        if (parentTaskId != null) stored.put("@parentTaskId", parentTaskId.toString());
        if (!previous.skipProfile()) {
            StudentProfilePolicy.defaultsFor(question, cohort, educationLevel)
                    .forEach((key, value) -> stored.put("@" + key, value));
        } else {
            stored.put("@skipProfile", "true");
        }
        previous.conditions().forEach((key, value) -> stored.put("@" + key, value));
        if (!previous.topic().isBlank()) stored.put("@topic", previous.topic());

        var selected = StudentSkills.resolve(skill, question);
        if (selected.isEmpty() && "auto".equals(skill) && !previous.topic().isBlank()) {
            selected = StudentSkills.resolve("auto", question + " " + previous.topic());
        }
        selected.ifPresentOrElse(info -> {
            var digest = StudentSkills.digest(info.name(), info.version());
            if (!digest.isEmpty()) {
                stored.put("@skill", info.name());
                stored.put("@version", info.version());
                stored.put("@digest", digest);
            }
        }, () -> {
            if (!"off".equals(skill)) {
                stored.put("@crossRefFollow", "true");
            }
        });
    }

    public record Frozen(Map<String, String> defaults, String skill, String version, String digest,
                         String topic, boolean followUp) {
        static Frozen from(Map<String, String> stored) {
            var defaults = new LinkedHashMap<String, String>();
            for (var slot : HybridSlotGapAnalyzer.AcademicSlot.values()) {
                var key = slot.conditionId();
                if (stored.containsKey("@" + key)) defaults.put(key, stored.get("@" + key));
            }
            return new Frozen(Map.copyOf(defaults), stored.getOrDefault("@skill", ""), stored.getOrDefault("@version", ""),
                    stored.getOrDefault("@digest", ""), stored.getOrDefault("@topic", ""), stored.containsKey("@parentTaskId"));
        }

        String contextualize(String question) {
            return topic.isEmpty() ? question : question + "（上题主题：" + topic + "）";
        }

        List<String> history() {
            return topic.isEmpty() ? List.of() : List.of("上题主题，仅用于理解追问：" + topic);
        }
    }

    // 拆出保留命名空间，避免技能元数据及父任务标识进入 Claim.when。
    static Map<String, String> conditions(Map<String, String> stored) {
        var conditions = new LinkedHashMap<>(stored);
        conditions.keySet().removeIf(key -> key.startsWith("@"));
        return conditions;
    }
}
