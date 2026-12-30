package com.zhku.knowledge.ruleagent.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Owner;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskSnapshot;
import com.zhku.knowledge.ruleagent.RuleAgentSessionEvidenceValidator;
import com.zhku.knowledge.ruleagent.RuleAgentSessionEvidenceValidator.EvidenceCheck;
import com.zhku.knowledge.ruleagent.RuleAgentSessionEvidenceValidator.EvidenceState;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.DbTaskStatus;
import com.zhku.knowledge.ruleagent.StudentRuleSessionRepository;
import com.zhku.knowledge.ruleagent.StudentRuleSessionRepository.SessionDetail;
import com.zhku.knowledge.ruleagent.StudentRuleSessionRepository.SessionPage;
import com.zhku.knowledge.ruleagent.StudentRuleSessionRepository.SessionSummary;
import com.zhku.knowledge.ruleagent.StudentRuleSessionRepository.SessionTaskRow;
import com.zhku.knowledge.security.PreviewIdentityRepository;
import com.zhku.knowledge.security.PreviewPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import static com.zhku.knowledge.ruleagent.web.RuleAgentWebSupport.owner;
import static com.zhku.knowledge.ruleagent.web.RuleAgentWebSupport.payload;
import static com.zhku.knowledge.ruleagent.web.RuleAgentWebSupport.reply;
import static com.zhku.knowledge.ruleagent.web.RuleAgentWebSupport.string;
import static com.zhku.knowledge.ruleagent.web.RuleAgentWebSupport.traceId;

/**
 * 学生端持久化查证会话 HTTP 入口。
 *
 * <p>为什么独立于短期 {@code /tasks} 运行态接口：
 * <ul>
 *   <li>会话按已认证账号 {@code userId} 隔离，跨浏览器、退出重登与超过 15 分钟后仍可恢复列表与阅读；</li>
 *   <li>运行态任务仍由 {@code /tasks} 严格按 {@code sessionNonce} 与 15 分钟 TTL 控制取消、澄清与追问；</li>
 *   <li>历史阅读每次实时重验引用证据：撤回或版本变更的旧结论不返回正文结果，也不开放原文引用读取。</li>
 * </ul>
 */
@RestController
@RequestMapping("/zhku/controlled-preview/v2/sessions")
public final class StudentRuleSessionController {

    public record SessionItemView(
            UUID taskId,
            UUID turnId,
            UUID runId,
            long snapshotVersion,
            String question,
            String status,
            boolean liveResumable,
            String evidenceState,
            String evidenceReason,
            boolean clarificationExpired,
            String clarificationQuestion,
            TaskSnapshot snapshot,
            Instant createdAt,
            Instant updatedAt,
            Instant expiresAt) {
    }

    public record SessionDetailView(
            UUID sessionId,
            String title,
            boolean userRenamed,
            long version,
            long itemCount,
            Instant lastActivityAt,
            Instant createdAt,
            Instant updatedAt,
            List<SessionItemView> items) {
    }

    private final StudentRuleSessionRepository sessions;
    private final RuleAgentSessionEvidenceValidator evidenceValidator;
    private final RuleAgentWebSupport web;
    private final Clock clock;

    public StudentRuleSessionController(
            StudentRuleSessionRepository sessions,
            RuleAgentSessionEvidenceValidator evidenceValidator,
            PreviewIdentityRepository identities,
            Clock clock) {
        this.sessions = sessions;
        this.evidenceValidator = evidenceValidator;
        this.web = new RuleAgentWebSupport(identities);
        this.clock = clock;
    }

    @GetMapping
    public ResponseEntity<?> list(
            @RequestParam(defaultValue = "30") int limit,
            @RequestParam(required = false) String cursor,
            @AuthenticationPrincipal PreviewPrincipal principal,
            HttpServletRequest request) {
        return web.invoke(principal, request, () -> {
            String requestTrace = traceId(request);
            try {
                SessionPage page = sessions.listSessions(principal.actor().userId(), limit, cursor);
                return reply(200, page, requestTrace);
            } catch (StudentRuleSessionRepository.Failure failure) {
                return mapFailure(failure, requestTrace);
            }
        });
    }

