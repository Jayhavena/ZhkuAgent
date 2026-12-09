package com.zhku.knowledge.ruleagent;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.ZoneId;
import java.util.Objects;
import org.springframework.core.env.Environment;

/**
 * 任务提交配额与滑动窗口频控策略。
 *
 * <p>为什么在线与模拟模式显式区分 {@code requireExplicit}：受控试点在线模式绝不允许
 * 在缺配或误配时静默放开单用户日任务和提交频控，必须在启动阶段 fail-fast 报错；
 * 仅非在线测试/模拟模式保留有界默认策略，避免既有多任务回归夹具失灵。</p>
 */
public record RuleAgentTaskQuotaPolicy(
        int actorDailyTaskLimit,
        int actorWindowTaskLimit,
        Duration actorRateWindow,
        ZoneId quotaZone
) {

    public static final String ACTOR_DAILY_TASKS_PROPERTY = "zhku.rule-agent.quota.actor-daily-tasks";
    public static final String ACTOR_DAILY_TASKS_ENV = "ZHKU_RULE_AGENT_ACTOR_DAILY_TASKS";
    public static final String ACTOR_WINDOW_TASKS_PROPERTY = "zhku.rule-agent.quota.actor-window-tasks";
    public static final String ACTOR_WINDOW_TASKS_ENV = "ZHKU_RULE_AGENT_ACTOR_WINDOW_TASKS";
    public static final String ACTOR_WINDOW_SECONDS_PROPERTY = "zhku.rule-agent.quota.actor-window-seconds";
    public static final String ACTOR_WINDOW_SECONDS_ENV = "ZHKU_RULE_AGENT_ACTOR_WINDOW_SECONDS";
    public static final String QUOTA_ZONE_ID_PROPERTY = "zhku.rule-agent.quota.zone-id";
    public static final String QUOTA_ZONE_ID_ENV = "ZHKU_RULE_AGENT_QUOTA_ZONE_ID";

    public static final int DEFAULT_SIMULATED_ACTOR_DAILY_TASKS = 100;
    public static final int DEFAULT_SIMULATED_ACTOR_WINDOW_TASKS = 30;
    public static final Duration DEFAULT_RATE_WINDOW = Duration.ofSeconds(60);

    public RuleAgentTaskQuotaPolicy {
        if (actorDailyTaskLimit < 1) {
            throw new IllegalArgumentException("单用户每日任务上限必须大于 0");
        }
        if (actorWindowTaskLimit < 1) {
            throw new IllegalArgumentException("单用户窗口任务上限必须大于 0");
        }
        Objects.requireNonNull(actorRateWindow, "滑动窗口时长不能为空");
        if (actorRateWindow.isZero() || actorRateWindow.isNegative()) {
            throw new IllegalArgumentException("滑动窗口时长必须大于 0");
        }
        Objects.requireNonNull(quotaZone, "配额时区不能为空");
    }

    public static RuleAgentTaskQuotaPolicy simulatedDefaults() {
        return new RuleAgentTaskQuotaPolicy(
                DEFAULT_SIMULATED_ACTOR_DAILY_TASKS,
                DEFAULT_SIMULATED_ACTOR_WINDOW_TASKS,
                DEFAULT_RATE_WINDOW,
                RuleAgentQuotaRepository.DEFAULT_QUOTA_ZONE);
    }

    public static RuleAgentTaskQuotaPolicy fromEnvironment(Environment env, boolean requireExplicit) {
        Objects.requireNonNull(env, "env 不能为空");
        Integer dailyLimit = resolveOptionalPositiveInt(
                env, ACTOR_DAILY_TASKS_PROPERTY, ACTOR_DAILY_TASKS_ENV, "单用户每日任务上限");
        Integer windowLimit = resolveOptionalPositiveInt(
                env, ACTOR_WINDOW_TASKS_PROPERTY, ACTOR_WINDOW_TASKS_ENV, "单用户窗口任务上限");
        Integer windowSeconds = resolveOptionalPositiveInt(
                env, ACTOR_WINDOW_SECONDS_PROPERTY, ACTOR_WINDOW_SECONDS_ENV, "滑动窗口秒数");
        ZoneId zone = resolveQuotaZone(env);

        if (requireExplicit && (dailyLimit == null || windowLimit == null)) {
            throw new IllegalArgumentException(
                    "受控在线模式必须显式配置单用户每日任务配额（" + ACTOR_DAILY_TASKS_PROPERTY
                            + " / " + ACTOR_DAILY_TASKS_ENV + "）与提交频控上限（"
                            + ACTOR_WINDOW_TASKS_PROPERTY + " / " + ACTOR_WINDOW_TASKS_ENV + "）");
        }

        int resolvedDaily = dailyLimit != null ? dailyLimit : DEFAULT_SIMULATED_ACTOR_DAILY_TASKS;
        int resolvedWindowLimit = windowLimit != null ? windowLimit : DEFAULT_SIMULATED_ACTOR_WINDOW_TASKS;
        Duration resolvedWindow = windowSeconds != null ? Duration.ofSeconds(windowSeconds) : DEFAULT_RATE_WINDOW;
        return new RuleAgentTaskQuotaPolicy(resolvedDaily, resolvedWindowLimit, resolvedWindow, zone);
    }

    public static ZoneId resolveQuotaZone(Environment env) {
        String raw = readConfiguredValue(env, QUOTA_ZONE_ID_PROPERTY, QUOTA_ZONE_ID_ENV, "配额时区");
        if (raw == null) {
            return RuleAgentQuotaRepository.DEFAULT_QUOTA_ZONE;
        }
        try {
            return ZoneId.of(raw);
        } catch (DateTimeException invalid) {
            throw new IllegalArgumentException("配额时区无效: " + raw, invalid);
        }
    }

    private static Integer resolveOptionalPositiveInt(
            Environment env,
            String propertyName,
            String envName,
            String label
    ) {
        String raw = readConfiguredValue(env, propertyName, envName, label);
        if (raw == null) {
            return null;
        }
        try {
            int parsed = Integer.parseInt(raw);
            if (parsed < 1) {
                throw new IllegalArgumentException(label + "必须大于 0");
            }
            return parsed;
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException(label + "必须为正整数: " + raw, invalid);
        }
    }

    private static String readConfiguredValue(
            Environment env,
            String propertyName,
            String envName,
            String label
    ) {
        String prop = env.getProperty(propertyName);
        if (prop != null) {
            String trimmed = prop.strip();
            if (trimmed.isEmpty()) {
                throw new IllegalArgumentException(label + "配置不能为空白");
            }
            return trimmed;
        }
        String envVal = env.getProperty(envName);
        if (envVal != null) {
            String trimmed = envVal.strip();
            if (trimmed.isEmpty()) {
                throw new IllegalArgumentException(label + "环境变量不能为空白");
            }
            return trimmed;
        }
        return null;
    }
}
