package com.zhku.knowledge.ruleagent.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.zhku.knowledge.ruleagent.RuleAgentContract;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStore;
import com.zhku.knowledge.ruleagent.StudentRuleSessionRepository;
import com.zhku.knowledge.ruleagent.TaskOptions;
import com.zhku.knowledge.rulecheck.RuleCheckOriginalEvidenceService;
import com.zhku.knowledge.rulecheck.RuleCheckVerifiedExcerpt;
import com.zhku.knowledge.security.PreviewIdentityRepository;
import com.zhku.knowledge.security.PreviewPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import static com.zhku.knowledge.ruleagent.RuleAgentContract.*;
import static com.zhku.knowledge.ruleagent.web.RuleAgentWebSupport.owner;
import static com.zhku.knowledge.ruleagent.web.RuleAgentWebSupport.payload;
import static com.zhku.knowledge.ruleagent.web.RuleAgentWebSupport.string;
import static com.zhku.knowledge.ruleagent.web.RuleAgentWebSupport.traceId;
import static com.zhku.knowledge.ruleagent.web.RuleAgentWebSupport.uuid;

/**
 * HTTP 仅映射任务合同、幂等键与链路追踪头；任务状态、CAS 并发续答与租约回收由 {@link RuleAgentTaskStore} 负责。
 */
@RestController
@RequestMapping("/zhku/controlled-preview/v2/tasks")
public final class RuleAgentTaskController {
    public static final String OWNER_ATTRIBUTE = "ZHKU_RULE_AGENT_OWNER";
    public static final String IDEMPOTENCY_HEADER = "Idempotency-Key";
    public static final String SESSION_ID_HEADER = "X-Zhku-Session-Id";
    private static final Pattern IDEMPOTENCY_PATTERN = Pattern.compile("^[A-Za-z0-9._:-]{1,128}$");

    @FunctionalInterface
    public interface OriginalReader {
        Optional<RuleCheckVerifiedExcerpt> read(Owner owner, UUID taskId, UUID token);
    }

    public record ErrorReply(String code, String message) { }

    public record Capabilities(int schemaVersion, boolean asynchronous) { }

    private final RuleAgentTaskStore tasks;
    private final RuleAgentWebSupport web;
    private final OriginalReader originals;
    private final RuleCheckOriginalEvidenceService locator;
    private final StudentRuleSessionRepository sessions;
    private final Clock clock;

    public RuleAgentTaskController(
            RuleAgentTaskStore tasks,
            PreviewIdentityRepository identities,
            OriginalReader originals,
            RuleCheckOriginalEvidenceService locator) {
        this(tasks, identities, originals, locator, null, Clock.systemUTC());
    }

    @Autowired
    public RuleAgentTaskController(
            RuleAgentTaskStore tasks,
            PreviewIdentityRepository identities,
            OriginalReader originals,
            RuleCheckOriginalEvidenceService locator,
            ObjectProvider<StudentRuleSessionRepository> sessionsProvider,
            ObjectProvider<Clock> clockProvider) {
        this(tasks, identities, originals, locator,
                sessionsProvider.getIfAvailable(),
                clockProvider.getIfAvailable(Clock::systemUTC));
    }

