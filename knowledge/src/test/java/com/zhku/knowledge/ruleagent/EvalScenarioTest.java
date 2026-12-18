package com.zhku.knowledge.ruleagent;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EvalScenarioTest {
    private EvalScenario scenario(String arm, String data) throws Exception {
        String json = """
                {"caseId":"X","question":"还有呢","anchors":[],"variant":"%s","scenario":%s}
                """.formatted(arm, data.strip());
        return EvalScenario.parse(RuleAgentEvalBatchCli.parseInput(json).getFirst());
    }

    @Test
    void fourArmsShareRoutingAndPreviousQuestionPolicyWithoutReusingAnAnswer() throws Exception {
        String data = """
                {"cohort":"2025","educationLevel":"UNDERGRADUATE","previousQuestion":"我是2024级，公选课挂科了能重修吗？"}
                """;
        var config = HybridOnlinePipelineConfig.defaults();
        for (String arm : new String[]{"A", "B", "C", "D"}) {
            var setup = scenario(arm, data);
            var input = setup.input("那要交钱吗？");
            var options = input.options();
            assertThat(options.followUp()).isEqualTo(!arm.equals("A"));
            assertThat(options.defaults().get("cohort")).isEqualTo(arm.equals("A") ? null : "2024");
            assertThat(options.defaults().get("educationLevel")).isEqualTo(arm.equals("A") ? null : "UNDERGRADUATE");
            assertThat(options.skill()).isEqualTo("CD".contains(arm) ? "exam-retake" : "");
            assertThat(setup.pipeline(config).skillLoopEnabled()).isEqualTo(arm.equals("D"));
            assertThat(options.history().toString()).doesNotContain("我是2024级");
        }
    }

    @Test
    void rejectsInvalidInputsAndCannotOverrideOperatorSwitch() throws Exception {
        for (String data : new String[]{"null", "[]", "{\"cohort\":2024}", "{\"skill\":\"missing\"}",
                "{\"previousAnswer\":\"secret\"}", "{\"cohort\":\"2099\"}"}) {
            assertThatThrownBy(() -> scenario("A", data)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> scenario("F", "{}")).isInstanceOf(IllegalArgumentException.class);
        var d = scenario("D", "{\"skill\":\"off\"}");
        assertThat(d.input("如何重修？").options().skill()).isEmpty();
        assertThatThrownBy(() -> d.pipeline(HybridOnlinePipelineConfig.defaults().withSkillLoop(false)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void crossRefToggleAppliesOnlyOnArmDAndCannotOverrideOperatorDisable() throws Exception {
        var config = HybridOnlinePipelineConfig.defaults();
        assertThat(scenario("C", "{}").pipeline(config).crossRefFollowEnabled()).isFalse();
        assertThat(scenario("B", "{}").pipeline(config).crossRefFollowEnabled()).isFalse();
        assertThat(scenario("A", "{}").pipeline(config).crossRefFollowEnabled()).isFalse();
        assertThat(scenario("D", "{\"crossRefFollow\":false}").pipeline(config).crossRefFollowEnabled()).isFalse();
        assertThat(scenario("D", "{\"crossRefFollow\":true}").pipeline(config).crossRefFollowEnabled()).isTrue();
        assertThat(scenario("D", "{}").pipeline(config.withCrossRefFollow(false)).crossRefFollowEnabled()).isFalse();
        assertThatThrownBy(() -> scenario("D", "{\"crossRefFollow\":true}").pipeline(config.withCrossRefFollow(false)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("EVAL_CROSS_REF_DISABLED");
        assertThatThrownBy(() -> scenario("C", "{\"crossRefFollow\":true}"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> scenario("D", "{\"crossRefFollow\":\"yes\"}"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
