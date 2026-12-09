package com.zhku.knowledge.feedback;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

public final class AnswerFeedbackService {
    private final AnswerFeedbackRepository repository;
    private final Clock clock;

    public AnswerFeedbackService(AnswerFeedbackRepository repository, Clock clock) {
        this.repository = Objects.requireNonNull(repository);
        this.clock = Objects.requireNonNull(clock);
    }

    public AnswerFeedbackReceipt submit(AnswerFeedbackSubmission submission) {
        // 主体摘要只用于幂等关联，避免把原始身份写进评测反馈表。
        String actorHash = hashActor(submission.actorId());
        var event = new AnswerFeedbackEvent(UUID.randomUUID(), submission.traceId(), submission.taskId(),
                submission.runId(), actorHash, submission.rating(), submission.reason(), clock.instant());
        AnswerFeedbackRepository.SaveOutcome outcome = repository.saveIfAbsent(event);
        AnswerFeedbackEvent stored = outcome.stored();
        return new AnswerFeedbackReceipt(true, outcome.duplicate(), stored.traceId(), stored.rating(), stored.reason());
    }

    private static String hashActor(UUID actorId) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(actorId.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 不可用", failure);
        }
    }
}
