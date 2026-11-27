package com.zhku.knowledge.ruleagent.web;

import com.zhku.knowledge.ruleagent.RuleAgentTraceContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 在请求入口提取或生成 {@code X-Trace-Id}，绑定到日志 {@code MDC("trace_id")} 并回写响应头。
 *
 * <p>为什么在过滤器层绑定并在响应前写头：保证鉴权失败、参数校验失败和正常业务响应都能携带同一
 * trace_id，且请求结束后清理 MDC 避免 Servlet 容器线程复用造成跨请求串线。</p>
 */
public final class RuleAgentTraceFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        String traceId = RuleAgentTraceContext.resolveOrGenerate(
                request.getHeader(RuleAgentTraceContext.TRACE_HEADER));
        request.setAttribute(RuleAgentTraceContext.REQUEST_ATTRIBUTE, traceId);
        response.setHeader(RuleAgentTraceContext.TRACE_HEADER, traceId);
        try (var ignored = RuleAgentTraceContext.bind(traceId)) {
            filterChain.doFilter(request, response);
        }
    }
}
