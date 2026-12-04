package com.zhku.knowledge.web;

import com.zhku.knowledge.conversation.ConversationStore;
import com.zhku.knowledge.conversation.InMemoryConversationStore;
import com.zhku.knowledge.conversation.elective.ElectiveRetakeConversationService;
import com.zhku.knowledge.conversation.elective.JdbcElectiveRetakeEvidenceFinder;
import com.zhku.knowledge.conversation.publicelective.AdjustmentEvidenceFinder;
import com.zhku.knowledge.conversation.publicelective.CreditLimitEvidenceFinder;
import com.zhku.knowledge.conversation.publicelective.JdbcAdjustmentEvidenceFinder;
import com.zhku.knowledge.conversation.publicelective.JdbcCreditLimitEvidenceFinder;
import com.zhku.knowledge.conversation.publicelective.PublicElectiveAdjustmentService;
import com.zhku.knowledge.conversation.publicelective.PublicElectiveConversationRouter;
import com.zhku.knowledge.conversation.publicelective.PublicElectiveCreditLimitService;
import com.zhku.knowledge.notice.AcademicTerm;
import com.zhku.knowledge.notice.CourseSelectionNoticeService;
import com.zhku.knowledge.notice.CurrentNoticeFinder;
import com.zhku.knowledge.notice.JdbcNoticeRepository;
import com.zhku.knowledge.notice.NoticeRepository;
import com.zhku.knowledge.answer.GroundedAnswerService;
import com.zhku.knowledge.publication.ReviewedKnowledgePublisher;
import com.zhku.knowledge.serviceguide.JdbcServiceGuideRepository;
import com.zhku.knowledge.serviceguide.ServiceGuideBindings;
import com.zhku.knowledge.serviceguide.ServiceGuideCardProvider;
import com.zhku.knowledge.serviceguide.ServiceGuideResolver;
import com.zhku.knowledge.telemetry.JdbcAnonymousTelemetryRepository;
import java.time.Clock;
import java.time.Duration;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 本机问答预览所需的内部资料服务配置。
 *
 * <p>服务只在专用 Profile 和显式开关同时开启时创建，防止默认应用启动时连接仅供本地验证的资料库。</p>
 */
@Configuration(proxyBeanMethods = false)
@Profile({"zhku-local-preview", "zhku-controlled-preview"})
@ConditionalOnExpression("${zhku.local-preview.enabled:false} or ${zhku.controlled-preview.enabled:false}")
public class ZhkuLocalPreviewConfiguration {

    @Bean
    LocalPreviewBindingGuard zhkuLocalPreviewBindingGuard(Environment environment) {
        // 读取覆盖后的有效值，而不是配置文件默认值；启用预览时不允许静默绑定所有网卡。
        return new LocalPreviewBindingGuard(environment.getProperty("server.address"));
    }

    private static final Duration CONVERSATION_TTL = Duration.ofMinutes(10);
    private static final Logger LOG = LoggerFactory.getLogger(
            ZhkuLocalPreviewConfiguration.class
    );

    @Bean
    GroundedAnswerService zhkuLocalPreviewAnswerService(LocalPreviewDatabase database) {
        ReviewedKnowledgePublisher publisher = new ReviewedKnowledgePublisher(
                database.source()
        );
        return new GroundedAnswerService(publisher::searchPublished);
    }

    @Bean
    Clock zhkuLocalPreviewClock() {
        return Clock.systemUTC();
    }

    @Bean
    ConversationStore zhkuLocalPreviewConversationStore() {
        return new InMemoryConversationStore();
    }

    @Bean
    JdbcElectiveRetakeEvidenceFinder zhkuLocalPreviewElectiveRetakeEvidenceFinder(LocalPreviewDatabase database) {
        return new JdbcElectiveRetakeEvidenceFinder(database.source());
    }

    @Bean
    ElectiveRetakeConversationService zhkuLocalPreviewElectiveRetakeConversationService(
            ConversationStore zhkuLocalPreviewConversationStore,
            JdbcElectiveRetakeEvidenceFinder zhkuLocalPreviewElectiveRetakeEvidenceFinder,
            Clock zhkuLocalPreviewClock) {
        return new ElectiveRetakeConversationService(
                zhkuLocalPreviewConversationStore,
                zhkuLocalPreviewElectiveRetakeEvidenceFinder,
                zhkuLocalPreviewClock,
                CONVERSATION_TTL);
    }

