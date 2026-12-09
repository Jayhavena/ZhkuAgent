package com.zhku.knowledge.ruleagent.web;

import com.zhku.knowledge.feedback.AnswerFeedbackRating;
import com.zhku.knowledge.feedback.AnswerFeedbackReason;
import com.zhku.knowledge.feedback.AnswerFeedbackService;
import com.zhku.knowledge.feedback.AnswerFeedbackSubmission;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStore;
import com.zhku.knowledge.security.PreviewIdentityRepository;
import com.zhku.knowledge.security.PreviewPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import static com.zhku.knowledge.ruleagent.web.RuleAgentWebSupport.owner;
import static com.zhku.knowledge.ruleagent.web.RuleAgentWebSupport.payload;
import static com.zhku.knowledge.ruleagent.web.RuleAgentWebSupport.string;
import static com.zhku.knowledge.ruleagent.web.RuleAgentWebSupport.traceId;
import static com.zhku.knowledge.ruleagent.web.RuleAgentWebSupport.uuid;

@RestController
@RequestMapping("/zhku/controlled-preview/v2/tasks")
public final class RuleAgentAnswerFeedbackController {
    private static final Set<String> REQUIRED = Set.of("runId", "rating");
    private static final Set<String> FIELDS = Set.of("runId", "rating", "reason");

    private final RuleAgentTaskStore tasks;
    private final AnswerFeedbackService feedback;
    private final RuleAgentWebSupport web;

    public RuleAgentAnswerFeedbackController(
            RuleAgentTaskStore tasks, PreviewIdentityRepository identities, AnswerFeedbackService feedback) {
        this.tasks = tasks;
        this.feedback = feedback;
        this.web = new RuleAgentWebSupport(identities);
    }

    @PostMapping("/{taskId}/feedback")
    public ResponseEntity<?> submit(
            @PathVariable UUID taskId,
            @RequestBody byte[] body,
            @AuthenticationPrincipal PreviewPrincipal principal,
            HttpServletRequest request) {
        return web.invoke(principal, request, () -> {
            var node = payload(body, REQUIRED, FIELDS);
            UUID runId = uuid(node, "runId");
            var rating = AnswerFeedbackRating.valueOf(string(node, "rating"));
            var reason = node.hasNonNull("reason") ? AnswerFeedbackReason.valueOf(string(node, "reason")) : null;
            // traceId 一律由服务端从归属且终止的对应 run 解析，防止 GET 轮询或客户端伪造 traceId 绕过单次评价幂等。
            var target = tasks.terminalAnswerTarget(owner(request), taskId, runId);
            String requestTrace = traceId(request);
            var receipt = feedback.submit(new AnswerFeedbackSubmission(
                    target.taskId(), target.runId(), target.traceId(), rating, reason, principal.actor().userId()));
            return RuleAgentWebSupport.reply(receipt.duplicate() ? 200 : 201, receipt, requestTrace);
        });
    }

    @ExceptionHandler({MethodArgumentTypeMismatchException.class, HttpMessageNotReadableException.class})
    public ResponseEntity<?> invalid(HttpServletRequest request) {
        return RuleAgentWebSupport.invalid(request);
    }
}
