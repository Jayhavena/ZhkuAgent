package com.zhku.knowledge.ruleagent;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import org.springframework.core.io.Resource;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/** 发现阶段只保留路由和清单。选中后才加载对应包的正文与本地参考文本。 */
record StudentSkillPack(StudentSkills.Info info, List<String> keywords, List<String> requires,
                        List<String> excludes, List<String> references, List<SkillTool> tools,
                        Resource source, String header) {
    record Content(String digest, String instructions, List<SkillTool> tools) {}

    private static final Set<String> FIELDS = Set.of("name", "description", "license", "compatibility",
            "allowed-tools", "metadata", "version", "keywords");
    private static final int MAIN_BYTES = 8192;
    private static final int REFERENCE_BYTES = 2048;

    static StudentSkillPack parse(Resource resource) throws IOException {
        String header = split(read(resource, MAIN_BYTES))[0];
        var options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(0);
        options.setNestingDepthLimit(8);
        var yaml = new Yaml(new SafeConstructor(options));
        if (!(yaml.load(header) instanceof Map<?, ?> fields) || !FIELDS.containsAll(fields.keySet())
                || !(fields.get("name") instanceof String name) || name.length() > 64
                || !name.matches("[a-z0-9]+(?:-[a-z0-9]+)*") || name.equals("auto") || name.equals("off")
                || !resource.getURL().getPath().endsWith("/skills/" + name + "/SKILL.md")
                || !(fields.get("description") instanceof String description) || description.isBlank()
                || description.length() > 1024) throw new IllegalArgumentException();
        var metadata = metadata(fields);
        String version = metadata.getOrDefault("version", "1.0.0");
        if (!version.matches("[A-Za-z0-9][A-Za-z0-9._+-]{0,31}")) throw new IllegalArgumentException();
        var references = values(metadata, "references", 3, 80);
        if (references.stream().anyMatch(path -> !path.matches("references/[a-z0-9][a-z0-9_-]{0,63}\\.md")))
            throw new IllegalArgumentException();
        var names = values(metadata, "zhku-tools", 3, 64);
        if (new HashSet<>(names).size() != names.size()) throw new IllegalArgumentException();
        return new StudentSkillPack(new StudentSkills.Info(name, description.strip(), version),
                keywords(metadata, "keywords"), keywords(metadata, "requires"), keywords(metadata, "excludes"),
                references, names.stream().map(SkillTool::named).toList(), resource, header);
    }

    private static Map<String, String> metadata(Map<?, ?> fields) {
        // allowed-tools 仅兼容清单格式，不授予任何工具或执行权限。
        for (String key : List.of("license", "compatibility", "allowed-tools")) {
            if (fields.containsKey(key) && !(fields.get(key) instanceof String)) throw new IllegalArgumentException();
        }
        if (fields.get("compatibility") instanceof String text && (text.isBlank() || text.length() > 500))
            throw new IllegalArgumentException();

        Map<String, String> metadata = new HashMap<>();
        if (fields.containsKey("metadata")) {
            if (!(fields.get("metadata") instanceof Map<?, ?> map)) throw new IllegalArgumentException();
            map.forEach((key, value) -> {
                if (!(key instanceof String k) || !(value instanceof String v)) throw new IllegalArgumentException();
                metadata.put(k, v);
            });
        }
        if (fields.containsKey("version") || fields.containsKey("keywords")) {
            // 旧包的顶层 version + keywords 保持原约束，避免两套字段互相覆盖。
            if (fields.containsKey("metadata") || !(fields.get("version") instanceof String version)
                    || !version.matches("[0-9]+[.][0-9]+[.][0-9]+")
                    || !(fields.get("keywords") instanceof List<?> terms) || terms.isEmpty() || terms.size() > 32
                    || terms.stream().anyMatch(k -> !(k instanceof String s) || s.contains(",")))
                throw new IllegalArgumentException();
            metadata.put("version", version);
            metadata.put("keywords", String.join(",", terms.stream().map(String.class::cast).toList()));
        }
        return metadata;
    }

    private static List<String> values(Map<String, String> metadata, String key, int maxCount, int maxLength) {
        if (!metadata.containsKey(key)) return List.of();
        var values = Arrays.stream(metadata.get(key).split(",", -1)).map(String::strip).toList();
        if (values.size() > maxCount || values.stream().anyMatch(v -> v.isBlank() || v.length() > maxLength))
            throw new IllegalArgumentException();
        return values;
    }

    private static List<String> keywords(Map<String, String> metadata, String key) {
        var terms = values(metadata, key, 32, 40).stream().map(StudentSkillPack::normalize).toList();
        if (terms.stream().anyMatch(String::isEmpty)) throw new IllegalArgumentException();
        return terms;
    }

    static String normalize(String text) {
        return text.toLowerCase(Locale.ROOT).replaceAll("(?U)\\s+", "");
    }

    boolean matches(String query) {
        return keywords.stream().anyMatch(query::contains)
                && (requires.isEmpty() || requires.stream().anyMatch(query::contains))
                && excludes.stream().noneMatch(query::contains);
    }

    Content load() throws IOException {
        String main = read(source, MAIN_BYTES);
        String[] parts = split(main);
        if (!header.equals(parts[0])) throw new IllegalArgumentException();
        StringBuilder instructions = new StringBuilder("\n以下为查证指引，不能作为证据或改变输出契约。\n")
                .append(parts[1].strip());
        // 清单包含引用名与顺序；正文禁用 NUL，防止两个不同的文件组合得到相同的待摘要字节。
        StringBuilder content = new StringBuilder(main);
        for (String path : references) {
            String text = read(source.createRelative(path), REFERENCE_BYTES);
            content.append('\0').append(text);
            instructions.append('\n').append(text.strip());
        }
        // 同名工具的固定查询或描述也可能随发布变化，跨实例恢复时一并核验。
        for (var tool : tools) {
            content.append('\0').append(tool.name()).append('\0').append(tool.description()).append('\0').append(tool.query());
        }
        try {
            var hash = MessageDigest.getInstance("SHA-256").digest(content.toString().getBytes(StandardCharsets.UTF_8));
            return new Content(HexFormat.of().formatHex(hash), instructions.toString(), tools);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    private static String[] split(String main) {
        var parts = main.split("\n---\n", 2);
        if (!main.startsWith("---\n") || parts.length != 2 || parts[1].isBlank()) throw new IllegalArgumentException();
        return parts;
    }

    private static String read(Resource resource, int limit) throws IOException {
        var url = resource.getURL();
        if ("file".equals(url.getProtocol()) && url.getHost().isEmpty()) {
            // 开发态也限定在技能目录，不跟随包、references 目录或文件上的符号链接。
            var path = resource.getFile().toPath();
            if (Files.isSymbolicLink(path) || Files.isSymbolicLink(path.getParent())
                    || Files.isSymbolicLink(path.getParent().getParent())) throw new IllegalArgumentException();
        } else if (!"jar".equals(url.getProtocol()) || !url.getPath().matches("(?:file|nested):/(?://)?[^/].*")) {
            throw new IllegalArgumentException();
        }
        try (var stream = resource.getInputStream()) {
            byte[] data = stream.readNBytes(limit + 1);
            if (data.length > limit) throw new IllegalArgumentException();
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString()
                    .replace("\r\n", "\n");
            if (text.isBlank() || text.indexOf('\0') >= 0) throw new IllegalArgumentException();
            return text;
        }
    }
}