    public RuleAgentTaskController(
            RuleAgentTaskStore tasks,
            PreviewIdentityRepository identities,
            OriginalReader originals,
            RuleCheckOriginalEvidenceService locator,
            StudentRuleSessionRepository sessions,
            Clock clock) {
        this.tasks = tasks;
        this.web = new RuleAgentWebSupport(identities);
        this.originals = originals;
        this.locator = locator;
        this.sessions = sessions;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    @GetMapping("/capabilities")
    public ResponseEntity<?> capabilities(@AuthenticationPrincipal PreviewPrincipal p, HttpServletRequest r) {
        return web.invoke(p, r, 200, () -> new Capabilities(SCHEMA_VERSION, true));
    }

    @PostMapping
    public ResponseEntity<?> create(
            @RequestBody byte[] body,
            @RequestHeader(value = IDEMPOTENCY_HEADER, required = false) String idempotencyHeader,
            @AuthenticationPrincipal PreviewPrincipal p,
            HttpServletRequest r) {
        return web.invoke(p, r, () -> {
            String headerKey = optionalIdempotencyKey(idempotencyHeader);
            var required = headerKey == null ? Set.of("question", "clientRequestId") : Set.of("question");
            JsonNode n = payload(body, required,
                    Set.of("question", "clientRequestId", "cohort", "educationLevel", "skill", "parentTaskId", "sessionId"));
            var options = new TaskOptions(n.has("cohort") ? string(n, "cohort") : null,
                    n.has("educationLevel") ? string(n, "educationLevel") : null,
                    n.has("skill") ? string(n, "skill") : "off",
                    n.has("parentTaskId") ? uuid(n, "parentTaskId") : null);
            UUID sessionId = n.hasNonNull("sessionId") ? uuid(n, "sessionId") : null;
            var taskOwner = owner(r);
            UUID clientRequestId = resolveClientRequestId(n, RequestAction.CREATE, headerKey);
            String idempotencyKey = headerKey != null ? headerKey : clientRequestId.toString();
            String traceId = traceId(r);
            String question = string(n, "question");
            var binding = sessions == null
                    ? com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.SessionBinding.NONE
                    : (sessionId != null
                            ? com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.SessionBinding.attachExisting(sessionId)
                            : com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.SessionBinding.autoCreate());
            var accepted = tasks.create(taskOwner, new CreateTask(question, clientRequestId), idempotencyKey, traceId, options, binding);
            UUID boundSessionId = sessions == null ? null
                    : sessions.findSessionIdByTaskId(taskOwner.actorId(), accepted.taskId()).orElse(null);
            return acceptedReply(202, accepted, traceId, boundSessionId);
        });
    }

    @GetMapping("/{taskId}")
    public ResponseEntity<?> snapshot(
            @PathVariable UUID taskId,
            @AuthenticationPrincipal PreviewPrincipal p,
            HttpServletRequest r) {
        return web.invoke(p, r, () -> {
            var taskOwner = owner(r);
            var snapshot = tasks.snapshot(taskOwner, taskId);
            // 发布时有效不代表现在仍可展示；刷新/恢复不能绕过原文入口重放已撤销的证据和结论。
            // 读取在TaskStore锁外，复用现有有界句柄校验，不重新执行Agent或消耗模型预算。
            if (snapshot.result() != null) {
                for (var proof : snapshot.result().evidence()) {
                    currentEvidence(taskOwner, taskId, proof);
                }
            }
            UUID boundSessionId = sessions == null ? null
                    : sessions.findSessionIdByTaskId(taskOwner.actorId(), taskId).orElse(null);
            var builder = ResponseEntity.ok()
                    .header("Cache-Control", "no-store")
                    .header(com.zhku.knowledge.ruleagent.RuleAgentTraceContext.TRACE_HEADER, traceId(r));
            // 仅在严格校验 owner/nonce/TTL 与现行证据通过后以可选响应头回传真实会话 ID，不改动快照 JSON 契约。
            if (boundSessionId != null) {
                builder.header(SESSION_ID_HEADER, boundSessionId.toString());
            }
            return builder.body(snapshot);
        });
    }

    @GetMapping("/requests/{action}/{requestId}")
    public ResponseEntity<?> lookup(
            @PathVariable RequestAction action,
            @PathVariable String requestId,
            @AuthenticationPrincipal PreviewPrincipal p,
            HttpServletRequest r) {
        return web.invoke(p, r, () -> {
            if (requestId == null || !IDEMPOTENCY_PATTERN.matcher(requestId).matches()) {
                throw new IllegalArgumentException();
            }
            var taskOwner = owner(r);
            var accepted = tasks.lookup(taskOwner, action, requestId);
            UUID boundSessionId = (action == RequestAction.CREATE && sessions != null)
                    ? sessions.findSessionIdByTaskId(taskOwner.actorId(), accepted.taskId()).orElse(null)
                    : null;
            return acceptedReply(200, accepted, traceId(r), boundSessionId);
        });
    }

    private static ResponseEntity<?> acceptedReply(int status, RuleAgentTaskStore.Accepted accepted,
                                                   String traceId, UUID sessionId) {
        var builder = ResponseEntity.status(status)
                .header("Cache-Control", "no-store")
                .header(com.zhku.knowledge.ruleagent.RuleAgentTraceContext.TRACE_HEADER, traceId);
        // 通过兼容响应头回传会话 ID，保持 Accepted 严格五字段 JSON 契约对旧客户端 100% 兼容。
        if (sessionId != null) {
            builder.header(SESSION_ID_HEADER, sessionId.toString());
        }
        return builder.body(accepted);
    }

    @PostMapping("/{taskId}/messages")
    public ResponseEntity<?> message(
            @PathVariable UUID taskId,
            @RequestBody byte[] body,
            @RequestHeader(value = IDEMPOTENCY_HEADER, required = false) String idempotencyHeader,
            @AuthenticationPrincipal PreviewPrincipal p,
            HttpServletRequest r) {
        return web.invoke(p, r, 202, () -> {
            String headerKey = optionalIdempotencyKey(idempotencyHeader);
            JsonNode n = headerKey == null
                    ? payload(body,
                            Set.of("message", "continuationToken", "expectedVersion", "clientRequestId"),
                            Set.of("message", "continuationToken", "expectedVersion", "clientRequestId"))
                    : payload(body,
                            Set.of("message", "continuationToken", "expectedVersion"),
                            Set.of("message", "continuationToken", "expectedVersion", "clientRequestId"));
            UUID clientRequestId = resolveClientRequestId(n, RequestAction.MESSAGE, headerKey);
            String idempotencyKey = headerKey != null ? headerKey : clientRequestId.toString();
            String traceId = traceId(r);
            return tasks.message(
                    owner(r),
                    taskId,
                    new Message(string(n, "message"), uuid(n, "continuationToken"), version(n), clientRequestId),
                    idempotencyKey,
                    traceId);
        });
    }

    @PostMapping("/{taskId}/cancel")
    public ResponseEntity<?> cancel(
            @PathVariable UUID taskId,
            @RequestBody byte[] body,
            @RequestHeader(value = IDEMPOTENCY_HEADER, required = false) String idempotencyHeader,
            @AuthenticationPrincipal PreviewPrincipal p,
            HttpServletRequest r) {
        return web.invoke(p, r, 202, () -> {
            String headerKey = optionalIdempotencyKey(idempotencyHeader);
            JsonNode n = headerKey == null
                    ? payload(body,
                            Set.of("runId", "expectedVersion", "clientRequestId"),
                            Set.of("runId", "expectedVersion", "clientRequestId"))
                    : payload(body,
                            Set.of("runId", "expectedVersion"),
                            Set.of("runId", "expectedVersion", "clientRequestId"));
            UUID clientRequestId = resolveClientRequestId(n, RequestAction.CANCEL, headerKey);
            String idempotencyKey = headerKey != null ? headerKey : clientRequestId.toString();
            String traceId = traceId(r);
            return tasks.cancel(
                    owner(r),
                    taskId,
                    new Cancel(uuid(n, "runId"), version(n), clientRequestId),
                    idempotencyKey,
                    traceId);
        });
    }

    @GetMapping("/{taskId}/originals/{token}")
    public ResponseEntity<?> original(
            @PathVariable UUID taskId,
            @PathVariable UUID token,
            @AuthenticationPrincipal PreviewPrincipal p,
            HttpServletRequest r) {
        return web.invoke(p, r, 200, () -> {
            var owner = owner(r);
            var snapshot = tasks.snapshot(owner, taskId);
            var proof = snapshot.result() == null ? null : snapshot.result().evidence().stream()
                    .filter(e -> e.originalToken().equals(token)).findFirst().orElse(null);
            // 只授权已发布且有用途关系的证据；猜到内部读取句柄不能访问候选或别的任务原文。
            if (proof == null) {
                throw new RuleAgentTaskStore.Failure(RuleAgentTaskStore.Code.NOT_AVAILABLE);
            }
            var quote = currentEvidence(owner, taskId, proof);
            var located = locator.locate(quote);
            if (located.code() == RuleCheckOriginalEvidenceService.Code.UNAVAILABLE) {
                throw new IllegalStateException();
            }
            if (located.code() != RuleCheckOriginalEvidenceService.Code.FOUND) {
                throw new RuleAgentTaskStore.Failure(RuleAgentTaskStore.Code.EXPIRED);
            }
            return located.original();
        });
    }

    private RuleCheckVerifiedExcerpt currentEvidence(Owner owner, UUID taskId, Evidence proof) {
        var quote = originals.read(owner, taskId, proof.originalToken())
                .orElseThrow(() -> new RuleAgentTaskStore.Failure(RuleAgentTaskStore.Code.EXPIRED));
        if (!proof.sourceId().equals(quote.sourceId())
                || !proof.chunkId().equals(quote.chunkId())
                || !proof.revision().equals(quote.revision())
                || !proof.checksum().equalsIgnoreCase(quote.checksum())
                || proof.startInclusive() != quote.startInclusive()
                || proof.endExclusive() != quote.endExclusive()
                || !proof.quote().equals(quote.text())) {
            throw new RuleAgentTaskStore.Failure(RuleAgentTaskStore.Code.EXPIRED);
        }
        return quote;
    }

    private static String optionalIdempotencyKey(String headerValue) {
        if (headerValue == null) {
            return null;
        }
        String trimmed = headerValue.trim();
        if (!IDEMPOTENCY_PATTERN.matcher(trimmed).matches()) {
            throw new IllegalArgumentException();
        }
        return trimmed;
    }

    private static UUID resolveClientRequestId(JsonNode node, RequestAction action, String headerKey) {
        if (node.has("clientRequestId")) {
            return uuid(node, "clientRequestId");
        }
        return UUID.nameUUIDFromBytes(
                ("idempotency:" + action.name() + ":" + headerKey).getBytes(StandardCharsets.UTF_8));
    }

    private static long version(JsonNode n) {
        var v = n.path("expectedVersion");
        if (!v.isIntegralNumber() || !v.canConvertToLong()) {
            throw new IllegalArgumentException();
        }
        return v.longValue();
    }

    @ExceptionHandler({
            org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class,
            org.springframework.http.converter.HttpMessageNotReadableException.class
    })
    public ResponseEntity<?> invalid(HttpServletRequest r) {
        return RuleAgentWebSupport.invalid(r);
    }

}
