package com.zhku.knowledge.rulecheck.web;

import com.zaxxer.hikari.HikariDataSource;
import com.zhku.knowledge.controlled.ControlledPreviewConfiguration;
import com.zhku.knowledge.ruleagent.BoundedVirtualTaskExecutor;
import com.zhku.knowledge.ruleagent.web.RuleAgentOnlineHttpConfiguration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.zhku.knowledge.security.RuleCheckPreviewSecurityConfiguration;
import com.zhku.knowledge.security.PreviewIdentityRepository;
import com.zhku.knowledge.rulecheck.*;
import com.zhku.knowledge.retrieval.Reviewed2025ControlledCatalogue;
import com.zhku.knowledge.retrieval.Reviewed2025ReportCatalogue;
import org.springframework.beans.factory.ObjectProvider;
import com.zhku.knowledge.retrieval.EmbeddingClient;
import com.zhku.knowledge.retrieval.RetrieverUnavailableException;
import java.net.URI;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;

/** 默认关闭；已审核2025单主题只由专用回环临时库的显式受控入口装配；全量预入库模式仅允许在显式 ONLINE+hybrid 下启用。 */
@Configuration(proxyBeanMethods=false)
public class RuleCheckPreviewConfiguration {
    private static final String PREFIX="zhku.rule-check-preview.";
    private static final String IDENTITY_PREFIX=PREFIX+"persistent-identity.";
    public static final String CATALOGUE_MODE_PRELOADED_FULL_HANDBOOK="PRELOADED_FULL_HANDBOOK";
    public static final String CONTAINER_DEPLOYMENT_PROPERTY=PREFIX+"container-deployment";
    public static final String MIN_INDEXED_VECTORS_PROPERTY="zhku.rule-agent.online.min-indexed-vectors";
    private static final Pattern TARGET=Pattern.compile("^jdbc:postgresql://127\\.0\\.0\\.1:([0-9]{4,5})/zhkuagent_rulecheck_e2e$");
    private static final Pattern CONTAINER_HOST=Pattern.compile("[A-Za-z0-9][A-Za-z0-9.-]{0,252}");
    private static final Pattern CONTAINER_DB_NAME=Pattern.compile("[a-z][a-z0-9_]{0,62}");
    private static final Pattern PROFILE_ID_PATTERN=Pattern.compile("[A-Za-z0-9._-]{1,128}");

    private record JdbcTarget(String host, int port, String database) { }

    public record PreloadedHandbookProfileStatus(String profileId, int dimensions, long activeIndexedVectors) { }

