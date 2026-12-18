package com.zhku.knowledge.controlled;

import com.zhku.knowledge.ruleagent.RuleAgentTaskQuotaPolicy;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStore;
import com.zhku.knowledge.ruleagent.web.RuleAgentOnlineHttpConfiguration;
import com.zhku.knowledge.rulecheck.web.RuleCheckPreviewApplication;
import com.zhku.knowledge.rulecheck.web.RuleCheckPreviewConfiguration;
import com.zhku.knowledge.security.PreviewIdentityRepository;
import com.zhku.knowledge.security.RuleCheckPreviewSecurityConfiguration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Linux 容器化全量 2025 手册受控试点服务端入口。
 *
 * <p>为什么独立于 {@link PersistentRuleCheckLocalHost}：
 * <ul>
 *   <li>保留本机回环宿主（10 条公选课 + stdin {@code STOP} 监管协议）的零破坏兼容；</li>
 *   <li>面向单机 Linux Docker 部署显式启用 {@code PRELOADED_FULL_HANDBOOK} + {@code container-deployment=true}，
 *       启动时只复用已入库的 1,281 切片向量索引，不依赖仓库源码目录与 10 条审核草稿；</li>
 *   <li>不读标准输入，由 Tomcat 非守护线程保活并在收到 {@code SIGTERM} 时通过 JVM 关闭钩子按序排空任务与连接池。</li>
 * </ul>
 */
public final class ControlledPilotDockerServer {

    private static final Logger LOG = LoggerFactory.getLogger(ControlledPilotDockerServer.class);
    private static final int MAX_ONLINE_CALL_ALLOWANCE = PersistentRuleCheckLocalHost.MAX_ONLINE_CALL_ALLOWANCE;
    private static final Set<String> ALLOWED_BIND_ADDRESSES = Set.of("0.0.0.0", "127.0.0.1", "::", "::1");

    private ControlledPilotDockerServer() {
    }

    public static void main(String[] args) {
        String[] options = options(args, System::getenv);
        Map<String, Object> defaults = defaultProperties(System::getenv);
        SpringApplication app = RuleCheckPreviewApplication.application();
        if (!defaults.isEmpty()) {
            app.setDefaultProperties(defaults);
        }
        // 关闭 Spring 默认钩子，统一由本入口控制“先停新任务 -> 等工作线程退出 -> 关上下文与连接池”的排空顺序。
        app.setRegisterShutdownHook(false);
        ConfigurableApplicationContext context = app.run(options);
        var drained = new AtomicBoolean(false);
        Runtime.getRuntime().addShutdownHook(new Thread(
                () -> drainAndClose(context, drained),
                "zhku-pilot-shutdown"));

        var status = context.getBean(RuleCheckPreviewConfiguration.PreloadedHandbookProfileStatus.class);
        String address = context.getEnvironment().getProperty("server.address", "0.0.0.0");
        String port = context.getEnvironment().getProperty("server.port", "8124");
        boolean inviteRequired = RuleCheckPreviewSecurityConfiguration.resolveRegisterInviteCode(context.getEnvironment()) != null;
        int minPasswordLength = RuleCheckPreviewSecurityConfiguration.resolveMinPasswordLength(context.getEnvironment());
        System.out.printf(
                "CONTROLLED_PILOT_SERVER_READY mode=PRELOADED_FULL_HANDBOOK profile=%s vectors=%d address=%s port=%s inviteCodeRequired=%s minPasswordLength=%d%n",
                status.profileId(), status.activeIndexedVectors(), address, port, inviteRequired, minPasswordLength);
        System.out.flush();
    }

