package com.zhku.knowledge.ruleagent.web;

import com.zhku.knowledge.ruleagent.InMemoryRuleAgentQuotaRepository;
import com.zhku.knowledge.ruleagent.JdbcRuleAgentQuotaRepository;
import com.zhku.knowledge.ruleagent.RuleAgentQuotaRepository;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * 持久化配额与频控仓储共享装配。
 *
 * <p>为什么独立抽出而不是内嵌在 {@link RuleAgentHttpConfiguration}：
 * 测试或精简上下文可能单独导入 {@link RuleAgentOnlineHttpConfiguration}，独立配置保证两种入口
 * 在有 {@link DataSource} 时统一先触发 Flyway {@code V34} 再装配 JDBC 仓储，无库单测则使用内存实现。</p>
 */
@Configuration(proxyBeanMethods = false)
public class RuleAgentQuotaConfiguration {

    @Bean
    @ConditionalOnMissingBean(RuleAgentQuotaRepository.class)
    RuleAgentQuotaRepository ruleAgentQuotaRepository(
            ObjectProvider<DataSource> dataSources,
            ObjectProvider<Flyway> flyways,
            ObjectProvider<PlatformTransactionManager> txManagers) {
        DataSource dataSource = dataSources.getIfAvailable();
        if (dataSource == null) {
            return new InMemoryRuleAgentQuotaRepository();
        }
        // 确保 V34 配额表在构造仓储及后续首次查询前已迁移就绪。
        flyways.getIfAvailable();
        PlatformTransactionManager txManager = txManagers.getIfAvailable(() -> new DataSourceTransactionManager(dataSource));
        return new JdbcRuleAgentQuotaRepository(dataSource, txManager);
    }
}
