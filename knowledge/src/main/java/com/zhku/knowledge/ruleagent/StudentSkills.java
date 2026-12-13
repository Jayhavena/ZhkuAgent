package com.zhku.knowledge.ruleagent;

import java.io.IOException;
import java.util.*;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

/** 只接受随应用发布的技能包。请求只能选目录里的名称，不能指定资源路径或检索工具。 */
public final class StudentSkills {
    public record Info(String name, String description, String version) {}
    record Route(Optional<Info> match, boolean ambiguous) {}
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
        String query = StudentSkillPack.normalize(question);
        var matches = ENTRIES.values().stream().filter(pack -> pack.matches(query)).limit(2).toList();
        // 多个意图同时满足时不按类路径顺序抢答。
        return new Route(matches.size() == 1 ? Optional.of(matches.getFirst().info()) : Optional.empty(), matches.size() > 1);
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
