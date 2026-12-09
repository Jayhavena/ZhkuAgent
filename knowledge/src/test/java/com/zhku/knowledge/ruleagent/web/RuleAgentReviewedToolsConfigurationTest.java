package com.zhku.knowledge.ruleagent.web;

import com.zhku.knowledge.testing.TestLayers;
import com.zhku.knowledge.retrieval.Reviewed2025ControlledCatalogue;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.*;
import java.time.Clock;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
/** 显式外部只读资料检查，不安装数据库、不创建模型客户端。 */
class RuleAgentReviewedToolsConfigurationTest {
    private static final String ISOLATED = "jdbc:postgresql://127.0.0.1:55621/zhkuagent_rulecheck_e2e";
    @Test void offByDefaultAndMissingDependenciesFailClosed(){
        var runner=new ApplicationContextRunner().withUserConfiguration(RuleAgentReviewedToolsConfiguration.class);
        runner.run(c->assertThat(c).doesNotHaveBean(RuleAgentTaskToolsRegistry.ToolFactory.class));
        runner.withPropertyValues("zhku.rule-agent-http.enabled=true","zhku.rule-agent-http.reviewed-tools-enabled=true").run(c->assertThat(c).hasFailed());
    }
    @Test void assetsRequireExplicitAbsoluteRoot(){
        assertThatThrownBy(()->new RuleAgentReviewedToolsConfiguration.Assets(Path.of("."))).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void reviewedOriginalsAcceptBothActualTargetsWithoutBorrowing() throws Exception {
        var configuration = new RuleAgentReviewedToolsConfiguration();
        var catalogue = mock(Reviewed2025ControlledCatalogue.class);
        when(catalogue.settings()).thenReturn(new com.zhku.knowledge.rulecheck.RuleCheckRuntimeSettings("test", "cut", "scope", "2025.9.2", 20, 5));
        var direct = mock(DriverManagerDataSource.class);
        when(direct.getUrl()).thenReturn(ISOLATED);
        try (var pool = new HikariDataSource()) {
            pool.setJdbcUrl(ISOLATED);
            assertThat(configuration.ruleAgentReviewedOriginals(catalogue, pool)).isNotNull();
            assertThat(pool.getHikariPoolMXBean()).isNull();
        }
        assertThat(configuration.ruleAgentReviewedOriginals(catalogue, direct)).isNotNull();
        verify(direct, never()).getConnection();
    }
    @Test void rejectsUnsafeOrDecorativePoolTargetsBeforeBorrowing() {
        var configuration = new RuleAgentReviewedToolsConfiguration();
        var catalogue = mock(Reviewed2025ControlledCatalogue.class);
        try (var pool = new HikariDataSource()) {
            for (var unsafe : List.of(ISOLATED.replace(":55621", ":54329"), ISOLATED.replace(":55621", ":65536"),
                    ISOLATED.replace("127.0.0.1", "localhost"), ISOLATED.replace("zhkuagent_rulecheck_e2e", "other"),
                    ISOLATED + "?password=do-not-echo")) {
                pool.setJdbcUrl(unsafe);
                assertThatThrownBy(() -> configuration.ruleAgentReviewedOriginals(catalogue, pool))
                        .isInstanceOf(IllegalArgumentException.class).hasMessageNotContaining("do-not-echo");
            }
            var backingSource = mock(DataSource.class);
            pool.setJdbcUrl(ISOLATED);
            pool.setDataSource(backingSource);
            assertThatThrownBy(() -> configuration.ruleAgentReviewedOriginals(catalogue, pool))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage("连接池必须使用专用JDBC目标");
            verifyNoInteractions(backingSource);
            pool.setDataSource(null);
            pool.setDataSourceClassName("org.postgresql.ds.PGSimpleDataSource");
            assertThatThrownBy(() -> configuration.ruleAgentReviewedOriginals(catalogue, pool))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage("连接池必须使用专用JDBC目标");
            assertThat(pool.getHikariPoolMXBean()).isNull();
        }
        verifyNoInteractions(catalogue);
    }
    @Tag(TestLayers.EXTERNAL_ASSET)
    @Test void externalQualificationAndConfiguredToolCreationDoNotConnect()throws Exception{
        String configured=System.getProperty("zhku.t06.reviewedRoot");Assumptions.assumeTrue(configured!=null,"仅显式只读外部资料路径才执行资格检查");
        Path root=Path.of(configured);var assets=new RuleAgentReviewedToolsConfiguration.Assets(root);assets.qualify();
        try(var catalogue=new Reviewed2025ControlledCatalogue(root)){
            var db=spy(new HikariDataSource());db.setJdbcUrl(ISOLATED);
            new ApplicationContextRunner().withUserConfiguration(RuleAgentReviewedToolsConfiguration.class)
                .withBean(Clock.class,Clock::systemUTC).withBean(javax.sql.DataSource.class,()->db)
                .withBean(Reviewed2025ControlledCatalogue.class,()->catalogue).withBean(RuleAgentReviewedToolsConfiguration.Assets.class,()->assets)
                .withPropertyValues("zhku.rule-agent-http.enabled=true","zhku.rule-agent-http.reviewed-tools-enabled=true")
                .run(c->{assertThat(c).hasNotFailed();var tools=c.getBean(RuleAgentTaskToolsRegistry.ToolFactory.class).create(new com.zhku.knowledge.ruleagent.RuleAgentContract.Owner(java.util.UUID.randomUUID(),java.util.UUID.randomUUID()),java.util.UUID.randomUUID());assertThat(tools).isNotNull();assertThat(c.getBean(com.zhku.knowledge.rulecheck.RuleCheckOriginalEvidenceService.class)).isNotNull();});
            verify(db,never()).getConnection();
        }
    }
}
