package com.zhku.knowledge.feedback;

import com.zhku.knowledge.ruleagent.RuleAgentTaskStore;
import com.zhku.knowledge.ruleagent.web.RuleAgentAnswerFeedbackController;
import com.zhku.knowledge.ruleagent.web.RuleAgentTaskController;
import com.zhku.knowledge.security.PreviewIdentityRepository;
import com.zhku.knowledge.security.PreviewPrincipal;
import com.zhku.knowledge.security.TrustedActor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static com.zhku.knowledge.ruleagent.RuleAgentContract.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 回答反馈入口的独立 MockMvc 契约测试。
 *
 * <p>任务仓储以替身返回真实合同快照，反馈仓储使用线程安全内存实现，因此覆盖
 * 所有权、终态、运行匹配、字段白名单和首次写入幂等，而不依赖数据库或 HTTP 监听。</p>
 */
class AnswerFeedbackContractAndHttpTest {

    private static final String PATH = "/zhku/controlled-preview/v2/tasks";
    private static final TrustedActor OWNER = new TrustedActor(UUID.randomUUID(), TrustedActor.Role.USER, 0);
    private static final TrustedActor OTHER = new TrustedActor(UUID.randomUUID(), TrustedActor.Role.USER, 0);
    private static final TrustedActor MAINTAINER = new TrustedActor(
            UUID.randomUUID(), TrustedActor.Role.MAINTAINER, 0);
    private static final UUID TERMINAL_TASK = UUID.randomUUID();
    private static final UUID SECOND_TERMINAL_TASK = UUID.randomUUID();
    private static final UUID ACTIVE_TASK = UUID.randomUUID();
    private static final UUID TERMINAL_RUN = UUID.randomUUID();
    private static final UUID SECOND_TERMINAL_RUN = UUID.randomUUID();
    private static final UUID ACTIVE_RUN = UUID.randomUUID();
    private static final String TERMINAL_TRACE = "run-trace-authoritative-1";
    private static final String SECOND_TERMINAL_TRACE = "run-trace-authoritative-2";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-10-14T08:00:00Z"), ZoneOffset.UTC);
    private static final Owner OWNER_SCOPE = new Owner(OWNER.userId(), UUID.randomUUID());

    private RuleAgentTaskStore tasks;
    private MockMvc mvc;

    @BeforeEach
    void setUp() throws Exception {
        tasks = mock(RuleAgentTaskStore.class);
        var identities = mock(PreviewIdentityRepository.class);
        var feedback = new AnswerFeedbackService(new InMemoryAnswerFeedbackRepository(), CLOCK);
        when(tasks.terminalAnswerTarget(any(Owner.class), any(UUID.class), any(UUID.class)))
                .thenAnswer(invocation -> {
                    Owner owner = invocation.getArgument(0);
                    UUID taskId = invocation.getArgument(1);
                    UUID runId = invocation.getArgument(2);
                    if (!owner.actorId().equals(OWNER.userId())) {
                        throw new RuleAgentTaskStore.Failure(RuleAgentTaskStore.Code.NOT_AVAILABLE);
                    }
                    if (taskId.equals(TERMINAL_TASK)) {
                        if (!runId.equals(TERMINAL_RUN)) {
                            throw new RuleAgentTaskStore.Failure(RuleAgentTaskStore.Code.CONFLICT);
                        }
                        return new RuleAgentTaskStore.TerminalAnswerTarget(
                                TERMINAL_TASK, TERMINAL_RUN, TERMINAL_TRACE);
                    }
                    if (taskId.equals(SECOND_TERMINAL_TASK)) {
                        if (!runId.equals(SECOND_TERMINAL_RUN)) {
                            throw new RuleAgentTaskStore.Failure(RuleAgentTaskStore.Code.CONFLICT);
                        }
                        return new RuleAgentTaskStore.TerminalAnswerTarget(
                                SECOND_TERMINAL_TASK, SECOND_TERMINAL_RUN, SECOND_TERMINAL_TRACE);
                    }
                    if (taskId.equals(ACTIVE_TASK)) {
                        throw new RuleAgentTaskStore.Failure(RuleAgentTaskStore.Code.CONFLICT);
                    }
                    throw new RuleAgentTaskStore.Failure(RuleAgentTaskStore.Code.NOT_AVAILABLE);
                });
        mvc = MockMvcBuilders.standaloneSetup(
                        new RuleAgentAnswerFeedbackController(tasks, identities, feedback))
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .build();
    }

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void helpfulCreates201AndDuplicateReturnsStoredRatingEvenIfResubmittedDifferent() throws Exception {
        MockHttpSession session = session(OWNER, OWNER_SCOPE);
        String helpfulBody = "{\"runId\":\"" + TERMINAL_RUN + "\",\"rating\":\"HELPFUL\"}";

        submit(session, OWNER, TERMINAL_TASK, helpfulBody)
                .andExpect(status().isCreated())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().exists("X-Trace-Id"))
                .andExpect(jsonPath("$.traceId").value(TERMINAL_TRACE))
                .andExpect(jsonPath("$.rating").value("HELPFUL"))
                .andExpect(jsonPath("$.reason").isEmpty())
                .andExpect(jsonPath("$.duplicate").value(false));

