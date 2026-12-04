package com.zhku.knowledge.ruleagent.web;

import com.fasterxml.jackson.databind.*;
import com.zhku.knowledge.feedback.AnswerFeedbackRating;
import com.zhku.knowledge.feedback.AnswerFeedbackRepository;
import com.zhku.knowledge.ruleagent.*;
import com.zhku.knowledge.rulecheck.*;
import com.zhku.knowledge.security.*;
import com.zhku.knowledge.rulecheck.web.RuleCheckAuthController;
import java.net.*;
import java.net.http.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.springframework.boot.*;
import org.springframework.boot.autoconfigure.*;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static com.zhku.knowledge.ruleagent.RuleAgentContract.*;
import com.zhku.agent.agent.runtime.*;

/** 随机回环HTTP、真实安全链/TaskStore；身份仓储与执行器显式为测试替身，零数据库/供应商。 */
@Timeout(90)
class RuleAgentTaskHttpTest {
    static final String P="/api/zhku/controlled-preview/v2";
    static final ObjectMapper JSON=new ObjectMapper();
    static final TrustedActor A=new TrustedActor(UUID.randomUUID(),TrustedActor.Role.USER,0);
    static final TrustedActor B=new TrustedActor(UUID.randomUUID(),TrustedActor.Role.USER,0);
    static final TrustedActor ADMIN=new TrustedActor(UUID.randomUUID(),TrustedActor.Role.MAINTAINER,0);
    static final AtomicInteger runs=new AtomicInteger();
    static final List<Map<String,Object>> exchanges=Collections.synchronizedList(new ArrayList<>());
    static final BlockingQueue<Runnable> queue=new LinkedBlockingQueue<>();
    static final AtomicBoolean originalCurrent=new AtomicBoolean(true);
    static final UUID TOKEN=UUID.randomUUID(),SOURCE=UUID.randomUUID(),CHUNK=UUID.randomUUID();
    static final String QUOTE="合成条款：仅用于接口验收。";
    static final String HASH=sha(QUOTE);
    static String sha(String value){try{return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));}catch(Exception e){throw new IllegalStateException(e);}}
    @SpringBootConfiguration(proxyBeanMethods=false)
    @EnableAutoConfiguration(exclude={DataSourceAutoConfiguration.class,UserDetailsServiceAutoConfiguration.class})
    @Import({RuleCheckPreviewSecurityConfiguration.class,RuleCheckAuthController.class,RuleAgentHttpConfiguration.class})
    static class App {
        @Bean Clock clock(){return Clock.systemUTC();}
        @Bean PreviewIdentityRepository identities(){
            var repo=mock(PreviewIdentityRepository.class);
            for(var entry:Map.of("student-a",A,"student-b",B,"maintainer",ADMIN).entrySet())
                when(repo.authenticate(eq(entry.getKey()),any(char[].class))).thenAnswer(call ->
                    Arrays.equals(call.getArgument(1, char[].class), "synthetic-only-password".toCharArray())
                        ? Optional.of(new PreviewPrincipal(entry.getValue())) : Optional.empty());
            return repo;
        }
        @Bean RuleAgentTaskStore.Factory factory(RuleAgentTaskToolsRegistry registry){return (owner,task)->new RuleAgentTaskStore.Work(){
            public boolean revalidate(ResultEnvelope old){return old.evidence().stream().allMatch(e->registry.read(owner,task,e.originalToken()).isPresent());}
            public RuleAgentRunner.Outcome run(AgentRunContext context,RuleAgentRunner.Input input){
                runs.incrementAndGet();context.start();
                // E13 跨层样本：模拟“查证正常完成、但当期资料不足且无办理能力”的真实终态，
                // 与 RuleResultPublisher 的 unsupportedDemand 分支保持同形，供 HTTP/前端契约对照。
                boolean insufficient=input.question().equals("今晚补选几点关？帮我补上。");
                boolean waiting=Set.of("澄清","我那门选修挂了，下次直接再上一遍就好了吧？").contains(input.question())&&input.userConditions().isEmpty();
                boolean incomplete=input.question().equals("漏答"),unresolved=input.question().equals("理解未完成");
                boolean failed=input.question().equals("故障")||incomplete||unresolved,gap=Set.of("缺证","这学期公选补选今晚几点关？现在还能帮我补上吗？").contains(input.question());
                var issue=insufficient?new Issue("material-gap",IssueKind.DATA_GAP,ReasonCode.UNSUPPORTED_DEMAND,
                        "当前可用的资料中没有足以确认当期截止时间的依据，无法确认今晚补选几点关闭。",
                        "本系统没有办理补选的权限，无法代为办理；请登录教务系统或联系教务处核实当期通知。"):
                    waiting?new Issue("condition",IssueKind.CLARIFICATION,ReasonCode.MISSING_CONDITION,"请确认课程类别","补充必要条件"):
                    failed?new Issue("failure",IssueKind.PROCESSING_FAILURE,incomplete?ReasonCode.ANSWER_COVERAGE_INCOMPLETE:unresolved?ReasonCode.QUESTION_UNDERSTANDING_UNRESOLVED:ReasonCode.MODEL_UNAVAILABLE,"模型处理失败","稍后重新查证"):
                    new Issue("gap",IssueKind.DATA_GAP,ReasonCode.CURRENT_NOTICE_MISSING,"未取得当期通知","核对当期通知");
                boolean claim=!waiting&&(!failed||incomplete)&&!gap&&!insufficient;
                boolean partial=input.question().equals("部分")||incomplete;
                var items=List.of(new Subquestion("q1",claim?(partial?Coverage.PARTIAL:Coverage.COMPLETE):Coverage.NONE,
                    claim?List.of(new Claim("answer","fixture-fact","合成确认内容",Map.of(),ConditionSource.USER_DECLARED)):List.of(),
                    claim&&!partial?List.of():List.of(issue),waiting?List.of(new Clarification("courseType","课程类别？",List.of("PUBLIC","PROFESSIONAL"))):List.of()));
                var tools=registry.open(owner,task);
                List<Evidence> evidence=List.of();
                if(claim){var found=tools.search(owner,task,context.runId(),1,new Search("q1","合成条款"));var read=tools.read(owner,task,context.runId(),2,new Read("q1",List.of(found.candidates().getFirst().handle())));evidence=read.observation().evidence();}
                var relations=claim?List.of(new EvidenceRelation(evidence.getFirst().id(),"q1",EvidenceRole.CLAIM,"answer")):List.<EvidenceRelation>of();
                var result=new ResultEnvelope(input.version(),context.runId(),"synthetic-http-v1","2025.9.2",items.getFirst().coverage(),items,evidence,relations);
                var state=failed?AgentRunState.FAILED:waiting||gap||partial||insufficient?AgentRunState.INCOMPLETE:AgentRunState.SUCCEEDED;
                context.finish(state);context.cleanupOnce(()->{});context.signalTermination();context.publishTermination();
                return new RuleAgentRunner.Outcome(new TaskSnapshot(3,task,UUID.randomUUID(),context.runId(),input.version(),waiting?TaskStatus.WAITING_USER:failed?TaskStatus.FAILED:TaskStatus.RESOLVED,state,true,result,waiting?UUID.randomUUID():null,new Execution(Mode.ONLINE,incomplete?5:0,claim?2:0,false,claim?AnswerSource.VERIFIED_RULE_ONLY:AnswerSource.NONE,ReplayCoverage.NOT_APPLICABLE)),List.of());
            }
        };}
        @Bean(name="ruleAgentHttpExecutor") java.util.concurrent.Executor executor(){return queue::add;}
        @Bean RuleAgentTaskToolsRegistry registry(Clock clock){
            return new RuleAgentTaskToolsRegistry((owner,task)->{
                var binding=new RuleCheckRuleTemplate.EvidenceBinding(SOURCE,CHUNK,"2025.9.2",HASH,0,QUOTE.length(),QUOTE);
                var fact=new RuleCheckRuleTemplate.Fact("fixture-fact","合成确认内容",true,Map.of(),List.of(binding));
                var rule=new RuleCheckRuleTemplate("fixture","2025.9.2",RuleCheckRuleTemplate.ReviewState.APPROVED,"SYNTHETIC_TEST",java.time.LocalDate.of(2026,10,14),List.of(fact),List.of(),List.of(),List.of());
                var candidate=new com.zhku.knowledge.retrieval.RetrievedChunk(CHUNK,QUOTE,"synthetic","synthetic",1,"2025.9.2",HASH,SOURCE);
                return new RuleAgentEvidenceTools(owner,task,new RuleCheckRuntimeSettings("p","c","s","2025.9.2",20,5),()->List.of(new RuleCheckApplicationService.CatalogEntry(rule,"合成范围")),(q,n)->List.of(candidate),
                    (s,c)->Optional.of(new RuleCheckEvidenceSnapshot("current",SOURCE,CHUNK,"2025.9.2",HASH,QUOTE,originalCurrent.get())),r->{},clock);
            },clock,RuleAgentTaskStore.DEFAULT_LIMITS.maxTasks());
        }
        @Bean RuleCheckOriginalEvidenceService locator(){return new RuleCheckOriginalEvidenceService((s,c)->Optional.of(new RuleCheckLocatedEvidence(new RuleCheckEvidenceSnapshot("current",SOURCE,CHUNK,"2025.9.2",HASH,QUOTE,originalCurrent.get()),"合成手册",null,"合成条款",null,null)),"2025.9.2",Set.of());}
    }
    private static SpringApplication application() {
        var app=new SpringApplication(App.class);app.setAdditionalProfiles("zhku-rule-check-preview");
        var settings=new HashMap<String,Object>();
        settings.put("server.port","0");settings.put("server.address","127.0.0.1");settings.put("server.servlet.context-path","/api");
        settings.put("server.servlet.session.timeout","15m");settings.put("server.servlet.session.persistent","false");settings.put("server.servlet.session.tracking-modes","cookie");
        settings.put("server.servlet.session.cookie.name","ZHKU_RULE_CHECK_SESSION");settings.put("server.servlet.session.cookie.path",P);
        settings.put("server.servlet.session.cookie.http-only","true");settings.put("server.servlet.session.cookie.secure","false");settings.put("server.servlet.session.cookie.same-site","strict");
        settings.put("zhku.rule-check-preview.enabled","true");settings.put("zhku.rule-agent-http.enabled","true");settings.put("logging.level.root","ERROR");settings.put("spring.main.allow-bean-definition-overriding","true");
        settings.put("spring.config.location","optional:classpath:/http-fixture-no-config.yml");
        app.setDefaultProperties(settings);
        return app;
    }

    @Test void actualHttpLifecycleIdentityVersionsOriginalsAndExit()throws Exception{
        runs.set(0);queue.clear();exchanges.clear();originalCurrent.set(true);
        int port;
        try(var context=(ServletWebServerApplicationContext)application().run()){
            port=context.getWebServer().getPort();var a=new User(port);var b=new User(port);var admin=new User(port);var anonymous=new User(port);
            assertThat(anonymous.get("/tasks/capabilities").statusCode()).isEqualTo(401);
            a.login("student-a");b.login("student-b");admin.login("maintainer");
            assertThat(admin.get("/tasks/capabilities").statusCode()).isEqualTo(403);
            assertThat(a.get("/tasks/capabilities").statusCode()).isEqualTo(200);
            var form=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+P+"/tasks")).header("Content-Type","application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString("question="+"x".repeat(70000))).build();
            assertThat(a.client.send(form,HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(415);
            String key=UUID.randomUUID().toString();var body=Map.of("question","澄清","clientRequestId",key);
            assertThat(a.post("/tasks",body,false).statusCode()).isEqualTo(403);
            assertThat(a.post("/tasks",Map.of("question","问题","clientRequestId",key,"actorId",B.userId()),true).statusCode()).isEqualTo(400);
            assertThat(a.send("POST","/tasks","{\"question\":\"一\",\"question\":\"二\",\"clientRequestId\":\""+key+"\"}",true).statusCode()).isEqualTo(400);
            assertThat(a.send("POST","/tasks","x".repeat(65537),true).statusCode()).isEqualTo(413);
            var accepted=a.post("/tasks",body,true);assertThat(accepted.statusCode()).isEqualTo(202);assertThat(accepted.headers().firstValue("Cache-Control")).hasValue("no-store");
            var ticket=JSON.readTree(accepted.body());String task=ticket.path("taskId").asText();
            assertThat(JSON.readTree(a.post("/tasks",body,true).body()).path("duplicate").asBoolean()).isTrue();
            assertThat(a.post("/tasks",Map.of("question","不同问题","clientRequestId",key),true).statusCode()).isEqualTo(409);
            assertThat(a.get("/tasks/requests/CREATE/"+key).statusCode()).isEqualTo(200);
            assertThat(b.get("/tasks/"+task).statusCode()).isEqualTo(404);
            assertThat(b.get("/tasks/requests/CREATE/"+key).statusCode()).isEqualTo(404);
            assertThat(JSON.readTree(a.get("/tasks/"+task).body()).path("terminated").asBoolean()).isFalse();
            assertThat(runs.get()).isZero();queue.remove().run();assertThat(runs.get()).isEqualTo(1);
            var waiting=JSON.readTree(a.get("/tasks/"+task).body());assertThat(waiting.path("taskStatus").asText()).isEqualTo("WAITING_USER");
            assertThat(waiting.path("terminated").asBoolean()).isTrue();
            var pendingFeedback = a.post("/tasks/" + task + "/feedback",
                    Map.of("runId", waiting.path("runId").asText(),
                            "rating", "INACCURATE", "reason", "OTHER"), true);
            assertThat(pendingFeedback.statusCode()).isEqualTo(409);
            assertThat(JSON.readTree(pendingFeedback.body()).path("code").asText()).isEqualTo("TASK_CONFLICT");
            var message=new HashMap<String,Object>();message.put("message","PUBLIC");message.put("continuationToken",waiting.path("continuationToken").asText());message.put("expectedVersion",1);message.put("clientRequestId",UUID.randomUUID());
            assertThat(a.post("/tasks/"+task+"/messages",message,true).statusCode()).isEqualTo(409);
            message.put("expectedVersion",1.5);assertThat(a.post("/tasks/"+task+"/messages",message,true).statusCode()).isEqualTo(400);
            message.put("expectedVersion",waiting.path("version").asLong());
            assertThat(a.post("/tasks/"+task+"/messages",message,true).statusCode()).isEqualTo(202);
            assertThat(a.post("/tasks/"+task+"/messages",message,true).statusCode()).isEqualTo(202);
            message.put("clientRequestId",UUID.randomUUID());assertThat(a.post("/tasks/"+task+"/messages",message,true).statusCode()).isEqualTo(409);
            queue.remove().run();assertThat(runs.get()).isEqualTo(2);
            var resolved=JSON.readTree(a.get("/tasks/"+task).body());assertThat(resolved.path("taskStatus").asText()).isEqualTo("RESOLVED");
            String originalToken=resolved.path("result").path("evidence").get(0).path("originalToken").asText();
            assertThat(b.get("/tasks/"+task+"/originals/"+originalToken).statusCode()).isEqualTo(404);
            assertThat(a.get("/tasks/"+task+"/originals/"+UUID.randomUUID()).statusCode()).isEqualTo(404);
            assertThat(a.get("/tasks/"+task+"/originals/"+originalToken).statusCode()).isEqualTo(200);
            originalCurrent.set(false);
            assertThat(a.get("/tasks/"+task+"/originals/"+originalToken).statusCode()).isEqualTo(409);
            // 刷新/恢复读取的也是已发布快照，不能绕过原文入口继续泄露已撤销的结论。
            var withdrawn=a.get("/tasks/"+task);
            assertThat(withdrawn.statusCode()).isEqualTo(409);
            assertThat(withdrawn.body()).doesNotContain(QUOTE);
            originalCurrent.set(true);
            for(String question:List.of("部分","缺证","故障","取消","理解未完成","漏答")){
                var t=JSON.readTree(a.post("/tasks",Map.of("question",question,"clientRequestId",UUID.randomUUID()),true).body());String id=t.path("taskId").asText();
                if(question.equals("取消")){
                    var cancel=Map.of("runId",t.path("runId").asText(),"expectedVersion",t.path("version").asLong(),"clientRequestId",UUID.randomUUID());
                    assertThat(a.post("/tasks/"+id+"/cancel",cancel,true).statusCode()).isEqualTo(202);
                    assertThat(JSON.readTree(a.get("/tasks/"+id).body()).path("terminated").asBoolean()).isFalse();
                }
                queue.remove().run();var s=JSON.readTree(a.get("/tasks/"+id).body());
                assertThat(s.path("taskStatus").asText()).isEqualTo(Set.of("故障","理解未完成","漏答").contains(question)?"FAILED":question.equals("取消")?"STOPPED":"RESOLVED");
                assertThat(a.get("/tasks/"+id+"/originals/"+originalToken).statusCode()).isEqualTo(404);
                assertThat(s.path("result").path("coverage").asText()).isEqualTo(Set.of("部分","漏答").contains(question)?"PARTIAL":"NONE");
                if(question.equals("漏答")){assertThat(s.path("execution").path("modelAttemptCount").asInt()).isEqualTo(5);assertThat(s.path("result").path("items").get(0).path("issues").get(0).path("reasonCode").asText()).isEqualTo("ANSWER_COVERAGE_INCOMPLETE");}
                if(question.equals("理解未完成"))assertThat(s.path("result").path("items").get(0).path("issues").get(0).path("reasonCode").asText()).isEqualTo("QUESTION_UNDERSTANDING_UNRESOLVED");
            }
            a.logout();a.login("student-a");assertThat(a.get("/tasks/"+task).statusCode()).isEqualTo(404);
            assertThat(context.getBean(RuleAgentTaskStore.class).activeJobs()).isZero();assertThat(queue).isEmpty();
        }
        try(var socket=new java.net.Socket()){assertThatThrownBy(()->socket.connect(new InetSocketAddress("127.0.0.1",port),500)).isInstanceOf(java.io.IOException.class);}
        String directory=System.getProperty("zhku.rulecheck.evidenceDir","");if(!directory.isBlank())JSON.writerWithDefaultPrettyPrinter().writeValue(java.nio.file.Path.of(directory,"http-exchanges.json").toFile(),Map.of("schemaVersion",3,"executionMode","TEST_SIMULATION_NO_PROVIDER","sourceSha",System.getProperty("zhku.sourceSha","5ee26d897d21b9639eae6852d1fbfd14f0e3afd4"),"providerCalls",0,"databaseCalls",0,"resourcesExited",true,"exchanges",exchanges));
    }
    @Test void answerFeedbackRequiresOwnedTerminalRunAndDeduplicatesByRun() throws Exception {
        queue.clear();
        originalCurrent.set(true);
        try (var context = (ServletWebServerApplicationContext) application().run()) {
            int port = context.getWebServer().getPort();
            var owner = new User(port);
            var other = new User(port);
            var maintainer = new User(port);
            owner.login("student-a");
            other.login("student-b");
            maintainer.login("maintainer");

            var created = owner.post("/tasks", Map.of("question", "合成条款", "clientRequestId", UUID.randomUUID()), true);
            assertThat(created.statusCode()).isEqualTo(202);
            String runTrace = created.headers().firstValue("X-Trace-Id").orElseThrow();
            var task = JSON.readTree(created.body());
            String taskId = task.get("taskId").asText();
            String runId = task.get("runId").asText();
            String path = "/tasks/" + taskId + "/feedback";
            var payload = Map.of("runId", runId, "rating", "HELPFUL");

            assertThat(owner.post(path, payload, false).statusCode()).isEqualTo(403);
            assertThat(maintainer.post(path, payload, true).statusCode()).isEqualTo(403);
            assertThat(other.post(path, payload, true).statusCode()).isEqualTo(404);
            var active = owner.post(path, payload, true);
            assertThat(active.statusCode()).isEqualTo(409);
            assertThat(JSON.readTree(active.body()).get("code").asText()).isEqualTo("TASK_CONFLICT");
            queue.remove().run();

            assertThat(owner.post(path, Map.of("rating", "HELPFUL"), true).statusCode()).isEqualTo(400);
            assertThat(owner.post(path, Map.of("runId", runId, "traceId", "spoofed-trace", "rating", "HELPFUL"), true)
                    .statusCode()).isEqualTo(400);
            assertThat(owner.post(path, Map.of("runId", runId, "rating", "HELPFUL", "comment", "合成文本"), true)
                    .statusCode()).isEqualTo(400);
            assertThat(owner.post(path, Map.of("runId", runId, "rating", "INACCURATE"), true).statusCode()).isEqualTo(400);
            assertThat(owner.post(path, Map.of("rating", "HELPFUL", "runId", UUID.randomUUID()), true)
                    .statusCode()).isEqualTo(409);

            var createdFeedback = owner.post(path, payload, true);
            assertThat(createdFeedback.statusCode()).isEqualTo(201);
            assertThat(createdFeedback.headers().firstValue("Cache-Control")).hasValue("no-store");
            assertThat(createdFeedback.headers().firstValue("X-Trace-Id")).isPresent();
            var createdJson = JSON.readTree(createdFeedback.body());
            assertThat(createdJson.get("traceId").asText()).isEqualTo(runTrace);
            assertThat(createdJson.get("rating").asText()).isEqualTo("HELPFUL");
            assertThat(createdJson.get("reason").isNull()).isTrue();
            assertThat(createdJson.get("duplicate").asBoolean()).isFalse();

            // 模拟刷新页面后 GET 快照带回不同 HTTP X-Trace-Id，再次提交仍按服务端 runId 幂等保留首次 HELPFUL。
            var reloadedGet = owner.get("/tasks/" + taskId);
            assertThat(reloadedGet.statusCode()).isEqualTo(200);
            var duplicate = owner.post(path, Map.of("runId", runId, "rating", "INACCURATE", "reason", "OTHER"), true);
            assertThat(duplicate.statusCode()).isEqualTo(200);
            var duplicateJson = JSON.readTree(duplicate.body());
            assertThat(duplicateJson.get("duplicate").asBoolean()).isTrue();
            assertThat(duplicateJson.get("traceId").asText()).isEqualTo(runTrace);
            assertThat(duplicateJson.get("rating").asText()).isEqualTo("HELPFUL");
            assertThat(duplicateJson.get("reason").isNull()).isTrue();

            var secondCreated = owner.post("/tasks", Map.of("question", "合成条款", "clientRequestId", UUID.randomUUID()), true);
            assertThat(secondCreated.statusCode()).isEqualTo(202);
            String secondRunTrace = secondCreated.headers().firstValue("X-Trace-Id").orElseThrow();
            var secondTask = JSON.readTree(secondCreated.body());
            queue.remove().run();
            var secondFeedback = owner.post(
                    "/tasks/" + secondTask.get("taskId").asText() + "/feedback",
                    Map.of("runId", secondTask.get("runId").asText(), "rating", "INACCURATE", "reason", "OTHER"),
                    true);
            assertThat(secondFeedback.statusCode()).isEqualTo(201);
            assertThat(JSON.readTree(secondFeedback.body()).get("traceId").asText()).isEqualTo(secondRunTrace);

            var repository = context.getBean(AnswerFeedbackRepository.class);
            var events = repository.findByRatingBetween(AnswerFeedbackRating.HELPFUL, Instant.EPOCH, Instant.MAX);
            assertThat(events).singleElement().satisfies(event -> {
                assertThat(event.traceId()).isEqualTo(runTrace);
                assertThat(event.runId().toString()).isEqualTo(runId);
                assertThat(event.actorHash()).isEqualTo(sha(A.userId().toString()));
            });
            assertThat(repository.findByRatingBetween(AnswerFeedbackRating.INACCURATE, Instant.EPOCH, Instant.MAX))
                    .singleElement().satisfies(event -> {
                        assertThat(event.traceId()).isEqualTo(secondRunTrace);
                        assertThat(event.runId().toString()).isEqualTo(secondTask.get("runId").asText());
                    });
        }
    }

    static class User{
        final HttpClient client;final int port;JsonNode csrf;
        // 本机Vite代理只协商HTTP/1.1；禁止Java默认h2c Upgrade被WebSocket升级处理挂起。
        User(int port){this.port=port;var cookies=new CookieManager(null,CookiePolicy.ACCEPT_ALL);client=HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).cookieHandler(cookies).connectTimeout(Duration.ofSeconds(2)).build();}
        HttpResponse<String> get(String path)throws Exception{return send("GET",path,null,false);}
        HttpResponse<String> post(String path,Object body,boolean token)throws Exception{return send("POST",path,JSON.writeValueAsString(body),token);}
        HttpResponse<String> send(String method,String path,String body,boolean token)throws Exception{
            var req=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+P+path)).timeout(Duration.ofSeconds(3)).header("Accept","application/json");
            if(body!=null)req.header("Content-Type","application/json; charset=UTF-8");if(token)req.header(csrf.path("headerName").asText(),csrf.path("token").asText());
            var response=client.send(req.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(body)).build(),HttpResponse.BodyHandlers.ofString());
            if(path.startsWith("/tasks"))exchanges.add(Map.of("method",method,"path",path,"input",body==null?"":body.length()>4096?"OVERSIZE_SYNTHETIC_INPUT":body,"status",response.statusCode(),"actual",response.body()));
            return response;
        }
        void login(String login)throws Exception{
            csrf=JSON.readTree(get("/auth/csrf").body());var req=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+P+"/auth/login")).header("Content-Type","application/x-www-form-urlencoded").header(csrf.path("headerName").asText(),csrf.path("token").asText()).POST(HttpRequest.BodyPublishers.ofString("username="+login+"&password=synthetic-only-password")).build();
            assertThat(client.send(req,HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);csrf=JSON.readTree(get("/auth/csrf").body());
        }
        void logout()throws Exception{assertThat(send("POST","/auth/logout",null,true).statusCode()).isEqualTo(204);}
    }
}
