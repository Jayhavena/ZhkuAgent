package com.zhku.knowledge.controlled;

import com.zhku.knowledge.retrieval.structured.RuleRetrievalPort;
import com.zhku.knowledge.ruleagent.DashScopeChatConfig;
import com.zhku.knowledge.ruleagent.HybridOnlineRuleAgentFactory;
import com.zhku.knowledge.ruleagent.RuleAgentOnlineFactory;
import com.zhku.knowledge.ruleagent.RuleAgentProviderCallBudget;
import com.zhku.knowledge.ruleagent.RuleChatClient;
import com.zhku.knowledge.ruleagent.demo.RuleAgentSimulatedDemoFactory;
import com.zhku.knowledge.ruleagent.web.RuleAgentOnlineHttpConfiguration;
import com.zhku.knowledge.ruleagent.web.RuleAgentTaskController;
import com.zhku.knowledge.ruleagent.web.RuleAgentTaskToolsRegistry;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import static org.assertj.core.api.Assertions.*;

/** 无数据库/模型；真实安全链与路由访问另由打包宿主HTTP验收。 */
class PersistentStudentTaskConfigurationTest {
    @Test @org.junit.jupiter.api.Timeout(40)
    void onlineAssemblyWithSyntheticProcessEnvironmentCreatesOnlyOnlineFactory(@org.junit.jupiter.api.io.TempDir Path temporary) throws Exception {
        // 用隔离子进程测试真实System.getenv路径，避免修改父进程环境或碰到本机供应商密钥。
        var output=temporary.resolve("assembly.log");
        String executable=System.getProperty("os.name").startsWith("Windows")?"java.exe":"java";
        var process=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin",executable).toString(),
            "-cp",System.getProperty("surefire.test.class.path",System.getProperty("java.class.path")),
            OnlineAssemblyChild.class.getName()).redirectErrorStream(true).redirectOutput(output.toFile());
        var env=process.environment();
        env.keySet().removeIf(k->k.startsWith("ZHKU_")||k.equals("DASHSCOPE_API_KEY")||k.equals("POSTGRES_PASSWORD")
            ||k.equals("JAVA_TOOL_OPTIONS")||k.equals("JDK_JAVA_OPTIONS")||k.equals("_JAVA_OPTIONS"));
        env.put("ZHKU_RULE_AGENT_MODE","ONLINE");env.put("DASHSCOPE_API_KEY","SYNTHETIC_NO_NETWORK_KEY");
        env.put("ZHKU_RULE_AGENT_AUTHORIZATION_ID","ASSEMBLY_ONLY_NOT_AUTHORIZED");env.put("ZHKU_RULE_AGENT_CALL_ALLOWANCE","10");
        var child=process.start();
        try {assertThat(child.waitFor(30,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(child.exitValue()).withFailMessage("ONLINE assembly child failed: %s",java.nio.file.Files.readString(output)).isZero();
            assertThat(java.nio.file.Files.readString(output)).contains("ONLINE_ASSEMBLY_OK calls=0 tools=0");
        } finally {if(child.isAlive()){child.destroyForcibly();child.waitFor(5,java.util.concurrent.TimeUnit.SECONDS);}}
    }
    public static final class OnlineAssemblyChild {
        public static void main(String[] args) {
            new PersistentStudentTaskConfigurationTest().runner()
                .withUserConfiguration(com.zhku.knowledge.ruleagent.web.RuleAgentOnlineHttpConfiguration.class)
                .withPropertyValues("zhku.persistent-student.enabled=true","zhku.rule-agent-http.enabled=true",
                    "zhku.rule-agent-http.online-enabled=true","zhku.rule-agent-launch.enabled=true","zhku.rule-agent-launch.executor=ONLINE",
                    RuleAgentOnlineHttpConfiguration.PIPELINE_MODE_PROPERTY+"="+RuleAgentOnlineHttpConfiguration.MODE_LEGACY)
                .run(c->{assertThat(c).hasNotFailed();assertThat(c).hasSingleBean(RuleAgentOnlineFactory.class);
                    assertThat(c).doesNotHaveBean(HybridOnlineRuleAgentFactory.class);
                    assertThat(c).hasSingleBean(RuleAgentTaskToolsRegistry.class);assertThat(c).doesNotHaveBean(RuleAgentSimulatedDemoFactory.class);
                    var factory=c.getBean(RuleAgentOnlineFactory.class);assertThat(factory.remainingCalls()).isEqualTo(10);
                    assertThat(factory.resourcesClosed()).isTrue();
                    assertThat(c.getBean(PersistentStudentRuntimeController.class).runtime().getBody().mode()).isEqualTo("ONLINE");
                    var options=c.getBean(com.zhku.knowledge.ruleagent.web.RuleAgentOnlineHttpConfiguration.Options.class);
                    assertThat(options.settings().model()).isEqualTo(com.zhku.knowledge.ruleagent.RuleAgentProvider.MODEL);
                    assertThat(options.settings().authorizationId()).isEqualTo("ASSEMBLY_ONLY_NOT_AUTHORIZED");
                    assertThat(options.allowance()).isEqualTo(10);
                });
            System.out.println("ONLINE_ASSEMBLY_OK calls=0 tools=0");
        }
    }
    @Test void onlineDefaultHybridAssemblyCreatesOnlyHybridFactoryWithoutLegacyOptions() {
        runner()
            .withUserConfiguration(RuleAgentOnlineHttpConfiguration.class)
            .withBean(RuleRetrievalPort.class, () -> req -> { throw new AssertionError("装配期不得调用检索"); })
            .withBean(RuleChatClient.class, () -> new RuleChatClient() {
                @Override public ChatResponse complete(ChatRequest request) {
                    throw new AssertionError("装配期不得调用模型");
                }
                @Override public String model() {
                    return DashScopeChatConfig.DEFAULT_MODEL;
                }
            })
            .withPropertyValues(
                "zhku.persistent-student.enabled=true",
                "zhku.rule-agent-http.enabled=true",
                "zhku.rule-agent-http.online-enabled=true",
                "zhku.rule-agent-launch.enabled=true",
                "zhku.rule-agent-launch.executor=ONLINE",
                "zhku.rule-agent.quota.daily-provider-calls=20",
                "zhku.rule-agent.quota.actor-daily-tasks=20",
                "zhku.rule-agent.quota.actor-window-tasks=10")
            .run(c -> {
                assertThat(c).hasNotFailed();
                assertThat(c).hasSingleBean(HybridOnlineRuleAgentFactory.class);
                assertThat(c).doesNotHaveBean(RuleAgentOnlineFactory.class);
                assertThat(c).doesNotHaveBean(RuleAgentSimulatedDemoFactory.class);
                assertThat(c).doesNotHaveBean(RuleAgentOnlineHttpConfiguration.Options.class);
                assertThat(c).hasSingleBean(RuleAgentTaskController.OriginalReader.class);
                assertThat(c.getBean(PersistentStudentRuntimeController.class).runtime().getBody().mode()).isEqualTo("ONLINE");
            });
    }
    ApplicationContextRunner runner() {
        return new ApplicationContextRunner().withUserConfiguration(PersistentStudentTaskConfiguration.class)
            .withBean(Clock.class,Clock::systemUTC)
            .withBean(RuleAgentTaskToolsRegistry.ToolFactory.class,()->(owner,task)->{throw new AssertionError("不应打开工具");})
            .withPropertyValues("zhku.rule-check-preview.repository-root="+Path.of("..").toAbsolutePath().normalize());
    }
    @Test void disabledConfigurationDoesNotInstallFactoriesOrRuntimeEndpoint() {
        runner().run(c->{assertThat(c).hasNotFailed();assertThat(c).doesNotHaveBean(RuleAgentSimulatedDemoFactory.class);
            assertThat(c).doesNotHaveBean(PersistentStudentRuntimeController.class);});
    }
    @Test void runtimeControllerConditionKeepsLegacyConfigurationOff() {
        new ApplicationContextRunner().withUserConfiguration(PersistentStudentRuntimeController.class)
            .run(c->{assertThat(c).hasNotFailed();assertThat(c).doesNotHaveBean(PersistentStudentRuntimeController.class);});
    }
    @Test void explicitSimulationHasOneRuntimeControllerAndNoOnlineFactory() {
        runner().withPropertyValues("zhku.persistent-student.enabled=true","zhku.rule-agent-http.enabled=true",
            "zhku.rule-agent-launch.enabled=true","zhku.rule-agent-launch.executor=SIMULATED").run(c->{
            assertThat(c).hasNotFailed();assertThat(c.getBeansOfType(PersistentStudentRuntimeController.class)).hasSize(1);
            assertThat(c).hasSingleBean(RuleAgentSimulatedDemoFactory.class);assertThat(c).doesNotHaveBean(RuleAgentOnlineFactory.class);
            assertThat(c.getBean(PersistentStudentRuntimeController.class).runtime().getBody().mode()).isEqualTo("SIMULATED");
        });
    }
    @Test void onlineCannotFallBackToSimulationWhenProviderAssemblyIsAbsent() {
        runner().withPropertyValues("zhku.persistent-student.enabled=true","zhku.rule-agent-http.enabled=true",
            "zhku.rule-agent-launch.enabled=true","zhku.rule-agent-launch.executor=ONLINE").run(c->assertThat(c).hasFailed());
    }

    @Test void onlineHybridStartupFailsFastWithoutExplicitQuotasOrWithZeroQuota() {
        // 缺少供应商日调用额度或缺少单用户日配额/频控时必须启动即报错，绝不静默放行 unlimited()。
        stubOnlineAssembly()
            .withPropertyValues(
                RuleAgentOnlineHttpConfiguration.PIPELINE_MODE_PROPERTY + "=" + RuleAgentOnlineHttpConfiguration.MODE_HYBRID,
                "zhku.rule-agent.quota.actor-daily-tasks=20",
                "zhku.rule-agent.quota.actor-window-tasks=10")
            .run(c -> assertThat(c).hasFailed());

        stubOnlineAssembly()
            .withPropertyValues(
                RuleAgentOnlineHttpConfiguration.PIPELINE_MODE_PROPERTY + "=" + RuleAgentOnlineHttpConfiguration.MODE_HYBRID,
                "zhku.rule-agent.quota.daily-provider-calls=0",
                "zhku.rule-agent.quota.actor-daily-tasks=20",
                "zhku.rule-agent.quota.actor-window-tasks=10")
            .run(c -> assertThat(c).hasFailed());

        stubOnlineAssembly()
            .withPropertyValues(
                RuleAgentOnlineHttpConfiguration.PIPELINE_MODE_PROPERTY + "=" + RuleAgentOnlineHttpConfiguration.MODE_HYBRID,
                "zhku.rule-agent.quota.daily-provider-calls=20")
            .run(c -> assertThat(c).hasFailed());
    }

    @Test void hybridModeWiresSingleSharedBoundedCallBudgetIntoFactory() {
        stubOnlineAssembly()
            .withPropertyValues(
                RuleAgentOnlineHttpConfiguration.PIPELINE_MODE_PROPERTY + "=" + RuleAgentOnlineHttpConfiguration.MODE_HYBRID,
                "zhku.rule-agent.online.call-allowance=6",
                "zhku.rule-agent.quota.actor-daily-tasks=20",
                "zhku.rule-agent.quota.actor-window-tasks=10")
            .run(c -> {
                assertThat(c).hasNotFailed();
                assertThat(c).hasSingleBean(RuleAgentProviderCallBudget.class);
                RuleAgentProviderCallBudget budget = c.getBean(RuleAgentProviderCallBudget.class);
                // 三个 HTTP 客户端必须共用同一个应用级额度，避免重试与备用模型各自再拿一份额度。
                assertThat(budget.snapshot().bounded()).isTrue();
                assertThat(budget.snapshot().limit()).isEqualTo(6);
                assertThat(c.getBean(HybridOnlineRuleAgentFactory.class).callBudget()).isSameAs(budget);
            });
    }

    @Test void callAllowanceEnvironmentParsingHonorsEnvVarAndRejectsMissingOrNonPositive() {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("p1a-test",
            Map.of("ZHKU_RULE_AGENT_CALL_ALLOWANCE", "6")));
        RuleAgentProviderCallBudget fromEnv = RuleAgentProviderCallBudget.fromEnvironment(env);
        assertThat(fromEnv.snapshot().bounded()).isTrue();
        assertThat(fromEnv.snapshot().limit()).isEqualTo(6);

        // 显式属性优先于兼容环境变量，避免宿主同时配置两份额度时行为不确定。
        StandardEnvironment precedence = new StandardEnvironment();
        precedence.getPropertySources().addFirst(new MapPropertySource("p1a-precedence",
            Map.of("zhku.rule-agent.online.call-allowance", "3", "ZHKU_RULE_AGENT_CALL_ALLOWANCE", "6")));
        assertThat(RuleAgentProviderCallBudget.fromEnvironment(precedence).snapshot().limit()).isEqualTo(3);

        StandardEnvironment missing = new StandardEnvironment();
        assertThatThrownBy(() -> RuleAgentProviderCallBudget.fromEnvironment(missing))
            .isInstanceOf(IllegalArgumentException.class);

        StandardEnvironment zero = new StandardEnvironment();
        zero.getPropertySources().addFirst(new MapPropertySource("p1a-zero",
            Map.of("ZHKU_RULE_AGENT_CALL_ALLOWANCE", "0")));
        assertThatThrownBy(() -> RuleAgentProviderCallBudget.fromEnvironment(zero))
            .isInstanceOf(IllegalArgumentException.class);

        StandardEnvironment negative = new StandardEnvironment();
        negative.getPropertySources().addFirst(new MapPropertySource("p1a-negative",
            Map.of("ZHKU_RULE_AGENT_CALL_ALLOWANCE", "-1")));
        assertThatThrownBy(() -> RuleAgentProviderCallBudget.fromEnvironment(negative))
            .isInstanceOf(IllegalArgumentException.class);

        // Hybrid 分支同样只读取环境变量名，不接触真实密钥；仅验证额度 Bean 的装配结果。
        stubOnlineAssembly()
            .withPropertyValues(
                RuleAgentOnlineHttpConfiguration.PIPELINE_MODE_PROPERTY + "=" + RuleAgentOnlineHttpConfiguration.MODE_HYBRID,
                "ZHKU_RULE_AGENT_CALL_ALLOWANCE=6",
                "ZHKU_RULE_AGENT_ACTOR_DAILY_TASKS=20",
                "ZHKU_RULE_AGENT_ACTOR_WINDOW_TASKS=10")
            .run(c -> {
                assertThat(c).hasNotFailed();
                RuleAgentProviderCallBudget budget = c.getBean(RuleAgentProviderCallBudget.class);
                assertThat(budget.snapshot().bounded()).isTrue();
                assertThat(budget.snapshot().limit()).isEqualTo(6);
                assertThat(c.getBean(HybridOnlineRuleAgentFactory.class).callBudget()).isSameAs(budget);
            });
    }

    ApplicationContextRunner stubOnlineAssembly() {
        return runner()
            .withUserConfiguration(RuleAgentOnlineHttpConfiguration.class)
            .withBean(RuleRetrievalPort.class, () -> req -> { throw new AssertionError("装配期不得调用检索"); })
            .withBean(RuleChatClient.class, () -> new RuleChatClient() {
                @Override public ChatResponse complete(ChatRequest request) {
                    throw new AssertionError("装配期不得调用模型");
                }
                @Override public String model() {
                    return DashScopeChatConfig.DEFAULT_MODEL;
                }
            })
            .withPropertyValues(
                "zhku.persistent-student.enabled=true",
                "zhku.rule-agent-http.enabled=true",
                "zhku.rule-agent-http.online-enabled=true",
                "zhku.rule-agent-launch.enabled=true",
                "zhku.rule-agent-launch.executor=ONLINE");
    }
}
