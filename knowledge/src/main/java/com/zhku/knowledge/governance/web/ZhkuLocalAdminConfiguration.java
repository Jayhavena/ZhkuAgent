package com.zhku.knowledge.governance.web;

import com.zhku.knowledge.governance.AnonymousTelemetryAggregateQueryService;
import com.zhku.knowledge.governance.CandidateReviewService;
import com.zhku.knowledge.governance.JdbcKnowledgeGovernanceRepository;
import com.zhku.knowledge.governance.KnowledgeGovernancePublisher;
import com.zhku.knowledge.governance.KnowledgeGovernanceRepository;
import com.zhku.knowledge.governance.KnowledgeSubmissionService;
import com.zhku.knowledge.governance.LocalKnowledgeFileStore;
import com.zhku.knowledge.feedback.FeedbackAggregateQueryService;
import com.zhku.knowledge.feedback.FeedbackRepository;
import com.zhku.knowledge.feedback.FeedbackRetentionService;
import com.zhku.knowledge.feedback.JdbcFeedbackRepository;
import com.zhku.knowledge.ingestion.PdfPageTextExtractor;
import com.zhku.knowledge.publication.LocalKnowledgePublisherFactory;
import com.zhku.knowledge.publication.ReviewedKnowledgePublisher;
import com.zhku.knowledge.notice.JdbcNoticeRepository;
import com.zhku.knowledge.notice.NoticeGovernancePublisher;
import com.zhku.knowledge.retrieval.CourseNoticeIndex;
import com.zhku.knowledge.retrieval.EmbeddingClient;
import com.zhku.knowledge.retrieval.JdbcEmbeddingProfileStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Path;
import java.time.Clock;

/** 本机管理员服务的受控装配，不进入通用 Agent 应用。 */
@Configuration(proxyBeanMethods = false)
@Profile("zhku-local-admin")
@ConditionalOnProperty(
        prefix = "zhku.local-admin",
        name = "enabled",
        havingValue = "true"
)
public class ZhkuLocalAdminConfiguration {

    @Bean
    DriverManagerDataSource zhkuLocalAdminDataSource() {
        return LocalKnowledgePublisherFactory.createDataSource();
    }

    @Bean
    KnowledgeGovernanceRepository zhkuLocalAdminRepository(
            DriverManagerDataSource dataSource
    ) {
        return new JdbcKnowledgeGovernanceRepository(dataSource);
    }

    @Bean
    LocalKnowledgeFileStore zhkuLocalAdminFileStore(
            @Value("${zhku.local-admin.storage-directory:data/local-admin}")
            String storageDirectory
    ) {
        return new LocalKnowledgeFileStore(Path.of(storageDirectory));
    }

    @Bean
    KnowledgeSubmissionService zhkuLocalAdminSubmissionService(
            KnowledgeGovernanceRepository repository,
            LocalKnowledgeFileStore fileStore
    ) {
        return new KnowledgeSubmissionService(
                repository,
                fileStore,
                new PdfPageTextExtractor(),
                Clock.systemUTC()
        );
    }

    @Bean
    CandidateReviewService zhkuLocalAdminReviewService(
            KnowledgeGovernanceRepository repository
    ) {
        return new CandidateReviewService(repository, Clock.systemUTC());
    }

    /** 仅接受显式配置的专用客户端，不自动外发上传资料或切换向量空间。 */
    @Bean
    @ConditionalOnMissingBean(CourseNoticeIndex.class)
    @ConditionalOnProperty(name = "zhku.local-admin.notice-index.enabled", havingValue = "true")
    CourseNoticeIndex courseNoticeIndex(
            DriverManagerDataSource dataSource,
            @Qualifier("courseNoticeEmbeddingClient") EmbeddingClient client,
            @Value("${zhku.local-admin.notice-index.profile-id}") String profileId,
            @Value("${zhku.local-admin.notice-index.provider}") String provider,
            @Value("${zhku.local-admin.notice-index.model}") String model,
            @Value("${zhku.local-admin.notice-index.chunking-version}") String chunkingVersion
    ) {
        if (System.getenv("ZHKU_DB_URL") == null || System.getenv("ZHKU_DB_URL").isBlank()) {
            throw new IllegalStateException("通知索引必须显式指定数据库");
        }
        var profile = new JdbcEmbeddingProfileStore(dataSource).findActive()
                .filter(p -> p.profileId().equals(profileId) && p.provider().equals(provider)
                        && p.model().equals(model) && p.dimensions() == client.dimensions())
                .orElseThrow(() -> new IllegalStateException("通知索引与在用向量空间不一致"));
        return new CourseNoticeIndex(dataSource, profile, chunkingVersion, client);
    }

    @Bean
    KnowledgeGovernancePublisher zhkuLocalAdminPublisher(
            KnowledgeGovernanceRepository repository,
            DriverManagerDataSource dataSource,
            ObjectProvider<CourseNoticeIndex> noticeIndex
    ) {
        return new KnowledgeGovernancePublisher(
                repository,
                new ReviewedKnowledgePublisher(dataSource),
                Clock.systemUTC(), noticeIndex::getIfAvailable
        );
    }

    @Bean
    JdbcNoticeRepository zhkuLocalAdminNoticeRepository(
            DriverManagerDataSource dataSource
    ) {
        return new JdbcNoticeRepository(dataSource);
    }

    @Bean
    NoticeGovernancePublisher zhkuLocalAdminNoticePublisher(
            KnowledgeGovernanceRepository repository,
            KnowledgeGovernancePublisher publisher,
            JdbcNoticeRepository noticeRepository,
            DriverManagerDataSource dataSource,
            @Value("${zhku.local-admin.notice-index.isolated-user-pdf:false}") boolean isolatedUserPdf
    ) {
        String url = dataSource.getUrl();
        boolean isolated = isolatedUserPdf && url != null
                && url.matches("jdbc:postgresql://127[.]0[.]0[.]1:[0-9]{4,5}/zhkuagent_rulecheck_e2e");
        return new NoticeGovernancePublisher(
                repository, publisher, noticeRepository, isolated
        );
    }

    @Bean
    FeedbackRepository zhkuLocalAdminFeedbackRepository(
            DriverManagerDataSource dataSource
    ) {
        return new JdbcFeedbackRepository(dataSource);
    }

    @Bean
    FeedbackAggregateQueryService zhkuLocalAdminFeedbackAggregateQueryService(
            FeedbackRepository feedbackRepository
    ) {
        return new FeedbackAggregateQueryService(feedbackRepository);
    }

    @Bean
    FeedbackRetentionService zhkuLocalAdminFeedbackRetentionService(
            FeedbackRepository feedbackRepository
    ) {
        return new FeedbackRetentionService(feedbackRepository, Clock.systemUTC());
    }

    @Bean
    AnonymousTelemetryAggregateQueryService zhkuLocalAdminTelemetryAggregateQueryService(
            DriverManagerDataSource dataSource
    ) {
        return new AnonymousTelemetryAggregateQueryService(dataSource);
    }

    @Bean
    LoopbackOnlyWebServerCustomizer loopbackOnlyWebServerCustomizer() {
        return new LoopbackOnlyWebServerCustomizer();
    }
}
