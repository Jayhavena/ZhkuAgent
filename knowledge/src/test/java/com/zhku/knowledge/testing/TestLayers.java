package com.zhku.knowledge.testing;

import java.util.Set;

/** 测试层按实际外部依赖标记；同一个测试可以同时依赖多个层。 */
public final class TestLayers {
    public static final String TEMPDB = "tempdb";
    public static final String ONLINE = "online";
    public static final String EXTERNAL_ASSET = "external-asset";
    public static final String MANUAL_HOST = "manual-host";
    public static final String WINDOWS_ONLY = "windows-only";

    public static final Set<String> ALL_TAGS = Set.of(TEMPDB, ONLINE, EXTERNAL_ASSET, MANUAL_HOST, WINDOWS_ONLY);

    private TestLayers() {
    }
}
