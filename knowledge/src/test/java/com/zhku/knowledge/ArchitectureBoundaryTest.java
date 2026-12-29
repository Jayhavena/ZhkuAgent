package com.zhku.knowledge;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.properties.HasName;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.zhku.knowledge.ruleagent.DashScopeHttpTransport;
import org.junit.jupiter.api.Test;

/**
 * 基于 ArchUnit 的核心模块架构依赖边界守卫（仅在 test 作用域运行）。
 *
 * <p>为什么在 PR 中用自动化测试固化分层边界：
 * 避免后续需求演进时把 Web/Servlet 控制器、Spring JDBC 模板或具体 HTTP 实现
 * 反向耦合进纯运行时状态机、契约核验器或结构化检索核心，导致离线评测脱离数据库后失效。</p>
 */
class ArchitectureBoundaryTest {

    private static final JavaClasses PRODUCTION_CLASSES = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("com.zhku.knowledge", "com.zhku.agent.agent.runtime");

    @Test
    void runtimeModuleMustRemainPureFromFrameworksAndKnowledgeModule() {
        assertThat(PRODUCTION_CLASSES).isNotEmpty();
        noClasses()
                .that().resideInAPackage("com.zhku.agent.agent.runtime..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "org.springframework.web..",
                        "org.springframework.boot..",
                        "org.springframework.jdbc..",
                        "org.springframework.context..",
                        "org.springframework.security..",
                        "org.springframework.transaction..",
                        "org.springframework.stereotype..",
                        "jakarta.servlet..",
                        "java.sql..",
                        "javax.sql..",
                        "java.net.http..",
                        "com.fasterxml.jackson..",
                        "com.zhku.knowledge.."
                )
                .check(PRODUCTION_CLASSES);
    }