    static void drainAndClose(ConfigurableApplicationContext app, AtomicBoolean drained) {
        if (!drained.compareAndSet(false, true)) {
            return;
        }
        try {
            if (app.isActive()) {
                int stores = app.getBeansOfType(RuleAgentTaskStore.class).size();
                if (stores == 1) {
                    app.getBean(RuleAgentTaskStore.class).close();
                    ExecutorService executor = app.getBean("ruleAgentHttpExecutor", ExecutorService.class);
                    executor.shutdownNow();
                    if (!executor.awaitTermination(25, TimeUnit.SECONDS)) {
                        LOG.warn("优雅退出超时：部分学生任务工作线程在 25s 内未结束");
                    }
                } else if (stores > 1) {
                    LOG.warn("检测到多个 RuleAgentTaskStore 实例（count={}），直接关闭应用上下文", stores);
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            LOG.warn("优雅退出等待被中断");
        } catch (RuntimeException failure) {
            LOG.warn("排空任务仓储时发生异常: {}", failure.getClass().getSimpleName());
        } finally {
            try {
                app.close();
            } finally {
                System.out.println("CONTROLLED_PILOT_SERVER_STOPPED");
                System.out.flush();
            }
        }
    }

    /** 敏感可选配置（如注册邀请码）走内存默认属性注入，不进入 Spring 命令行参数数组或日志。 */
    static Map<String, Object> defaultProperties(Function<String, String> environment) {
        Map<String, Object> props = new LinkedHashMap<>();
        String inviteCode = validateOptionalInviteCode(environment.apply("ZHKU_REGISTER_INVITE_CODE"));
        if (inviteCode != null) {
            props.put(RuleCheckPreviewSecurityConfiguration.REGISTER_INVITE_CODE_PROPERTY, inviteCode);
        }
        return props;
    }

    public static String[] options(String[] args, Function<String, String> environment) {
        if (args != null && args.length != 0) {
            throw new IllegalArgumentException("容器服务端参数仅由进程环境变量提供，禁止通过命令行传入");
        }
        String address = firstNonBlank(environment.apply("ZHKU_SERVER_ADDRESS"), "0.0.0.0");
        if (!ALLOWED_BIND_ADDRESSES.contains(address)) {
            throw new IllegalArgumentException("监听地址仅允许 0.0.0.0、127.0.0.1、:: 或 ::1");
        }
        int port = Integer.parseInt(firstNonBlank(environment.apply("ZHKU_RULECHECK_PORT"), "8124"));
        if (port < 1024 || port > 65535) {
            throw new IllegalArgumentException("监听端口必须位于 1024..65535");
        }
        String cookieSecure = firstNonBlank(environment.apply("ZHKU_COOKIE_SECURE"), "false");
        if (!Set.of("true", "false").contains(cookieSecure)) {
            throw new IllegalArgumentException("ZHKU_COOKIE_SECURE 必须为 true 或 false");
        }
        // 启动阶段先做格式校验；明文邀请码走 defaultProperties/进程环境注入，绝不落入命令行参数数组。
        validateOptionalInviteCode(environment.apply("ZHKU_REGISTER_INVITE_CODE"));
        int minPasswordLength = parseMinPasswordLength(environment.apply("ZHKU_MIN_PASSWORD_LENGTH"));

        // 密码与供应商密钥只校验存在性，绝不拼入 Spring 命令行参数数组。
        String dbUrl = required(environment, "ZHKU_DB_URL");
        String dbUser = firstNonBlank(
                firstNonBlank(environment.apply("ZHKU_DB_USERNAME"), environment.apply("ZHKU_DB_USER")),
                "zhkuagent");
        required(environment, "ZHKU_DB_PASSWORD");
        required(environment, "DASHSCOPE_API_KEY");

        String identityEnabledRaw = firstNonBlank(environment.apply("ZHKU_RULECHECK_IDENTITY_DB_ENABLED"), "true");
        if (!Set.of("true", "false").contains(identityEnabledRaw)) {
            throw new IllegalArgumentException("ZHKU_RULECHECK_IDENTITY_DB_ENABLED 必须为 true 或 false");
        }
        boolean identityEnabled = "true".equals(identityEnabledRaw);
        String identityUrl = null;
        if (identityEnabled) {
            identityUrl = required(environment, "ZHKU_RULECHECK_IDENTITY_DB_URL");
            required(environment, "ZHKU_RULECHECK_IDENTITY_DB_USER");
            required(environment, "ZHKU_RULECHECK_IDENTITY_DB_PASSWORD");
        }

        int onlineAllowance = parsePositiveInt(required(environment, "ZHKU_RULE_AGENT_CALL_ALLOWANCE"),
                "ZHKU_RULE_AGENT_CALL_ALLOWANCE");
        if (onlineAllowance > MAX_ONLINE_CALL_ALLOWANCE) {
            throw new IllegalArgumentException("在线宿主额度必须为 1 至 " + MAX_ONLINE_CALL_ALLOWANCE);
        }
        int actorDailyTasks = parsePositiveInt(required(environment, "ZHKU_RULE_AGENT_ACTOR_DAILY_TASKS"),
                "ZHKU_RULE_AGENT_ACTOR_DAILY_TASKS");
        int actorWindowTasks = parsePositiveInt(required(environment, "ZHKU_RULE_AGENT_ACTOR_WINDOW_TASKS"),
                "ZHKU_RULE_AGENT_ACTOR_WINDOW_TASKS");
        String windowSecondsRaw = environment.apply("ZHKU_RULE_AGENT_ACTOR_WINDOW_SECONDS");
        int actorWindowSeconds = windowSecondsRaw == null
                ? (int) RuleAgentTaskQuotaPolicy.DEFAULT_RATE_WINDOW.toSeconds()
                : parsePositiveInt(windowSecondsRaw, "ZHKU_RULE_AGENT_ACTOR_WINDOW_SECONDS");

        String profileId = firstNonBlank(environment.apply("ZHKU_RULE_AGENT_ONLINE_PROFILE_ID"), "zhku-handbook-2025-1024");
        String minVectorsRaw = environment.apply("ZHKU_RULE_AGENT_MIN_INDEXED_VECTORS");
        long minVectors = minVectorsRaw == null || minVectorsRaw.isBlank()
                ? 1L
                : parsePositiveLong(minVectorsRaw, "ZHKU_RULE_AGENT_MIN_INDEXED_VECTORS");

        List<String> options = new ArrayList<>(List.of(
                "--server.address=" + address,
                "--server.port=" + port,
                "--server.shutdown=graceful",
                "--spring.lifecycle.timeout-per-shutdown-phase=25s",
                "--server.servlet.session.cookie.secure=" + cookieSecure,
                "--spring.main.banner-mode=off",
                "--logging.level.root=WARN",
                "--logging.level.com.zhku.knowledge.controlled=INFO",
                "--logging.level.com.zhku.knowledge.ruleagent=INFO",
                "--logging.level.com.zhku.knowledge.retrieval.structured=INFO",
                "--zhku.db.url=" + dbUrl,
                "--zhku.db.username=" + dbUser,
                "--zhku.rule-check-preview.enabled=true",
                "--zhku.rule-check-preview.initialize=true",
                "--zhku.rule-check-preview.container-deployment=true",
                "--zhku.rule-check-preview.catalogue-mode=" + RuleCheckPreviewConfiguration.CATALOGUE_MODE_PRELOADED_FULL_HANDBOOK,
                "--" + RuleCheckPreviewSecurityConfiguration.MIN_PASSWORD_LENGTH_PROPERTY + "=" + minPasswordLength,
                "--zhku.rule-check-preview.persistent-identity.enabled=" + identityEnabled,
                "--zhku.rule-check-preview.profile-id=" + profileId,
                "--zhku.rule-check-preview.chunking-version=structured-parent-child-v1",
                "--zhku.rule-check-preview.required-scope=STUDENT_HANDBOOK_RULES",
                "--zhku.rule-check-preview.reference-revision=2025.9.2",
                "--zhku.rule-check-preview.candidate-limit=32",
                "--zhku.rule-check-preview.result-limit=8",
                "--zhku.persistent-student.enabled=true",
                "--zhku.rule-agent-http.enabled=true",
                "--zhku.rule-agent-launch.enabled=true",
                "--zhku.rule-agent-launch.executor=ONLINE",
                "--zhku.rule-agent-http.online-enabled=true",
                "--zhku.rule-agent-http.reviewed-tools-enabled=false",
                "--" + RuleAgentOnlineHttpConfiguration.PIPELINE_MODE_PROPERTY + "=" + RuleAgentOnlineHttpConfiguration.MODE_HYBRID,
                "--zhku.rule-agent.online.profile-id=" + profileId,
                "--" + RuleCheckPreviewConfiguration.MIN_INDEXED_VECTORS_PROPERTY + "=" + minVectors,
                "--zhku.rule-agent.quota.daily-provider-calls=" + onlineAllowance,
                "--zhku.rule-agent.online.call-allowance=" + onlineAllowance,
                "--zhku.rule-agent.quota.actor-daily-tasks=" + actorDailyTasks,
                "--zhku.rule-agent.quota.actor-window-tasks=" + actorWindowTasks,
                "--zhku.rule-agent.quota.actor-window-seconds=" + actorWindowSeconds));

        if (identityEnabled) {
            options.add("--zhku.rule-check-preview.persistent-identity.url=" + identityUrl);
        }

        appendOptional(options, environment, "ZHKU_RULE_AGENT_ONLINE_EMBEDDING_MODEL", "zhku.rule-agent.online.embedding-model");
        appendOptional(options, environment, "ZHKU_RULE_AGENT_ONLINE_EMBEDDING_ENDPOINT", "zhku.rule-agent.online.embedding-endpoint");
        appendOptional(options, environment, "ZHKU_RULE_AGENT_ONLINE_RERANK_MODEL", "zhku.rule-agent.online.rerank-model");
        appendOptional(options, environment, "ZHKU_RULE_AGENT_ONLINE_RERANK_FALLBACK_MODEL", "zhku.rule-agent.online.rerank-fallback-model");
        appendOptional(options, environment, "ZHKU_RULE_AGENT_ONLINE_RERANK_ENABLED", "zhku.rule-agent.online.rerank-enabled");
        appendOptional(options, environment, "ZHKU_RULE_AGENT_ONLINE_RERANK_ENDPOINT", "zhku.rule-agent.online.rerank-endpoint");
        appendOptional(options, environment, "ZHKU_RULE_AGENT_ONLINE_CHAT_MODEL", "zhku.rule-agent.online.chat-model");
        appendOptional(options, environment, "ZHKU_RULE_AGENT_ONLINE_CHAT_ENDPOINT", "zhku.rule-agent.online.chat-endpoint");
        appendOptionalPositiveInt(options, environment, "ZHKU_RULE_AGENT_HTTP_MAX_CONCURRENT", "zhku.rule-agent-http.max-concurrent-executions");
        appendOptionalPositiveInt(options, environment, "ZHKU_RULE_AGENT_HTTP_MAX_QUEUED", "zhku.rule-agent-http.max-queued-executions");
        appendOptional(options, environment, "ZHKU_RULE_AGENT_ONLINE_CANDIDATE_LIMIT", "zhku.rule-agent.online.candidate-limit");
        appendOptional(options, environment, "ZHKU_RULE_AGENT_ONLINE_TOP_K", "zhku.rule-agent.online.top-k");
        appendOptional(options, environment, "ZHKU_RULE_AGENT_ONLINE_ABSTAIN_THRESHOLD", "zhku.rule-agent.online.abstain-rerank-threshold");
        appendOptional(options, environment, "ZHKU_RULE_AGENT_ONLINE_ABSTAIN_GRAY_ZONE_MIN_TOP1", "zhku.rule-agent.online.abstain-gray-zone-min-top1");
        appendOptional(options, environment, "ZHKU_RULE_AGENT_ONLINE_ABSTAIN_GRAY_ZONE_MIN_TOP2", "zhku.rule-agent.online.abstain-gray-zone-min-top2");
        appendOptional(options, environment, "ZHKU_RULE_AGENT_ONLINE_MIN_PASSAGE_SCORE", "zhku.rule-agent.online.min-passage-rerank-score");
        appendOptional(options, environment, "ZHKU_RULE_AGENT_ONLINE_CROSS_REF_FOLLOW_ENABLED",
                "zhku.rule-agent.online.cross-ref-follow-enabled");

        return options.toArray(String[]::new);
    }

    private static int parseMinPasswordLength(String raw) {
        if (raw == null || raw.isBlank()) {
            return PreviewIdentityRepository.DEFAULT_MIN_PASSWORD_LENGTH;
        }
        try {
            int parsed = Integer.parseInt(raw.strip());
            if (parsed < PreviewIdentityRepository.MIN_ALLOWED_PASSWORD_LENGTH
                    || parsed > PreviewIdentityRepository.MAX_PASSWORD_LENGTH) {
                throw new IllegalArgumentException();
            }
            return parsed;
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("ZHKU_MIN_PASSWORD_LENGTH 必须为 8 至 64 的整数");
        }
    }

    private static String validateOptionalInviteCode(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.strip();
        if (trimmed.length() > 128) {
            throw new IllegalArgumentException("ZHKU_REGISTER_INVITE_CODE 长度不得超过 128 个字符");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (ch < 32 || ch == 127) {
                throw new IllegalArgumentException("ZHKU_REGISTER_INVITE_CODE 不得包含控制字符");
            }
        }
        return trimmed;
    }

    private static void appendOptional(List<String> options, Function<String, String> env, String envKey, String propKey) {
        String value = env.apply(envKey);
        if (value != null && !value.isBlank()) {
            options.add("--" + propKey + "=" + value.strip());
        }
    }

    private static void appendOptionalPositiveInt(List<String> options, Function<String, String> env, String envKey, String propKey) {
        String raw = env.apply(envKey);
        if (raw != null && !raw.isBlank()) {
            options.add("--" + propKey + "=" + parsePositiveInt(raw, envKey));
        }
    }

    private static String required(Function<String, String> env, String name) {
        String value = env.apply(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("缺少启动环境变量: " + name);
        }
        return value.strip();
    }

    private static String firstNonBlank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.strip();
    }

    private static int parsePositiveInt(String raw, String name) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(name + " 必须为大于 0 的整数");
        }
        int parsed = Integer.parseInt(raw.strip());
        if (parsed < 1) {
            throw new IllegalArgumentException(name + " 必须大于 0");
        }
        return parsed;
    }

    private static long parsePositiveLong(String raw, String name) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(name + " 必须为大于 0 的整数");
        }
        long parsed = Long.parseLong(raw.strip());
        if (parsed < 1L) {
            throw new IllegalArgumentException(name + " 必须大于 0");
        }
        return parsed;
    }
}