    @Bean
    CreditLimitEvidenceFinder zhkuLocalPreviewCreditLimitEvidenceFinder(LocalPreviewDatabase database) {
        return new JdbcCreditLimitEvidenceFinder(database.source());
    }

    @Bean
    PublicElectiveCreditLimitService zhkuLocalPreviewCreditLimitService(
            CreditLimitEvidenceFinder zhkuLocalPreviewCreditLimitEvidenceFinder) {
        return new PublicElectiveCreditLimitService(zhkuLocalPreviewCreditLimitEvidenceFinder);
    }

    /**
     * "选课调整办理"主题（阶段 9 A-4 批2）：显式主题边界 + 以已发布证据为依据作答。
     *
     * <p>与学分上限主题并列装配、互不吞并：判定集中在各自服务内，顺序由路由器显式声明。</p>
     */
    @Bean
    AdjustmentEvidenceFinder zhkuLocalPreviewAdjustmentEvidenceFinder(LocalPreviewDatabase database) {
        return new JdbcAdjustmentEvidenceFinder(database.source());
    }

    @Bean
    PublicElectiveAdjustmentService zhkuLocalPreviewAdjustmentService(
            AdjustmentEvidenceFinder zhkuLocalPreviewAdjustmentEvidenceFinder) {
        return new PublicElectiveAdjustmentService(zhkuLocalPreviewAdjustmentEvidenceFinder);
    }

    @Bean
    NoticeRepository zhkuLocalPreviewNoticeRepository(LocalPreviewDatabase database) {
        return new JdbcNoticeRepository(database.source());
    }

    @Bean
    @ConditionalOnProperty(
            prefix = "zhku.local-preview",
            name = {"current-academic-term", "course-selection-official-query-url"}
    )
    CourseSelectionNoticeService zhkuLocalPreviewCourseSelectionNoticeService(
            NoticeRepository zhkuLocalPreviewNoticeRepository,
            Clock zhkuLocalPreviewClock,
            @Value("${zhku.local-preview.current-academic-term}")
            String currentAcademicTerm,
            @Value("${zhku.local-preview.course-selection-official-query-url}")
            String officialQueryUrl
    ) {
        // 启动即记录受控动态范围，避免页面静默退化到静态规则却难以排查。
        LOG.info("已启用当前选课通知问答，学期为 {}", currentAcademicTerm);
        return new CourseSelectionNoticeService(
                new CurrentNoticeFinder(
                        zhkuLocalPreviewNoticeRepository,
                        zhkuLocalPreviewClock
                ),
                new AcademicTerm(currentAcademicTerm),
                officialQueryUrl
        );
    }

    @Bean
    PublicElectiveConversationRouter zhkuLocalPreviewConversationRouter(
            ConversationStore zhkuLocalPreviewConversationStore,
            ElectiveRetakeConversationService zhkuLocalPreviewElectiveRetakeConversationService,
            PublicElectiveCreditLimitService zhkuLocalPreviewCreditLimitService,
            ObjectProvider<CourseSelectionNoticeService>
                    zhkuLocalPreviewCourseSelectionNoticeService,
            PublicElectiveAdjustmentService zhkuLocalPreviewAdjustmentService,
            Clock zhkuLocalPreviewClock) {
        return new PublicElectiveConversationRouter(
                zhkuLocalPreviewConversationStore,
                zhkuLocalPreviewElectiveRetakeConversationService,
                zhkuLocalPreviewCreditLimitService,
                zhkuLocalPreviewCourseSelectionNoticeService.getIfAvailable(),
                zhkuLocalPreviewAdjustmentService,
                zhkuLocalPreviewClock);
    }

    @Bean
    LocalPreviewAnswerChain zhkuLocalPreviewAnswerChain(
            ConversationStore zhkuLocalPreviewConversationStore,
            PublicElectiveConversationRouter zhkuLocalPreviewConversationRouter,
            ObjectProvider<CourseSelectionNoticeService> zhkuLocalPreviewCourseSelectionNoticeService,
            ObjectProvider<com.zhku.knowledge.rag.RetrievalAugmentedAnswerService>
                    zhkuLocalPreviewRetrievalService,
            Clock zhkuLocalPreviewClock) {
        // 检索增强级可缺省：未配置 zhku.rag.* 时为 null，该级整体跳过，链路退化为既有四级行为。
        return new LocalPreviewAnswerChain(
                zhkuLocalPreviewConversationStore,
                zhkuLocalPreviewConversationRouter,
                zhkuLocalPreviewCourseSelectionNoticeService.getIfAvailable(),
                zhkuLocalPreviewRetrievalService.getIfAvailable(),
                zhkuLocalPreviewClock);
    }

