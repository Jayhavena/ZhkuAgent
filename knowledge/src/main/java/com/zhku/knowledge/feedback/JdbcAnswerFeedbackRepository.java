package com.zhku.knowledge.feedback;

import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import javax.sql.DataSource;

public final class JdbcAnswerFeedbackRepository implements AnswerFeedbackRepository {
    private final DataSource dataSource;

    public JdbcAnswerFeedbackRepository(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource);
    }

    @Override
    public SaveOutcome saveIfAbsent(AnswerFeedbackEvent event) {
        // 让数据库在一次写入中按回答运行和主体摘要去重；冲突时回读真实已存事件，不回显本次未落库的评分。
        String insertSql = """
                INSERT INTO answer_feedback_events
                    (id, trace_id, task_id, run_id, actor_hash, rating, reason_code, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (task_id, run_id, actor_hash) DO NOTHING
                """;
        String selectExistingSql = """
                SELECT id, trace_id, task_id, run_id, actor_hash, rating, reason_code, created_at
                FROM answer_feedback_events
                WHERE task_id = ? AND run_id = ? AND actor_hash = ?
                """;
        try (var connection = dataSource.getConnection()) {
            try (var statement = connection.prepareStatement(insertSql)) {
                statement.setObject(1, event.id());
                statement.setString(2, event.traceId());
                statement.setObject(3, event.taskId());
                statement.setObject(4, event.runId());
                statement.setString(5, event.actorHash());
                statement.setString(6, event.rating().name());
                statement.setString(7, event.reason() == null ? null : event.reason().name());
                statement.setTimestamp(8, Timestamp.from(event.createdAt()));
                if (statement.executeUpdate() == 1) {
                    return new SaveOutcome(event, false);
                }
            }
            try (var lookup = connection.prepareStatement(selectExistingSql)) {
                lookup.setObject(1, event.taskId());
                lookup.setObject(2, event.runId());
                lookup.setString(3, event.actorHash());
                try (var results = lookup.executeQuery()) {
                    if (results.next()) {
                        String reason = results.getString("reason_code");
                        var existing = new AnswerFeedbackEvent(
                                results.getObject("id", UUID.class), results.getString("trace_id"),
                                results.getObject("task_id", UUID.class), results.getObject("run_id", UUID.class),
                                results.getString("actor_hash"), AnswerFeedbackRating.valueOf(results.getString("rating")),
                                reason == null ? null : AnswerFeedbackReason.valueOf(reason),
                                results.getTimestamp("created_at").toInstant());
                        return new SaveOutcome(existing, true);
                    }
                }
            }
            throw new IllegalStateException("重复反馈记录读取失败");
        } catch (SQLException failure) {
            throw new IllegalStateException("保存回答反馈失败", failure);
        }
    }

    @Override
    public List<AnswerFeedbackEvent> findByRatingBetween(
            AnswerFeedbackRating rating, Instant fromInclusive, Instant toExclusive) {
        String sql = """
                SELECT id, trace_id, task_id, run_id, actor_hash, rating, reason_code, created_at
                FROM answer_feedback_events
                WHERE rating = ? AND created_at >= ? AND created_at < ?
                ORDER BY created_at, id
                """;
        try (var connection = dataSource.getConnection();
             var statement = connection.prepareStatement(sql)) {
            statement.setString(1, rating.name());
            statement.setTimestamp(2, Timestamp.from(fromInclusive));
            statement.setTimestamp(3, Timestamp.from(toExclusive));
            try (var results = statement.executeQuery()) {
                var events = new ArrayList<AnswerFeedbackEvent>();
                while (results.next()) {
                    String reason = results.getString("reason_code");
                    events.add(new AnswerFeedbackEvent(
                            results.getObject("id", UUID.class), results.getString("trace_id"),
                            results.getObject("task_id", UUID.class), results.getObject("run_id", UUID.class),
                            results.getString("actor_hash"), AnswerFeedbackRating.valueOf(results.getString("rating")),
                            reason == null ? null : AnswerFeedbackReason.valueOf(reason),
                            results.getTimestamp("created_at").toInstant()));
                }
                return List.copyOf(events);
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("读取回答反馈失败", failure);
        }
    }
}
