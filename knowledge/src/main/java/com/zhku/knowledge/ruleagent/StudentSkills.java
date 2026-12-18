package com.zhku.knowledge.ruleagent;

import java.io.IOException;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

/** 只接受随应用发布的技能包。请求只能选目录里的名称，不能指定资源路径或检索工具。 */
public final class StudentSkills {
    public record Info(String name, String description, String version) {}
    record Route(Optional<Info> match, boolean ambiguous) {}
    private static final int MAX_COUPLED_SKILLS = 2;
    private static final Pattern RETAKE_OR_GRAD_INTENT = Pattern.compile("补考|重修|挂科|不及格|没过|未通过|没通过|学分|毕业");
    private static final Pattern DEGREE_OR_GRAD_CONSEQUENCE = Pattern.compile("学位|结业|毕业证|毕业资格|肄业");
    private static final Pattern APPEAL_OR_HEARING_INTENT = Pattern.compile("申诉|听证");
    private static final Pattern STATUS_WARNING_OR_WITHDRAW = Pattern.compile("学业预警|学业警示|退学|留级");
    private static final Pattern CHEATING_RETAKE_COUPLE = Pattern.compile("(作弊|违纪|解除处分).*(重修|补考|考核)|(重修|补考|考核).*(作弊|违纪|解除处分)");
    private static final Pattern UNRELATED_DISCIPLINE_OFFENSE = Pattern.compile("打架|斗殴|盗窃|诈骗|赌博|夜不归宿|晚归|违章电器|水电");
    private static final Map<String, StudentSkillPack> ENTRIES = discover();

    private StudentSkills() {}

    public static List<Info> catalogue() {
        return ENTRIES.values().stream().map(StudentSkillPack::info).toList();
    }

    private static Map<String, StudentSkillPack> discover() {
        try {
            return index(new PathMatchingResourcePatternResolver().getResources("classpath*:skills/*/SKILL.md"));
        } catch (IOException unavailable) {
            return Map.of();
        }
    }

    static Map<String, StudentSkillPack> index(Resource... resources) {
        Map<String, StudentSkillPack> entries = new TreeMap<>();
        Set<String> duplicates = new HashSet<>();
        for (var resource : resources) {
            try {
                var pack = StudentSkillPack.parse(resource);
                var name = pack.info().name();
                if (entries.putIfAbsent(name, pack) != null) duplicates.add(name);
            } catch (IOException | RuntimeException invalid) {
                // 单个包损坏不影响基础查证和其他技能。
            }
        }
        duplicates.forEach(entries::remove);
        return Collections.unmodifiableMap(entries);
    }

    static Optional<Info> resolve(String mode, String question) {
        if ("off".equals(mode)) return Optional.empty();
        if (!"auto".equals(mode)) return Optional.ofNullable(ENTRIES.get(mode)).map(StudentSkillPack::info);
        return route(question).match();
    }

    static Route route(String question) {
        return route(ENTRIES.values(), question);
    }

    static Route route(Collection<StudentSkillPack> packs, String question) {
        String query = StudentSkillPack.normalize(question);
        // 至多探查 3 个命中包，以区分双技能协同耦合与超出 2 个技能组合上限的多意图混杂。
        var matches = packs.stream().filter(pack -> pack.matches(query)).limit(MAX_COUPLED_SKILLS + 1L).toList();
        if (matches.isEmpty()) {
            return new Route(Optional.empty(), false);
        }
        if (matches.size() == 1) {
            return new Route(Optional.of(matches.getFirst().info()), false);
        }
        if (matches.size() > MAX_COUPLED_SKILLS) {
            return new Route(Optional.empty(), true);
        }
        return resolvePairConflict(matches.get(0), matches.get(1), query)
                .map(primary -> new Route(Optional.of(primary.info()), false))
                .orElseGet(() -> new Route(Optional.empty(), true));
    }