    @PostMapping
    public ResponseEntity<?> create(
            @RequestBody(required = false) byte[] body,
            @AuthenticationPrincipal PreviewPrincipal principal,
            HttpServletRequest request) {
        return web.invoke(principal, request, () -> {
            String requestTrace = traceId(request);
            try {
                String title = null;
                if (body != null && body.length > 0) {
                    JsonNode node = payload(body, Set.of(), Set.of("title"));
                    if (node.hasNonNull("title")) {
                        title = string(node, "title");
                    }
                }
                SessionSummary created = sessions.createSession(principal.actor().userId(), title, clock.instant());
                return reply(201, created, requestTrace);
            } catch (StudentRuleSessionRepository.Failure failure) {
                return mapFailure(failure, requestTrace);
            }
        });
    }

    @GetMapping("/{sessionId}")
    public ResponseEntity<?> detail(
            @PathVariable UUID sessionId,
            @AuthenticationPrincipal PreviewPrincipal principal,
            HttpServletRequest request) {
        return web.invoke(principal, request, () -> {
            String requestTrace = traceId(request);
            Owner currentOwner = owner(request);
            Instant now = clock.instant();
            var detailOpt = sessions.findDetail(principal.actor().userId(), sessionId);
            if (detailOpt.isEmpty()) {
                return reply(404, new RuleAgentTaskController.ErrorReply(
                        "SESSION_NOT_AVAILABLE", "未找到该查证会话。"), requestTrace);
            }
            SessionDetail detail = detailOpt.get();
            List<SessionItemView> itemViews = detail.items().stream()
                    .map(row -> projectItem(row, currentOwner, now))
                    .toList();
            SessionSummary s = detail.summary();
            return reply(200, new SessionDetailView(
                    s.sessionId(), s.title(), s.userRenamed(), s.version(), s.itemCount(),
                    s.lastActivityAt(), s.createdAt(), s.updatedAt(), itemViews), requestTrace);
        });
    }

    @PatchMapping("/{sessionId}")
    public ResponseEntity<?> rename(
            @PathVariable UUID sessionId,
            @RequestBody byte[] body,
            @AuthenticationPrincipal PreviewPrincipal principal,
            HttpServletRequest request) {
        return web.invoke(principal, request, () -> {
            String requestTrace = traceId(request);
            try {
                JsonNode node = payload(body, Set.of("title"), Set.of("title", "expectedVersion"));
                String title = string(node, "title");
                Long expectedVersion = null;
                if (node.hasNonNull("expectedVersion")) {
                    var v = node.path("expectedVersion");
                    if (!v.isIntegralNumber() || !v.canConvertToLong()) {
                        throw new IllegalArgumentException();
                    }
                    expectedVersion = v.longValue();
                }
                SessionSummary updated = sessions.renameSession(
                        principal.actor().userId(), sessionId, title, expectedVersion, clock.instant());
                return reply(200, updated, requestTrace);
            } catch (StudentRuleSessionRepository.Failure failure) {
                return mapFailure(failure, requestTrace);
            }
        });
    }

    @DeleteMapping("/{sessionId}")
    public ResponseEntity<?> delete(
            @PathVariable UUID sessionId,
            @AuthenticationPrincipal PreviewPrincipal principal,
            HttpServletRequest request) {
        return web.invoke(principal, request, () -> {
            String requestTrace = traceId(request);
            boolean deleted = sessions.deleteSession(principal.actor().userId(), sessionId);
            if (!deleted) {
                return reply(404, new RuleAgentTaskController.ErrorReply(
                        "SESSION_NOT_AVAILABLE", "未找到该查证会话。"), requestTrace);
            }
            return ResponseEntity.noContent()
                    .header("Cache-Control", "no-store")
                    .header(com.zhku.knowledge.ruleagent.RuleAgentTraceContext.TRACE_HEADER, requestTrace)
                    .build();
        });
    }

