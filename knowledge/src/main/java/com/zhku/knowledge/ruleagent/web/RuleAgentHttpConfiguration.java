package com.zhku.knowledge.ruleagent.web;

import com.zhku.knowledge.feedback.AnswerFeedbackRepository;
import com.zhku.knowledge.feedback.AnswerFeedbackService;
import com.zhku.knowledge.feedback.InMemoryAnswerFeedbackRepository;
import com.zhku.knowledge.feedback.JdbcAnswerFeedbackRepository;
import com.zhku.knowledge.ruleagent.BoundedVirtualTaskExecutor;
import com.zhku.knowledge.ruleagent.HybridOnlinePipelineConfig;
import com.zhku.knowledge.ruleagent.InMemoryRuleAgentTaskStateRepository;
import com.zhku.knowledge.ruleagent.InMemoryStudentRuleSessionRepository;
import com.zhku.knowledge.ruleagent.JdbcRuleAgentTaskStateRepository;
import com.zhku.knowledge.ruleagent.JdbcStudentRuleSessionRepository;
import com.zhku.knowledge.ruleagent.RuleAgentContract;
import com.zhku.knowledge.ruleagent.RuleAgentLeaseReaper;
import com.zhku.knowledge.ruleagent.RuleAgentQuotaRepository;
import com.zhku.knowledge.ruleagent.RuleAgentSessionEvidenceValidator;
import com.zhku.knowledge.ruleagent.RuleAgentTaskQuotaPolicy;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStore;
import com.zhku.knowledge.ruleagent.StudentRuleSessionRepository;
import com.zhku.knowledge.rulecheck.RuleCheckOriginalEvidenceService;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;