    private static Optional<StudentSkillPack> resolvePairConflict(
            StudentSkillPack first, StudentSkillPack second, String query) {
        String left = first.info().name();
        String right = second.info().name();
        StudentSkillPack a = left.compareTo(right) <= 0 ? first : second;
        StudentSkillPack b = left.compareTo(right) <= 0 ? second : first;
        String pair = a.info().name() + "+" + b.info().name();
        return switch (pair) {
            // 考勤/旷考与补考重修：涉及补考、重修、挂科、学分或毕业后果时归口 exam-retake（携带毕业工具），其余缓考/缺考/考勤归口 attendance-leave-exam。
            case "attendance-leave-exam+exam-retake" -> Optional.of(RETAKE_OR_GRAD_INTENT.matcher(query).find() ? b : a);
            // 考勤/旷课与纪律处分：排除宿舍/打架等非教务违纪拼接后，归口 discipline-sanction。
            case "attendance-leave-exam+discipline-sanction" ->
                    UNRELATED_DISCIPLINE_OFFENSE.matcher(query).find() ? Optional.empty() : Optional.of(b);
            // 考勤/请假与学籍异动（休学/退学/转专业红线）：归口 major-transfer-status。
            case "attendance-leave-exam+major-transfer-status" -> Optional.of(b);
            // 考勤/缓考与毕业学位后果：归口 graduation-degree（携带毕业学分核查工具）。
            case "attendance-leave-exam+graduation-degree" -> Optional.of(b);
            // 处分与毕业/学位后果：归口 graduation-degree（同步携带 graduation-credits 核查结业与学位条件）。
            case "discipline-sanction+graduation-degree" -> Optional.of(b);
            // 处分与学籍异动：问退学/学籍处理的申诉或听证且不涉及转专业时归口 discipline-sanction，其余（如受处分能否转专业/复学）归口 major-transfer-status。
            case "discipline-sanction+major-transfer-status" ->
                    Optional.of(APPEAL_OR_HEARING_INTENT.matcher(query).find() && !query.contains("转专业") ? a : b);
            // 考试作弊/违纪受处分后能否重修属同一条文边界，归口 exam-retake；无关联的违纪与挂科混问保持歧义回退。
            case "discipline-sanction+exam-retake" ->
                    CHEATING_RETAKE_COUPLE.matcher(query).find() ? Optional.of(b) : Optional.empty();
            // 毕业/学位与学籍异动：纯转专业资格（不问学位/结业/毕业证）归口 major-transfer-status；论文作假混问转专业属无关拼接，安全回退。
            case "graduation-degree+major-transfer-status" -> {
                if (query.contains("转专业") && (query.contains("论文作假") || query.contains("雷同率"))) {
                    yield Optional.empty();
                }
                yield Optional.of(query.contains("转专业") && !DEGREE_OR_GRAD_CONSEQUENCE.matcher(query).find() ? b : a);
            }
            // 挂科/重修与学位/结业后果：问学位/结业/毕业证时归口 graduation-degree，其余保持 exam-retake。
            case "exam-retake+graduation-degree" ->
                    Optional.of(DEGREE_OR_GRAD_CONSEQUENCE.matcher(query).find() ? b : a);
            // 公选课学分与结业/学位后果：仅当明确问结业/学位/毕业证时归口 graduation-degree，其余双问保持歧义回退。
            case "elective-credit+graduation-degree" ->
                    DEGREE_OR_GRAD_CONSEQUENCE.matcher(query).find() ? Optional.of(b) : Optional.empty();
            // 挂科导致学业预警/退学（不含补考/重修双问）归口 major-transfer-status，否则视为无关双问回退。
            case "exam-retake+major-transfer-status" ->
                    STATUS_WARNING_OR_WITHDRAW.matcher(query).find() && !query.contains("补考") && !query.contains("重修")
                            ? Optional.of(b) : Optional.empty();
            // 其余无耦合关联的双意图（如公选课学分+补考重修）及未知自定义组合一律安全回退。
            default -> Optional.empty();
        };
    }

    static String digest(String name, String version) {
        return load(name, version).map(StudentSkillPack.Content::digest).orElse("");
    }

    static String instructions(String name, String version) {
        return instructions(name, version, "");
    }

    static String instructions(String name, String version, String digest) {
        // 旧任务只有版本号。新任务必须校验实际送入模型的这份内容，避免同版本替换指引。
        return load(name, version)
                .filter(content -> "".equals(digest) || content.digest().equals(digest))
                .map(StudentSkillPack.Content::instructions).orElse("");
    }

    static List<SkillTool> tools(String name, String version, String digest) {
        // 只有版本号的旧任务可以读取指引，但不能追溯启用后来增加的工具。
        if (digest == null || digest.isBlank()) return List.of();
        return load(name, version).filter(content -> content.digest().equals(digest))
                .map(StudentSkillPack.Content::tools).orElse(List.of());
    }

    private static Optional<StudentSkillPack.Content> load(String name, String version) {
        if (name == null) return Optional.empty();
        var pack = ENTRIES.get(name);
        if (pack == null || !pack.info().version().equals(version)) return Optional.empty();
        try {
            return Optional.of(pack.load());
        } catch (IOException | IllegalArgumentException unavailable) {
            return Optional.empty();
        }
    }
}