    @GetMapping("/{sessionId}/items/{taskId}/originals/{token}")
    public ResponseEntity<?> original(
            @PathVariable UUID sessionId,
            @PathVariable UUID taskId,
            @PathVariable UUID token,
            @AuthenticationPrincipal PreviewPrincipal principal,
            HttpServletRequest request) {
        return web.invoke(principal, request, 200, () -> {
            SessionTaskRow row = sessions.findOwnedItem(principal.actor().userId(), sessionId, taskId)
                    .orElseThrow(() -> new com.zhku.knowledge.ruleagent.RuleAgentTaskStore.Failure(
                            com.zhku.knowledge.ruleagent.RuleAgentTaskStore.Code.NOT_AVAILABLE));
            return evidenceValidator.locateIfValid(row.owner(), row.taskId(), row.snapshot(), token).original();
        });
    }

    private SessionItemView projectItem(SessionTaskRow row, Owner currentOwner, Instant now) {
        boolean liveResumable = row.owner().equals(currentOwner) && now.isBefore(row.expiresAt());
        String displayStatus = switch (row.status()) {
            case QUEUED, RUNNING -> "ACTIVE";
            default -> row.status().name();
        };

        // 对非当前会话或已过期的待澄清任务，绝不外泄 continuationToken，也不伪造非法 TaskSnapshot。
        if (row.status() == DbTaskStatus.WAITING_USER && !liveResumable) {
            String clarificationQuestion = row.snapshot() == null || row.snapshot().result() == null
                    ? null
                    : row.snapshot().result().items().stream()
                            .flatMap(q -> q.clarification().stream())
                            .map(c -> c.question())
                            .findFirst()
                            .orElse(null);
            EvidenceCheck check = evidenceValidator.check(row);
            return new SessionItemView(
                    row.taskId(), row.turnId(), row.runId(), row.snapshotVersion(),
                    row.question(), displayStatus, false,
                    check.state().name(), check.reasonCode(),
                    true, clarificationQuestion,
                    null,
                    row.createdAt(), row.updatedAt(), row.expiresAt());
        }

        // 未完成且不再可实时恢复的运行任务（如跨浏览器/已超期）：诚实标注未完成，不假装仍在运行。
        if ((row.status() == DbTaskStatus.QUEUED || row.status() == DbTaskStatus.RUNNING) && !liveResumable) {
            return new SessionItemView(
                    row.taskId(), row.turnId(), row.runId(), row.snapshotVersion(),
                    row.question(), "FAILED", false,
                    EvidenceState.NOT_APPLICABLE.name(), null,
                    false, null,
                    null,
                    row.createdAt(), row.updatedAt(), row.expiresAt());
        }

        EvidenceCheck check = evidenceValidator.check(row);
        // 证据撤回、变化、版本升级或暂不可核验时，绝不继续下发旧结论与旧证据。
        TaskSnapshot exposedSnapshot = (check.state() == EvidenceState.VALID
                || check.state() == EvidenceState.NOT_APPLICABLE)
                ? row.snapshot()
                : null;
        return new SessionItemView(
                row.taskId(), row.turnId(), row.runId(), row.snapshotVersion(),
                row.question(), displayStatus, liveResumable,
                check.state().name(), check.reasonCode(),
                false, null,
                exposedSnapshot,
                row.createdAt(), row.updatedAt(), row.expiresAt());
    }

    private static ResponseEntity<?> mapFailure(StudentRuleSessionRepository.Failure failure, String requestTrace) {
        return switch (failure.code) {
            case NOT_AVAILABLE -> reply(404, new RuleAgentTaskController.ErrorReply(
                    "SESSION_NOT_AVAILABLE", "未找到该查证会话。"), requestTrace);
            case CONFLICT -> reply(409, new RuleAgentTaskController.ErrorReply(
                    "SESSION_CONFLICT", "会话版本已更新，请刷新后重试。"), requestTrace);
            case INVALID_INPUT -> reply(400, new RuleAgentTaskController.ErrorReply(
                    "INVALID_SESSION_REQUEST", "会话请求参数无效。"), requestTrace);
        };
    }

    @ExceptionHandler({MethodArgumentTypeMismatchException.class, HttpMessageNotReadableException.class})
    public ResponseEntity<?> invalid(HttpServletRequest request) {
        return RuleAgentWebSupport.invalid(request);
    }
}