/** 显式开关且依赖外部提供真实Factory/原文端口；缺配置启动失败，不加载测试替身。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "zhku.rule-agent-http.enabled", havingValue = "true")
@Import({RuleAgentTaskController.class, StudentRuleSessionController.class, RuleAgentAnswerFeedbackController.class,
        RuleAgentQuotaConfiguration.class, RuleAgentOnlineHttpConfiguration.class,
        RuleAgentReviewedToolsConfiguration.class})
public class RuleAgentHttpConfiguration {
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "zhku.rule-agent-http.online-enabled", havingValue = "true")
    @Import(StudentContextController.class)
    static class StudentOptionsConfiguration {}

    @Bean(name = "ruleAgentHttpExecutor", destroyMethod = "shutdown")
    @ConditionalOnMissingBean(name = "ruleAgentHttpExecutor")
    ExecutorService ruleAgentExecutor(Environment environment) {
        int maxConcurrent = environment.getProperty(
                "zhku.rule-agent-http.max-concurrent-executions",
                Integer.class,
                BoundedVirtualTaskExecutor.DEFAULT_MAX_CONCURRENT);
        int maxQueued = environment.getProperty(
                "zhku.rule-agent-http.max-queued-executions",
                Integer.class,
                BoundedVirtualTaskExecutor.DEFAULT_MAX_QUEUED);
        return new BoundedVirtualTaskExecutor(maxConcurrent, maxQueued);
    }

    @Bean
    @ConditionalOnMissingBean(RuleAgentTaskStateRepository.class)
    RuleAgentTaskStateRepository ruleAgentTaskStateRepository(
            ObjectProvider<DataSource> dataSources,
            ObjectProvider<Flyway> flyways,
            ObjectProvider<PlatformTransactionManager> txManagers) {
        DataSource dataSource = dataSources.getIfAvailable();
        if (dataSource == null) {
            return new InMemoryRuleAgentTaskStateRepository();
        }
        // 确保规则库迁移在任务仓储启用前已完成，避免 V24 表尚未就绪。
        flyways.getIfAvailable();
        PlatformTransactionManager txManager = txManagers.getIfAvailable(() -> new DataSourceTransactionManager(dataSource));
        return new JdbcRuleAgentTaskStateRepository(dataSource, txManager);
    }

    @Bean
    @ConditionalOnMissingBean(StudentRuleSessionRepository.class)
    StudentRuleSessionRepository studentRuleSessionRepository(
            ObjectProvider<DataSource> dataSources,
            ObjectProvider<Flyway> flyways,
            ObjectProvider<PlatformTransactionManager> txManagers,
            RuleAgentTaskStateRepository taskStateRepository) {
        DataSource dataSource = dataSources.getIfAvailable();
        if (dataSource == null) {
            return new InMemoryStudentRuleSessionRepository(taskStateRepository);
        }
        // 复用规则库迁移顺序，确保持久化会话表 V38 已就绪。
        flyways.getIfAvailable();
        PlatformTransactionManager txManager = txManagers.getIfAvailable(() -> new DataSourceTransactionManager(dataSource));
        return new JdbcStudentRuleSessionRepository(dataSource, txManager);
    }

    @Bean
    @ConditionalOnMissingBean(RuleAgentSessionEvidenceValidator.class)
    RuleAgentSessionEvidenceValidator ruleAgentSessionEvidenceValidator(
            ObjectProvider<DataSource> dataSources,
            RuleAgentTaskController.OriginalReader originals,
            RuleCheckOriginalEvidenceService locator,
            Environment environment) {
        String defaultRevision = environment.getProperty(
                "zhku.rule-agent.online.default-reference-revision",
                HybridOnlinePipelineConfig.DEFAULT_REFERENCE_REVISION);
        DataSource dataSource = dataSources.getIfAvailable();
        RuleAgentSessionEvidenceValidator.LiveEvidenceReader reader = dataSource != null
                ? RuleAgentSessionEvidenceValidator.jdbcReader(dataSource)
                : (owner, taskId, proof) -> originals.read(owner, taskId, proof.originalToken())
                        .map(quote -> new RuleAgentSessionEvidenceValidator.LiveEvidence(
                                quote, quote.revision(), quote.revision()));
        return new RuleAgentSessionEvidenceValidator(reader, locator, defaultRevision);
    }

    @Bean
    @ConditionalOnMissingBean(RuleAgentTaskQuotaPolicy.class)
    RuleAgentTaskQuotaPolicy ruleAgentTaskQuotaPolicy(Environment environment) {
        boolean requireExplicit = environment.getProperty("zhku.rule-agent-http.online-enabled", Boolean.class, false)
                && !RuleAgentOnlineHttpConfiguration.MODE_LEGACY.equals(
                        environment.getProperty(RuleAgentOnlineHttpConfiguration.PIPELINE_MODE_PROPERTY,
                                RuleAgentOnlineHttpConfiguration.MODE_HYBRID));
        return RuleAgentTaskQuotaPolicy.fromEnvironment(environment, requireExplicit);
    }

    @Bean
    @ConditionalOnMissingBean(AnswerFeedbackRepository.class)
    AnswerFeedbackRepository answerFeedbackRepository(
            ObjectProvider<DataSource> dataSources, ObjectProvider<Flyway> flyways) {
        DataSource dataSource = dataSources.getIfAvailable();
        if (dataSource == null) {
            return new InMemoryAnswerFeedbackRepository();
        }
        // 复用规则库迁移的初始化顺序，保证 JDBC 反馈端口启用时 V33 已执行。
        flyways.getIfAvailable();
        return new JdbcAnswerFeedbackRepository(dataSource);
    }

    @Bean
    @ConditionalOnMissingBean(AnswerFeedbackService.class)
    AnswerFeedbackService answerFeedbackService(
            AnswerFeedbackRepository repository, ObjectProvider<Clock> clocks) {
        return new AnswerFeedbackService(repository, clocks.getIfAvailable(Clock::systemUTC));
    }

    @Bean(destroyMethod = "close")
    RuleAgentTaskStore ruleAgentTaskStore(
            @Qualifier("ruleAgentHttpExecutor") Executor executor,
            RuleAgentTaskStore.Factory factory,
            Clock clock,
            RuleAgentTaskStateRepository stateRepository,
            RuleAgentQuotaRepository quotaRepository,
            RuleAgentTaskQuotaPolicy quotaPolicy,
            Environment environment) {
        long leaseDurationMs = environment.getProperty("zhku.rule-agent-http.lease-duration-ms", Long.class, 120_000L);
        long maxRunMs = environment.getProperty("zhku.rule-agent-http.max-run-ms", Long.class,
                (long) RuleAgentContract.DEFAULT_BUDGET.maxRunMillis());
        int maxRetries = environment.getProperty("zhku.rule-agent-http.max-retries", Integer.class, 2);
        int reaperBatchSize = environment.getProperty("zhku.rule-agent-http.reaper-batch-size", Integer.class, 32);
        long orphanGraceMs = environment.getProperty(
                "zhku.rule-agent-http.orphan-queue-grace-ms",
                Long.class,
                RuleAgentTaskStateRepository.ReliabilityConfig.DEFAULT_ORPHAN_QUEUE_GRACE_PERIOD.toMillis());
        var reliability = new RuleAgentTaskStateRepository.ReliabilityConfig(
                Duration.ofMillis(leaseDurationMs), maxRetries, reaperBatchSize, Duration.ofMillis(orphanGraceMs));
        return new RuleAgentTaskStore(
                executor, factory, clock, RuleAgentTaskStore.DEFAULT_LIMITS, stateRepository, reliability,
                Duration.ofMillis(maxRunMs), quotaRepository, quotaPolicy);
    }

    @Bean(destroyMethod = "close")
    RuleAgentLeaseReaper ruleAgentLeaseReaper(RuleAgentTaskStore taskStore, Environment environment) {
        boolean enabled = environment.getProperty("zhku.rule-agent-http.reaper-enabled", Boolean.class, true);
        long intervalMs = environment.getProperty("zhku.rule-agent-http.reaper-interval-ms", Long.class, 15_000L);
        return new RuleAgentLeaseReaper(taskStore, enabled, intervalMs);
    }

    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    FilterRegistrationBean<RuleAgentTraceFilter> ruleAgentTraceFilter() {
        var registration = new FilterRegistrationBean<>(new RuleAgentTraceFilter());
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        registration.addUrlPatterns("/zhku/controlled-preview/v2/*");
        return registration;
    }
}
