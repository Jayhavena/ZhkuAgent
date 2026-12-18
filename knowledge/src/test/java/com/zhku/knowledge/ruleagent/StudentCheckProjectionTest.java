package com.zhku.knowledge.ruleagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhku.agent.agent.runtime.AgentRunState;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.AuditEvent;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.DbTaskStatus;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.ReliabilityConfig;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.TaskRecord;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStore.StudentCheck;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static com.zhku.knowledge.ruleagent.RuleAgentContract.*;
import static com.zhku.knowledge.ruleagent.RuleAgentTaskStore.DEFAULT_LIMITS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StudentCheckProjectionTest {
    private static final Instant NOW = Instant.parse("2026-10-12T01:00:00Z");
    private static final String CHECKS = """
            [{"tool":"retake-rules","status":"ADDED"},{"tool":"graduation-credits","status":"NO_NEW_EVIDENCE"}]""";
    private final Owner owner = new Owner(UUID.randomUUID(), UUID.randomUUID());
    private final InMemoryRuleAgentTaskStateRepository repository = new InMemoryRuleAgentTaskStateRepository();

    @Test
    void defaultContextKeepsItsShapeAndOnlyExplicitReadsExposeTheTwoPublicFields() throws Exception {
        var row = completed(skill("exam-retake"));
        var json = new ObjectMapper();
        try (var store = store(NOW)) {
            var original = store.studentContext(owner, row.taskId());
            var defaultJson = json.valueToTree(original);
            assertThat(defaultJson).isEqualTo(json.readTree("""
                    {"skill":"exam-retake","version":"2.0.0","parentTaskId":null,"suggestions":{}}"""));
            assertThat(store.studentContext(owner, row.taskId(), false)).isEqualTo(original);

            var context = store.studentContext(owner, row.taskId(), true);
            assertThat(context.checks()).containsExactly(new StudentCheck("retake-rules", "ADDED"),
                    new StudentCheck("graduation-credits", "NO_NEW_EVIDENCE"));
            assertThat(json.valueToTree(context).get("checks")).isEqualTo(json.readTree(CHECKS));
            assertThat(json.writeValueAsString(context)).doesNotContain("secret", row.runId().toString(), "@digest");
        }
    }

    @Test
    void requiresOwnerSessionAndAnUnexpiredTaskBeforeReadingChecks() {
        var row = completed(skill("exam-retake"));
        try (var store = store(NOW); var expiredStore = store(row.expiresAt())) {
            for (var other : List.of(new Owner(owner.actorId(), UUID.randomUUID()),
                    new Owner(UUID.randomUUID(), owner.sessionNonce()))) {
                assertThatThrownBy(() -> store.studentContext(other, row.taskId(), true))
                        .isInstanceOf(RuleAgentTaskStore.Failure.class).hasMessage("NOT_AVAILABLE");
            }
            assertThatThrownBy(() -> expiredStore.studentContext(owner, row.taskId(), true))
                    .isInstanceOf(RuleAgentTaskStore.Failure.class).hasMessage("EXPIRED");
        }
    }

    @Test
    void skipsTheAuditQueryWithoutAMatchingFrozenSkill() {
        var legacy = Map.of("@skill", "exam-retake", "@version", "2.0.0");
        var changed = skill("exam-retake");
        changed.put("@digest", "0".repeat(64));
        try (var store = store(NOW)) {
            for (var stored : List.of(Map.<String, String>of(), legacy, changed)) {
                var row = completed(stored);
                assertThat(StudentCheckProjection.read(row, NOW, id -> { throw new AssertionError(); })).isEmpty();
                var context = store.studentContext(owner, row.taskId(), true);
                assertThat(context.checks()).isEmpty();
                assertThat(new ObjectMapper().valueToTree(context).has("checks")).isFalse();
            }
        }
    }

    @Test
    void dropsChecksWhenClarificationExpiresOrANewRunStarts() {
        var row = completed(skill("exam-retake"), true);
        try (var store = store(NOW); var expired = store(row.waitingExpiresAt())) {
            assertThat(store.studentContext(owner, row.taskId(), true).checks()).hasSize(2);
            assertThat(expired.studentContext(owner, row.taskId(), true).checks()).isEmpty();
            var next = repository.submitClarification(owner, row.taskId(), row.continuationToken(),
                    row.dbVersion(), row.snapshotVersion(), "retry", "hash", row.conditions(),
                    row.snapshot().result(), DEFAULT_LIMITS, "trace-id", NOW).resumedTask();
            assertThat(next.runId()).isNotEqualTo(row.runId());
            assertThat(StudentCheckProjection.read(row, NOW, repository::listAuditEvents)).isEmpty();
            assertThat(store.studentContext(owner, row.taskId(), true).checks()).isEmpty();
        }
    }

    @Test
    void acceptsJdbcCompletionAndIgnoresSupplementaryOrUnrelatedEvents() {
        var row = completed(skill("elective-credit"));
        String checks = """
                [{"tool":"elective-credits","status":"UNAVAILABLE"}]""";
        var event = completion(row.taskId(), detail(row, checks));
        var supplementary = new AuditEvent(UUID.randomUUID(), row.taskId(), "trace-id", "RE_RETRIEVE",
                "RUNNING", "RUNNING", 3L, null, detail(row, CHECKS), NOW);
        var unrelated = completion(UUID.randomUUID(), detail(row, CHECKS));
        assertThat(StudentCheckProjection.read(row, NOW, id -> List.of(event, supplementary, unrelated)))
                .containsExactly(new StudentCheck("elective-credits", "UNAVAILABLE"));
        var latest = completion(row.taskId(), detail(row, checks.replace("UNAVAILABLE", "CONFLICT")));
        assertThat(StudentCheckProjection.read(row, NOW, id -> List.of(event, latest)))
                .containsExactly(new StudentCheck("elective-credits", "CONFLICT"));
    }

    @Test
    void rejectsTheWholeListOnStaleOrDamagedLatestResultsWithoutFallingBack() {
        var row = completed(skill("exam-retake"));
        String valid = detail(row, CHECKS);
        var old = completion(row.taskId(), valid);
        for (String invalid : List.of("{}", "{", valid + "{}", valid.replace("skill_checks", "legacy"),
                valid.replace(row.runId().toString(), UUID.randomUUID().toString()),
                valid.replace(":2,", ":1,"), valid.replace(":2,", ":2.0,"), valid.replace(":2,", ":\"2\","),
                valid.replace(":2,", ":18446744073709551618,"), valid.replace("ADDED", "unknown"),
                valid.replace("graduation-credits", "retake-rules"), valid.replace("retake-rules", "elective-credits"),
                valid.replace("retake-rules", "unknown"), valid.replace("\"ADDED\"", "true"),
                valid.replace("\"ADDED\"", "\"ADDED\",\"query\":\"secret\""),
                valid.replace("\"ADDED\"", "\"ADDED\",\"status\":\"CONFLICT\""),
                detail(row, "{\"nested\":" + CHECKS + "}"), detail(row, CHECKS.replace("]", ",{}]")))) {
            assertThat(StudentCheckProjection.read(row, NOW, id -> List.of(old, completion(id, invalid))))
                    .as(invalid).isEmpty();
        }
    }

    @Test
    void crossRefChecksProjectWithAndWithoutMatchedSkillAndRejectTamperedFields() throws Exception {
        String crossRef = """
                [{"tool":"cross-ref-follow","status":"ADDED","sourceClause":"第七条","targetClause":"第四十一条"},
                 {"tool":"cross-ref-follow","status":"UNRESOLVED_EXTERNAL","sourceClause":"第二十六条","targetClause":"《仲恺农业工程学院学生考试规则》"}]""";
        var autoStored = new HashMap<String, String>();
        new TaskOptions(null, null, "auto").freeze("延长学习年限如何申请？", autoStored);
        assertThat(autoStored).containsEntry("@crossRefFollow", "true");
        var noSkillRow = completed(autoStored);
        var noSkillEvents = List.of(completion(noSkillRow.taskId(), detail(noSkillRow, crossRef)));
        assertThat(StudentCheckProjection.read(noSkillRow, NOW, id -> noSkillEvents))
                .containsExactly(
                        new StudentCheck("cross-ref-follow", "ADDED", "第七条", "第四十一条"),
                        new StudentCheck("cross-ref-follow", "UNRESOLVED_EXTERNAL", "第二十六条", "《仲恺农业工程学院学生考试规则》"));

        var skillRow = completed(skill("exam-retake"));
        String combined = """
                [{"tool":"retake-rules","status":"ADDED"},
                 {"tool":"cross-ref-follow","status":"ADDED","sourceClause":"第四十二条","targetClause":"第四十七条"}]""";
        assertThat(StudentCheckProjection.read(skillRow, NOW, id -> List.of(completion(id, detail(skillRow, combined)))))
                .containsExactly(
                        new StudentCheck("retake-rules", "ADDED"),
                        new StudentCheck("cross-ref-follow", "ADDED", "第四十二条", "第四十七条"));

        var noToolsSkillRow = completed(skill("discipline-sanction", "受到记过处分怎么申诉？"));
        String crossRefOnly = """
                [{"tool":"cross-ref-follow","status":"ADDED","sourceClause":"第七条","targetClause":"第四十一条"}]""";
        assertThat(StudentCheckProjection.read(noToolsSkillRow, NOW,
                id -> List.of(completion(id, detail(noToolsSkillRow, crossRefOnly)))))
                .containsExactly(new StudentCheck("cross-ref-follow", "ADDED", "第七条", "第四十一条"));

        for (String tampered : List.of(
                """
                [{"tool":"cross-ref-follow","status":"ADDED"}]""",
                """
                [{"tool":"cross-ref-follow","status":"ADDED","sourceClause":"第七条","targetClause":"第三章"}]""",
                """
                [{"tool":"cross-ref-follow","status":"ADDED","sourceClause":"第七条","targetClause":"第四十一条"},
                 {"tool":"cross-ref-follow","status":"ADDED","sourceClause":"第十二条","targetClause":"第十一条"}]""",
                """
                [{"tool":"cross-ref-follow","status":"ADDED","sourceClause":"第七条","targetClause":"第四十一条","raw":"secret"}]""")) {
            assertThat(StudentCheckProjection.read(noSkillRow, NOW, id -> List.of(completion(id, detail(noSkillRow, tampered)))))
                    .as(tampered).isEmpty();
        }
    }

    private RuleAgentTaskStore store(Instant now) {
        return new RuleAgentTaskStore(Runnable::run, (o, id) -> { throw new AssertionError(); },
                Clock.fixed(now, ZoneOffset.UTC), DEFAULT_LIMITS, repository, ReliabilityConfig.defaults());
    }

    private static Map<String, String> skill(String name) {
        return skill(name, "如何补考？");
    }

    private static Map<String, String> skill(String name, String question) {
        var stored = new HashMap<String, String>();
        new TaskOptions(null, null, name).freeze(question, stored);
        return stored;
    }

    private TaskRecord completed(Map<String, String> stored) {
        return completed(stored, false);
    }

    private TaskRecord completed(Map<String, String> stored, boolean waiting) {
        var row = repository.createTask(owner, "secret", UUID.randomUUID().toString(), "hash", stored,
                NOW.plusSeconds(60), 0, DEFAULT_LIMITS, "trace-id", NOW).createdTask();
        var claim = repository.claimForExecution(row.taskId(), row.runId(), row.dbVersion(),
                Duration.ofSeconds(30), NOW, "trace-id").orElseThrow();
        var item = new Subquestion("q1", Coverage.NONE, List.of(), waiting
                ? List.of(new Issue("missing", IssueKind.CLARIFICATION, ReasonCode.MISSING_CONDITION, "课程性质", "请选择"))
                : List.of(), waiting ? List.of(new Clarification("course", "课程性质？", List.of("必修", "选修"))) : List.of());
        var result = new ResultEnvelope(2, row.runId(), "catalogue", "revision",
                Coverage.NONE, List.of(item), List.of(), List.of());
        var snapshot = new TaskSnapshot(SCHEMA_VERSION, row.taskId(), row.turnId(), row.runId(), 2,
                waiting ? TaskStatus.WAITING_USER : TaskStatus.RESOLVED, AgentRunState.INCOMPLETE, true, result,
                waiting ? UUID.randomUUID() : null,
                new Execution(Mode.ONLINE, 2, 2, true, AnswerSource.NONE, ReplayCoverage.NOT_APPLICABLE));
        assertThat(repository.completeExecution(row.taskId(), row.runId(), claim.dbVersion(),
                DbTaskStatus.valueOf(snapshot.taskStatus().name()), snapshot, snapshot.continuationToken(),
                waiting ? NOW.plusSeconds(20) : null, waiting ? 1 : 0, 2, null, "trace-id", 5L, null,
                detail(row, CHECKS), NOW)).isTrue();
        return repository.findTask(owner, row.taskId(), NOW);
    }

    private static AuditEvent completion(UUID taskId, String detail) {
        return new AuditEvent(UUID.randomUUID(), taskId, "trace-id", "TASK_COMPLETED",
                "RUNNING", "RESOLVED", 5L, null, detail, NOW);
    }

    private static String detail(TaskRecord row, String checks) {
        return """
                {"runId":"%s","snapshotVersion":2,"model":"secret","query":"secret","skill_checks":%s}"""
                .formatted(row.runId(), checks);
    }
}
