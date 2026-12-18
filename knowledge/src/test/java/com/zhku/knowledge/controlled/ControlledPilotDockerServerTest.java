package com.zhku.knowledge.controlled;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalPort;
import com.zhku.knowledge.ruleagent.DashScopeChatConfig;
import com.zhku.knowledge.ruleagent.HybridOnlinePipelineConfig;
import com.zhku.knowledge.ruleagent.HybridOnlineRuleAgentFactory;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStore;
import com.zhku.knowledge.ruleagent.RuleChatClient;
import com.zhku.knowledge.ruleagent.web.RuleAgentHttpConfiguration;
import com.zhku.knowledge.ruleagent.web.RuleAgentOnlineHttpConfiguration;
import com.zhku.knowledge.ruleagent.web.RuleAgentReviewedToolsConfiguration;
import com.zhku.knowledge.rulecheck.RuleCheckOriginalEvidenceService;
import com.zhku.knowledge.rulecheck.web.RuleCheckAuthController;
import com.zhku.knowledge.rulecheck.web.RuleCheckPreviewConfiguration;
import com.zhku.knowledge.security.PreviewIdentityRepository;
import com.zhku.knowledge.security.PreviewPrincipal;
import com.zhku.knowledge.security.RuleCheckPreviewSecurityConfiguration;
import com.zhku.knowledge.security.TrustedActor;
import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ControlledPilotDockerServerTest {

    private static final Map<String, String> BASE_DOCKER_ENV = Map.ofEntries(
            Map.entry("ZHKU_DB_URL", "jdbc:postgresql://postgres:5432/zhkuagent_rulecheck_e2e"),
            Map.entry("ZHKU_DB_USERNAME", "zhkuagent"),
            Map.entry("ZHKU_DB_PASSWORD", "synthetic-rule-pass"),
            Map.entry("ZHKU_RULECHECK_IDENTITY_DB_URL", "jdbc:postgresql://postgres:5432/zhkuagent_rulecheck_identity"),
            Map.entry("ZHKU_RULECHECK_IDENTITY_DB_USER", "zhkuagent"),
            Map.entry("ZHKU_RULECHECK_IDENTITY_DB_PASSWORD", "synthetic-id-pass"),
            Map.entry("DASHSCOPE_API_KEY", "synthetic-dashscope-key"),
            Map.entry("ZHKU_RULE_AGENT_CALL_ALLOWANCE", "500"),
            Map.entry("ZHKU_RULE_AGENT_ACTOR_DAILY_TASKS", "30"),
            Map.entry("ZHKU_RULE_AGENT_ACTOR_WINDOW_TASKS", "5"));

    @Test
    void dockerOptionsProducePreloadedFullHandbookConfigWithoutLeakingSecrets() {
        var env = new HashMap<>(BASE_DOCKER_ENV);
        env.put("ZHKU_COOKIE_SECURE", "true");
        env.put("ZHKU_RULE_AGENT_MIN_INDEXED_VECTORS", "1200");
        env.put("ZHKU_RULE_AGENT_ONLINE_CANDIDATE_LIMIT", "40");
        env.put("ZHKU_RULE_AGENT_ONLINE_ABSTAIN_GRAY_ZONE_MIN_TOP1", "0.66");
        env.put("ZHKU_RULE_AGENT_ONLINE_ABSTAIN_GRAY_ZONE_MIN_TOP2", "0.61");
        env.put("ZHKU_RULE_AGENT_ONLINE_CROSS_REF_FOLLOW_ENABLED", "false");
        env.put("ZHKU_MIN_PASSWORD_LENGTH", "8");
        env.put("ZHKU_REGISTER_INVITE_CODE", "synthetic-pilot-invite");

        List<String> opts = List.of(ControlledPilotDockerServer.options(new String[0], env::get));
        Map<String, Object> defaults = ControlledPilotDockerServer.defaultProperties(env::get);
        assertThat(opts).contains(
                "--server.address=0.0.0.0",
                "--server.port=8124",
                "--server.shutdown=graceful",
                "--server.servlet.session.cookie.secure=true",
                "--zhku.rule-check-preview.container-deployment=true",
                "--zhku.rule-check-preview.catalogue-mode=PRELOADED_FULL_HANDBOOK",
                "--zhku.rule-check-preview.min-password-length=8",
                "--zhku.rule-agent-http.online-enabled=true",
                "--zhku.rule-agent-http.reviewed-tools-enabled=false",
                "--zhku.rule-agent-launch.executor=ONLINE",
                "--zhku.rule-agent.online.pipeline-mode=hybrid",
                "--zhku.rule-agent.online.profile-id=zhku-handbook-2025-1024",
                "--zhku.rule-agent.online.min-indexed-vectors=1200",
                "--zhku.rule-agent.online.candidate-limit=40",
                "--zhku.rule-agent.online.abstain-gray-zone-min-top1=0.66",
                "--zhku.rule-agent.online.abstain-gray-zone-min-top2=0.61",
                "--zhku.rule-agent.online.cross-ref-follow-enabled=false",
                "--zhku.rule-agent.quota.daily-provider-calls=500");
        assertThat(opts).noneMatch(s -> s.contains("synthetic-rule-pass")
                || s.contains("synthetic-id-pass")
                || s.contains("synthetic-dashscope-key")
                || s.contains("synthetic-pilot-invite"));
        assertThat(defaults).containsEntry(
                RuleCheckPreviewSecurityConfiguration.REGISTER_INVITE_CODE_PROPERTY,
                "synthetic-pilot-invite");

        env.put("ZHKU_MIN_PASSWORD_LENGTH", "7");
        assertThatThrownBy(() -> ControlledPilotDockerServer.options(new String[0], env::get))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ZHKU_MIN_PASSWORD_LENGTH");
    }

    @Test
    void dockerOptionsRejectCliArgsAndInvalidBoundaries() {
        assertThatThrownBy(() -> ControlledPilotDockerServer.options(new String[]{"--server.port=9000"}, BASE_DOCKER_ENV::get))
                .isInstanceOf(IllegalArgumentException.class);

        for (String missingKey : List.of("ZHKU_DB_URL", "ZHKU_DB_PASSWORD", "DASHSCOPE_API_KEY",
                "ZHKU_RULECHECK_IDENTITY_DB_URL", "ZHKU_RULE_AGENT_CALL_ALLOWANCE",
                "ZHKU_RULE_AGENT_ACTOR_DAILY_TASKS", "ZHKU_RULE_AGENT_ACTOR_WINDOW_TASKS")) {
            var env = new HashMap<>(BASE_DOCKER_ENV);
            env.remove(missingKey);
            assertThatThrownBy(() -> ControlledPilotDockerServer.options(new String[0], env::get))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        var badAllowance = new HashMap<>(BASE_DOCKER_ENV);
        badAllowance.put("ZHKU_RULE_AGENT_CALL_ALLOWANCE", "5001");
        assertThatThrownBy(() -> ControlledPilotDockerServer.options(new String[0], badAllowance::get))
                .isInstanceOf(IllegalArgumentException.class);

        var badCookie = new HashMap<>(BASE_DOCKER_ENV);
        badCookie.put("ZHKU_COOKIE_SECURE", "yes");
        assertThatThrownBy(() -> ControlledPilotDockerServer.options(new String[0], badCookie::get))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void containerPreloadedGuardAcceptsDockerServiceUrlsAndEnforcesIsolation() {
        MockEnvironment validContainer = containerPreloadedEnv();
        assertThatCode(() -> RuleCheckPreviewConfiguration.validateEnvironment(validContainer))
                .doesNotThrowAnyException();

        // 容器部署开关不允许配合 CLOSED 或 REVIEWED_2025_CONTROLLED 弱化本地回环边界。
        assertThatThrownBy(() -> RuleCheckPreviewConfiguration.validateEnvironment(
                containerPreloadedEnv().withProperty("zhku.rule-check-preview.catalogue-mode", "CLOSED")))
                .isInstanceOf(IllegalArgumentException.class);

        // 非容器模式依然拒绝 0.0.0.0 与非回环数据库地址。
        assertThatThrownBy(() -> RuleCheckPreviewConfiguration.validateEnvironment(
                containerPreloadedEnv().withProperty("zhku.rule-check-preview.container-deployment", "false")))
                .isInstanceOf(IllegalArgumentException.class);

        // 容器模式仍拒绝共享演示库端口 54329 与嵌入式凭据。
        for (String badUrl : List.of(
                "jdbc:postgresql://postgres:54329/zhkuagent_rulecheck_e2e",
                "jdbc:postgresql://user:pass@postgres:5432/zhkuagent_rulecheck_e2e",
                "jdbc:postgresql://postgres:5432/zhkuagent_rulecheck_e2e?sslmode=disable")) {
            assertThatThrownBy(() -> RuleCheckPreviewConfiguration.validateEnvironment(
                    containerPreloadedEnv().withProperty("zhku.db.url", badUrl)))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        // 单 PG16 容器同端口不同 database 名称允许放行；同端口同库名仍拒绝。
        MockEnvironment dualDbSamePort = containerPreloadedEnv()
                .withProperty("zhku.rule-check-preview.persistent-identity.enabled", "true")
                .withProperty("zhku.rule-check-preview.persistent-identity.url",
                        "jdbc:postgresql://postgres:5432/zhkuagent_rulecheck_identity");
        assertThatCode(() -> RuleCheckPreviewConfiguration.validateEnvironment(dualDbSamePort, BASE_DOCKER_ENV::get))
                .doesNotThrowAnyException();

        MockEnvironment collidingDualDb = containerPreloadedEnv()
                .withProperty("zhku.rule-check-preview.persistent-identity.enabled", "true")
                .withProperty("zhku.rule-check-preview.persistent-identity.url",
                        "jdbc:postgresql://postgres:5432/zhkuagent_rulecheck_e2e");
        assertThatThrownBy(() -> RuleCheckPreviewConfiguration.validateEnvironment(collidingDualDb, BASE_DOCKER_ENV::get))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("database");

        // PRELOADED_FULL_HANDBOOK 禁止开启旧 10 条公选课 reviewed-tools 或退回 legacy/SIMULATED。
        assertThatThrownBy(() -> RuleCheckPreviewConfiguration.validateEnvironment(
                containerPreloadedEnv().withProperty("zhku.rule-agent-http.reviewed-tools-enabled", "true")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RuleCheckPreviewConfiguration.validateEnvironment(
                containerPreloadedEnv().withProperty("zhku.rule-agent.online.pipeline-mode", "legacy")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RuleCheckPreviewConfiguration.validateEnvironment(
                containerPreloadedEnv().withProperty("zhku.rule-agent.online.profile-id", "controlled-2025-local")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void onlineHybridModeSelectsHybridOriginalLocatorOverLegacyAndHonorsPipelineOverrides() {
        DataSource mockDs = mock(DataSource.class);
        Flyway mockFlyway = mock(Flyway.class);
        PreviewIdentityRepository mockIdentity = mock(PreviewIdentityRepository.class);
        RuleRetrievalPort stubRetriever = req -> {
            throw new AssertionError("装配阶段不得调用检索");
        };
        RuleChatClient stubChat = new RuleChatClient() {
            @Override public ChatResponse complete(ChatRequest request) { throw new AssertionError("装配阶段不得调用模型"); }
            @Override public String model() { return DashScopeChatConfig.DEFAULT_MODEL; }
        };

        // 模拟 RuleCheckPreviewApplication 真实 @Import 顺序：RuleCheckPreviewConfiguration 在前，RuleAgentHttpConfiguration 在后。
        new ApplicationContextRunner()
                .withAllowBeanDefinitionOverriding(true)
                .withUserConfiguration(
                        RuleCheckPreviewConfiguration.class,
                        RuleAgentHttpConfiguration.class,
                        PersistentStudentTaskConfiguration.class)
                .withBean("ruleCheckDataSource", DataSource.class, () -> mockDs)
                .withBean("ruleCheckMigration", Flyway.class, () -> mockFlyway)
                .withBean("ruleCheckIdentityRepository", PreviewIdentityRepository.class, () -> mockIdentity)
                .withBean("preloadedHandbookProfileGuard", RuleCheckPreviewConfiguration.PreloadedHandbookProfileStatus.class,
                        () -> new RuleCheckPreviewConfiguration.PreloadedHandbookProfileStatus("zhku-handbook-2025-1024", 1024, 1233))
                .withBean(RuleRetrievalPort.class, () -> stubRetriever)
                .withBean(RuleChatClient.class, () -> stubChat)
                .withInitializer(ctx -> ctx.getEnvironment().setActiveProfiles("zhku-rule-check-preview"))
                .withPropertyValues(
                        "zhku.rule-check-preview.enabled=true",
                        "zhku.rule-check-preview.initialize=true",
                        "zhku.rule-check-preview.container-deployment=true",
                        "zhku.rule-check-preview.catalogue-mode=PRELOADED_FULL_HANDBOOK",
                        "zhku.rule-check-preview.persistent-identity.enabled=false",
                        "zhku.rule-check-preview.profile-id=zhku-handbook-2025-1024",
                        "zhku.rule-check-preview.chunking-version=structured-parent-child-v1",
                        "zhku.rule-check-preview.required-scope=STUDENT_HANDBOOK_RULES",
                        "zhku.rule-check-preview.reference-revision=2025.9.2",
                        "zhku.rule-check-preview.candidate-limit=32",
                        "zhku.rule-check-preview.result-limit=8",
                        "zhku.db.url=jdbc:postgresql://postgres:5432/zhkuagent_rulecheck_e2e",
                        "zhku.db.username=zhkuagent",
                        "spring.flyway.enabled=false",
                        "spring.flyway.out-of-order=false",
                        "server.address=0.0.0.0",
                        "server.servlet.context-path=/api",
                        "server.servlet.session.timeout=15m",
                        "server.servlet.session.persistent=false",
                        "server.servlet.session.tracking-modes=cookie",
                        "server.servlet.session.cookie.name=ZHKU_RULE_CHECK_SESSION",
                        "server.servlet.session.cookie.path=/api/zhku/controlled-preview/v2",
                        "server.servlet.session.cookie.http-only=true",
                        "server.servlet.session.cookie.secure=false",
                        "server.servlet.session.cookie.same-site=strict",
                        "zhku.persistent-student.enabled=true",
                        "zhku.rule-agent-http.enabled=true",
                        "zhku.rule-agent-http.online-enabled=true",
                        "zhku.rule-agent-http.reviewed-tools-enabled=false",
                        "zhku.rule-agent-launch.enabled=true",
                        "zhku.rule-agent-launch.executor=ONLINE",
                        "zhku.rule-agent.online.pipeline-mode=hybrid",
                        "zhku.rule-agent.online.profile-id=zhku-handbook-2025-1024",
                        "zhku.rule-agent.online.candidate-limit=40",
                        "zhku.rule-agent.online.top-k=6",
                        "zhku.rule-agent.online.abstain-rerank-threshold=0.68",
                        "zhku.rule-agent.online.abstain-gray-zone-min-top1=0.63",
                        "zhku.rule-agent.online.abstain-gray-zone-min-top2=0.58",
                        "zhku.rule-agent.quota.daily-provider-calls=500",
                        "zhku.rule-agent.quota.actor-daily-tasks=30",
                        "zhku.rule-agent.quota.actor-window-tasks=5")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(RuleCheckOriginalEvidenceService.class);
                    // 确认全量混合原文定位器生效，未被旧单范围 ruleCheckOriginalEvidenceService 抢占。
                    assertThat(context.containsBean("ruleAgentHybridOriginalLocator")).isTrue();
                    assertThat(context.containsBean("ruleCheckOriginalEvidenceService")).isFalse();
                    assertThat(context).hasSingleBean(HybridOnlineRuleAgentFactory.class);
                    assertThat(context).doesNotHaveBean(RuleAgentReviewedToolsConfiguration.Assets.class);

                    HybridOnlinePipelineConfig cfg = context.getBean(HybridOnlinePipelineConfig.class);
                    assertThat(cfg.candidateLimit()).isEqualTo(40);
                    assertThat(cfg.topK()).isEqualTo(6);
                    assertThat(cfg.abstainRerankThreshold()).isEqualTo(0.68);
                    assertThat(cfg.abstainGrayZoneMinTop1()).isEqualTo(0.63);
                    assertThat(cfg.abstainGrayZoneMinTop2()).isEqualTo(0.58);
                });

        // 非在线混合分支（online-enabled=false）仍保留旧 ruleCheckOriginalEvidenceService，不破坏既有模式。
        new ApplicationContextRunner()
                .withAllowBeanDefinitionOverriding(true)
                .withUserConfiguration(RuleCheckPreviewConfiguration.class)
                .withBean("ruleCheckDataSource", DataSource.class, () -> mockDs)
                .withBean("ruleCheckMigration", Flyway.class, () -> mockFlyway)
                .withBean("ruleCheckIdentityRepository", PreviewIdentityRepository.class, () -> mockIdentity)
                .withInitializer(ctx -> ctx.getEnvironment().setActiveProfiles("zhku-rule-check-preview"))
                .withPropertyValues(
                        "zhku.rule-check-preview.enabled=true",
                        "zhku.rule-check-preview.initialize=true",
                        "zhku.rule-check-preview.catalogue-mode=CLOSED",
                        "zhku.rule-check-preview.persistent-identity.enabled=false",
                        "zhku.rule-check-preview.profile-id=synthetic-http",
                        "zhku.rule-check-preview.chunking-version=synthetic-v1",
                        "zhku.rule-check-preview.required-scope=PUBLIC_ELECTIVE_CREDIT_LIMIT",
                        "zhku.rule-check-preview.reference-revision=2025.9.2",
                        "zhku.rule-check-preview.candidate-limit=20",
                        "zhku.rule-check-preview.result-limit=5",
                        "zhku.db.url=jdbc:postgresql://127.0.0.1:55462/zhkuagent_rulecheck_e2e",
                        "zhku.db.username=zhkuagent",
                        "spring.flyway.enabled=false",
                        "spring.flyway.out-of-order=false",
                        "server.address=127.0.0.1",
                        "server.servlet.context-path=/api",
                        "server.servlet.session.timeout=15m",
                        "server.servlet.session.persistent=false",
                        "server.servlet.session.tracking-modes=cookie",
                        "server.servlet.session.cookie.name=ZHKU_RULE_CHECK_SESSION",
                        "server.servlet.session.cookie.path=/api/zhku/controlled-preview/v2",
                        "server.servlet.session.cookie.http-only=true",
                        "server.servlet.session.cookie.secure=false",
                        "server.servlet.session.cookie.same-site=strict",
                        "zhku.rule-agent-http.enabled=true",
                        "zhku.rule-agent-http.online-enabled=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(RuleCheckOriginalEvidenceService.class);
                    assertThat(context.containsBean("ruleCheckOriginalEvidenceService")).isTrue();
                    assertThat(context.containsBean("ruleAgentHybridOriginalLocator")).isFalse();
                });
    }

    @Test
    void cookieSecureTruePropagatesToLogoutClearCookieAndKeepsLegacyRoutesDenied() {
        TrustedActor user = new TrustedActor(UUID.randomUUID(), TrustedActor.Role.USER, 0);
        new WebApplicationContextRunner()
                .withUserConfiguration(RuleCheckPreviewSecurityConfiguration.class, RuleCheckAuthController.class, SecurityStubConfig.class)
                .withBean(PreviewIdentityRepository.class, () -> {
                    var repo = mock(PreviewIdentityRepository.class);
                    when(repo.authenticate(anyString(), any())).thenReturn(Optional.of(new PreviewPrincipal(user)));
                    when(repo.account(any())).thenReturn(new PreviewIdentityRepository.Account(
                            user.userId(), "pilot-a", "pilot-a", "ACTIVE", java.time.Instant.parse("2026-01-01T00:00:00Z")));
                    return repo;
                })
                .withInitializer(ctx -> ctx.getEnvironment().setActiveProfiles("zhku-rule-check-preview"))
                .withPropertyValues(
                        "zhku.rule-check-preview.enabled=true",
                        "zhku.rule-check-preview.container-deployment=true",
                        "zhku.rule-check-preview.catalogue-mode=PRELOADED_FULL_HANDBOOK",
                        "server.address=0.0.0.0",
                        "server.servlet.context-path=/api",
                        "server.servlet.session.timeout=15m",
                        "server.servlet.session.persistent=false",
                        "server.servlet.session.tracking-modes=cookie",
                        "server.servlet.session.cookie.name=ZHKU_RULE_CHECK_SESSION",
                        "server.servlet.session.cookie.path=/api/zhku/controlled-preview/v2",
                        "server.servlet.session.cookie.http-only=true",
                        "server.servlet.session.cookie.secure=true",
                        "server.servlet.session.cookie.same-site=strict")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    var mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
                    String p = RuleCheckPreviewSecurityConfiguration.PREFIX;
                    var session = (MockHttpSession) mvc.perform(post(p + "/auth/login")
                                    .param("username", "pilot-a").param("password", "synthetic-password").with(csrf()))
                            .andExpect(status().isOk())
                            .andReturn().getRequest().getSession(false);

                    // 容器模式同样维持 /rule-check* 与 /tasks/runtime 封锁，绝不放宽。
                    mvc.perform(get(p + "/rule-check").session(session)).andExpect(status().isForbidden());
                    mvc.perform(get(p + "/tasks/runtime").session(session)).andExpect(status().isForbidden());

                    var logoutResponse = mvc.perform(post(p + "/auth/logout").session(session).with(csrf()))
                            .andExpect(status().isNoContent())
                            .andExpect(header().doesNotExist("Location"))
                            .andReturn().getResponse();
                    assertThat(logoutResponse.getHeaders("Set-Cookie")).anySatisfy(cookie ->
                            assertThat(cookie).contains("ZHKU_RULE_CHECK_SESSION=", "Secure", "HttpOnly", "SameSite=Strict"));
                });
    }

    @Test
    void drainAndCloseDrainsTaskStoreAndExecutorInOrderAndIsIdempotent() throws Exception {
        var app = new GenericApplicationContext();
        var store = mock(RuleAgentTaskStore.class);
        var executor = mock(ExecutorService.class);
        when(executor.awaitTermination(25, TimeUnit.SECONDS)).thenReturn(true);
        app.getBeanFactory().registerSingleton("taskStore", store);
        app.getBeanFactory().registerSingleton("ruleAgentHttpExecutor", executor);
        app.refresh();

        var drained = new AtomicBoolean(false);
        ControlledPilotDockerServer.drainAndClose(app, drained);
        ControlledPilotDockerServer.drainAndClose(app, drained);

        var order = Mockito.inOrder(store, executor);
        order.verify(store, times(1)).close();
        order.verify(executor, times(1)).shutdownNow();
        order.verify(executor, times(1)).awaitTermination(25, TimeUnit.SECONDS);
        assertThat(app.isActive()).isFalse();
    }

    private static MockEnvironment containerPreloadedEnv() {
        var e = new MockEnvironment();
        e.setActiveProfiles("zhku-rule-check-preview");
        Map.ofEntries(
                Map.entry("zhku.rule-check-preview.enabled", "true"),
                Map.entry("zhku.rule-check-preview.initialize", "true"),
                Map.entry("zhku.rule-check-preview.container-deployment", "true"),
                Map.entry("zhku.rule-check-preview.catalogue-mode", "PRELOADED_FULL_HANDBOOK"),
                Map.entry("zhku.rule-check-preview.persistent-identity.enabled", "false"),
                Map.entry("zhku.rule-check-preview.profile-id", "zhku-handbook-2025-1024"),
                Map.entry("zhku.rule-check-preview.chunking-version", "structured-parent-child-v1"),
                Map.entry("zhku.rule-check-preview.required-scope", "STUDENT_HANDBOOK_RULES"),
                Map.entry("zhku.rule-check-preview.reference-revision", "2025.9.2"),
                Map.entry("zhku.rule-check-preview.candidate-limit", "32"),
                Map.entry("zhku.rule-check-preview.result-limit", "8"),
                Map.entry("zhku.db.url", "jdbc:postgresql://postgres:5432/zhkuagent_rulecheck_e2e"),
                Map.entry("zhku.db.username", "zhkuagent"),
                Map.entry("spring.flyway.enabled", "false"),
                Map.entry("spring.flyway.out-of-order", "false"),
                Map.entry("server.address", "0.0.0.0"),
                Map.entry("server.servlet.context-path", "/api"),
                Map.entry("server.servlet.session.timeout", "15m"),
                Map.entry("server.servlet.session.persistent", "false"),
                Map.entry("server.servlet.session.tracking-modes", "cookie"),
                Map.entry("server.servlet.session.cookie.name", "ZHKU_RULE_CHECK_SESSION"),
                Map.entry("server.servlet.session.cookie.path", "/api/zhku/controlled-preview/v2"),
                Map.entry("server.servlet.session.cookie.http-only", "true"),
                Map.entry("server.servlet.session.cookie.secure", "false"),
                Map.entry("server.servlet.session.cookie.same-site", "strict"),
                Map.entry("zhku.rule-agent-http.enabled", "true"),
                Map.entry("zhku.rule-agent-http.online-enabled", "true"),
                Map.entry("zhku.rule-agent-http.reviewed-tools-enabled", "false"),
                Map.entry("zhku.rule-agent-launch.executor", "ONLINE"),
                Map.entry("zhku.rule-agent.online.pipeline-mode", "hybrid"),
                Map.entry("zhku.rule-agent.online.profile-id", "zhku-handbook-2025-1024")
        ).forEach(e::setProperty);
        return e;
    }

    @Configuration(proxyBeanMethods = false)
    static class TestStubInfra {
        // 占位配置，保证测试中显式注册的数据源/迁移 Bean 优先于配置类默认定义。
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    static class SecurityStubConfig {
        @Bean ObjectMapper objectMapper() { return new ObjectMapper(); }
        @Bean Clock clock() { return Clock.systemUTC(); }
    }
}
