package com.zhku.knowledge.controlled;

import com.zhku.knowledge.ruleagent.*;
import com.zhku.knowledge.ruleagent.demo.RuleAgentSimulatedDemoFactory;
import com.zhku.knowledge.ruleagent.web.*;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;

/** 持久身份宿主的显式任务装配；模式互斥，在线缺配置时绝不回退工程模拟。 */
@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(name="zhku.persistent-student.enabled",havingValue="true")
@Import({PersistentStudentRuntimeController.class,RuleAgentControlledLaunchConfiguration.class,PersistentStudentTaskConfiguration.Simulated.class,
        PersistentStudentTaskConfiguration.Online.class})
public class PersistentStudentTaskConfiguration {
    @Bean
    @ConditionalOnProperty(name="zhku.rule-agent-http.reviewed-tools-enabled",havingValue="true")
    RuleAgentReviewedToolsConfiguration.Assets persistentStudentAssets(Environment env) {
        return new RuleAgentReviewedToolsConfiguration.Assets(Path.of(env.getRequiredProperty("zhku.rule-check-preview.repository-root")));
    }
    @Configuration(proxyBeanMethods=false)
    @ConditionalOnProperty(name=RuleAgentControlledLaunchConfiguration.MODE_PROPERTY,havingValue="SIMULATED")
    static class Simulated {
        @Bean(destroyMethod="close") RuleAgentTaskToolsRegistry persistentStudentRegistry(RuleAgentTaskToolsRegistry.ToolFactory tools,Clock clock) {
            return new RuleAgentTaskToolsRegistry(tools,clock,RuleAgentTaskStore.DEFAULT_LIMITS.maxTasks());
        }
        @Bean(name=RuleAgentControlledLaunchConfiguration.SIMULATED_EXECUTOR_BEAN)
        RuleAgentSimulatedDemoFactory persistentStudentSimulation(RuleAgentTaskToolsRegistry registry,Clock clock) {
            return new RuleAgentSimulatedDemoFactory(registry,clock);
        }
    }
    @Configuration(proxyBeanMethods=false)
    @ConditionalOnProperty(name=RuleAgentControlledLaunchConfiguration.MODE_PROPERTY,havingValue="ONLINE")
    static class Online {
        /** 默认在线混合管线分支：由 {@link RuleAgentOnlineHttpConfiguration} 统一装配 {@link HybridOnlineRuleAgentFactory}，不强绑旧版授权额度环境变量。 */
        @Configuration(proxyBeanMethods=false)
        @ConditionalOnProperty(
                prefix="zhku.rule-agent.online",
                name="pipeline-mode",
                havingValue=RuleAgentOnlineHttpConfiguration.MODE_HYBRID,
                matchIfMissing=true)
        static class Hybrid {
            @Bean
            @ConditionalOnMissingBean(HybridOnlinePipelineConfig.class)
            HybridOnlinePipelineConfig persistentStudentHybridPipelineConfig(Environment environment) {
                // 透传 Environment，避免默认 Bean 吞掉 zhku.rule-agent.online.* 检索/重排/预算覆盖项。
                return RuleAgentOnlineHttpConfiguration.resolvePipelineConfig(environment);
            }
        }

        /** 显式切换 {@code zhku.rule-agent.online.pipeline-mode=legacy} 时保留旧版供应商配置与额度校验，支持无缝回退。 */
        @Configuration(proxyBeanMethods=false)
        @ConditionalOnProperty(
                prefix="zhku.rule-agent.online",
                name="pipeline-mode",
                havingValue=RuleAgentOnlineHttpConfiguration.MODE_LEGACY,
                matchIfMissing=false)
        static class Legacy {
            @Bean RuleAgentOnlineHttpConfiguration.Options persistentStudentOnlineOptions() {
                Map<String,String> env=System.getenv();
                var settings=RuleAgentProvider.Settings.environment(env);
                int allowance=Integer.parseInt(env.getOrDefault("ZHKU_RULE_AGENT_CALL_ALLOWANCE","0"));
                // 仅保存白名单用量元数据，不保存请求/响应正文或密钥；额度归宿主，澄清不能重新领额度。
                var log=org.slf4j.LoggerFactory.getLogger(PersistentStudentTaskConfiguration.class);
                return new RuleAgentOnlineHttpConfiguration.Options(settings,()->System.getenv("DASHSCOPE_API_KEY"),
                    trace->log.info("STUDENT_PROVIDER taskId={} runId={} purpose={} phase={} status={} reason={} inputTokens={} outputTokens={}",
                        trace.taskId(),trace.runId(),trace.purpose(),trace.phase(),trace.status(),trace.reason(),trace.inputTokens(),trace.outputTokens()),allowance);
            }
        }
    }
}
