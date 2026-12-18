package com.zhku.knowledge.ruleagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.zhku.knowledge.ruleagent.RuleAgentEvalBatchCli.JSON;

/** 同一题只改变可用的上下文和工具。上一题模拟已完成的直接上题，不读写学生账号或历史任务。 */
record EvalScenario(String variant, TaskOptions options, String previous, Boolean crossRefFollow) {
    private static final Set<String> FIELDS = Set.of("cohort", "educationLevel", "skill", "previousQuestion");

    EvalScenario(String variant, TaskOptions options, String previous) {
        this(variant, options, previous, null);
    }

    static EvalScenario parse(JsonNode row) {
        var data = row.path("scenario");
        if (!row.has("variant") && !row.has("scenario")) return new EvalScenario("", TaskOptions.NONE, "");
        var arm = row.path("variant").asText("");
        if (!Set.of("A", "B", "C", "D").contains(arm) || !data.isObject())
            throw new IllegalArgumentException("EVAL_SCENARIO");
        data.fields().forEachRemaining(entry -> {
            var value = entry.getValue();
            if ("crossRefFollow".equals(entry.getKey())) {
                if (!value.isBoolean()) throw new IllegalArgumentException("EVAL_FIELD");
                return;
            }
            if (!FIELDS.contains(entry.getKey()) || !value.isTextual() || value.textValue().isBlank()
                    || value.textValue().length() > 2048) throw new IllegalArgumentException("EVAL_FIELD");
        });
        Boolean follow = data.has("crossRefFollow") ? data.get("crossRefFollow").booleanValue() : null;
        if (!"D".equals(arm) && Boolean.TRUE.equals(follow)) {
            throw new IllegalArgumentException("EVAL_FIELD");
        }
        String skill = data.path("skill").asText("auto");
        if (!Set.of("auto", "off").contains(skill) && StudentSkills.resolve(skill, "").isEmpty())
            throw new IllegalArgumentException("EVAL_SKILL");
        String previous = data.path("previousQuestion").asText("");
        var requested = new TaskOptions(data.path("cohort").textValue(), data.path("educationLevel").textValue(),
                skill, previous.isEmpty() ? null : UUID.randomUUID());
        return switch (arm) {
            case "A" -> new EvalScenario(arm, TaskOptions.NONE, "", follow);
            case "B" -> new EvalScenario(arm, new TaskOptions(requested.cohort(), requested.educationLevel(),
                    "off", requested.parentTaskId()), previous, follow);
            default -> new EvalScenario(arm, requested, previous, follow);
        };
    }

    HybridOnlinePipelineConfig pipeline(HybridOnlinePipelineConfig config) {
        // 实验不绕过运维关闭开关。D 不可运行时在付费前拒绝整批。
        if ("D".equals(variant) && (!config.skillLoopEnabled() || !config.supplementaryRetrievalEnabled()
                || config.maxSupplementaryQueries() == 0 || config.topK() <= 1))
            throw new IllegalArgumentException("EVAL_LOOP_DISABLED");
        if ("D".equals(variant) && Boolean.TRUE.equals(crossRefFollow) && !config.crossRefFollowEnabled())
            throw new IllegalArgumentException("EVAL_CROSS_REF_DISABLED");
        if (variant.isEmpty()) return config;
        if (!"D".equals(variant)) {
            if (Boolean.TRUE.equals(crossRefFollow)) throw new IllegalArgumentException("EVAL_FIELD");
            return config.withSkillLoop(false).withCrossRefFollow(false);
        }
        boolean follow = crossRefFollow != null ? crossRefFollow : config.crossRefFollowEnabled();
        return config.withSkillLoop(true).withCrossRefFollow(follow);
    }

    RuleAgentRunner.Input input(String question) {
        var stored = new LinkedHashMap<String, String>();
        var follow = previous.isEmpty() ? StudentFollowUp.EMPTY : StudentFollowUp.from(previous, Map.of(), question);
        options.freeze(question, stored, follow);
        var questions = variant.isEmpty() ? List.of(new RuleAgentRunner.Question("q1", question))
                : RuleAgentTaskStore.splitQuestions(question);
        return new RuleAgentRunner.Input(new RuleAgentContract.Owner(UUID.randomUUID(), UUID.randomUUID()),
                UUID.randomUUID(), 2, question, questions, stored);
    }

    void project(ObjectNode row, RuleAgentRunner.Input input, Map<String, String> conditions, Map<String, Object> audit) {
        if (variant.isEmpty()) return;
        row.put("variant", variant).put("skill", input.options().skill())
                .put("skillApplied", Boolean.TRUE.equals(audit.get("skill_applied")))
                .put("followUp", input.options().followUp())
                .put("planAttempts", ((Number) audit.getOrDefault("skill_plan_attempts", 0)).intValue())
                .put("loopStop", String.valueOf(audit.getOrDefault("skill_loop_stop", "")));
        row.set("skillChecks", JSON.valueToTree(audit.getOrDefault("skill_checks", List.of())));
        var effective = row.putObject("appliedConditions");
        if (conditions != null) {
            for (var key : List.of("cohort", "educationLevel")) {
                if (conditions.containsKey(key)) effective.put(key, conditions.get(key));
            }
        }
    }
}
