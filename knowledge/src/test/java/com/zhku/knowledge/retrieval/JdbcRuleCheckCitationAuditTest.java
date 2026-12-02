package com.zhku.knowledge.retrieval;

import com.zhku.knowledge.testing.TestLayers;

import com.zhku.knowledge.ZhkuDatabaseTestConfig;
import com.zhku.knowledge.ZhkuFlywayTestSupport;
import com.zhku.knowledge.rag.*;
import com.zhku.knowledge.rulecheck.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;

@Tag(TestLayers.TEMPDB)
class JdbcRuleCheckCitationAuditTest {
    // 合成夹具只入专用临时库；发布字段不代表真实资料放行。
    private static final String TEXT="合成条款：每期上限4。";
    private final UUID source=UUID.randomUUID(), chunk=UUID.randomUUID(), run=UUID.randomUUID(), entry=UUID.randomUUID();
    private final String profile="audit-"+UUID.randomUUID();
    private final List<String> profiles=new ArrayList<>();
    private final List<UUID> additionalChunks=new ArrayList<>();
    private final Instant now=Instant.parse("2026-10-08T10:00:00Z");
    private DataSource dataSource;
    private boolean targetVerified;
    private JdbcRuleCheckCitationAuditRepository audit;

    @BeforeEach void setUp() throws SQLException { setUpAt(System.getProperty("zhku.db.url")); }
    void setUpAt(String target) throws SQLException {
        targetVerified=false;
        RuleCheckDatabaseTestTarget.verify(target);
        targetVerified=true;
        String user=System.getProperty("zhku.db.user","zhkuagent"), password=ZhkuDatabaseTestConfig.databasePassword();
        dataSource=new DriverManagerDataSource(target,user,password);
        ZhkuFlywayTestSupport.migrate(target,user,password);
        update("""
            INSERT INTO knowledge_source(id,title,source_type,source_version,publication_status,published_at,
                content_checksum,visibility_scope,publication_scope,review_notice,sharing_rights_confirmed,document_family,knowledge_scope)
            VALUES(?,'合成审计夹具','STUDENT_HANDBOOK','v1','PUBLISHED',CURRENT_TIMESTAMP,?,
                'STUDENT_VISIBLE','本地验证','非真实审核',TRUE,'STUDENT_HANDBOOK','PUBLIC_ELECTIVE')
            """,source,sha(TEXT));
        update("INSERT INTO knowledge_chunk(id,source_id,chunk_index,source_locator,page_number,content,content_checksum) VALUES(?,?,0,'合成页1',1,?,?)",chunk,source,TEXT,sha(TEXT));
        profiles.add(profile);
        update("INSERT INTO embedding_profile(profile_id,provider,model,dimensions,status,activated_at) VALUES(?,'fixture','none',3,'ACTIVE',CURRENT_TIMESTAMP)",profile);
        addEntry(entry,run,profile,"span-v1");
        audit=new JdbcRuleCheckCitationAuditRepository(dataSource,profile,"span-v1","PUBLIC_ELECTIVE");
    }
    private void addEntry(UUID e,UUID r,String p,String version) throws SQLException {
        update("INSERT INTO retrieval_index_run(id,profile_id,chunking_version,status,finished_at,indexed_entries) VALUES(?,?,?,'COMPLETED',CURRENT_TIMESTAMP,1)",r,p,version);
        update("INSERT INTO retrieval_index_entry(id,run_id,profile_id,chunk_id,source_version,chunking_version,content_checksum,created_at) VALUES(?,?,?,?,'v1',?,?,CURRENT_TIMESTAMP + INTERVAL '1 day')",e,r,p,chunk,version,sha(TEXT));
    }
    @AfterEach void tearDown() throws SQLException {
        if (!targetVerified || dataSource==null) return;
        var chunks=new ArrayList<>(additionalChunks);chunks.add(chunk);
        // 新增多片段夹具也必须逐项清理；断言失败仍会进入cleanup，不能留下RESTRICT外键阻塞退出。
        for(UUID id:chunks)update("DELETE FROM citation_audit WHERE index_entry_id IN (SELECT id FROM retrieval_index_entry WHERE chunk_id=?)",id);
        for(UUID id:chunks)update("DELETE FROM retrieval_index_entry WHERE chunk_id=?",id);
        for(String p:profiles) { update("DELETE FROM retrieval_index_run WHERE profile_id=?",p); update("DELETE FROM embedding_profile WHERE profile_id=?",p); }
        for(UUID id:chunks)update("DELETE FROM knowledge_chunk WHERE id=?",id);update("DELETE FROM knowledge_source WHERE id=?",source);
    }
    private CitationAuditRecord row() {
        return new CitationAuditRecord("audit-"+UUID.randomUUID(),chunk,"RULE_CHECK_CAPTURE",now,source,"v1",sha(TEXT),TEXT);
    }
    private void persisted(CitationAuditRecord row,UUID expectedEntry) throws SQLException {
        try(var connection=dataSource.getConnection(); var statement=connection.prepareStatement("SELECT index_entry_id,route,created_at FROM citation_audit WHERE citation_id=?")) {
            statement.setString(1,row.citationId()); try(var rows=statement.executeQuery()) {
                assertThat(rows.next()).isTrue(); assertThat(rows.getObject(1,UUID.class)).isEqualTo(expectedEntry);
                assertThat(rows.getString(2)).isEqualTo(row.route()); assertThat(rows.getTimestamp(3).toInstant()).isEqualTo(now);
                assertThat(rows.next()).isFalse();
            }
        }
    }
    private void refused(CitationAuditRecord row) throws SQLException {
        assertThatThrownBy(()->audit.record(row)).isInstanceOf(IllegalStateException.class);
        try(var connection=dataSource.getConnection();var statement=connection.prepareStatement("SELECT count(*) FROM citation_audit WHERE citation_id=?")) {
            statement.setString(1,row.citationId()); try(var rows=statement.executeQuery()){rows.next();assertThat(rows.getInt(1)).isZero();}
        }
    }
    private void recorded(CitationAuditRecord row) { assertThatCode(()->audit.record(row)).doesNotThrowAnyException(); }
    @Test void captureRoutePersistsExactEntryAndTimestamp() throws SQLException { var row=row();recorded(row);persisted(row,entry); }
    @Test void newerBuildingProfileCannotHijackAuditEntry() throws SQLException {
        String other="building-"+UUID.randomUUID();profiles.add(other);
        update("INSERT INTO embedding_profile(profile_id,provider,model,dimensions,status) VALUES(?,'fixture','none',3,'BUILDING')",other);
        addEntry(UUID.randomUUID(),UUID.randomUUID(),other,"span-v1");
        var row=row();recorded(row);persisted(row,entry);
    }
    @Test void newerDifferentChunkingCannotHijackAuditEntry() throws SQLException {
        addEntry(UUID.randomUUID(),UUID.randomUUID(),profile,"span-v2");
        var row=row();recorded(row);persisted(row,entry);
    }
    @Test void missingFixedProfileCannotFallBackToLatest() throws SQLException {
        var wrong=new JdbcRuleCheckCitationAuditRepository(dataSource,"missing-profile","span-v1","PUBLIC_ELECTIVE");
        assertThatThrownBy(()->wrong.record(row())).isInstanceOf(IllegalStateException.class);
    }
    @Test void wrongSourceIdentityIsRejected() throws SQLException {
        var r=row();refused(new CitationAuditRecord(r.citationId(),chunk,r.route(),now,UUID.randomUUID(),"v1",sha(TEXT),TEXT));
    }
    @Test void capturedVersionCannotFollowReindexedNewVersion() throws SQLException {
        update("UPDATE knowledge_source SET source_version='v2' WHERE id=?",source);
        update("UPDATE retrieval_index_entry SET source_version='v2' WHERE id=?",entry);refused(row());
    }
    @Test void capturedHashCannotFollowChangedCurrentHashes() throws SQLException {
        update("UPDATE knowledge_chunk SET content_checksum=? WHERE id=?","0".repeat(64),chunk);
        update("UPDATE retrieval_index_entry SET content_checksum=? WHERE id=?","0".repeat(64),entry);refused(row());
    }
    @Test void changedBodyWithStaleStoredHashIsRejected() throws SQLException {
        update("UPDATE knowledge_chunk SET content=? WHERE id=?",TEXT+"新增内容",chunk);refused(row());
    }
    @Test void withdrawnOrPrivateSourceCannotBeAudited() throws SQLException {
        update("UPDATE knowledge_source SET publication_status='ARCHIVED',visibility_scope='INTERNAL_ONLY' WHERE id=?",source);refused(row());
    }
    @Test void unpublishedSourceCannotBeAuditedWithOldCapturedIdentity() throws SQLException {
        // 资格撤回不改变原chunk/version/hash，审计仍须按当前状态拒绝；未发布行按库约束转内部。
        for(String status:List.of("DRAFT","REVIEWING")) {
            update("UPDATE knowledge_source SET publication_status=?,visibility_scope='INTERNAL_ONLY' WHERE id=?",status,source);
            refused(row());
        }
    }
    @Test void publishedButInternalSourceCannotBeAudited() throws SQLException {
        update("UPDATE knowledge_source SET visibility_scope='INTERNAL_ONLY' WHERE id=?",source);refused(row());
    }
    @Test void unknownSharingAndWrongScopeAreRejected() throws SQLException {
        update("UPDATE knowledge_source SET visibility_scope='INTERNAL_ONLY',sharing_rights_confirmed=FALSE WHERE id=?",source);refused(row());
        update("UPDATE knowledge_source SET sharing_rights_confirmed=TRUE,visibility_scope='STUDENT_VISIBLE',knowledge_scope='OTHER' WHERE id=?",source);refused(row());
    }
    @Test void retiredProfileCannotBeAudited() throws SQLException {
        update("UPDATE embedding_profile SET status='RETIRED' WHERE profile_id=?",profile);refused(row());
    }
    @Test void incompleteRunCannotBeAudited() throws SQLException {
        update("UPDATE retrieval_index_run SET status='RUNNING',finished_at=NULL WHERE id=?",run);refused(row());
    }
    @Test void mismatchedRunProfileCannotBeAudited() throws SQLException {
        String other="other-"+UUID.randomUUID();profiles.add(other);
        update("INSERT INTO embedding_profile(profile_id,provider,model,dimensions,status) VALUES(?,'fixture','none',3,'BUILDING')",other);
        update("UPDATE retrieval_index_run SET profile_id=? WHERE id=?",other,run);refused(row());
    }
    @Test void mismatchedRunChunkingCannotBeAudited() throws SQLException {
        update("UPDATE retrieval_index_run SET chunking_version='span-v2' WHERE id=?",run);refused(row());
    }
    @Test void checksumHexCaseDoesNotChangeIdentity() throws SQLException {
        var r=row();var upper=new CitationAuditRecord(r.citationId(),chunk,r.route(),now,source,"v1",sha(TEXT).toUpperCase(Locale.ROOT),TEXT);
        recorded(upper);persisted(upper,entry);
    }
    @Test void duplicateCitationCannotBecomeSecondSuccessfulAudit() throws SQLException {
        var r=row();recorded(r);assertThatThrownBy(()->audit.record(r)).isInstanceOf(IllegalStateException.class);persisted(r,entry);
    }
    @Test void oldRetrievalRouteRemainsSupported() throws SQLException {
        var legacy=new JdbcCitationAuditRepository(dataSource);
        var r=new CitationAuditRecord("legacy-"+UUID.randomUUID(),chunk,"RETRIEVAL_AUGMENTED",now);
        legacy.record(r);persisted(r,entry);
    }
    @Test void realLexicalCaptureAuditAndDecisionAreConnected() throws SQLException {
        var lexical=new JdbcLexicalCandidateRetriever(dataSource,new RetrievalEligibilityFilter(Clock.fixed(now,ZoneOffset.UTC)),profile,"PUBLIC_ELECTIVE");
        var retrieved=new HybridRetrievalService(new HybridCandidateFuser()).retrieve("合成条款",10,1,lexical,(q,n)->List.of()).chunks();
        var verifier=new RuleCheckEvidenceVerifier(new JdbcRuleCheckEvidenceReader(dataSource,profile,"span-v1","PUBLIC_ELECTIVE"));
        var capture=new RuleCheckEvidenceCapture(verifier,()->"captured-"+UUID.randomUUID(),audit,Clock.fixed(now,ZoneOffset.UTC));
        var captured=capture.capture(retrieved);assertThat(captured.accepted()).isTrue();
        var snapshot=captured.snapshots().getFirst();
        persisted(new CitationAuditRecord(snapshot.citationId(),chunk,"RULE_CHECK_CAPTURE",now),entry);
        var binding=new RuleCheckRuleTemplate.EvidenceBinding(source,chunk,"v1",sha(TEXT),0,TEXT.length(),TEXT);
        var rule=new RuleCheckRuleTemplate("synthetic-only","v1",RuleCheckRuleTemplate.ReviewState.APPROVED,"合成测试责任",java.time.LocalDate.of(2026,10,8),
                List.of(new RuleCheckRuleTemplate.Fact("limit","合成规则每期上限4",true,Map.of(),List.of(binding))),List.of(),List.of(),List.of());
        assertThat(new RuleCheckDecisionService(verifier).decide(rule,Map.of(),captured.snapshots()).status()).isEqualTo(RuleCheckDecision.Status.ANSWERED);
        update("UPDATE knowledge_source SET publication_status='ARCHIVED',visibility_scope='INTERNAL_ONLY' WHERE id=?",source);
        assertThat(new RuleCheckDecisionService(verifier).decide(rule,Map.of(),captured.snapshots()).status()).isEqualTo(RuleCheckDecision.Status.INSUFFICIENT_EVIDENCE);
    }
    private void update(String sql,Object...values) throws SQLException {
        try(var c=dataSource.getConnection();var s=c.prepareStatement(sql)){for(int i=0;i<values.length;i++)s.setObject(i+1,values[i]);s.executeUpdate();}
    }
    private EmbeddingClient fixedEmbedding() {
        return new EmbeddingClient() {
            public float[] embed(String query) {return new float[]{1,0,0};}
            public int dimensions() {return 3;}
        };
    }
    private RuleCheckRuleTemplate syntheticRule() {
        var binding=new RuleCheckRuleTemplate.EvidenceBinding(source,chunk,"v1",sha(TEXT),0,TEXT.length(),TEXT);
        return new RuleCheckRuleTemplate("synthetic-only","v1",RuleCheckRuleTemplate.ReviewState.APPROVED,
                "合成测试责任",java.time.LocalDate.of(2026,10,8),
                List.of(new RuleCheckRuleTemplate.Fact("limit","合成上限4",true,Map.of(),List.of(binding))),List.of(),List.of(),List.of());
    }
    @Test void bothRetrieversFilterFixedChunkingBeforeReturningCandidates() throws SQLException {
        addEntry(UUID.randomUUID(),UUID.randomUUID(),profile,"span-v2");
        update("UPDATE retrieval_index_entry SET embedding='[1,0,0]'::vector WHERE chunk_id=?",chunk);
        var filter=new RetrievalEligibilityFilter(Clock.fixed(now,ZoneOffset.UTC));
        var lexical=new JdbcLexicalCandidateRetriever(dataSource,filter,profile,"PUBLIC_ELECTIVE","span-v1");
        var vector=new JdbcVectorCandidateRetriever(dataSource,filter,profile,"PUBLIC_ELECTIVE","span-v1",fixedEmbedding());
        assertThat(lexical.retrieve("合成条款",20)).hasSize(1);
        assertThat(vector.retrieve("合成条款",20)).hasSize(1);
        assertThat(new JdbcLexicalCandidateRetriever(dataSource,filter,profile,"PUBLIC_ELECTIVE","missing-cut").retrieve("合成条款",20)).isEmpty();
        assertThat(new JdbcVectorCandidateRetriever(dataSource,filter,profile,"PUBLIC_ELECTIVE","missing-cut",fixedEmbedding()).retrieve("合成条款",20)).isEmpty();
    }
    @Test void factoryConnectsActualSqlRetrievalCaptureAuditAndDecision() throws SQLException {
        addEntry(UUID.randomUUID(),UUID.randomUUID(),profile,"span-v2");
        update("UPDATE retrieval_index_entry SET embedding='[1,0,0]'::vector WHERE chunk_id=?",chunk);
        var catalogue=List.of(new RuleCheckApplicationService.CatalogEntry(syntheticRule(),"合成上限查询"));
        String citation="factory-"+UUID.randomUUID();
        var settings=new RuleCheckRuntimeSettings(profile,"span-v1","PUBLIC_ELECTIVE","v1",20,5);
        var service=RuleCheckRuntimeFactory.create(dataSource,settings,()->catalogue,(q,o)->"synthetic-only",
                fixedEmbedding(),()->citation,Clock.fixed(now,ZoneOffset.UTC));
        var result=service.check("合成条款",Map.of());
        assertThat(result.status()).isEqualTo(RuleCheckDecision.Status.ANSWERED);
        assertThat(result.confirmedFacts().getFirst().evidence().getFirst().citationId()).isEqualTo(citation);
        persisted(new CitationAuditRecord(citation,chunk,"RULE_CHECK_CAPTURE",now),entry);
        var wrongSettings=new RuleCheckRuntimeSettings(profile,"missing-cut","PUBLIC_ELECTIVE","v1",20,5);
        var wrong=RuleCheckRuntimeFactory.create(dataSource,wrongSettings,()->catalogue,(q,o)->"synthetic-only",
                fixedEmbedding(),()->"unused",Clock.fixed(now,ZoneOffset.UTC));
        assertThat(wrong.check("合成条款",Map.of()).status()).isEqualTo(RuleCheckDecision.Status.INSUFFICIENT_EVIDENCE);
    }
    @Test void factoryRefusesSourceWithdrawnBetweenAuditAndDecision() throws SQLException {
        var catalogue=List.of(new RuleCheckApplicationService.CatalogEntry(syntheticRule(),"合成上限查询"));
        var loads=new AtomicInteger();
        java.util.function.Supplier<List<RuleCheckApplicationService.CatalogEntry>> dynamic=()->{
            if(loads.incrementAndGet()==2) {
                try {update("UPDATE knowledge_source SET publication_status='ARCHIVED',visibility_scope='INTERNAL_ONLY' WHERE id=?",source);}
                catch(SQLException e) {throw new IllegalStateException(e);}
            }
            return catalogue;
        };
        String citation="withdraw-"+UUID.randomUUID();
        var service=RuleCheckRuntimeFactory.create(dataSource,new RuleCheckRuntimeSettings(profile,"span-v1","PUBLIC_ELECTIVE","v1",20,5),
                dynamic,(q,o)->"synthetic-only",fixedEmbedding(),()->citation,Clock.fixed(now,ZoneOffset.UTC));
        assertThat(service.check("合成条款",Map.of()).status()).isEqualTo(RuleCheckDecision.Status.INSUFFICIENT_EVIDENCE);
        assertThat(loads.get()).isEqualTo(2);
        persisted(new CitationAuditRecord(citation,chunk,"RULE_CHECK_CAPTURE",now),entry);
    }
    @Test void factoryKeepsLexicalEvidenceWhenActualEmbeddingAdapterFailuresOccur() throws SQLException {
        var catalogue=List.of(new RuleCheckApplicationService.CatalogEntry(syntheticRule(),"合成上限查询"));
        var failures=List.of(new ModelCallFailedException("合成供应商故障",new IllegalStateException()),
                new ModelOutputFormatException("合成输出故障"));
        for(RuntimeException failure:failures) {
            String citation="fallback-"+UUID.randomUUID();
            EmbeddingClient broken=new EmbeddingClient() {
                public int dimensions() {return 3;}
                public float[] embed(String query) {throw failure;}
            };
            var service=RuleCheckRuntimeFactory.create(dataSource,new RuleCheckRuntimeSettings(profile,"span-v1","PUBLIC_ELECTIVE","v1",20,5),
                    ()->catalogue,(q,o)->"synthetic-only",broken,()->citation,Clock.fixed(now,ZoneOffset.UTC));
            assertThat(service.check("合成条款",Map.of()).status()).isEqualTo(RuleCheckDecision.Status.ANSWERED);
            persisted(new CitationAuditRecord(citation,chunk,"RULE_CHECK_CAPTURE",now),entry);
        }
    }
    private RuleCheckApplicationService continuationFactory(AtomicInteger selections) {
        var original=syntheticRule();var fact=original.facts().getFirst();
        var condition=new RuleCheckRuleTemplate.Condition("type","合成类型",List.of("ordinary","other"));
        var rule=new RuleCheckRuleTemplate(original.ruleId(),original.referenceRevision(),original.reviewState(),original.reviewer(),original.reviewedAt(),
            List.of(new RuleCheckRuleTemplate.Fact(fact.id(),fact.text(),false,Map.of("type","ordinary"),fact.evidenceBindings())),List.of(condition),List.of(),List.of());
        var catalogue=List.of(new RuleCheckApplicationService.CatalogEntry(rule,"合成续答范围"));
        return RuleCheckRuntimeFactory.create(dataSource,new RuleCheckRuntimeSettings(profile,"span-v1","PUBLIC_ELECTIVE","v1",20,5),
            ()->catalogue,(q,o)->{selections.incrementAndGet();return "synthetic-only";},fixedEmbedding(),()->"round-"+UUID.randomUUID(),Clock.fixed(now,ZoneOffset.UTC));
    }
    private int currentAuditCount() throws SQLException {
        try(var c=dataSource.getConnection();var p=c.prepareStatement("SELECT count(*) FROM citation_audit WHERE index_entry_id=?")) {
            p.setObject(1,entry);try(var rows=p.executeQuery()){rows.next();return rows.getInt(1);}
        }
    }
    @Test void actualJdbcContinuationRetakesEvidenceAndAuditsWithoutReselectingRule() throws SQLException {
        var selections=new AtomicInteger();var service=continuationFactory(selections);
        var first=service.checkWithContext("合成条款",Map.of());assertThat(first.continuation()).isNotNull();
        assertThat(first.decision().status()).isEqualTo(RuleCheckDecision.Status.NEED_CLARIFICATION);assertThat(currentAuditCount()).isEqualTo(1);
        var next=service.resume(first.continuation(),Map.of("type","ordinary"));
        assertThat(next.decision().status()).isEqualTo(RuleCheckDecision.Status.ANSWERED);assertThat(next.continuation()).isNull();
        assertThat(next.decision().confirmedFacts().getFirst().evidence().getFirst().text()).isEqualTo(TEXT);
        assertThat(selections).hasValue(1);assertThat(currentAuditCount()).isEqualTo(2);
    }
    @Test void actualJdbcWithdrawalBetweenRoundsRefusesStoredContinuation() throws SQLException {
        var selections=new AtomicInteger();var service=continuationFactory(selections);
        var first=service.checkWithContext("合成条款",Map.of());assertThat(first.continuation()).isNotNull();
        update("UPDATE knowledge_source SET publication_status='ARCHIVED',visibility_scope='INTERNAL_ONLY' WHERE id=?",source);
        var next=service.resume(first.continuation(),Map.of("type","ordinary"));
        assertThat(next.decision().status()).isEqualTo(RuleCheckDecision.Status.INSUFFICIENT_EVIDENCE);
        assertThat(next.decision().confirmedFacts()).isEmpty();assertThat(next.continuation()).isNull();
        assertThat(selections).hasValue(1);assertThat(currentAuditCount()).isEqualTo(1);
    }
    @Test void actualJdbcFinalRecheckRejectsPostDecisionPublicationVersionBodyHashAndCutChanges() throws SQLException {
        var catalogue=List.of(new RuleCheckApplicationService.CatalogEntry(syntheticRule(),"合成上限查询"));
        var service=RuleCheckRuntimeFactory.create(dataSource,new RuleCheckRuntimeSettings(profile,"span-v1","PUBLIC_ELECTIVE","v1",20,5),
            ()->catalogue,(q,o)->"synthetic-only",fixedEmbedding(),()->"release-"+UUID.randomUUID(),Clock.fixed(now,ZoneOffset.UTC));
        var result=service.checkWithContext("合成条款",Map.of());assertThat(result.decision().status()).isEqualTo(RuleCheckDecision.Status.ANSWERED);
        int audits=currentAuditCount();assertThat(service.isCurrent(result)).isTrue();
        update("UPDATE knowledge_source SET publication_status='ARCHIVED',visibility_scope='INTERNAL_ONLY' WHERE id=?",source);
        assertThat(service.isCurrent(result)).isFalse();
        update("UPDATE knowledge_source SET publication_status='PUBLISHED',visibility_scope='STUDENT_VISIBLE' WHERE id=?",source);
        assertThat(service.isCurrent(result)).isTrue();
        update("UPDATE knowledge_source SET source_version='v2' WHERE id=?",source);assertThat(service.isCurrent(result)).isFalse();
        update("UPDATE knowledge_source SET source_version='v1' WHERE id=?",source);assertThat(service.isCurrent(result)).isTrue();
        String changed="合成上限40";update("UPDATE knowledge_chunk SET content=?,content_checksum=? WHERE id=?",changed,sha(changed),chunk);
        update("UPDATE retrieval_index_entry SET content_checksum=? WHERE id=?",sha(changed),entry);assertThat(service.isCurrent(result)).isFalse();
        update("UPDATE knowledge_chunk SET content=?,content_checksum=? WHERE id=?",TEXT,sha(TEXT),chunk);
        update("UPDATE retrieval_index_entry SET content_checksum=? WHERE id=?",sha(TEXT),entry);assertThat(service.isCurrent(result)).isTrue();
        update("UPDATE retrieval_index_entry SET chunking_version='changed-cut' WHERE id=?",entry);assertThat(service.isCurrent(result)).isFalse();
        update("UPDATE retrieval_index_entry SET chunking_version='span-v1' WHERE id=?",entry);
        assertThat(service.isCurrent(result)).isTrue();assertThat(currentAuditCount()).isEqualTo(audits);
    }
    @Test void actualJdbcFinalRecheckAlsoRejectsPendingConditionWithoutOutgoingQuotes() throws SQLException {
        var selections=new AtomicInteger();var service=continuationFactory(selections);var result=service.checkWithContext("合成条款",Map.of());
        assertThat(result.decision().status()).isEqualTo(RuleCheckDecision.Status.NEED_CLARIFICATION);assertThat(result.decision().confirmedFacts()).isEmpty();
        assertThat(service.isCurrent(result)).isTrue();update("UPDATE knowledge_source SET publication_status='ARCHIVED',visibility_scope='INTERNAL_ONLY' WHERE id=?",source);
        assertThat(service.isCurrent(result)).isFalse();assertThat(selections).hasValue(1);assertThat(currentAuditCount()).isEqualTo(1);
    }
    @Test void actualJdbcUnclaimedCapturedChunkBodyChangeCannotHideBehindOldChecksumFields() throws SQLException {
        UUID otherChunk=UUID.randomUUID();additionalChunks.add(otherChunk);
        update("INSERT INTO knowledge_chunk(id,source_id,chunk_index,source_locator,page_number,content,content_checksum) VALUES(?,?,1,'合成页2',2,?,?)",otherChunk,source,TEXT,sha(TEXT));
        update("INSERT INTO retrieval_index_entry(id,run_id,profile_id,chunk_id,source_version,chunking_version,content_checksum) VALUES(?,?,?,?,'v1','span-v1',?)",UUID.randomUUID(),run,profile,otherChunk,sha(TEXT));
        update("UPDATE retrieval_index_run SET indexed_entries=2 WHERE id=?",run);
        var catalogue=List.of(new RuleCheckApplicationService.CatalogEntry(syntheticRule(),"合成上限查询"));
        var service=RuleCheckRuntimeFactory.create(dataSource,new RuleCheckRuntimeSettings(profile,"span-v1","PUBLIC_ELECTIVE","v1",20,5),
            ()->catalogue,(q,o)->"synthetic-only",fixedEmbedding(),()->"unused-"+UUID.randomUUID(),Clock.fixed(now,ZoneOffset.UTC));
        var result=service.checkWithContext("合成条款",Map.of());assertThat(result.decision().status()).isEqualTo(RuleCheckDecision.Status.ANSWERED);
        assertThat(result.releaseBinding().references()).hasSize(2);assertThat(service.isCurrent(result)).isTrue();
        // 模拟正文漂移但checksum字段未更新；必须计算未输出片段的实际hash，不能只比两份旧字段。
        update("UPDATE knowledge_chunk SET content='合成未使用片段正文变化' WHERE id=?",otherChunk);
        assertThat(service.isCurrent(result)).isFalse();
    }
    private static String sha(String text) {
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));}
        catch(Exception e){throw new AssertionError(e);}
    }
}
