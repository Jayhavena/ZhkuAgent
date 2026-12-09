package com.zhku.knowledge.testing;

import java.nio.file.Path;
import java.util.Locale;

/** 子进程和可执行文件指纹都以运行测试的 JDK 为准，避免依赖 PATH 中的其他 JDK。 */
public final class JavaExecutables {
    private JavaExecutables() {
    }

    public static Path currentJava() {
        return Path.of(System.getProperty("java.home"), "bin", isWindows() ? "java.exe" : "java");
    }

    public static String currentJavaPath() {
        return currentJava().toString();
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("win");
    }
}