    @Test
    void contractAndCitationVerifierMustStayFreeOfWebJdbcAndHttp() {
        noClasses()
                .that().haveNameMatching(
                        "com\\.zhku\\.knowledge\\.ruleagent\\.(RuleAgentContract|DeterministicCitationVerifier)(\\$..*)?")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "..web..",
                        "com.zhku.knowledge.controlled..",
                        "jakarta.servlet..",
                        "org.springframework.jdbc..",
                        "java.sql..",
                        "javax.sql..",
                        "java.net.http.."
                )
                .check(PRODUCTION_CLASSES);
    }

    @Test
    void ruleAgentCoreMustNotDependOnWebControlledOrServlet() {
        noClasses()
                .that().resideInAPackage("com.zhku.knowledge.ruleagent")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "com.zhku.knowledge.ruleagent.web..",
                        "com.zhku.knowledge.controlled..",
                        "com.zhku.knowledge.web..",
                        "com.zhku.knowledge.rulecheck.web..",
                        "jakarta.servlet.."
                )
                .check(PRODUCTION_CLASSES);
    }

    @Test
    void studentEntryPointsMustNotDependOnOfflineEvaluation() {
        // 新增路由、补查与证据复核默认受检。只豁免同包已知的离线入口，不按 Cli/Eval 后缀放行。
        var online = JavaClass.Predicates.resideInAnyPackage(
                "com.zhku.knowledge.ruleagent..", "com.zhku.knowledge.rulecheck..",
                "com.zhku.knowledge.notice..", "com.zhku.knowledge.retrieval.structured..")
                .and(DescribedPredicate.not(HasName.Predicates.nameMatching(
                        "com\\.zhku\\.knowledge\\.ruleagent\\.((RuleAgentEvalBatchCli|RuleAgentTraceEvaluator|"
                                + "EvalBatchCase|EvalBatchRun|EvalCorpus|EvalScenario)(\\$.*)?|RuleAgentTraceInspectCli)")));
        assertThat(PRODUCTION_CLASSES.stream().filter(online).map(JavaClass::getName).toList())
                .contains("com.zhku.knowledge.notice.NoticeQuery",
                        "com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever",
                        "com.zhku.knowledge.ruleagent.HybridOnlineRuleAgentPipeline",
                        "com.zhku.knowledge.ruleagent.RuleAgentOnlineSupport")
                .doesNotContain("com.zhku.knowledge.ruleagent.RuleAgentEvalBatchCli");
        noClasses().that(online)
                .should().dependOnClassesThat().resideInAPackage("com.zhku.knowledge.eval..")
                .check(PRODUCTION_CLASSES);
    }

    @Test
    void onlinePipelineAndFactoryMustNotCoupleToWebOrJdbcRepositories() {
        noClasses()
                .that().haveNameMatching(
                        "com\\.zhku\\.knowledge\\.ruleagent\\.(HybridOnlineRuleAgentPipeline|HybridOnlineRuleAgentFactory)(\\$..*)?")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "..web..",
                        "com.zhku.knowledge.controlled..",
                        "jakarta.servlet..",
                        "org.springframework.jdbc..",
                        "javax.sql.."
                )
                .check(PRODUCTION_CLASSES);

        noClasses()
                .that().haveNameMatching(
                        "com\\.zhku\\.knowledge\\.ruleagent\\.(HybridOnlineRuleAgentPipeline|HybridOnlineRuleAgentFactory)(\\$..*)?")
                .should().dependOnClassesThat().haveNameMatching(
                        "com\\.zhku\\.knowledge\\.ruleagent\\.JdbcRuleAgent(TaskState|Quota)Repository(\\$..*)?")
                .check(PRODUCTION_CLASSES);
    }

    @Test
    void structuredRetrievalMustStayIsolatedFromWebAndOnlineOrchestration() {
        noClasses()
                .that().resideInAPackage("com.zhku.knowledge.retrieval..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "..web..",
                        "com.zhku.knowledge.controlled..",
                        "jakarta.servlet.."
                )
                .check(PRODUCTION_CLASSES);

        noClasses()
                .that().resideInAPackage("com.zhku.knowledge.retrieval..")
                .should().dependOnClassesThat().haveNameMatching(
                        "com\\.zhku\\.knowledge\\.ruleagent\\.(DashScopeHttpRuleChatClient|HybridOnlineRuleAgentPipeline|HybridOnlineRuleAgentFactory)(\\$..*)?")
                .check(PRODUCTION_CLASSES);
    }

    @Test
    void dashScopeHttpClientsMustRouteThroughSharedTransportWithoutWebOrJdbc() {
        classes()
                .that().haveNameMatching(
                        ".*\\.DashScopeHttp(EmbeddingClient|RulePassageReranker|RuleChatClient)")
                .should().dependOnClassesThat().haveFullyQualifiedName(DashScopeHttpTransport.class.getName())
                .check(PRODUCTION_CLASSES);

        noClasses()
                .that().haveNameMatching(
                        ".*\\.DashScopeHttp(EmbeddingClient|RulePassageReranker|RuleChatClient)(\\$..*)?")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "..web..",
                        "com.zhku.knowledge.controlled..",
                        "jakarta.servlet..",
                        "org.springframework.jdbc..",
                        "javax.sql.."
                )
                .check(PRODUCTION_CLASSES);
    }

    @Test
    void publicationAndPromptHelpersMustStayFreeOfHttpClientsAndJdbc() {
        noClasses()
                .that().haveNameMatching(
                        "com\\.zhku\\.knowledge\\.ruleagent\\.(RulePublicationGate|RulePublicationContract|RuleResultPublisher|EvidencePromptAssembler|EvidenceContextPacker)(\\$..*)?")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "..web..",
                        "com.zhku.knowledge.controlled..",
                        "jakarta.servlet..",
                        "org.springframework.jdbc..",
                        "javax.sql..",
                        "java.net.http.."
                )
                .check(PRODUCTION_CLASSES);

        noClasses()
                .that().haveNameMatching(
                        "com\\.zhku\\.knowledge\\.ruleagent\\.(RulePublicationGate|RulePublicationContract|RuleResultPublisher|EvidencePromptAssembler|EvidenceContextPacker)(\\$..*)?")
                .should().dependOnClassesThat().haveNameMatching(".*\\.DashScopeHttp.*")
                .check(PRODUCTION_CLASSES);
    }
}
