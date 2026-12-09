package com.zhku.knowledge.feedback;

public record AnswerFeedbackReceipt(
        boolean accepted, boolean duplicate, String traceId, AnswerFeedbackRating rating,
        AnswerFeedbackReason reason) { }
