package com.zhku.knowledge.ruleagent.web;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Owner;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStore;
import com.zhku.knowledge.ruleagent.RuleAgentTraceContext;
import com.zhku.knowledge.security.PreviewIdentityRepository;
import com.zhku.knowledge.security.PreviewPrincipal;
import com.zhku.knowledge.security.TrustedActor;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;

import static com.zhku.knowledge.ruleagent.web.RuleAgentTaskController.OWNER_ATTRIBUTE;

// 两个入口共用同一会话绑定，避免同一用户在同一会话中得到不同的任务所有权。
final class RuleAgentWebSupport {
    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private record Binding(TrustedActor actor, Owner owner) { }

    private final PreviewIdentityRepository identities;

    RuleAgentWebSupport(PreviewIdentityRepository identities) {
        this.identities = identities;
    }

    ResponseEntity<?> invoke(
            PreviewPrincipal principal,
            HttpServletRequest request,
            int status,
            Supplier<?> operation) {
        return invoke(principal, request, () -> reply(status, operation.get(), traceId(request)));
    }

    ResponseEntity<?> invoke(
            PreviewPrincipal principal, HttpServletRequest request, Supplier<ResponseEntity<?>> operation) {
        String traceId = traceId(request);
        try (var ignored = RuleAgentTraceContext.bind(traceId)) {
            if (principal == null) {
                return error(401, "AUTHENTICATION_REQUIRED", traceId);
            }
            if (principal.actor().role() != TrustedActor.Role.USER) {
                return error(403, "ROLE_DENIED", traceId);
            }
            var session = request.getSession(false);
            Binding binding;
            try {
                identities.requireCurrent(principal.actor());
                if (session == null) {
                    return error(401, "AUTH_REVOKED", traceId);
                }
                synchronized (session) {
                    requireActor(session, principal.actor());
                    var old = session.getAttribute(OWNER_ATTRIBUTE);
                    if (old instanceof Binding b && b.actor().equals(principal.actor())) {
                        binding = b;
                    } else {
                        binding = new Binding(principal.actor(), new Owner(principal.actor().userId(), UUID.randomUUID()));
                        session.setAttribute(OWNER_ATTRIBUTE, binding);
                    }
                }
                request.setAttribute(OWNER_ATTRIBUTE, binding);
                ResponseEntity<?> response = operation.get();
                identities.requireCurrent(principal.actor());
                synchronized (session) {
                    requireActor(session, principal.actor());
                    if (session.getAttribute(OWNER_ATTRIBUTE) != binding) {
                        return error(401, "AUTH_REVOKED", traceId);
                    }
                }
                return response;
            } catch (PreviewIdentityRepository.Failure failure) {
                return error(failure.code() == PreviewIdentityRepository.Code.IDENTITY_UNAVAILABLE ? 503 : 401,
                        failure.code().name(), traceId);
            } catch (RuleAgentTaskStore.Failure failure) {
                return switch (failure.code) {
                    case NOT_AVAILABLE -> error(404, "TASK_NOT_AVAILABLE", traceId);
                    case CONFLICT -> error(409, "TASK_CONFLICT", traceId);
                    case EXPIRED -> error(409, "TASK_EXPIRED", traceId);
                    case CAPACITY -> error(429, "TASK_CAPACITY", traceId);
                    case DAILY_QUOTA_EXCEEDED -> error(429, "ACTOR_DAILY_QUOTA_EXCEEDED",
                            "今日查证任务配额已达上限，请明日再试。", traceId);
                    case RATE_LIMITED -> error(429, "TASK_RATE_LIMITED",
                            "提交查证任务过于频繁，请稍后再试。", traceId);
                    case NEEDS_CONFIRMATION -> error(422, "NEEDS_CONFIRMATION", traceId);
                    case NEW_TASK_REQUIRED -> error(422, "NEW_TASK_REQUIRED", traceId);
                    case CLOSED -> error(503, "TASK_SERVICE_UNAVAILABLE", traceId);
                };
            } catch (IllegalArgumentException invalid) {
                return error(400, "INVALID_TASK_REQUEST", traceId);
            } catch (IllegalStateException invalidSession) {
                return error(503, "TASK_SERVICE_UNAVAILABLE", traceId);
            } catch (RuntimeException unavailable) {
                return error(503, "TASK_SERVICE_UNAVAILABLE", traceId);
            }
        }
    }

    static String traceId(HttpServletRequest request) {
        Object existing = request.getAttribute(RuleAgentTraceContext.REQUEST_ATTRIBUTE);
        if (existing instanceof String value && !value.isBlank()) {
            return value;
        }
        String resolved = RuleAgentTraceContext.resolveOrGenerate(request.getHeader(RuleAgentTraceContext.TRACE_HEADER));
        request.setAttribute(RuleAgentTraceContext.REQUEST_ATTRIBUTE, resolved);
        return resolved;
    }

    static Owner owner(HttpServletRequest r) {
        return ((Binding) r.getAttribute(OWNER_ATTRIBUTE)).owner();
    }

    private static void requireActor(HttpSession session, TrustedActor actor) {
        var stored = session.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
        if (!(stored instanceof SecurityContext context)
                || context.getAuthentication() == null
                || !(context.getAuthentication().getPrincipal() instanceof PreviewPrincipal p)
                || !p.actor().equals(actor)) {
            throw new PreviewIdentityRepository.Failure(PreviewIdentityRepository.Code.AUTH_REVOKED);
        }
    }

    static JsonNode payload(byte[] body, Set<String> required, Set<String> allowed) {
        try {
            var n = JSON.readTree(body);
            if (n == null || !n.isObject()) {
                throw new IllegalArgumentException();
            }
            for (String req : required) {
                if (!n.has(req)) {
                    throw new IllegalArgumentException();
                }
            }
            n.fieldNames().forEachRemaining(k -> {
                if (!allowed.contains(k)) {
                    throw new IllegalArgumentException();
                }
            });
            return n;
        } catch (Exception invalid) {
            throw new IllegalArgumentException();
        }
    }

    static String string(JsonNode n, String key) {
        if (!n.path(key).isTextual()) {
            throw new IllegalArgumentException();
        }
        return n.path(key).textValue();
    }

    static UUID uuid(JsonNode n, String key) {
        String value = string(n, key);
        if (!value.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")) {
            throw new IllegalArgumentException();
        }
        return UUID.fromString(value);
    }

    static ResponseEntity<?> invalid(HttpServletRequest request) {
        return error(400, "INVALID_TASK_REQUEST", traceId(request));
    }

    private static ResponseEntity<?> error(int status, String code, String traceId) {
        return error(status, code, "请求未获确认，请根据任务状态继续操作。", traceId);
    }

    private static ResponseEntity<?> error(int status, String code, String message, String traceId) {
        return reply(status, new RuleAgentTaskController.ErrorReply(code, message), traceId);
    }

    static ResponseEntity<?> reply(int status, Object value, String traceId) {
        return ResponseEntity.status(status)
                .header("Cache-Control", "no-store")
                .header(RuleAgentTraceContext.TRACE_HEADER, traceId)
                .body(value);
    }
}
