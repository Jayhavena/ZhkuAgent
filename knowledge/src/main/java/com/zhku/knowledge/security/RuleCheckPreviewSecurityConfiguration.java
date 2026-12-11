package com.zhku.knowledge.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.web.SecurityFilterChain;

/** 独立v2身份边界；实际Application和数据库装配另行验收。 */
@Configuration(proxyBeanMethods=false)
@EnableWebSecurity
@Profile("zhku-rule-check-preview")
public class RuleCheckPreviewSecurityConfiguration {
    public static final String PREFIX="/zhku/controlled-preview/v2";
    public static final String COOKIE_NAME="ZHKU_RULE_CHECK_SESSION";
    public static final String COOKIE_PATH="/api"+PREFIX;
    public static final String REGISTER_INVITE_CODE_PROPERTY="zhku.rule-check-preview.register-invite-code";
    public static final String MIN_PASSWORD_LENGTH_PROPERTY="zhku.rule-check-preview.min-password-length";
    private static final int MAX_INVITE_CODE_LENGTH=128;
    @Bean static BeanFactoryPostProcessor ruleCheckSecurityGuard(Environment environment) {
        validateEnvironment(environment); return factory->{};
    }
    public static void validateEnvironment(Environment environment) {
        var profiles=environment.getActiveProfiles();
        if (profiles.length!=1 || !"zhku-rule-check-preview".equals(profiles[0])
                || !"true".equals(environment.getProperty("zhku.rule-check-preview.enabled")))
            throw new IllegalArgumentException("查证身份要求独立profile与显式开关");
        String containerDeployment = environment.getProperty("zhku.rule-check-preview.container-deployment", "false");
        if (!"true".equals(containerDeployment) && !"false".equals(containerDeployment))
            throw new IllegalArgumentException("容器部署开关必须为true或false");
        boolean containerMode = "true".equals(containerDeployment);
        if (containerMode && !"PRELOADED_FULL_HANDBOOK".equals(environment.getProperty("zhku.rule-check-preview.catalogue-mode")))
            throw new IllegalArgumentException("容器部署模式仅允许与PRELOADED_FULL_HANDBOOK全量预入库模式配合");
        String address = environment.getProperty("server.address");
        if (containerMode && ("0.0.0.0".equals(address) || "::".equals(address))) {
            // 显式容器部署模式仅在隔离 Docker 内网暴露给 Nginx 反代，故放行全网卡监听；旧本机入口仍强制回环。
        } else {
            new com.zhku.knowledge.web.LocalPreviewBindingGuard(address);
        }
        // 必须检查实际配置；默认值只在守卫中存在并不会替应用创建正确cookie。
        String[][] required={{"server.servlet.context-path","/api"},
                {"server.servlet.session.persistent","false"},{"server.servlet.session.tracking-modes","cookie"},
                {"server.servlet.session.cookie.name",COOKIE_NAME},{"server.servlet.session.cookie.path",COOKIE_PATH},
                {"server.servlet.session.cookie.http-only","true"},
                {"server.servlet.session.cookie.same-site","strict"}};
        for (var setting:required) if (!setting[1].equals(environment.getProperty(setting[0])))
            throw new IllegalArgumentException("查证会话配置必须显式绑定独立cookie");
        // 本地HTTP可显式关闭Secure；TLS部署显式启用，禁止遗漏配置。
        if (!java.util.Set.of("true","false").contains(environment.getProperty("server.servlet.session.cookie.secure","")))
            throw new IllegalArgumentException("查证Cookie必须显式声明Secure");
        String timeout=environment.getProperty("server.servlet.session.timeout");
        try {
            if (timeout==null || !java.time.Duration.ofMinutes(15).equals(org.springframework.boot.convert.DurationStyle.detectAndParse(timeout)))
                throw new IllegalArgumentException();
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("查证会话闲置期固定15分钟");
        }
        for (String forbidden:new String[]{"server.servlet.session.cookie.domain","server.servlet.session.cookie.max-age",
                "server.servlet.session.store-dir","spring.session.store-type"})
            if(environment.getProperty(forbidden)!=null)throw new IllegalArgumentException("查证身份禁止域扩展或持久化");
        for (String forbidden:new String[]{"zhku.controlled-preview.enabled","zhku.controlled-preview.conversations.enabled",
                "zhku.local-preview.enabled","zhku.local-admin.enabled","zhku.rag.enabled","zhku.streaming.enabled",
                "zhku.campus-agent.enabled","zhku.campus-agent.archive.enabled"})
            if(!"false".equals(environment.getProperty(forbidden,"false")))
                throw new IllegalArgumentException("查证身份禁止其他预览或任务入口混用");
        resolveMinPasswordLength(environment);
        resolveRegisterInviteCode(environment);
    }
    /** 解析并校验密码最小长度（默认 16 保持既有安全契约，显式放宽仅允许 8..64）。 */
    public static int resolveMinPasswordLength(Environment environment) {
        String raw = environment.getProperty(MIN_PASSWORD_LENGTH_PROPERTY);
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
            throw new IllegalArgumentException("查证密码最小长度必须为 8 至 64 的整数");
        }
    }
    /** 解析可选注册邀请码；留空表示关闭邀请码限制，非空时仅校验格式且绝不在报错中回显明文。 */
    public static String resolveRegisterInviteCode(Environment environment) {
        String raw = environment.getProperty(REGISTER_INVITE_CODE_PROPERTY);
        if (raw == null || raw.isBlank()) {
            raw = environment.getProperty("ZHKU_REGISTER_INVITE_CODE");
        }
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.strip();
        if (trimmed.length() > MAX_INVITE_CODE_LENGTH) {
            throw new IllegalArgumentException("查证注册邀请码长度不得超过 128 个字符");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (ch < 32 || ch == 127) {
                throw new IllegalArgumentException("查证注册邀请码不得包含控制字符");
            }
        }
        return trimmed;
    }
    @Bean AuthenticationProvider ruleCheckAuthenticationProvider(PreviewIdentityRepository repository,Clock clock) {
        return new PreviewSecurityConfiguration.Provider(repository,clock);
    }
    @Bean SecurityFilterChain ruleCheckSecurityFilterChain(HttpSecurity http,AuthenticationProvider ruleCheckAuthenticationProvider,
            PreviewIdentityRepository repository,ObjectMapper mapper,Environment environment) throws Exception {
        boolean cookieSecure=Boolean.parseBoolean(environment.getProperty("server.servlet.session.cookie.secure"));
        var persistent=new PersistentPreviewLogin(repository,cookieSecure);
        return PreviewSecurityConfiguration.buildChain(http,ruleCheckAuthenticationProvider,repository,mapper,PREFIX,COOKIE_NAME,false,true,persistent,cookieSecure);
    }
}
