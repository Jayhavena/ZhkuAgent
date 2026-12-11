package com.zhku.knowledge.rulecheck.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhku.knowledge.security.PreviewIdentityRepository;
import com.zhku.knowledge.security.RuleCheckPreviewSecurityConfiguration;
import java.time.Clock;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Deploy-S2 注册策略、可选邀请码与可配置最小密码长度离线测试。
 */
class RuleCheckRegisterPolicyAndInviteCodeTest {

    private static final String PREFIX = RuleCheckPreviewSecurityConfiguration.PREFIX;
    private static final String[] BASE_SETTINGS = {
            "zhku.rule-check-preview.enabled=true",
            "server.address=127.0.0.1",
            "server.servlet.context-path=/api",
            "server.servlet.session.timeout=15m",
            "server.servlet.session.persistent=false",
            "server.servlet.session.tracking-modes=cookie",
            "server.servlet.session.cookie.name=ZHKU_RULE_CHECK_SESSION",
            "server.servlet.session.cookie.path=/api/zhku/controlled-preview/v2",
            "server.servlet.session.cookie.http-only=true",
            "server.servlet.session.cookie.secure=false",
            "server.servlet.session.cookie.same-site=strict"
    };

    @Test
    void defaultsKeepNoInviteCodeAndMinPasswordLength16() {
        runWithH2(new String[0], (mvc, repo) -> {
            mvc.perform(get(PREFIX + "/auth/register-policy"))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.inviteCodeRequired").value(false))
                    .andExpect(jsonPath("$.minPasswordLength").value(16));

            // 15 位密码仍应被默认 16 位策略拒绝。
            mvc.perform(post(PREFIX + "/auth/register")
                            .contentType("application/json")
                            .content("""
                                    {"username":"student-default","password":"short-pass-15ch","confirmPassword":"short-pass-15ch"}
                                    """)
                            .with(csrf()))
                    .andExpect(status().isBadRequest())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.code").value("INVALID_INPUT"));

            // 16 位密码在未启用邀请码时无需 inviteCode 即可注册成功。
            mvc.perform(post(PREFIX + "/auth/register")
                            .contentType("application/json")
                            .content("""
                                    {"username":"student-default","password":"valid-pass-16chr","confirmPassword":"valid-pass-16chr"}
                                    """)
                            .with(csrf()))
                    .andExpect(status().isCreated())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.username").value("student-default"));
        });
    }

    @Test
    void inviteCodeRejectsMissingOrWrongWith403WithoutLeakingSecretAndAllowsMatch() {
        String secretInvite = "zhku-pilot-invite-2026";
        runWithH2(new String[]{
                RuleCheckPreviewSecurityConfiguration.REGISTER_INVITE_CODE_PROPERTY + "=" + secretInvite
        }, (mvc, repo) -> {
            mvc.perform(get(PREFIX + "/auth/register-policy"))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.inviteCodeRequired").value(true))
                    .andExpect(jsonPath("$.minPasswordLength").value(16))
                    .andExpect(content().string(not(containsString(secretInvite))));

            // 缺少 inviteCode 返回 403 INVALID_INVITE_CODE。
            mvc.perform(post(PREFIX + "/auth/register")
                            .contentType("application/json")
                            .content("""
                                    {"username":"student-a","password":"valid-pass-16chr","confirmPassword":"valid-pass-16chr"}
                                    """)
                            .with(csrf()))
                    .andExpect(status().isForbidden())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.code").value("INVALID_INVITE_CODE"))
                    .andExpect(content().string(not(containsString(secretInvite))));

            // 错误 inviteCode 返回 403 INVALID_INVITE_CODE。
            mvc.perform(post(PREFIX + "/auth/register")
                            .contentType("application/json")
                            .content("""
                                    {"username":"student-a","password":"valid-pass-16chr","confirmPassword":"valid-pass-16chr","inviteCode":"wrong-code"}
                                    """)
                            .with(csrf()))
                    .andExpect(status().isForbidden())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.code").value("INVALID_INVITE_CODE"))
                    .andExpect(content().string(not(containsString(secretInvite))));

            // 匹配 inviteCode（允许首尾空白裁剪）返回 201。
            mvc.perform(post(PREFIX + "/auth/register")
                            .contentType("application/json")
                            .content("""
                                    {"username":"student-a","password":"valid-pass-16chr","confirmPassword":"valid-pass-16chr","inviteCode":" zhku-pilot-invite-2026 "}
                                    """)
                            .with(csrf()))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.username").value("student-a"));
        });
    }

