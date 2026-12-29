package com.zhku.knowledge.ruleagent.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStore;
import com.zhku.knowledge.ruleagent.StudentSkills;
import com.zhku.knowledge.security.PreviewIdentityRepository;
import com.zhku.knowledge.security.PreviewPrincipal;
import com.zhku.knowledge.security.RuleCheckPreviewSecurityConfiguration;
import com.zhku.knowledge.security.StudentMemory;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@ConditionalOnProperty(name = RuleAgentOnlineHttpConfiguration.PIPELINE_MODE_PROPERTY, havingValue = "hybrid", matchIfMissing = true)
@RequestMapping(RuleCheckPreviewSecurityConfiguration.PREFIX)
public final class StudentContextController {
    private final PreviewIdentityRepository identities;
    private final RuleAgentWebSupport web;
    private final RuleAgentTaskStore tasks;
    private final java.util.List<StudentSkills.Info> skills;

    public StudentContextController(PreviewIdentityRepository identities, RuleAgentTaskStore tasks) {
        this.tasks = tasks;
        this.identities = identities;
        this.web = new RuleAgentWebSupport(identities);
        this.skills = StudentSkills.catalogue();
    }

    @GetMapping("/tasks/{taskId}/context")
    public ResponseEntity<?> context(@PathVariable UUID taskId, @AuthenticationPrincipal PreviewPrincipal p,
                                     HttpServletRequest request) {
        return web.invoke(p, request, 200, () -> tasks.studentContext(RuleAgentWebSupport.owner(request), taskId,
                "true".equals(request.getParameter("includeChecks"))));
    }

    @GetMapping("/memory")
    public ResponseEntity<?> read(@AuthenticationPrincipal PreviewPrincipal p, HttpServletRequest request) {
        return web.invoke(p, request, 200, () -> identities.memory(p.actor()));
    }

    @PutMapping("/memory")
    public ResponseEntity<?> save(@AuthenticationPrincipal PreviewPrincipal p, HttpServletRequest request) throws IOException {
        var bytes = request.getInputStream().readNBytes(2049);
        if (bytes.length > 2048) return RuleAgentWebSupport.reply(413, Map.of("code", "REQUEST_TOO_LARGE"),
                RuleAgentWebSupport.traceId(request));
        return web.invoke(p, request, () -> {
            var n = RuleAgentWebSupport.payload(bytes, Set.of("detail"),
                    Set.of("cohort", "educationLevel", "detail", "expected"));
            var memory = parseMemory(n);
            var trace = RuleAgentWebSupport.traceId(request);
            if (n.has("expected")) {
                var expected = n.get("expected");
                if (!expected.isObject() || expected.size() != 3 || !expected.has("cohort")
                        || !expected.has("educationLevel") || !expected.has("detail")) {
                    throw new IllegalArgumentException();
                }
                if (!identities.updateMemory(p.actor(), Optional.of(memory), Optional.of(parseMemory(expected)))) {
                    return RuleAgentWebSupport.reply(409, new RuleAgentTaskController.ErrorReply(
                            "MEMORY_CONFLICT", "账户资料已变化，请重新确认。"), trace);
                }
            } else {
                identities.updateMemory(p.actor(), Optional.of(memory));
            }
            return RuleAgentWebSupport.reply(200, memory, trace);
        });
    }

    private static StudentMemory parseMemory(JsonNode n) {
        return new StudentMemory(n.hasNonNull("cohort") ? RuleAgentWebSupport.string(n, "cohort") : null,
                n.hasNonNull("educationLevel") ? RuleAgentWebSupport.string(n, "educationLevel") : null,
                RuleAgentWebSupport.string(n, "detail"));
    }

    @DeleteMapping("/memory")
    public ResponseEntity<?> clear(@AuthenticationPrincipal PreviewPrincipal p, HttpServletRequest request) {
        return web.invoke(p, request, 200, () -> {
            identities.updateMemory(p.actor(), Optional.empty());
            return StudentMemory.EMPTY;
        });
    }

    @GetMapping("/skills")
    public ResponseEntity<?> skills(@AuthenticationPrincipal PreviewPrincipal p, HttpServletRequest request) {
        return web.invoke(p, request, 200, () -> Map.of("skills", skills));
    }
}
