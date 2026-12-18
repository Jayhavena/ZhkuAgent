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
import java.util.regex.Pattern;

/** 仅从已通过归属校验的任务读取本轮持久化结果，不推测补查是否发生。 */
final class StudentCheckProjection {
    private static final String CLAUSE_CHARS = "一二三四五六七八九十百零〇\\d";
    private static final String SAFE_BOOK_CHARS = "\u4e00-\u9fffA-Za-z0-9（）()、，·—\\-";
    private static final Set<String> SKILL_STATUSES = Set.of("ADDED", "NO_NEW_EVIDENCE", "UNAVAILABLE", "CONFLICT");
    private static final Set<String> CROSS_REF_STATUSES = Set.of(
            "ADDED", "NO_NEW_EVIDENCE", "UNAVAILABLE", "CONFLICT",
            "UNRESOLVED_EXTERNAL", "AMBIGUOUS", "REF_CROSS_VERSION");
    private static final Pattern SOURCE_CLAUSE_LABEL = Pattern.compile(
            "^(?:第[" + CLAUSE_CHARS + "]{1,8}条|正文片段)$");
    private static final Pattern TARGET_CLAUSE_LABEL = Pattern.compile(
            "^第[" + CLAUSE_CHARS + "]{1,8}条$");
    private static final Pattern DIAGNOSTIC_TARGET_LABEL = Pattern.compile(
            "^(?:第[" + CLAUSE_CHARS + "]{1,8}[章节条]|第[\\d、,，]{1,16}条|《[" + SAFE_BOOK_CHARS + "]{2,48}》)$");
    private static final Pattern DISALLOWED_BOOK_CHARS = Pattern.compile("[^" + SAFE_BOOK_CHARS + "]");

    private StudentCheckProjection() {}

    static List<StudentCheck> read(TaskRecord row, Instant now, Function<UUID, List<AuditEvent>> loadEvents) {
        var stored = row.conditions();
        var snapshot = row.snapshot();
        if (snapshot == null || !snapshot.terminated()
                || !snapshot.taskId().equals(row.taskId()) || !snapshot.runId().equals(row.runId())
                || snapshot.version() != row.snapshotVersion() || !snapshot.taskStatus().name().equals(row.status().name())) {
            return List.of();
        }
        if (row.status() == DbTaskStatus.WAITING_USER
                && (row.waitingExpiresAt() == null || !now.isBefore(row.waitingExpiresAt()))) {
            return List.of();
        }

        List<SkillTool> tools = List.of();
        boolean allowCrossRef = false;
        if (stored.containsKey("@skill")) {
            String skill = stored.get("@skill");
            String version = stored.get("@version");
            String digest = stored.get("@digest");
            String expectedDigest = StudentSkills.digest(skill, version);
            if (digest == null || digest.isBlank() || expectedDigest.isEmpty() || !expectedDigest.equals(digest)) {
                return List.of();
            }
            tools = StudentSkills.tools(skill, version, digest);
            allowCrossRef = true;
        } else if ("true".equals(stored.get("@crossRefFollow"))) {
            allowCrossRef = true;
        } else {
            return List.of();
        }

        // JDBC 的成功事件名为 TASK_COMPLETED，内存仓储沿用 TASK_RESOLVED。最新结果缺失或损坏时不能回退到上一轮。
        for (var event : loadEvents.apply(row.taskId()).reversed()) {
            if (!row.taskId().equals(event.taskId())) continue;
            // 查询任务后、读取审计前可能已提交澄清，此时旧快照的补查已失效。
            if ("TASK_CLARIFICATION_RESUMED".equals(event.eventType())) return List.of();
            if (!"RUNNING".equals(event.fromStatus())) continue;
            if (!("TASK_" + row.status()).equals(event.eventType())
                    && !(row.status() == DbTaskStatus.RESOLVED && "TASK_COMPLETED".equals(event.eventType()))) continue;
            if (!row.status().name().equals(event.toStatus())) return List.of();
            return parse(event.detailJson(), row, tools, allowCrossRef);
        }
        return List.of();
    }

    static String sanitizeExternalBookLabel(String raw) {
        if (raw == null || raw.isBlank()) {
            return "外部规章";
        }
        String clean = DISALLOWED_BOOK_CHARS.matcher(raw).replaceAll("");
        if (clean.length() > 48) {
            clean = clean.substring(0, 48);
        }
        return clean.length() >= 2 ? clean : "外部规章";
    }

    private static List<StudentCheck> parse(
            String detailJson,
            TaskRecord row,
            List<SkillTool> tools,
            boolean allowCrossRef
    ) {
        try {
            var detail = RuleAgentJson.readTreeStrict(detailJson);
            var version = detail.path("snapshotVersion");
            var checks = detail.path("skill_checks");
            if (!row.runId().toString().equals(detail.path("runId").textValue())
                    || !version.isIntegralNumber() || !version.canConvertToLong() || version.longValue() != row.snapshotVersion()
                    || !checks.isArray() || checks.size() > 4) {
                return List.of();
            }
            var remaining = new HashSet<>(tools);
            var seenCrossRefs = new HashSet<String>();
            var result = new ArrayList<StudentCheck>();
            int skillCount = 0;
            int crossRefCount = 0;
            int executedFollowCount = 0;
            for (var check : checks) {
                if (!check.isObject()) {
                    return List.of();
                }
                String tool = check.path("tool").textValue();
                String status = check.path("status").textValue();
                if (tool == null || status == null) {
                    return List.of();
                }
                if (SkillToolLoop.CROSS_REF_TOOL.equals(tool)) {
                    String sourceClause = check.path("sourceClause").textValue();
                    String targetClause = check.path("targetClause").textValue();
                    if (!allowCrossRef || check.size() != 4
                            || !CROSS_REF_STATUSES.contains(status)
                            || sourceClause == null || targetClause == null
                            || !SOURCE_CLAUSE_LABEL.matcher(sourceClause).matches()) {
                        return List.of();
                    }
                    boolean diagnosticStatus = !SKILL_STATUSES.contains(status) && !"REF_CROSS_VERSION".equals(status);
                    Pattern targetPattern = diagnosticStatus ? DIAGNOSTIC_TARGET_LABEL : TARGET_CLAUSE_LABEL;
                    if (!targetPattern.matcher(targetClause).matches()) {
                        return List.of();
                    }
                    if (!seenCrossRefs.add(sourceClause + "|" + targetClause) || ++crossRefCount > 2) {
                        return List.of();
                    }
                    if (SKILL_STATUSES.contains(status) && ++executedFollowCount > SkillToolLoop.MAX_CROSS_REF_FOLLOWS) {
                        return List.of();
                    }
                    result.add(new StudentCheck(tool, status, sourceClause, targetClause));
                } else {
                    if (check.size() != 2 || !SKILL_STATUSES.contains(status)
                            || !remaining.remove(SkillTool.named(tool)) || ++skillCount > 2) {
                        return List.of();
                    }
                    result.add(new StudentCheck(tool, status));
                }
            }
            return List.copyOf(result);
        } catch (IllegalArgumentException invalid) {
            return List.of();
        }
    }
}
