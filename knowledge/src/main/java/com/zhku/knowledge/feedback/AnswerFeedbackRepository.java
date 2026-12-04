package com.zhku.knowledge.feedback;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

public interface AnswerFeedbackRepository {
    /** 原子首次写入结果：重复评价时返回数据库中已持久化的首次事件。 */
    record SaveOutcome(AnswerFeedbackEvent stored, boolean duplicate) {
        public SaveOutcome {
            Objects.requireNonNull(stored);
        }
    }

    /** 同一回答运行与主体只保留首次评价；发生重复冲突时返回已持久化事件。 */
    SaveOutcome saveIfAbsent(AnswerFeedbackEvent event);

    List<AnswerFeedbackEvent> findByRatingBetween(
            AnswerFeedbackRating rating, Instant fromInclusive, Instant toExclusive);
}
