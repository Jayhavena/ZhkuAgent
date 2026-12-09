package com.zhku.knowledge.feedback;

import java.time.Instant;
import java.util.UUID;

public record AnswerFeedbackEvent(
        UUID id, String traceId, UUID taskId, UUID runId, String actorHash,
        AnswerFeedbackRating rating, AnswerFeedbackReason reason, Instant createdAt) { }
