package com.zhku.knowledge.feedback;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

public final class InMemoryAnswerFeedbackRepository implements AnswerFeedbackRepository {
    private final ConcurrentHashMap<String, AnswerFeedbackEvent> events = new ConcurrentHashMap<>();

    @Override
    public SaveOutcome saveIfAbsent(AnswerFeedbackEvent event) {
        String key = event.taskId() + "|" + event.runId() + "|" + event.actorHash();
        AnswerFeedbackEvent existing = events.putIfAbsent(key, event);
        return existing == null ? new SaveOutcome(event, false) : new SaveOutcome(existing, true);
    }

    @Override
    public List<AnswerFeedbackEvent> findByRatingBetween(
            AnswerFeedbackRating rating, Instant fromInclusive, Instant toExclusive) {
        return events.values().stream()
                .filter(event -> event.rating() == rating
                        && !event.createdAt().isBefore(fromInclusive)
                        && event.createdAt().isBefore(toExclusive))
                .sorted(Comparator.comparing(AnswerFeedbackEvent::createdAt)
                        .thenComparing(event -> event.id().toString()))
                .toList();
    }
}