    /**
     * 匿名遥测写入端口（阶段 10）：装配即在问答后记一行白名单维度；不装配则不记录。
     *
     * <p>与清单链路同样独立成 bean、不碰密码装配；它只是**旁路**——写库失败只 warn，
     * 不影响作答（由 `LocalPreviewTelemetryWiringTest` 锁定）。</p>
     */
    @Bean
    JdbcAnonymousTelemetryRepository zhkuLocalPreviewTelemetryRepository(LocalPreviewDatabase database) {
        return new JdbcAnonymousTelemetryRepository(database.source());
    }

    @Bean
    LocalPreviewConversationFacade zhkuLocalPreviewConversationFacade(
            ConversationStore zhkuLocalPreviewConversationStore,
            LocalPreviewAnswerChain zhkuLocalPreviewAnswerChain,
            Clock zhkuLocalPreviewClock,
            ServiceGuideCardProvider zhkuLocalPreviewServiceGuideCardProvider,
            JdbcAnonymousTelemetryRepository zhkuLocalPreviewTelemetryRepository) {
        return new LocalPreviewConversationFacade(
                zhkuLocalPreviewConversationStore,
                zhkuLocalPreviewAnswerChain,
                zhkuLocalPreviewClock,
                CONVERSATION_TTL,
                zhkuLocalPreviewServiceGuideCardProvider,
                // 绑定键显式写死在本机装配里（方案 A）：不按问题猜清单，换绑定＝改代码＝走评审。
                ServiceGuideBindings.ELECTIVE_ADJUST,
                zhkuLocalPreviewTelemetryRepository);
    }

    /**
     * 办事清单卡片提供者（阶段 9，方案 A：配置驱动显式绑定）。
     *
     * <p><b>为什么独立成 bean 且不碰密码装配</b>：清单链路只消费既有的 `LocalPreviewDatabase`，
     * 与线 B 的"密码只来自 Environment"纪律保持分离——两侧各自的改动都不需要动对方。</p>
     *
     * <p><b>可缺省性</b>：该 bean 未装配时门面拿到 null 提供者，回答卡的 `guideCard` 恒为 null，
     * 既有四级行为完全不变；解析不到清单时也只是卡片降级为"只留人工渠道"，不会拒答。</p>
     */
    @Bean
    ServiceGuideCardProvider zhkuLocalPreviewServiceGuideCardProvider(
            LocalPreviewDatabase database,
            Clock zhkuLocalPreviewClock) {
        ServiceGuideResolver resolver = new ServiceGuideResolver(
                new JdbcServiceGuideRepository(database.source()),
                zhkuLocalPreviewClock);
        return new ServiceGuideCardProvider(ServiceGuideBindings.firstBatch(), resolver);
    }

    /**
     * 预览容器从 Spring Environment 获取密码，既可读取 OS 环境变量，也能让夹具注入临时值。
     * CLI 仍使用 LocalKnowledgePublisherFactory 的环境变量 fail-fast，避免两条入口放宽密码纪律。
     */
    @Bean
    LocalPreviewDatabase localPreviewDatabase(Environment environment,
            @Qualifier("controlledDataSource") ObjectProvider<DataSource> controlledPool) {
        if (java.util.Arrays.asList(environment.getActiveProfiles()).contains("zhku-controlled-preview")) {
            // 受控领域读取共用已校验的池；缺少受控装配时启动失败，避免退回演示库。
            return new LocalPreviewDatabase(controlledPool.getObject());
        }
        String password = environment.getProperty("ZHKU_DB_PASSWORD");
        if (password == null || password.isBlank()) {
            throw new IllegalArgumentException("缺少数据库密码：请设置环境变量 ZHKU_DB_PASSWORD");
        }
        return new LocalPreviewDatabase(new DriverManagerDataSource(
                environment.getProperty(
                        "zhku.db.url", "jdbc:postgresql://127.0.0.1:54329/zhkuagent"
                ),
                environment.getProperty("zhku.db.user", "zhkuagent"),
                password
        ));
    }

    // 本机预览的直接源不注册为DataSource，避免影响宿主的自动装配；公开给流式配置接入 SSE 审计。
    public record LocalPreviewDatabase(DataSource source) {}
}
