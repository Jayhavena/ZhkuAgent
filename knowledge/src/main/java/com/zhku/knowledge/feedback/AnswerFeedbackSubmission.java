package com.zhku.knowledge.feedback;

import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

public record AnswerFeedbackSubmission(
        UUID taskId, UUID runId, String traceId, AnswerFeedbackRating rating,
        AnswerFeedbackReason reason, UUID actorId) {
    // 与请求追踪头接受相同字符集，提交时严格校验以免悄悄替换关联键。
    private static final Pattern TRACE_ID = Pattern.compile("^[A-Za-z0-9._-]{8,64}$");

    public AnswerFeedbackSubmission {
        Objects.requireNonNull(taskId);
        Objects.requireNonNull(runId);
        Objects.requireNonNull(actorId);
        Objects.requireNonNull(rating);
        if (traceId == null || !TRACE_ID.matcher(traceId).matches()) {
            throw new IllegalArgumentException("无效的追踪标识");
        }
        if ((rating == AnswerFeedbackRating.INACCURATE) != (reason != null)) {
            throw new IllegalArgumentException("反馈原因与评价类型不匹配");
        }
    }
}