        // 即使重复提交时携带不同评分和不同 HTTP X-Trace-Id，也必须按服务端 runId 保留并返回原已存评价。
        mvc.perform(post(PATH + "/" + TERMINAL_TASK + "/feedback")
                        .session(session)
                        .with(principal(OWNER))
                        .header("X-Trace-Id", "synthetic-reload-get-trace")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"runId\":\"" + TERMINAL_RUN + "\",\"rating\":\"INACCURATE\",\"reason\":\"OTHER\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate").value(true))
                .andExpect(jsonPath("$.traceId").value(TERMINAL_TRACE))
                .andExpect(jsonPath("$.rating").value("HELPFUL"))
                .andExpect(jsonPath("$.reason").isEmpty());
    }

    @Test
    void inaccurateRequiresMatchingReasonAndRejectsUnknownOrClientTraceFields() throws Exception {
        MockHttpSession session = session(OWNER, OWNER_SCOPE);

        submit(session, OWNER, SECOND_TERMINAL_TASK,
                "{\"runId\":\"" + SECOND_TERMINAL_RUN + "\",\"rating\":\"INACCURATE\","
                        + "\"reason\":\"CITATION_MISMATCH\"}")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.traceId").value(SECOND_TERMINAL_TRACE))
                .andExpect(jsonPath("$.rating").value("INACCURATE"))
                .andExpect(jsonPath("$.reason").value("CITATION_MISMATCH"));

        // 必须带 runId，禁止客户端上传 traceId 或任意未知字段；HELPFUL 不允许携带原因，INACCURATE 必须携带原因。
        submit(session, OWNER, TERMINAL_TASK, "{\"rating\":\"HELPFUL\"}")
                .andExpect(status().isBadRequest());
        submit(session, OWNER, TERMINAL_TASK,
                "{\"runId\":\"" + TERMINAL_RUN + "\",\"traceId\":\"client-spoofed\",\"rating\":\"HELPFUL\"}")
                .andExpect(status().isBadRequest());
        submit(session, OWNER, TERMINAL_TASK,
                "{\"runId\":\"" + TERMINAL_RUN + "\",\"rating\":\"HELPFUL\",\"reason\":\"OTHER\"}")
                .andExpect(status().isBadRequest());
        submit(session, OWNER, TERMINAL_TASK,
                "{\"runId\":\"" + TERMINAL_RUN + "\",\"rating\":\"INACCURATE\"}")
                .andExpect(status().isBadRequest());
        submit(session, OWNER, TERMINAL_TASK,
                "{\"runId\":\"" + TERMINAL_RUN + "\",\"rating\":\"HELPFUL\",\"comment\":\"自由文本\"}")
                .andExpect(status().isBadRequest());
        submit(session, OWNER, TERMINAL_TASK, "{\"runId\":\"" + TERMINAL_RUN + "\"}")
                .andExpect(status().isBadRequest());
    }

    @Test
    void activeTaskIsRejectedWithConflict() throws Exception {
        submit(session(OWNER, OWNER_SCOPE), OWNER, ACTIVE_TASK,
                "{\"runId\":\"" + ACTIVE_RUN + "\",\"rating\":\"HELPFUL\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("TASK_CONFLICT"));
    }

    @Test
    void wrongOwnerOrUnknownTaskIsNotFound() throws Exception {
        submit(session(OTHER, new Owner(OTHER.userId(), UUID.randomUUID())), OTHER, TERMINAL_TASK,
                "{\"runId\":\"" + TERMINAL_RUN + "\",\"rating\":\"HELPFUL\"}")
                .andExpect(status().isNotFound());
        submit(session(OWNER, OWNER_SCOPE), OWNER, UUID.randomUUID(),
                "{\"runId\":\"" + TERMINAL_RUN + "\",\"rating\":\"HELPFUL\"}")
                .andExpect(status().isNotFound());
    }

    @Test
    void serverResolvesAuthoritativeRunTraceIndependentOfRequestHeader() throws Exception {
        String httpTrace = "synthetic-http-header-trace";
        mvc.perform(post(PATH + "/" + TERMINAL_TASK + "/feedback")
                        .session(session(OWNER, OWNER_SCOPE))
                        .with(principal(OWNER))
                        .header("X-Trace-Id", httpTrace)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"runId\":\"" + TERMINAL_RUN + "\",\"rating\":\"HELPFUL\"}"))
                .andExpect(status().isCreated())
                .andExpect(header().string("X-Trace-Id", httpTrace))
                .andExpect(jsonPath("$.traceId").value(TERMINAL_TRACE));
    }

    @Test
    void mismatchedRunIdIsRejectedWithConflict() throws Exception {
        submit(session(OWNER, OWNER_SCOPE), OWNER, TERMINAL_TASK,
                "{\"runId\":\"" + UUID.randomUUID() + "\",\"rating\":\"HELPFUL\"}")
                .andExpect(status().isConflict());
    }

    @Test
    void maintainerCannotSubmitFeedback() throws Exception {
        submit(session(MAINTAINER, new Owner(MAINTAINER.userId(), UUID.randomUUID())),
                MAINTAINER, TERMINAL_TASK, "{\"runId\":\"" + TERMINAL_RUN + "\",\"rating\":\"HELPFUL\"}")
                .andExpect(status().isForbidden());
    }

    private ResultActions submit(
            MockHttpSession session, TrustedActor actor, UUID taskId, String body) throws Exception {
        return mvc.perform(post(PATH + "/" + taskId + "/feedback")
                .session(session)
                .with(principal(actor))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private static MockHttpSession session(TrustedActor actor, Owner owner) throws Exception {
        var session = new MockHttpSession();
        session.setAttribute(RuleAgentTaskController.OWNER_ATTRIBUTE, binding(actor, owner));
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(token(actor));
        session.setAttribute(
                HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, context);
        return session;
    }

    private static RequestPostProcessor principal(TrustedActor actor) {
        return request -> {
            var context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(token(actor));
            SecurityContextHolder.setContext(context);
            return request;
        };
    }

    private static UsernamePasswordAuthenticationToken token(TrustedActor actor) {
        return UsernamePasswordAuthenticationToken.authenticated(
                new PreviewPrincipal(actor), null,
                List.of(new SimpleGrantedAuthority("ROLE_" + actor.role().name())));
    }

    /** 复用生产控制器的会话绑定类型，避免测试复制一份可能漂移的私有协议。 */
    private static Object binding(TrustedActor actor, Owner owner) throws Exception {
        Class<?> type = Class.forName(
                "com.zhku.knowledge.ruleagent.web.RuleAgentWebSupport$Binding");
        var constructor = type.getDeclaredConstructor(TrustedActor.class, Owner.class);
        constructor.setAccessible(true);
        return constructor.newInstance(actor, owner);
    }
}
