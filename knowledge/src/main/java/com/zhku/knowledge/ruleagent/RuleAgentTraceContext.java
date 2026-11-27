package com.zhku.knowledge.ruleagent;

import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.MDC;

/**
 * 任务链路追踪上下文工具：统一管理 {@code X-Trace-Id} 解析与 SLF4J {@code MDC("trace_id")} 绑定。
 *
 * <p>为什么限制字符集与长度：直接把外部请求头写入日志 MDC 会有 CRLF/控制字符日志注入风险；
 * 非法或缺失时自动回退服务端生成的 UUID，确保跨 HTTP 与异步虚拟线程始终有唯一可核查的 trace_id。</p>
 */
public final class RuleAgentTraceContext {

    public static final String TRACE_HEADER = "X-Trace-Id";
    public static final String MDC_KEY = "trace_id";
    public static final String REQUEST_ATTRIBUTE = "ZHKU_RULE_AGENT_TRACE_ID";
    private static final Pattern VALID_TRACE_ID = Pattern.compile("^[A-Za-z0-9._-]{8,64}$");

    private RuleAgentTraceContext() {
    }

    /** 若外部请求头合法则透传，否则生成新的服务端 UUID。 */
    public static String resolveOrGenerate(String candidate) {
        if (candidate != null) {
            String trimmed = candidate.trim();
            if (VALID_TRACE_ID.matcher(trimmed).matches()) {
                return trimmed;
            }
        }
        return UUID.randomUUID().toString();
    }

    /** 优先复用当前线程 MDC 中已绑定的合法 trace_id，缺失时生成新值。 */
    public static String currentOrGenerate() {
        return resolveOrGenerate(MDC.get(MDC_KEY));
    }

    /** 绑定 trace_id 到当前线程 MDC，并在作用域结束时精准恢复原值，防止线程复用污染。 */
    public static Scope bind(String traceId) {
        String resolved = resolveOrGenerate(traceId);
        String previous = MDC.get(MDC_KEY);
        MDC.put(MDC_KEY, resolved);
        return () -> {
            if (previous == null) {
                MDC.remove(MDC_KEY);
            } else {
                MDC.put(MDC_KEY, previous);
            }
        };
    }

    /** 将完整 MDC 快照绑定到异步工作线程并在退出时恢复原上下文。 */
    public static Scope bindSnapshot(Map<String, String> snapshot) {
        Map<String, String> previous = MDC.getCopyOfContextMap();
        if (snapshot == null || snapshot.isEmpty()) {
            MDC.clear();
        } else {
            MDC.setContextMap(snapshot);
        }
        return () -> {
            if (previous == null || previous.isEmpty()) {
                MDC.clear();
            } else {
                MDC.setContextMap(previous);
            }
        };
    }

    @FunctionalInterface
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }
}