    /** 在线混合管线由 RuleAgentOnlineHttpConfiguration.Hybrid 提供全量/父子兼容的原文定位器，避免被旧单范围定位器抢占。 */
    static final class NotOnlineHybridCondition implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return !isOnlineHybrid(context.getEnvironment());
        }
    }

    @Bean static BeanFactoryPostProcessor ruleCheckEarlyGuard(Environment environment) {
        validateEnvironment(environment);return factory->{};
    }
    public static void validateEnvironment(Environment environment) {
        validateEnvironment(environment, System::getenv);
    }

    public static void validateEnvironment(Environment environment, java.util.function.Function<String, String> processEnv) {
        RuleCheckPreviewSecurityConfiguration.validateEnvironment(environment);
        boolean containerMode = containerDeployment(environment);
        String dbUrl = environment.getProperty("zhku.db.url", "");
        JdbcTarget ruleTarget;
        if (containerMode) {
            ruleTarget = parseContainerJdbcUrl(dbUrl, "容器规章库地址非法或包含凭据/查询参数");
        } else {
            var match=TARGET.matcher(dbUrl);
            // 暂只允许验收库；取得密码或打开initialize也不授权迁移原演示库。
            if(!match.matches())throw new IllegalArgumentException("查证启动仅允许显式专用回环临时数据库");
            int port=Integer.parseInt(match.group(1));
            if(port<1024||port>65535||port==54329)throw new IllegalArgumentException("查证数据库端口非法或指向原库");
            ruleTarget = new JdbcTarget("127.0.0.1", port, "zhkuagent_rulecheck_e2e");
        }
        String username=environment.getProperty("zhku.db.username");
        if(username==null||!username.matches("[A-Za-z_][A-Za-z0-9_]{0,62}")
                ||!username.equals(environment.getProperty("zhku.db.user",username)))
            throw new IllegalArgumentException("查证数据库用户名必须显式且一致");
        for(String key:new String[]{"spring.datasource.url","spring.datasource.username","spring.datasource.password",
                "spring.flyway.url","spring.flyway.user","spring.flyway.password"})
            if(environment.getProperty(key)!=null)throw new IllegalArgumentException("查证数据库不接受其他目标或凭据装配");
        if(environment instanceof ConfigurableEnvironment configured)
            for(var source:configured.getPropertySources())
                if(source instanceof EnumerablePropertySource<?> enumerable && !(source instanceof SystemEnvironmentPropertySource))
                    for(String key:enumerable.getPropertyNames())
                        if(key.equals("zhku.db.password")||key.equals("ZHKU_DB_PASSWORD"))
                            throw new IllegalArgumentException("查证数据库密码仅来自进程环境");
        if(System.getProperty("ZHKU_DB_PASSWORD")!=null)throw new IllegalArgumentException("查证数据库密码仅来自进程环境");
        if(!"true".equals(environment.getProperty(PREFIX+"initialize"))
                ||!"false".equals(environment.getProperty("spring.flyway.enabled"))
                ||!"false".equals(environment.getProperty("spring.flyway.out-of-order")))
            throw new IllegalArgumentException("查证迁移要求显式同意且禁止自动与乱序迁移");
        if(!"CLOSED".equals(environment.getProperty(PREFIX+"catalogue-mode"))
                && !controlled(environment)
                && !preloadedFullHandbook(environment))
            throw new IllegalArgumentException("真实资料未通过时查证目录必须关闭");
        validatePersistentIdentity(environment, ruleTarget, containerMode, processEnv);
        runtimeSettings(environment);
        if (preloadedFullHandbook(environment)) {
            if (!"true".equals(environment.getProperty("zhku.rule-agent-http.enabled"))
                    || !"true".equals(environment.getProperty("zhku.rule-agent-http.online-enabled"))
                    || !"ONLINE".equals(environment.getProperty("zhku.rule-agent-launch.executor"))
                    || RuleAgentOnlineHttpConfiguration.MODE_LEGACY.equals(
                            environment.getProperty(RuleAgentOnlineHttpConfiguration.PIPELINE_MODE_PROPERTY,
                                    RuleAgentOnlineHttpConfiguration.MODE_HYBRID))) {
                throw new IllegalArgumentException("全量预入库模式必须配合 ONLINE + hybrid 管线");
            }
            if ("true".equalsIgnoreCase(environment.getProperty("zhku.rule-agent-http.reviewed-tools-enabled", "false"))) {
                throw new IllegalArgumentException("全量预入库模式禁止启用 10 条公选课 reviewed-tools");
            }
            String onlineProfile = resolveOnlineProfileId(environment);
            if (!PROFILE_ID_PATTERN.matcher(onlineProfile).matches() || "controlled-2025-local".equals(onlineProfile)) {
                throw new IllegalArgumentException("全量预入库模式必须指定独立的非受控回放 profile-id");
            }
            resolveMinIndexedVectors(environment);
        }
        if(controlled(environment)) {
            if(!java.util.Set.of("SEALED_REPLAY","TASK_PLAN_REPLAY").contains(environment.getProperty(PREFIX+"selector-mode",""))
                    ||!"controlled-2025-local".equals(environment.getProperty(PREFIX+"profile-id"))
                    ||!"handbook-2025-clause-verbatim-v1".equals(environment.getProperty(PREFIX+"chunking-version"))
                    ||!"RULE_CHECK_PUBLIC_ELECTIVE_2025".equals(environment.getProperty(PREFIX+"required-scope"))
                    ||!"20".equals(environment.getProperty(PREFIX+"candidate-limit"))
                    ||!"5".equals(environment.getProperty(PREFIX+"result-limit")))
                throw new IllegalArgumentException("受控2025组合必须完整且显式，当前只允许封存回放");
            try {
                var root=java.nio.file.Path.of(environment.getProperty(PREFIX+"repository-root","")).normalize();
                if(!root.isAbsolute()||!java.nio.file.Files.isDirectory(root.resolve("knowledge/src")))throw new IllegalArgumentException();
                // 资料和回放资格在数据库连接/迁移/监听前检查；目录开关不能代替原件及直接审核记录。
                if(taskReplay(environment)) {
                    new Reviewed2025ReportCatalogue(root).close();
                    try(var replay=new SealedRuleTaskReplay(root,environment.getProperty(PREFIX+"task-batch-directory",SealedRuleTaskReplay.BASE),environment.getProperty(PREFIX+"task-package-sha256"),environment.getProperty(PREFIX+"task-summary-sha256"))){}
                } else {
                    new Reviewed2025ControlledCatalogue(root).close();
                    try(var replay=new SealedRuleSelectionReplay(root)){}
                }
            }catch(Exception invalid){throw new IllegalArgumentException("受控资料、回放或根目录不合格");}
        }
    }
    private static void validatePersistentIdentity(
            Environment environment, JdbcTarget ruleTarget, boolean containerMode,
            java.util.function.Function<String, String> processEnv) {
        String enabled=environment.getProperty(PREFIX+"persistent-identity.enabled","false");
        if(!"true".equals(enabled)&&!"false".equals(enabled))
            throw new IllegalArgumentException("持久身份开关必须为true或false");
        if(!"true".equals(enabled))return;
        String identityUrl = environment.getProperty(PREFIX+"persistent-identity.url","");
        if (containerMode) {
            // 容器部署允许单 PG16 容器同端口建双 database 以节省 2C2G 内存，但两库名称必须隔离，绝不混用同一数据库。
            JdbcTarget identityTarget = parseContainerJdbcUrl(identityUrl, "容器持久身份库地址非法或包含凭据/查询参数");
            if (identityTarget.host().equalsIgnoreCase(ruleTarget.host())
                    && identityTarget.port() == ruleTarget.port()
                    && identityTarget.database().equals(ruleTarget.database())) {
                throw new IllegalArgumentException("容器持久身份库与规章库必须使用不同的 database 名称");
            }
        } else {
            // 限定唯一库名、回环地址与独立端口；禁止URL参数、别名和指向演示实例。
            var target=Pattern.compile("^jdbc:postgresql://127\\.0\\.0\\.1:([0-9]{4,5})/zhkuagent_rulecheck_identity$")
                    .matcher(identityUrl);
            if(!target.matches())throw new IllegalArgumentException("持久身份库必须是明确命名的专用回环数据库");
            int port=Integer.parseInt(target.group(1));
            if(port<1024||port>65535||port==54329||port==ruleTarget.port())
                throw new IllegalArgumentException("持久身份库必须使用独立且非演示库端口");
        }
        String username=processEnv.apply("ZHKU_RULECHECK_IDENTITY_DB_USER");
        String password=processEnv.apply("ZHKU_RULECHECK_IDENTITY_DB_PASSWORD");
        if(username==null||!username.matches("[A-Za-z_][A-Za-z0-9_]{0,62}")||password==null||password.isBlank())
            throw new IllegalArgumentException("持久身份库要求显式进程环境凭据");
    }
    private static JdbcTarget parseContainerJdbcUrl(String rawUrl, String errorMessage) {
        if (rawUrl == null || !rawUrl.startsWith("jdbc:postgresql://")) {
            throw new IllegalArgumentException(errorMessage);
        }
        try {
            URI uri = URI.create(rawUrl.substring("jdbc:".length()));
            String host = uri.getHost();
            int port = uri.getPort();
            String path = uri.getPath();
            if (host == null || !CONTAINER_HOST.matcher(host).matches()
                    || port < 1024 || port > 65535 || port == 54329
                    || path == null || !path.startsWith("/") || !CONTAINER_DB_NAME.matcher(path.substring(1)).matches()
                    || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
                throw new IllegalArgumentException(errorMessage);
            }
            return new JdbcTarget(host, port, path.substring(1));
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException(errorMessage);
        }
    }
    static boolean controlled(Environment e){return "REVIEWED_2025_CONTROLLED".equals(e.getProperty(PREFIX+"catalogue-mode"));}
    static boolean preloadedFullHandbook(Environment e){return CATALOGUE_MODE_PRELOADED_FULL_HANDBOOK.equals(e.getProperty(PREFIX+"catalogue-mode"));}
    static boolean containerDeployment(Environment e){return "true".equals(e.getProperty(CONTAINER_DEPLOYMENT_PROPERTY,"false"));}
    static boolean isOnlineHybrid(Environment e){
        return "true".equalsIgnoreCase(e.getProperty("zhku.rule-agent-http.enabled"))
                && "true".equalsIgnoreCase(e.getProperty("zhku.rule-agent-http.online-enabled"))
                && !RuleAgentOnlineHttpConfiguration.MODE_LEGACY.equalsIgnoreCase(
                        e.getProperty(RuleAgentOnlineHttpConfiguration.PIPELINE_MODE_PROPERTY,
                                RuleAgentOnlineHttpConfiguration.MODE_HYBRID));
    }
    static String resolveOnlineProfileId(Environment environment) {
        return environment.getProperty(
                "zhku.rule-agent.online.profile-id",
                environment.getProperty(PREFIX + "profile-id", "zhku-handbook-2025-1024"));
    }
    static long resolveMinIndexedVectors(Environment environment) {
        String raw = environment.getProperty(MIN_INDEXED_VECTORS_PROPERTY);
        if (raw == null || raw.isBlank()) {
            return 1L;
        }
        try {
            long value = Long.parseLong(raw.strip());
            if (value < 1L) {
                throw new IllegalArgumentException("最小预入库向量数必须大于0");
            }
            return value;
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("最小预入库向量数必须为正整数");
        }
    }
    static boolean taskReplay(Environment e){return controlled(e)&&"TASK_PLAN_REPLAY".equals(e.getProperty(PREFIX+"selector-mode"));}
    static RuleCheckRuntimeSettings runtimeSettings(Environment environment) {
        try {
            String[] keys={"profile-id","chunking-version","required-scope","reference-revision"};
            var values=new String[4];
            for(int i=0;i<keys.length;i++) {
                values[i]=environment.getProperty(PREFIX+keys[i]);
                if(values[i]==null||values[i].isBlank()||values[i].length()>128)throw new IllegalArgumentException();
            }
            if(!"2025.9.2".equals(values[3]))throw new IllegalArgumentException();
            return new RuleCheckRuntimeSettings(values[0],values[1],values[2],values[3],
                Integer.parseInt(environment.getProperty(PREFIX+"candidate-limit","")),
                Integer.parseInt(environment.getProperty(PREFIX+"result-limit","")));
        } catch(RuntimeException invalid) {throw new IllegalArgumentException("查证运行边界与预算必须显式且合格");}
    }
    @Bean(destroyMethod="close") public HikariDataSource ruleCheckDataSource(Environment environment) {
        validateEnvironment(environment);
        String password=System.getenv("ZHKU_DB_PASSWORD");
        if(password==null||password.isBlank())throw new IllegalArgumentException("缺少数据库环境凭据");
        int workers = "true".equalsIgnoreCase(environment.getProperty("zhku.rule-agent-http.enabled"))
                ? environment.getProperty("zhku.rule-agent-http.max-concurrent-executions", Integer.class,
                        BoundedVirtualTaskExecutor.DEFAULT_MAX_CONCURRENT)
                : 0;
        // 每个活动任务只持短事务，另留两个连接给前台请求和租约维护；共享身份库再留两个工作槽。
        int defaultSize = workers + 2 + (persistentIdentity(environment) ? 0 : 2);
        return ControlledPreviewConfiguration.newPostgresPool(environment, PREFIX+"pool", defaultSize,
                "zhku-rule-check", environment.getProperty("zhku.db.url"),
                environment.getProperty("zhku.db.username"), password);
    }
    @Bean(initMethod="migrate") public Flyway ruleCheckMigration(DataSource ruleCheckDataSource) {
        return Flyway.configure().dataSource(ruleCheckDataSource).locations("classpath:db/migration").outOfOrder(false).load();
    }
    @Bean
    @ConditionalOnProperty(name=PREFIX+"catalogue-mode", havingValue=CATALOGUE_MODE_PRELOADED_FULL_HANDBOOK)
    public PreloadedHandbookProfileStatus preloadedHandbookProfileGuard(
            DataSource ruleCheckDataSource, Flyway ruleCheckMigration, Environment environment) {
        return verifyPreloadedHandbookProfile(ruleCheckDataSource, environment);
    }
    public static PreloadedHandbookProfileStatus verifyPreloadedHandbookProfile(DataSource dataSource, Environment environment) {
        String profileId = resolveOnlineProfileId(environment);
        long minVectors = resolveMinIndexedVectors(environment);
        try (Connection connection = dataSource.getConnection()) {
            int dimensions;
            try (PreparedStatement ps = connection.prepareStatement(
                    "SELECT status, dimensions FROM embedding_profile WHERE profile_id = ?")) {
                ps.setString(1, profileId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new IllegalStateException("全量预入库模式启动失败：目标 profile 未在册（" + profileId + "），请先执行 StructuredHandbookIngestCli 入库");
                    }
                    String status = rs.getString("status");
                    dimensions = rs.getInt("dimensions");
                    if (!"ACTIVE".equals(status) || dimensions != 1024) {
                        throw new IllegalStateException("全量预入库模式启动失败：目标 profile 状态或维度不合格（profile="
                                + profileId + ", status=" + status + ", dimensions=" + dimensions + "）");
                    }
                }
            }
            long activeVectors;
            try (PreparedStatement ps = connection.prepareStatement("""
                    SELECT count(*)
                    FROM retrieval_index_entry e
                    JOIN retrieval_index_run r ON r.id = e.run_id
                    JOIN knowledge_chunk c ON c.id = e.chunk_id
                    JOIN knowledge_source s ON s.id = c.source_id
                    WHERE e.profile_id = ?
                      AND r.status = 'COMPLETED'
                      AND r.profile_id = e.profile_id
                      AND e.effective_status = 'ACTIVE'
                      AND c.effective_status = 'ACTIVE'
                      AND s.effective_status = 'ACTIVE'
                      AND s.publication_status = 'PUBLISHED'
                      AND s.visibility_scope = 'STUDENT_VISIBLE'
                      AND s.sharing_rights_confirmed = TRUE
                      AND e.embedding_1024 IS NOT NULL
                    """)) {
                ps.setString(1, profileId);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    activeVectors = rs.getLong(1);
                }
            }
            if (activeVectors < minVectors) {
                throw new IllegalStateException("全量预入库模式启动失败：目标 profile 有效 1024 维向量不足（profile="
                        + profileId + ", actual=" + activeVectors + ", required>=" + minVectors + "）");
            }
            return new PreloadedHandbookProfileStatus(profileId, dimensions, activeVectors);
        } catch (SQLException failure) {
            throw new IllegalStateException("全量预入库模式校验向量索引失败", failure);
        }
    }
    private static boolean persistentIdentity(Environment environment) {
        return "true".equals(environment.getProperty(IDENTITY_PREFIX+"enabled","false"));
    }

    @Bean(destroyMethod="close")
    @ConditionalOnProperty(name=IDENTITY_PREFIX+"enabled", havingValue="true")
    PersistentIdentityPool ruleCheckPersistentIdentityPool(Environment environment) {
        validateEnvironment(environment);
        // 用独立类型管理关闭，避免按DataSource注入的业务、目录和Flyway误选持久身份库。
        var pool = ControlledPreviewConfiguration.newPostgresPool(environment, IDENTITY_PREFIX+"pool", 2,
                "zhku-rule-check-identity", environment.getProperty(IDENTITY_PREFIX+"url"),
                System.getenv("ZHKU_RULECHECK_IDENTITY_DB_USER"), System.getenv("ZHKU_RULECHECK_IDENTITY_DB_PASSWORD"));
        return new PersistentIdentityPool(pool);
    }

    record PersistentIdentityPool(HikariDataSource source) implements AutoCloseable {
        @Override public void close() { source.close(); }
    }

    @Bean(destroyMethod="close") public PreviewIdentityRepository ruleCheckIdentityRepository(
            DataSource ruleCheckDataSource, Flyway ruleCheckMigration, Environment environment,
            Optional<PersistentIdentityPool> persistentPool) {
        int minPasswordLength = RuleCheckPreviewSecurityConfiguration.resolveMinPasswordLength(environment);
        if (!persistentIdentity(environment)) return new PreviewIdentityRepository(ruleCheckDataSource, minPasswordLength);
        var identity = persistentPool.orElseThrow(() -> new IllegalStateException("持久身份池未装配"));
        // 明确依赖让身份工作线程先关闭。独立迁移位置只包含身份约束与登录表。
        Flyway.configure().dataSource(identity.source()).locations("classpath:db/rulecheck-identity-migration").outOfOrder(false).load().migrate();
        return new PreviewIdentityRepository(identity.source(), minPasswordLength);
    }
    @Bean public Clock ruleCheckClock() {return Clock.systemUTC();}
    @Bean public RuleCheckClarificationStore ruleCheckClarificationStore(Clock ruleCheckClock) {return new RuleCheckClarificationStore(ruleCheckClock);}
    @Bean public RuleCheckCitationStore ruleCheckCitationStore(Clock ruleCheckClock) {return new RuleCheckCitationStore(ruleCheckClock);}
    @Bean
    @Conditional(NotOnlineHybridCondition.class)
    public RuleCheckOriginalEvidenceService ruleCheckOriginalEvidenceService(DataSource ruleCheckDataSource,
            Flyway ruleCheckMigration,RuleCheckRuntimeSettings settings) {
        var reader=new JdbcRuleCheckEvidenceReader(ruleCheckDataSource,settings.profileId(),settings.chunkingVersion(),settings.requiredScope());
        // 未审核官网host前只提供库内定位，不把资料字段自动升级为安全原件链接。
        return new RuleCheckOriginalEvidenceService(reader::readLocated,settings.referenceRevision(),java.util.Set.of());
    }
    @Bean(destroyMethod="close") public Reviewed2025ControlledCatalogue reviewed2025Catalogue(Environment environment,
            DataSource ruleCheckDataSource,Flyway ruleCheckMigration)throws Exception {
        if(!controlled(environment))return null;
        var root=java.nio.file.Path.of(environment.getProperty(PREFIX+"repository-root"));
        Reviewed2025ControlledCatalogue catalogue=taskReplay(environment)?new Reviewed2025ReportCatalogue(root):new Reviewed2025ControlledCatalogue(root);
        catalogue.installOnIsolatedDatabase(ruleCheckDataSource);return catalogue;
    }
    @Bean(destroyMethod="close") public SealedRuleSelectionReplay ruleCheckSelectionReplay(Environment environment)throws Exception {
        return controlled(environment)&&!taskReplay(environment)?new SealedRuleSelectionReplay(java.nio.file.Path.of(environment.getProperty(PREFIX+"repository-root"))):null;
    }
    @Bean(destroyMethod="close") public SealedRuleTaskReplay ruleCheckTaskReplay(Environment environment)throws Exception {
        return taskReplay(environment)?new SealedRuleTaskReplay(java.nio.file.Path.of(environment.getProperty(PREFIX+"repository-root")),
            environment.getProperty(PREFIX+"task-batch-directory",SealedRuleTaskReplay.BASE),
            environment.getProperty(PREFIX+"task-package-sha256"),environment.getProperty(PREFIX+"task-summary-sha256")):null;
    }
    @Bean public RuleCheckRuntimeSettings ruleCheckRuntimeSettings(Environment environment,ObjectProvider<Reviewed2025ControlledCatalogue> catalogue) {
        var actual=catalogue.getIfAvailable();return actual==null?runtimeSettings(environment):actual.settings();
    }
    @Bean public RuleCheckApplicationService ruleCheckApplicationService(DataSource ruleCheckDataSource,Flyway ruleCheckMigration,
            RuleCheckRuntimeSettings settings,Clock ruleCheckClock,Environment environment,
            ObjectProvider<Reviewed2025ControlledCatalogue> catalogue,ObjectProvider<SealedRuleSelectionReplay> replay,
            ObjectProvider<SealedRuleTaskReplay> taskReplay)throws Exception {
        if(controlled(environment)) {
            var actual=catalogue.getObject();var entries=actual.reviewedCatalogue(java.nio.file.Path.of(environment.getProperty(PREFIX+"repository-root")));
            if(taskReplay(environment))return RuleCheckRuntimeFactory.createEvidenceFirst2025(ruleCheckDataSource,settings,()->{
                // 审核资格不是启动时的永久许可；每次选择、发布和续答都重新核对直接审核记录。
                try{return actual.reviewedCatalogue(java.nio.file.Path.of(environment.getProperty(PREFIX+"repository-root")));}
                catch(Exception revoked){throw new IllegalStateException("审核目录资格已变化");}
            },taskReplay.getObject(),()->java.util.UUID.randomUUID().toString(),ruleCheckClock);
            return RuleCheckRuntimeFactory.createControlled2025(ruleCheckDataSource,settings,()->entries,replay.getObject(),()->java.util.UUID.randomUUID().toString(),ruleCheckClock);
        }
        // 关闭目录或全量预入库模式下旧同步 /rule-check 路由均已 denyAll，禁止旧同步入口偷接真实学生请求。
        return RuleCheckRuntimeFactory.create(ruleCheckDataSource,settings,List::of,
            (question,options)->{throw new IllegalStateException("规则选择尚未启用");},
            new EmbeddingClient() {
                public float[] embed(String text) {throw new RetrieverUnavailableException("向量外发尚未启用");}
                public int dimensions() {return 1024;}
            },()->java.util.UUID.randomUUID().toString(),ruleCheckClock);
    }
    @Bean public Jackson2ObjectMapperBuilderCustomizer ruleCheckStrictRequests() {
        // 重复键会覆盖先前的条件，尾随JSON会制造两个解读；都不能默默接受。
        return builder->builder.featuresToEnable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
            DeserializationFeature.FAIL_ON_TRAILING_TOKENS,com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    }
}
