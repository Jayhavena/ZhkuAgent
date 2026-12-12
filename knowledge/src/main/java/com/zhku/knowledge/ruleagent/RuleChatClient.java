package com.zhku.knowledge.ruleagent;

import java.util.Objects;

/**
 * 规则查证大模型对话抽象端口（与 HTTP 实现解耦，便于离线单测注入确定性桩实现）。
 */
public interface RuleChatClient {

    enum ErrorKind {
        MISSING_API_KEY,
        AUTH_FAILURE,
        QUOTA_COOLDOWN,
        RATE_LIMITED,
        TIMEOUT,
        CONNECTION_FAILURE,
        UPSTREAM_ERROR,
        INVALID_RESPONSE,
        BUDGET_EXHAUSTED,
        INTERRUPTED
    }

    record ChatRequest(String systemPrompt, String userPrompt, String traceId) {
        public ChatRequest {
            Objects.requireNonNull(systemPrompt, "systemPrompt 不能为空");
            Objects.requireNonNull(userPrompt, "userPrompt 不能为空");
            traceId = RuleAgentTraceContext.resolveOrGenerate(traceId);
        }
    }

    record TokenUsage(int promptTokens, int completionTokens, int totalTokens, int cachedPromptTokens) {
        public static final TokenUsage ZERO = new TokenUsage(0, 0, 0, 0);

        public TokenUsage(int promptTokens, int completionTokens, int totalTokens) {
            this(promptTokens, completionTokens, totalTokens, 0);
        }

        public TokenUsage {
            promptTokens = Math.max(0, promptTokens);
            completionTokens = Math.max(0, completionTokens);
            totalTokens = Math.max(promptTokens + completionTokens, totalTokens);
            cachedPromptTokens = Math.max(0, Math.min(promptTokens, cachedPromptTokens));
        }

        public TokenUsage plus(TokenUsage other) {
            if (other == null) {
                return this;
            }
            return new TokenUsage(
                    promptTokens + other.promptTokens,
                    completionTokens + other.completionTokens,
                    totalTokens + other.totalTokens,
                    cachedPromptTokens + other.cachedPromptTokens
            );
        }
    }

    record ChatResponse(
            String content,
            String model,
            TokenUsage usage,
            long latencyMs,
            String finishReason
    ) {
        public ChatResponse {
            Objects.requireNonNull(content, "content 不能为空");
            Objects.requireNonNull(model, "model 不能为空");
            usage = usage == null ? TokenUsage.ZERO : usage;
            latencyMs = Math.max(0L, latencyMs);
        }
    }

    final class ChatClientException extends RuntimeException {
        private final ErrorKind errorKind;
        private final Integer httpStatus;

        public ChatClientException(ErrorKind errorKind, String message) {
            this(errorKind, null, message, null);
        }

        public ChatClientException(ErrorKind errorKind, Integer httpStatus, String message, Throwable cause) {
            super(message, cause);
            this.errorKind = Objects.requireNonNull(errorKind, "errorKind 不能为空");
            this.httpStatus = httpStatus;
        }

        public ErrorKind errorKind() {
            return errorKind;
        }

        public Integer httpStatus() {
            return httpStatus;
        }
    }

    ChatResponse complete(ChatRequest request);

    String model();

    /** 对话客户端声明的最大输出 token 上限；0 表示未声明（如离线桩）。 */
    default int maxOutputTokens() {
        return 0;
    }
}
