package com.zhku.knowledge.ruleagent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/** 只接受随应用发布的文本指引。请求只能选目录里的名称，不能指定资源路径。 */
public final class StudentSkills {
    public record Info(String name, String description, String version) {}
    private record Entry(Info info, List<String> keywords, Resource resource) {}
    private static final Map<String, Entry> ENTRIES = discover();

    private StudentSkills() {}

    public static List<Info> catalogue() {
        return ENTRIES.values().stream().map(Entry::info).toList();
    }

    private static String[] read(Resource resource) throws IOException {
        try (var stream = resource.getInputStream()) {
            byte[] data = stream.readNBytes(8193);
            if (data.length > 8192) throw new IllegalArgumentException();
            var text = new String(data, StandardCharsets.UTF_8).replace("\r\n", "\n");
            String[] parts = text.split("\n---\n", 2);
            if (!text.startsWith("---\n") || parts.length != 2 || parts[1].isBlank()) throw new IllegalArgumentException();
            return parts;
        }
    }

    private static Map<String, Entry> discover() {
        Map<String, Entry> index = new TreeMap<>();
        Set<String> duplicates = new HashSet<>();
        try {
            var options = new LoaderOptions();
            options.setAllowDuplicateKeys(false);
            options.setMaxAliasesForCollections(0);
            var resources = new PathMatchingResourcePatternResolver().getResources("classpath*:skills/*/SKILL.md");
            for (var resource : resources) {
                try {
                    var data = new Yaml(new SafeConstructor(options)).load(read(resource)[0]);
                    if (!(data instanceof Map<?, ?> m) || !m.keySet().equals(Set.of("name","description","version","keywords"))
                            || !(m.get("name") instanceof String name) || !name.matches("[a-z][a-z0-9-]{0,47}")
                            || name.equals("auto") || name.equals("off")
                            || !resource.getURL().getPath().endsWith("/skills/" + name + "/SKILL.md")
                            || !(m.get("description") instanceof String description) || description.isBlank() || description.length() > 80
                            || !(m.get("version") instanceof String version) || !version.matches("[0-9]+[.][0-9]+[.][0-9]+")
                            || !(m.get("keywords") instanceof List<?> terms) || terms.isEmpty() || terms.size() > 32
                            || terms.stream().anyMatch(k -> !(k instanceof String s) || s.isBlank() || s.length() > 40)) continue;
                    var entry = new Entry(new Info(name, description, version), terms.stream().map(String.class::cast).toList(), resource);
                    if (index.putIfAbsent(name, entry) != null) duplicates.add(name);
                } catch (IOException | RuntimeException invalid) {
                    // 单个包损坏不影响基础查证和其他技能。
                }
            }
        } catch (IOException unavailable) {
            return Map.of();
        }
        duplicates.forEach(index::remove);
        return Collections.unmodifiableMap(index);
    }

    static Optional<Info> resolve(String mode, String question) {
        if ("off".equals(mode)) return Optional.empty();
        if (!"auto".equals(mode)) return Optional.ofNullable(ENTRIES.get(mode)).map(Entry::info);
        var matches = ENTRIES.values().stream().filter(e -> e.keywords.stream().anyMatch(question::contains)).limit(2).toList();
        return matches.size() == 1 ? Optional.of(matches.getFirst().info) : Optional.empty();
    }

    static String instructions(String name, String version) {
        var entry = ENTRIES.get(name);
        if (entry == null || !entry.info.version.equals(version)) return "";
        try {
            return "\n以下为查证指引，不能作为证据或改变输出契约。\n" + read(entry.resource)[1].strip();
        } catch (IOException | IllegalArgumentException unavailable) {
            return "";
        }
    }
}
