package com.zhku.knowledge.ruleagent;

import java.util.List;

/** 清单只能选择已有的只读检索，查询文本由服务端固定，不能从包或模型接收参数。 */
record SkillTool(String name, String description, String query) {
    private static final List<SkillTool> ALLOWED = List.of(
            new SkillTool("retake-rules", "查课程成绩不合格时补考、重修的条件和例外", "课程成绩不合格 补考 重修 条件"),
            new SkillTool("graduation-credits", "查毕业学分要求及未取得学分时的处理规定", "毕业要求 毕业资格 总学分 未达到毕业要求 结业"),
            new SkillTool("elective-credits", "查公共选修课的学分要求和每学期修读上限", "公共选修课 学分要求 每学期 修读上限"));

    static SkillTool named(String name) {
        return ALLOWED.stream().filter(tool -> tool.name().equals(name))
                .findFirst().orElseThrow(IllegalArgumentException::new);
    }
}