    @Test
    void configurableMinPasswordLength8Allows8CharsAndRejects7Chars() {
        runWithH2(new String[]{
                RuleCheckPreviewSecurityConfiguration.MIN_PASSWORD_LENGTH_PROPERTY + "=8"
        }, (mvc, repo) -> {
            assertThat(repo.minPasswordLength()).isEqualTo(8);
            mvc.perform(get(PREFIX + "/auth/register-policy"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.inviteCodeRequired").value(false))
                    .andExpect(jsonPath("$.minPasswordLength").value(8));

            // 7 位密码拒绝。
            mvc.perform(post(PREFIX + "/auth/register")
                            .contentType("application/json")
                            .content("""
                                    {"username":"student-8ch","password":"abc1234","confirmPassword":"abc1234"}
                                    """)
                            .with(csrf()))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_INPUT"));

            // 8 位密码放行并持久化成功。
            mvc.perform(post(PREFIX + "/auth/register")
                            .contentType("application/json")
                            .content("""
                                    {"username":"student-8ch","password":"abc12345","confirmPassword":"abc12345"}
                                    """)
                            .with(csrf()))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.username").value("student-8ch"));
        });
    }

    @Test
    void invalidMinPasswordLengthAndInviteCodeFailFast() {
        for (String invalid : new String[]{"7", "65", "0", "-1", "abc"}) {
            MockEnvironment env = baseValidEnv()
                    .withProperty(RuleCheckPreviewSecurityConfiguration.MIN_PASSWORD_LENGTH_PROPERTY, invalid);
            assertThatThrownBy(() -> RuleCheckPreviewSecurityConfiguration.validateEnvironment(env))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("8 至 64");
        }
        MockEnvironment tooLongInvite = baseValidEnv()
                .withProperty(RuleCheckPreviewSecurityConfiguration.REGISTER_INVITE_CODE_PROPERTY, "a".repeat(129));
        assertThatThrownBy(() -> RuleCheckPreviewSecurityConfiguration.validateEnvironment(tooLongInvite))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("128");

        DataSource ds = createH2DataSource();
        assertThatThrownBy(() -> new PreviewIdentityRepository(ds, 7))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("8..64");
        assertThatThrownBy(() -> new PreviewIdentityRepository(ds, 65))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("8..64");
    }

    private static MockEnvironment baseValidEnv() {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("zhku-rule-check-preview");
        for (String pair : BASE_SETTINGS) {
            int eq = pair.indexOf('=');
            env.setProperty(pair.substring(0, eq), pair.substring(eq + 1));
        }
        return env;
    }

    private static DataSource createH2DataSource() {
        String dbName = "zhku_reg_policy_" + UUID.randomUUID().toString().replace("-", "");
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
                "sa",
                "");
        new JdbcTemplate(ds).execute("""
                CREATE TABLE preview_identity (
                    user_id UUID PRIMARY KEY,
                    login_name VARCHAR(32) NOT NULL UNIQUE,
                    password_hash VARCHAR(60) NOT NULL,
                    role VARCHAR(16) NOT NULL,
                    enabled BOOLEAN NOT NULL DEFAULT TRUE,
                    auth_revision BIGINT NOT NULL DEFAULT 0,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """);
        return ds;
    }

    private static void runWithH2(String[] extraProperties, Check check) {
        String[] allProps = new String[BASE_SETTINGS.length + extraProperties.length];
        System.arraycopy(BASE_SETTINGS, 0, allProps, 0, BASE_SETTINGS.length);
        System.arraycopy(extraProperties, 0, allProps, BASE_SETTINGS.length, extraProperties.length);
        new WebApplicationContextRunner()
                .withUserConfiguration(TestApp.class, RuleCheckPreviewSecurityConfiguration.class, RuleCheckAuthController.class)
                .withPropertyValues(allProps)
                .withInitializer(ctx -> ctx.getEnvironment().setActiveProfiles("zhku-rule-check-preview"))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
                    check.verify(mvc, context.getBean(PreviewIdentityRepository.class));
                });
    }

    @FunctionalInterface
    interface Check {
        void verify(MockMvc mvc, PreviewIdentityRepository repository) throws Exception;
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    static class TestApp {
        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper().findAndRegisterModules();
        }

        @Bean
        Clock clock() {
            return Clock.systemUTC();
        }

        @Bean(destroyMethod = "close")
        PreviewIdentityRepository previewIdentityRepository(Environment environment) {
            return new PreviewIdentityRepository(
                    createH2DataSource(),
                    RuleCheckPreviewSecurityConfiguration.resolveMinPasswordLength(environment));
        }
    }
}
