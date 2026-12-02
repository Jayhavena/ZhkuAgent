package com.zhku.knowledge.testing;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;

/**
 * 为默认离线诊断测试解析并按需创建输出目录。
 *
 * <p>显式传入 {@code zhku.rulecheck.evidenceDir} 时严格校验并直接使用，不把空白或非法路径回退到
 * 工作目录；未传入时才使用 Surefire 的 {@code zhku.test.scratchEvidenceDir}（与调用方
 * {@code zhku.rulecheck.evidenceDir} 语义隔离，防止触发可选 {@code CREATE_NEW} 导出或绕过留档门禁）。</p>
 */
public final class TestEvidenceDirs {
    public static final String EXPLICIT_PROPERTY = "zhku.rulecheck.evidenceDir";
    public static final String SCRATCH_PROPERTY = "zhku.test.scratchEvidenceDir";

    private TestEvidenceDirs() {
    }

    public static Path resolveOfflineDiagnosticDir() throws IOException {
        String explicit = System.getProperty(EXPLICIT_PROPERTY);
        if (explicit != null) {
            if (explicit.isBlank()) {
                throw new IllegalArgumentException("显式传入的 -D" + EXPLICIT_PROPERTY + " 不能为空白");
            }
            return ensureDirectory(explicit, EXPLICIT_PROPERTY);
        }
        String scratch = System.getProperty(SCRATCH_PROPERTY);
        if (scratch != null) {
            if (scratch.isBlank()) {
                throw new IllegalArgumentException("显式传入的 -D" + SCRATCH_PROPERTY + " 不能为空白");
            }
            return ensureDirectory(scratch, SCRATCH_PROPERTY);
        }
        Path fallback = Path.of(System.getProperty("java.io.tmpdir"), "zhku-surefire-evidence")
                .toAbsolutePath().normalize();
        Files.createDirectories(fallback);
        return fallback;
    }

    private static Path ensureDirectory(String raw, String propertyName) throws IOException {
        Path dir;
        try {
            dir = Path.of(raw).toAbsolutePath().normalize();
        } catch (InvalidPathException cause) {
            throw new IllegalArgumentException("无效目录属性 -D" + propertyName + "=" + raw, cause);
        }
        Files.createDirectories(dir);
        return dir;
    }
}
