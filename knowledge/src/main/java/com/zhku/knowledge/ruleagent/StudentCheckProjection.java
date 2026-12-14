package com.zhku.knowledge.ruleagent;

import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.AuditEvent;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.DbTaskStatus;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.TaskRecord;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStore.StudentCheck;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/** 仅从已通过归属校验的任务读取本轮持久化结果，不推测补查是否发生。 */
final class StudentCheckProjection {
    private static final Set<String> STATUSES = Set.of("ADDED", "NO_NEW_EVIDENCE", "UNAVAILABLE", "CONFLICT");

    private StudentCheckProjection() {}

    static List<StudentCheck> read(TaskRecord row, Instant now, Function<UUID, List<AuditEvent>> loadEvents) {
        var stored = row.conditions();
        var snapshot = row.snapshot();
        if (!stored.containsKey("@skill") || snapshot == null || !snapshot.terminated()
                || !snapshot.taskId().equals(row.taskId()) || !snapshot.runId().equals(row.runId())
                || snapshot.version() != row.snapshotVersion() || !snapshot.taskStatus().name().equals(row.status().name()))
            return List.of();
        if (row.status() == DbTaskStatus.WAITING_USER
                && (row.waitingExpiresAt() == null || !now.isBefore(row.waitingExpiresAt()))) return List.of();
        var tools = StudentSkills.tools(stored.get("@skill"), stored.get("@version"), stored.get("@digest"));
        if (tools.isEmpty()) return List.of();

        // JDBC 的成功事件名为 TASK_COMPLETED，内存仓储沿用 TASK_RESOLVED。最新结果缺失或损坏时不能回退到上一轮。
        for (var event : loadEvents.apply(row.taskId()).reversed()) {
            if (!row.taskId().equals(event.taskId())) continue;
            // 查询任务后、读取审计前可能已提交澄清，此时旧快照的补查已失效。
            if ("TASK_CLARIFICATION_RESUMED".equals(event.eventType())) return List.of();
            if (!"RUNNING".equals(event.fromStatus())) continue;
            if (!("TASK_" + row.status()).equals(event.eventType())
                    && !(row.status() == DbTaskStatus.RESOLVED && "TASK_COMPLETED".equals(event.eventType()))) continue;
            if (!row.status().name().equals(event.toStatus())) return List.of();
            return parse(event.detailJson(), row, tools);
        }
        return List.of();
    }

    private static List<StudentCheck> parse(String detailJson, TaskRecord row, List<SkillTool> tools) {
        try {
            var detail = RuleAgentJson.readTreeStrict(detailJson);
            var version = detail.path("snapshotVersion");
            var checks = detail.path("skill_checks");
            if (!row.runId().toString().equals(detail.path("runId").textValue())
                    || !version.isIntegralNumber() || !version.canConvertToLong() || version.longValue() != row.snapshotVersion()
                    || !checks.isArray() || checks.size() > 2) return List.of();
            var remaining = new HashSet<>(tools);
            var result = new ArrayList<StudentCheck>();
            for (var check : checks) {
                String tool = check.path("tool").textValue();
                String status = check.path("status").textValue();
                if (check.size() != 2 || status == null || !STATUSES.contains(status)
                        || !remaining.remove(SkillTool.named(tool))) return List.of();
                result.add(new StudentCheck(tool, status));
            }
            return List.copyOf(result);
        } catch (IllegalArgumentException invalid) {
            return List.of();
        }
    }
}
