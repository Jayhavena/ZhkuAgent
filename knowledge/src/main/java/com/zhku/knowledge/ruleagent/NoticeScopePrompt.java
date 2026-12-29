package com.zhku.knowledge.ruleagent;

import com.zhku.knowledge.notice.NoticeQuery;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;

/** 在年级硬过滤之前只查可见范围。绝不以候选选项替用户填写条件。 */
final class NoticeScopePrompt {
    private NoticeScopePrompt() {}

    static Optional<HybridSlotGapAnalyzer.SlotClarificationPrompt> ask(
            String question, Map<String, String> conditions, NoticeEvidenceGroupPort port) {
        String cohort = conditions.get("cohort");
        String course = conditions.get("courseType");
        String q = question.replaceAll("\\s+", "");
        if (!"UNDERGRADUATE".equals(conditions.getOrDefault("educationLevel", "UNDERGRADUATE"))
                || !q.matches(".*(公选|通识选修|公共选修|专业选修|补选|正选|停开|改选|退课|选完课|课表|选课).*")
                || q.matches(".*(密码|账号|选中|结果|成功|选上|报上|必修|(?<!是)不是|并非|专升本|名额|资格).*")
                || (cohort == null && q.matches(".*[0-9]{2}(级|届|年入学).*"))) return Optional.empty();
        // 通知元数据只说明范围，不能代替手册考核状态分叉或毕业要求。
        boolean noticeContext = q.matches(".*(选课通知|本次选课|本学期|学年第|正选|补选|选课期间).*");
        if (!noticeContext && (HybridSlotGapAnalyzer.asksAboutMissedExam(q)
                || q.contains("毕业") && q.contains("学分"))) return Optional.empty();
        boolean missingInText = !q.matches(".*(公选|通识选修|公共选修|专业选修).*")
                && q.matches(".*(选课|正选).*") && q.matches(".*(时间|何时|什么时候|今天|明天|还能|时段|几点|开始|截止).*");
        boolean unspecified = course == null && missingInText;
        if (course != null && missingInText) {
            if (!List.of("PUBLIC", "PROFESSIONAL").contains(course)) return Optional.empty();
            q += HybridSlotGapAnalyzer.toChineseConditionDescription(Map.of("courseType", course));
        }
        if (cohort != null && !unspecified) return Optional.empty();
        var scopes = port.scopes();
        if (scopes.size() > 256) return Optional.empty();
        var years = new TreeSet<String>();
        var types = new TreeSet<String>();
        for (var scope : scopes) {
            if (cohort != null && !cohort.equals(scope.cohort())) continue;
            var direct = NoticeQuery.resolve(q, scope.cohort());
            if (direct != null && direct.allows(scope.family())) years.add(scope.cohort());
            if (unspecified && (direct == null || q.matches(".*(能选课|可以选课|选课时段|选课时间).*"))) {
                for (String type : List.of("PUBLIC", "PROFESSIONAL")) {
                    String suffix = HybridSlotGapAnalyzer.toChineseConditionDescription(Map.of("courseType", type));
                    var candidate = direct == null ? NoticeQuery.resolve(q + suffix, scope.cohort())
                            : new NoticeQuery(direct.term(), "PUBLIC".equals(type) ? "PUBLIC_ELECTIVE" : "MAJOR_ELECTIVE",
                                    "COURSE_SELECTION");
                    if (candidate != null && "COURSE_SELECTION".equals(candidate.type()) && candidate.allows(scope.family())) {
                        years.add(scope.cohort());
                        types.add(type);
                    }
                }
            }
        }
        var values = cohort == null ? years : types;
        if (values.size() < 2 || values.size() > 32) return Optional.empty();
        return Optional.of(new HybridSlotGapAnalyzer.SlotClarificationPrompt(
                cohort == null ? "cohort" : "courseType",
                cohort == null ? "要查询哪个入学年级的选课通知？" : "要查询哪类选修课的办理时间？",
                List.copyOf(values), List.of(), "NOTICE_SCOPE"));
    }
}
