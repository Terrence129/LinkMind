package com.linkmind.conversation.work;

import com.linkmind.LinkMindApplication;
import com.linkmind.agent.tool.AgentTool;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.ConversationSchema;
import com.linkmind.conversation.assistant.OriginMapper;
import com.linkmind.conversation.context.ConversationContext;
import com.linkmind.conversation.session.Session;
import com.linkmind.conversation.session.SessionService;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.conversation.turn.TurnJournal;
import com.linkmind.conversation.turn.TurnQueue;
import com.linkmind.finance.input.PrivateInputs;
import com.linkmind.memory.PersonalContext;
import com.linkmind.model.ModelCatalog;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.CookieManager;
import java.net.URI;
import java.net.http.*;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

/** Loopback login, real Web submissions, grants, operation ledger and Work execution.
 * The model proposal is deterministic. No model, connector or external recipient is contacted. */
@EnabledIfEnvironmentVariable(named="LINKMIND_CONCURRENCY_TESTS",matches="1")
@EnabledIfEnvironmentVariable(named="LINKMIND_DB_PORT",matches="(?!5432$)[1-9][0-9]{3,4}")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WorkEntryDatabaseTest {
    private static final String OWNER="replay-a", OTHER="replay-b", PROFILE="/assistant/profile";
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final String ORIGIN="http://127.0.0.1:5173";
    private static final ModelCatalog.Choice CHOICE=new ModelCatalog.Choice("fixture","fixture");
    private final String schema="entry_test_"+UUID.randomUUID().toString().replace("-","");
    private final HttpClient http=HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
    private String base;
    private ConfigurableApplicationContext app;
    private JdbcTemplate bootstrap,db;
    private TransactionTemplate tx;
    private SessionService sessions;
    private OriginMapper origins;
    private WorkMapper works;
    private WorkService service;
    private ConversationMapper mapper;

    @BeforeAll void start() throws Exception {
        var env=System.getenv();
        String url="jdbc:postgresql://127.0.0.1:"+env.get("LINKMIND_DB_PORT")+"/linkmind_demo?currentSchema="+schema;
        bootstrap=new JdbcTemplate(new DriverManagerDataSource(url,env.getOrDefault("LINKMIND_DB_USER",System.getProperty("user.name")),
                env.getOrDefault("LINKMIND_DB_PASSWORD","")));
        bootstrap.execute("CREATE SCHEMA "+schema);
        app=new SpringApplicationBuilder(LinkMindApplication.class).profiles("replay").run(
                "--server.port=0","--server.address=127.0.0.1","--spring.datasource.url="+url,"--linkmind.web.origin="+ORIGIN,
                "--linkmind.replay.password-a=alpha","--linkmind.replay.password-b=beta",
                "--linkmind.model.primary.provider=fixture","--linkmind.model.primary.id=fixture",
                "--linkmind.model.primary.protocol=deepseek-chat","--linkmind.model.primary.key=fixture",
                "--linkmind.model.primary.url=http://127.0.0.1:1/unused",
                "--LINKMIND_CUSTOM_CONTEXT_WINDOW=131072","--LINKMIND_CUSTOM_MAX_OUTPUT=16384");
        app.getBean(ConversationSchema.class).ensureReady();
        db=app.getBean(JdbcTemplate.class);
        tx=app.getBean(TransactionTemplate.class);
        sessions=app.getBean(SessionService.class);
        origins=app.getBean(OriginMapper.class);
        works=app.getBean(WorkMapper.class);
        service=app.getBean(WorkService.class);
        mapper=app.getBean(ConversationMapper.class);
        base="http://127.0.0.1:"+app.getEnvironment().getProperty("local.server.port")+"/api";
        request("/session",Map.of("username",OWNER,"password","alpha"),200);
    }

    @AfterAll void close() {
        http.close();
        if (app!=null) app.close();
        if (bootstrap!=null) bootstrap.execute("DROP SCHEMA "+schema+" CASCADE");
    }

    private JsonNode request(String path,Object body,int status) throws Exception {
        return request(http,path,body,status);
    }

    private JsonNode request(HttpClient browser,String path,Object body,int status) throws Exception {
        var request=HttpRequest.newBuilder(URI.create(base+path)).header("Origin",ORIGIN);
        if (body!=null) request.header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        var response=browser.send(request.build(),HttpResponse.BodyHandlers.ofString());
        assertEquals(status,response.statusCode(),path);
        return response.body().isEmpty() ? JSON.nullNode() : JSON.readTree(response.body());
    }

    private Map<String,Object> input(String text) {
        return Map.of("clientMessageId",UUID.randomUUID(),"provider","fixture","model","fixture","text",text);
    }

    private record Proposal(Turn turn,Turn.Step step,UUID operation,UUID message,String name) {}

    private Proposal proposal(String owner, Session source, boolean user, String name) {
        var data=JSON.convertValue(input("检查公开版本"), Session.Submission.class);
        var receipt=user ? sessions.submit(owner,source.id(),data)
                : sessions.deliver(new Session.Input(source.id(),source.entry(),owner,CHOICE,"后台回执",UUID.randomUUID()),
                    null,Turn.WebSearch.OFF);
        if (user) assertEquals(receipt,sessions.submit(owner,source.id(),data));
        var turn=new Turn(receipt.turnId(),source.id(),owner,CHOICE,app.getBean(ModelCatalog.class).settings(CHOICE),null);
        db.update("""
                UPDATE conversation_turn SET state='RUNNING',execution_sequence=first_sequence,
                    worker_until=now()+interval '5 minutes' WHERE id=?
                """,turn.turnId());
        var reply=mapper.newReply(turn);
        var ids=JSON.writeValueAsString(List.of(receipt.messageId()));
        mapper.insertModelCall(new ConversationMapper.ModelCall(turn.turnId(),"INITIAL",reply.sequence()-1,ids,
                reply.id(),"[]","[]","[]",null,100,1,null,null));
        mapper.acceptInput(turn.turnId(),1,1);
        var scope=mapper.turnAccess(turn).scope(turn);
        var definitions=app.getBean("workCapabilities",AgentTool.Provider.class).tools(scope)
                .stream().map(AgentTool::definition).toList();
        var version=definitions.stream().filter(d -> d.name().equals(name)).findFirst().orElseThrow().version();
        var operation=UUID.randomUUID();
        mapper.insertTools(List.of(new ConversationMapper.ToolRow(source.id(),operation,turn.turnId(),1,0,
                "proposal",name,version,scope.grantVersion(),"fingerprint","PROPOSED",null,null)));
        var step=new Turn.Step(1,1,reply.sequence()-1,List.of(),reply,Turn.Inputs.EMPTY,definitions,
                List.of(),Map.of(),Map.of(),List.of(),new ConversationContext.Snapshot(scope,List.of(),PersonalContext.EMPTY,null));
        return new Proposal(turn,step,operation,receipt.messageId(),name);
    }

    private Turn.ToolProgress execute(Proposal p, JsonNode args) {
        return service.executeWorkTool(p.turn(),p.step(),p.name(),"proposal",args,()->null);
    }

    private JsonNode weekly() {
        return JSON.valueToTree(Map.of("title","复核资料","goal","核对变化","days",List.of(1),
                "time","11:00","zone","UTC","fixedText","复核到期"));
    }

    private UUID accept(Proposal p) {
        var result=execute(p,weekly());
        assertEquals("SUCCEEDED",result.state(),result.reason());
        assertEquals(result,execute(p,weekly()));
        app.getBean(TurnJournal.class).endTurn(p.turn().turnId(),"COMPLETED","STOP");
        return UUID.fromString(result.receipt().path("workId").asString());
    }

    @Test void claimOneCoalescedStaticSlotUnderConcurrentScansAndRedelivery() throws Exception {
        var chat=sessions.create(OTHER);
        var alarm=tx.execute(status -> {
            var p=proposal(OTHER,chat,true,WorkTools.RECURRING);
            var args=JSON.readTree("""
                {"title":"定点提醒","goal":"确认资料","fixedText":"到点复核","zone":"Asia/Shanghai","triggers":[
                  {"start":"2098-04-02T11:00:00+08:00","rrule":null,"except":[]},
                  {"start":"2098-04-02T11:00:00+08:00","rrule":"FREQ=DAILY;COUNT=1","except":[]}]}
                """);
            var result=execute(p,args);
            assertEquals("SUCCEEDED",result.state(),result.reason());
            app.getBean(TurnJournal.class).endTurn(p.turn().turnId(),"COMPLETED","STOP");
            UUID id=UUID.fromString(result.receipt().path("workId").asString());
            var view=service.viewWork(OTHER,id);
            assertEquals(1,view.schedule().upcoming().size());
            var rule=works.find(id).orElseThrow().schedule().orElseThrow().rule();
            var due=OffsetDateTime.now(java.time.ZoneOffset.UTC).minusSeconds(2).withNano(0);
            var once=new CalendarTrigger(due.toString(),null,List.of());
            works.changeSchedule(id,new WorkSchedule(null,null,rule.zone(),List.of(once,once),List.of()),due);
            return works.due(OTHER).stream().filter(a -> a.workId().equals(id)).findFirst().orElseThrow();
        });
        var inbox=app.getBean(WorkInbox.class);
        try (var pool=Executors.newFixedThreadPool(3)) {
            var calls=pool.invokeAll(Collections.nCopies(3,(Callable<Void>)()->{ inbox.wake(OTHER,alarm); return null; }));
            for (var call : calls) call.get();
            inbox.wake(OTHER,alarm);
            var view=service.viewWork(OTHER,alarm.workId());
            assertEquals("COMPLETED",view.state());
            assertNull(view.schedule().nextAt());
            assertEquals("RESULT",view.schedule().lastStatus());
            assertEquals(1,view.runs().size());
            assertEquals(1,view.deliveries().size());
            assertEquals("到点复核",view.deliveries().getFirst().text());
            assertEquals(0,db.queryForObject("SELECT count(*) FROM delegated_work_input WHERE work_id=?",Integer.class,view.id()));
        } finally {
            sessions.changeHistory(OTHER,chat.id(),"delete");
        }
    }

    @Test void adjustingAnotherInstanceDoesNotAdvanceOrDuplicateTheHead() {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            var source=sessions.create(OTHER);
            var id=accept(proposal(OTHER,source,true,WorkTools.RECURRING));
            var item=service.viewWork(OTHER,id);
            var first=item.schedule().nextAt();
            var third=first.plusWeeks(2);
            var move=new WorkSchedule.Change(UUID.randomUUID(),item.version(),WorkSchedule.Action.MOVE,
                    null,null,null,null,third.minusDays(1).toString(),third.toString());
            var moved=service.changeSchedule(OTHER,id,move);
            assertEquals(moved.version(),service.changeSchedule(OTHER,id,move).version());
            assertTrue(first.isEqual(moved.schedule().nextAt()));
            assertTrue(third.minusDays(1).isEqual(moved.schedule().upcoming().get(2)));
            assertTrue(third.plusWeeks(1).isEqual(moved.schedule().upcoming().get(3)));
            var paused=service.changeSchedule(OTHER,id,new WorkSchedule.Change(UUID.randomUUID(),moved.version(),
                    WorkSchedule.Action.PAUSE_TRIGGER,null,null,null));
            assertEquals("WAITING",paused.state());
            assertTrue(paused.schedule().paused());
            assertNull(paused.schedule().nextAt());
            db.update("UPDATE work_schedule SET next_at=now()-interval '10 seconds' WHERE work_id=?",id);
            assertFalse(works.due(OTHER).stream().anyMatch(a->a.workId().equals(id)));
            var resumed=service.changeSchedule(OTHER,id,new WorkSchedule.Change(UUID.randomUUID(),paused.version(),
                    WorkSchedule.Action.RESUME_TRIGGER,null,null,null));
            assertEquals("MISSED",resumed.schedule().lastStatus());
            assertTrue(resumed.deliveries().isEmpty());
            assertTrue(resumed.schedule().nextAt().isAfter(OffsetDateTime.now()));
        });
    }

    @Test void queuedAutomaticInputExpiresAndScopeChangesWithItsRevision() {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            var source=sessions.create(OTHER);
            var id=accept(proposal(OTHER,source,true,WorkTools.RECURRING));
            db.update("UPDATE work_schedule SET fixed_text=NULL,next_at=now()-interval '1 second' WHERE work_id=?",id);
            var due=works.due(OTHER).stream().filter(a -> a.workId().equals(id)).findFirst().orElseThrow();
            var inbox=app.getBean(WorkInbox.class);
            inbox.wake(OTHER,due);
            var turn=works.find(id).orElseThrow().lastTurnId();
            assertTrue(works.currentTrigger(turn));
            db.update("UPDATE work_schedule_run SET scheduled_for=now()-interval '3 minutes' WHERE work_id=?",id);
            assertFalse(works.currentTrigger(turn));
            db.update("UPDATE work_schedule_run SET scheduled_for=now() WHERE work_id=?",id);
            assertTrue(works.currentTrigger(turn));
            db.update("UPDATE work_schedule SET revision=revision+1 WHERE work_id=?",id);
            assertFalse(works.currentTrigger(turn));
        });
    }

    @Test void ownerReferenceSurvivesRetryButCannotSelectAnotherAssignmentOrStaleRevision() {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            var source=sessions.create(OTHER);
            var id=accept(proposal(OTHER,source,true,WorkTools.RECURRING));
            var version=works.find(id).orElseThrow().version();
            var ref=new WorkReferences.Reference(id,version);
            var data=new java.util.HashMap<>(input("明天先别提醒"));
            data.put("workReference",ref);
            var send=JSON.convertValue(data,Session.Submission.class);
            var receipt=sessions.submit(OTHER,source.id(),send);
            assertEquals(receipt,sessions.submit(OTHER,source.id(),send));
            var selected=app.getBean(WorkReferences.class);
            var turn=new Turn(receipt.turnId(),source.id(),OTHER,CHOICE,
                    app.getBean(ModelCatalog.class).settings(CHOICE),null);
            assertTrue(selected.matches(turn,id));
            assertFalse(selected.matches(turn,UUID.randomUUID()));
            assertFalse(selected.context(new AgentTool.Scope(turn,"CHAT",1,false,true,false)).isEmpty());
            assertTrue(selected.context(new AgentTool.Scope(turn,"CHAT",1,true,true,false)).isEmpty());
            assertThrows(WorkView.WorkRejection.class,()->selected.bind(OWNER,source.id(),receipt.messageId(),ref));
            works.touch(id);
            assertFalse(selected.matches(turn,id));
            data.put("clientMessageId",UUID.randomUUID());
            assertThrows(WorkView.WorkRejection.class,()->sessions.submit(OTHER,source.id(),
                    JSON.convertValue(data,Session.Submission.class)));
        });
    }

    @Test void mutingStoresOneFreshCheckWithoutRecordingOrDispatchingStaleContent() {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            var source=sessions.create(OTHER);
            var proposal=proposal(OTHER,source,true,WorkTools.RECURRING);
            var id=accept(proposal);
            var item=works.find(id).orElseThrow();
            db.update("""
                    INSERT INTO work_trigger_policy(work_id,web,follow_up,changes_only,quiet_start,quiet_end)
                    VALUES(?,false,false,false,to_char(now() AT TIME ZONE 'UTC' - interval '1 hour','HH24:MI'),
                        to_char(now() AT TIME ZONE 'UTC' + interval '1 hour','HH24:MI'))
                    ON CONFLICT(work_id) DO UPDATE SET quiet_start=excluded.quiet_start,quiet_end=excluded.quiet_end
                    """,id);
            var delivery=app.getBean(WorkDelivery.class);
            assertTrue(delivery.quiet(id));
            UUID op=UUID.randomUUID();
            assertFalse(delivery.publish(item,proposal.turn(),op,"不可补发旧内容"));
            assertFalse(delivery.publish(item,proposal.turn(),UUID.randomUUID(),"不可补发旧内容"));
            assertEquals(1,db.queryForObject("SELECT count(*) FROM work_alarm WHERE work_id=? AND NOT consumed",Integer.class,id));
            assertEquals(0,db.queryForObject("SELECT count(*) FROM delegated_work_message WHERE work_id=?",Integer.class,id));
            assertTrue(delivery.currentAlarm(op));
            db.update("UPDATE work_schedule SET revision=revision+1 WHERE work_id=?",id);
            assertFalse(delivery.currentAlarm(op));
            assertFalse(delivery.repeatedEffect(UUID.randomUUID()));
            assertFalse(app.getBean(WorkDeliveryMapper.class).reported(id,proposal.turn().turnId(),"not delivered"));
        });
    }

    @Test void explicitChatAuthorizationUsesBothVersionsAndReturnsOnlyToThatChat() {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            var main=sessions.main(OTHER);
            var source=sessions.create(OTHER);
            var unrelated=sessions.create(OTHER);
            db.update("UPDATE conversation SET fixture_tools_version=3 WHERE id=?",main.id());
            db.update("UPDATE conversation SET fixture_tools_version=8 WHERE id=?",source.id());
            var p=proposal(OTHER,source,true,WorkTools.RECURRING);
            var proof=origins.web(OTHER,source.id(),p.turn().turnId(),p.operation()).orElseThrow();
            assertEquals(p.message(),proof.messageId());
            assertEquals(p.turn().turnId(),proof.turnId());
            assertEquals(main.id(),proof.mainId());
            assertEquals(8,proof.originGrantVersion());
            assertEquals(3,proof.mainGrantVersion());
            assertTrue(origins.web(OWNER,source.id(),proof.turnId(),p.operation()).isEmpty());
            assertTrue(origins.web(OTHER,unrelated.id(),proof.turnId(),p.operation()).isEmpty());
            UUID id=accept(p);
            var item=works.find(id).orElseThrow();
            assertEquals(3,mapper.toolAccess(item.workerId()).version());
            assertTrue(works.authorized(id,item.version()));
            assertEquals(id,service.workItems(OTHER,source.id(),false,false).getFirst().id());
            assertEquals(id,service.workItems(OTHER,null,false,false).getFirst().id());
            assertTrue(service.workItems(OTHER,unrelated.id(),false,false).isEmpty());
            assertTrue(service.workItems(OTHER,main.id(),false,false).isEmpty());
            assertThrows(ResponseStatusException.class,()->service.viewWork(OWNER,id));
            assertTrue(origins.capabilities(OTHER,source.id(),p.message()).orElseThrow().work());
            assertFalse(origins.capabilities(OTHER,main.id(),null).orElseThrow().fork());
            assertTrue(origins.capabilities(OTHER,unrelated.id(),p.message()).isEmpty());
            assertTrue(works.discover(unrelated.id(),8,false,"",10,0).isEmpty());
            assertEquals(1,works.discover(source.id(),8,false,"",10,0).size());
            var action=new WorkSchedule.Change(UUID.randomUUID(),item.version(),WorkSchedule.Action.RUN,null,null,null);
            assertEquals("复核到期",service.changeSchedule(OTHER,id,action).deliveries().getFirst().text());
            assertEquals(1,service.changeSchedule(OTHER,id,action).deliveries().size());
            assertEquals(0,db.queryForObject("SELECT count(*) FROM channel_work_notice WHERE owner_id=?",Integer.class,OTHER));
            var current=proposal(OTHER,source,true,WorkTools.READ);
            var records=mapper.searchActivity(OTHER,source.id(),current.turn().turnId(),
                    mapper.lastMessageSequence(source.id()),8,"",0,5);
            assertEquals(id.toString(),JSON.readTree(records.getFirst()).at("/tools/0/workId").asString());
            db.update("UPDATE conversation SET fixture_tools_version=9 WHERE id=?",source.id());
            assertTrue(service.workItems(OTHER,source.id(),false,false).isEmpty());
            assertTrue(works.due(OTHER).isEmpty());
            assertThrows(ResponseStatusException.class,()->service.changeSchedule(OTHER,id,action));
        });
    }

    @Test void aReceiptOrChangedInputCannotDelegateEvenInAWebTurn() {
        tx.executeWithoutResult(txStatus -> {
            txStatus.setRollbackOnly();
            var source=sessions.create(OTHER);
            var p=proposal(OTHER,source,false,WorkTools.RECURRING);
            assertTrue(origins.web(OTHER,source.id(),p.turn().turnId(),p.operation()).isEmpty());
            assertEquals("WORK_ORIGIN_REQUIRED",execute(p,weekly()).reason());
            var next=proposal(OTHER,sessions.create(OTHER),true,WorkTools.RECURRING);
            db.update("UPDATE conversation_message SET text='更正' WHERE id=?",next.message());
            assertTrue(origins.web(OTHER,next.turn().conversationId(),next.turn().turnId(),next.operation()).isEmpty());
            assertEquals("WORK_ORIGIN_REQUIRED",execute(next,weekly()).reason());
            assertNull(mapper.findMain(OTHER));
        });
    }

    @Test void anExplicitObservationUsesTheMessageAndCannotExecuteWorkerInstructions() {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            var chat=sessions.create(OTHER);
            ObservationFixtures.publish(app.getBean(com.linkmind.finance.data.evidence.EvidenceStore.class),OTHER);
            var observations=app.getBean(WorkObservations.class);
            var targets=observations.targets(OTHER,chat.id(),"fixture/fixture");
            assertEquals(1,targets.size());
            assertTrue(observations.targets(OTHER,chat.id(),"different/model").isEmpty());
            var first=proposal(OTHER,chat,true,WorkTools.ACCEPT);
            var args=JSON.createObjectNode().put("title","跟进资料").put("goal","检查新版本");
            args.set("observation",ObservationFixtures.spec(targets.getFirst().targetRef()));
            var result=execute(first,args);
            assertEquals("SUCCEEDED",result.state(),result.reason());
            var id=UUID.fromString(result.receipt().path("workId").asString());
            var item=works.find(id).orElseThrow();
            assertTrue(item.observation());
            assertNull(item.scopeGrantId());
            assertEquals(first.message(),item.originMessageId());
            assertEquals("WAITING",item.state());
            assertTrue(works.liveTurns(item.workerId()).isEmpty());
            assertThrows(WorkView.WorkRejection.class,()->service.controlWork(OTHER,id,
                    new WorkView.WorkCommand(UUID.randomUUID(),item.version(),WorkView.WorkAction.STEER,"扩大范围",null)));
            var paused=service.controlWork(OTHER,id,new WorkView.WorkCommand(UUID.randomUUID(),item.version(),
                    WorkView.WorkAction.PAUSE,null,null));
            assertEquals("PAUSED",paused.state());
            var resumed=service.controlWork(OTHER,id,new WorkView.WorkCommand(UUID.randomUUID(),paused.version(),
                    WorkView.WorkAction.RESUME,null,null));
            assertEquals("WAITING",resumed.state());
            assertTrue(works.liveTurns(item.workerId()).isEmpty());
            assertEquals("WITHDRAWN",service.withdrawWork(OTHER,id,resumed.version()).state());
        });
    }

    @Test void deletingTheOriginCancelsItsQueuedWorkAndNeverReroutesIt() {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            var chat=sessions.create(OTHER);
            var unrelated=sessions.create(OTHER);
            var first=proposal(OTHER,chat,true,WorkTools.ACCEPT);
            var result=execute(first,JSON.createObjectNode().put("title","一次核对").put("goal","核对材料").putNull("observation"));
            assertEquals("SUCCEEDED",result.state(),result.reason());
            var id=UUID.fromString(result.receipt().path("workId").asString());
            var item=works.find(id).orElseThrow();
            assertEquals("ACTIVE",item.state());
            assertEquals(1,works.liveTurns(item.workerId()).size());
            var read=proposal(OTHER,unrelated,true,WorkTools.READ);
            assertEquals("WORK_NOT_VISIBLE",execute(read,JSON.createObjectNode().put("workId",id.toString())).reason());
            sessions.changeHistory(OTHER,chat.id(),"delete");
            assertTrue(works.liveTurns(item.workerId()).isEmpty());
            assertEquals("WITHDRAWN",works.find(id).orElseThrow().state());
            assertFalse(works.visible(OTHER,id));
            assertTrue(service.workItems(OTHER,null,false,false).isEmpty());
            assertThrows(ResponseStatusException.class,()->service.viewWork(OTHER,id));
        });
    }

    private Session.Receipt submit(Session chat,String delivery,UUID target) {
        var data=new HashMap<>(input("核对文字"));
        data.put("delivery",delivery);
        if (target!=null) data.put("targetTurnId",target);
        return sessions.submit(OTHER,chat.id(),JSON.convertValue(data,Session.Submission.class));
    }

    private void pause() {
        db.update("""
                INSERT INTO assistant_preferences(owner_id,revision,display_name,avatar,style,instructions,
                    introduced,paused,generation) VALUES(?,1,'','','','',true,true,2)
                """,OTHER);
    }

    @Test void steeringChecksBothTurnsAndStillWorksForCurrentChatDuringPause() {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            var chat=sessions.create(OTHER);
            var original=proposal(OTHER,chat,true,WorkTools.ACCEPT).turn().turnId();
            var pending=submit(chat,"QUEUE",null);
            var first=mapper.listQueue(List.of(chat.id())).getFirst();
            pause();
            assertEquals(409,assertThrows(ResponseStatusException.class,
                    () -> submit(chat,"STEER",original)).getStatusCode().value());
            var edit=new Session.QueueChange(Session.QueueAction.EDIT,first.version(),"修改",null,null);
            assertThrows(ResponseStatusException.class,
                    () -> sessions.changeQueue(OTHER,chat.id(),pending.messageId(),edit));
            var fresh=submit(chat,"QUEUE",null);
            var second=mapper.listQueue(List.of(chat.id())).getLast();
            var toPrevious=new Session.QueueChange(Session.QueueAction.STEER,second.version(),null,null,original);
            assertThrows(ResponseStatusException.class,
                    () -> sessions.changeQueue(OTHER,chat.id(),fresh.messageId(),toPrevious));
            app.getBean(TurnJournal.class).endTurn(original,"COMPLETED","STOP");
            var current=submit(chat,null,null).turnId();
            db.update("UPDATE conversation_turn SET state='RUNNING' WHERE id=?",current);
            var toCurrent=new Session.QueueChange(Session.QueueAction.STEER,first.version(),null,null,current);
            assertThrows(ResponseStatusException.class,
                    () -> sessions.changeQueue(OTHER,chat.id(),pending.messageId(),toCurrent));
            assertEquals(current,submit(chat,"STEER",current).turnId());
            assertEquals(current,sessions.changeQueue(OTHER,chat.id(),fresh.messageId(),
                    new Session.QueueChange(Session.QueueAction.STEER,second.version(),null,null,current)));
            assertEquals(List.of(first),mapper.listQueue(List.of(chat.id())));
        });
    }

    private Session.Receipt interrupt(Session chat) {
        var receipt=submit(chat,"QUEUE",null);
        app.getBean(TurnJournal.class).endTurn(receipt.turnId(),"INTERRUPTED","WORKER_INTERRUPTED");
        return receipt;
    }

    @Test void directRecoveryStaysIdempotentAndCannotRestoreAnotherGeneration() {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            var queue=app.getBean(TurnQueue.class);
            var chat=sessions.create(OTHER);
            var before=interrupt(chat).turnId();
            var main=interrupt(sessions.main(OTHER)).turnId();
            pause();
            for (var stale:List.of(before,main)) {
                assertEquals(409,assertThrows(ResponseStatusException.class,
                        () -> queue.recover(OTHER,stale,UUID.randomUUID())).getStatusCode().value());
                assertTrue(mapper.findRecovery(stale).isEmpty());
            }
            var current=interrupt(chat).turnId();
            var ordinary=submit(chat,"QUEUE",null).turnId();
            assertEquals(List.of(current),mapper.recoveryCandidates(ordinary));
            var operation=UUID.randomUUID();
            var successor=queue.recover(OTHER,current,operation);
            assertEquals(successor,queue.recover(OTHER,current,operation));
            assertEquals(successor,queue.recover(OTHER,current,UUID.randomUUID()));
            assertEquals(current,mapper.findScopedTurn(chat.id(),successor).orElseThrow().resumedFrom());
            assertEquals(0,db.queryForObject("SELECT count(*) FROM conversation_message WHERE turn_id=?",Integer.class,successor));
            var other=interrupt(chat).turnId();
            assertThrows(ResponseStatusException.class,() -> queue.recover(OTHER,other,operation));
            assertTrue(mapper.findRecovery(other).isEmpty());
        });
    }

    @Test void directRecoveryRechecksTheRecordedRevisionAndKeepsPairedRequestsOnTheirChannel() {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            var queue=app.getBean(TurnQueue.class);
            var changed=interrupt(sessions.create(OTHER));
            db.update("UPDATE conversation_message SET text='已修订' WHERE id=?",changed.messageId());
            assertThrows(ResponseStatusException.class,() -> queue.recover(OTHER,changed.turnId(),UUID.randomUUID()));
            assertTrue(mapper.findRecovery(changed.turnId()).isEmpty());

            var channels=app.getBean(ChannelMapper.class);
            var connection=new ChannelMapper.Connection(OTHER,"synthetic","local",true,1,0,
                    "fixture","fixture","test","test",UUID.randomUUID());
            assertEquals(1,channels.enable(connection));
            var peer=new ChannelMapper.Thread(OTHER,"dm",UUID.randomUUID(),"dm","direct","",null,true,null,0,connection.id());
            channels.createConversation(peer);
            channels.createThread(peer);
            channels.challenge(connection,"dm","fixture",OffsetDateTime.now().plusMinutes(1));
            channels.link(connection.id(),"dm","sender");
            var main=sessions.main(OTHER);
            var event=UUID.randomUUID();
            var inbound=sessions.deliver(new Session.Input(main.id(),"MAIN",OTHER,CHOICE,"本机测试",event),
                    null,Turn.WebSearch.OFF).turnId();
            db.update("""
                    INSERT INTO channel_event(id,owner_id,connection_id,thread_id,message_id,sender_id,grant_version,
                        text,owner_turn,turn_id) VALUES(?,?,?,'dm','input','sender',1,'本机测试',true,?)
                    """,event,OTHER,connection.id(),inbound);
            db.update("UPDATE conversation_turn SET state='INTERRUPTED' WHERE id=?",inbound);
            assertTrue(channels.ownerTurnAllowed(inbound));
            assertTrue(mapper.recoveryCandidates(submit(main,"QUEUE",null).turnId()).isEmpty());
            assertEquals(409,assertThrows(ResponseStatusException.class,
                    () -> queue.recover(OTHER,inbound,UUID.randomUUID())).getStatusCode().value());
            assertTrue(mapper.findRecovery(inbound).isEmpty());
        });
    }

    @Test void twoWebRecoveryRequestsCreateOneSuccessorAndNoNewWebInput() throws Exception {
        var chat=sessions.create(OWNER);
        try (var pool=Executors.newFixedThreadPool(2)) {
            var original=tx.execute(status -> {
                var source=sessions.submit(OWNER,chat.id(),JSON.convertValue(input("重新核对"),Session.Submission.class));
                app.getBean(TurnJournal.class).endTurn(source.turnId(),"INTERRUPTED","WORKER_INTERRUPTED");
                proposal(OWNER,chat,true,WorkTools.ACCEPT); // Hold the queue without invoking a model.
                return source.turnId();
            });
            Callable<JsonNode> resume=() -> request("/turns/"+original+"/resume",Map.of("operationId",UUID.randomUUID()),202);
            var responses=pool.invokeAll(List.of(resume,resume));
            var receipt=responses.getFirst().get();
            assertEquals(receipt,responses.getLast().get());
            var successor=mapper.findRecovery(original).orElseThrow();
            assertEquals(successor.toString(),receipt.path("turnId").asString());
            assertEquals(2,db.queryForObject("""
                    SELECT count(*) FROM conversation_recovery_request
                    WHERE interrupted_turn_id=? AND successor_turn_id=?
                    """,Integer.class,original,successor));
            assertEquals(0,db.queryForObject("SELECT count(*) FROM conversation_message WHERE turn_id=?",Integer.class,successor));
        } finally {
            sessions.changeHistory(OWNER,chat.id(),"delete");
        }
    }

    @Test void directRecoveryRetainsHistoryButStopsWhenTheOriginalReplyLostItsSource() {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            var chat=sessions.create(OTHER);
            var interrupted=proposal(OTHER,chat,true,WorkTools.ACCEPT).turn().turnId();
            app.getBean(TurnJournal.class).endTurn(interrupted,"INTERRUPTED","WORKER_INTERRUPTED");
            var reply=mapper.listReplies(interrupted).getFirst();
            assertTrue(app.getBean(ChannelMapper.class).replyMemoryCurrent(interrupted));
            db.update("INSERT INTO conversation_background(message_id,item_id,revision) VALUES(?,?,1)",
                    reply.id(),UUID.randomUUID());
            assertFalse(app.getBean(ChannelMapper.class).replyMemoryCurrent(interrupted));
            var queue=app.getBean(TurnQueue.class);
            assertEquals(409,assertThrows(ResponseStatusException.class,
                    () -> queue.recover(OTHER,interrupted,UUID.randomUUID())).getStatusCode().value());
            assertTrue(mapper.findRecovery(interrupted).isEmpty());
            assertEquals(List.of(reply),mapper.listReplies(interrupted));
        });
    }

    @Test void privateSubmissionQueuesAloneAndLaterEmptyRefsStillBindTheLogin() throws Exception {
        var chat=sessions.create(OWNER);
        var path="/conversations/"+chat.id();
        // Keep the real queue pending throughout the checks, without contacting a model.
        var busy=tx.execute(status -> proposal(OWNER,chat,true,WorkTools.ACCEPT));
        assertNotNull(busy);
        try {
            var before=new HashMap<>(input("普通问题"));
            before.put("delivery","QUEUE");
            request(path+"/turns",before,202);
            var waiting=mapper.listQueue(List.of(chat.id())).getFirst();
            var cash=Map.of("positionId",UUID.randomUUID(),"kind","cash","currency","CNY","cash","17.51");
            var receipt=request(path+"/private-inputs",Map.of("operationId",UUID.randomUUID(),
                    "kind","portfolio","retention","memory","purposes",List.of("calculate","display"),
                    "data",Map.of("asOf","2025-11-08T09:00:00Z","baseCurrency","CNY","positions",List.of(cash))),200);
            UUID ref=UUID.fromString(receipt.path("privateInputRef").asString());
            request(path+"/private-inputs/"+ref+"/confirm",Map.of("operationId",UUID.randomUUID(),"expectedRev",1),200);
            var inputs=app.getBean(PrivateInputs.class);
            // Saving unchanged text does not admit the old message to newly confirmed material.
            var waitingPath=path+"/queue/"+waiting.messageId();
            request(waitingPath,Map.of("action","EDIT","version",waiting.version(),"text",waiting.text()),204);
            assertThrows(ResponseStatusException.class,()->inputs.checkOrigin(OWNER,chat.id(),ref,waiting.messageId()));
            request(waitingPath,Map.of("action","REMOVE","version",waiting.version()+1),204);
            var body=new HashMap<>(input("按这份材料核对"));
            body.put("privateInputRefs",List.of(ref));
            var accepted=request(path+"/turns",body,202);
            assertEquals(accepted,request(path+"/turns",body,202));
            body.put("privateInputRefs",List.of(UUID.randomUUID()));
            request(path+"/turns",body,409);
            var message=UUID.fromString(accepted.path("messageId").asString());
            var queued=mapper.listQueue(List.of(chat.id())).getFirst();
            assertEquals(message,queued.messageId());
            assertNotEquals(busy.turn().turnId(),queued.turnId());
            assertEquals(1,db.queryForObject("SELECT count(*) FROM finance_private_binding WHERE message_id=?",Integer.class,message));
            var edit=path+"/queue/"+message;
            request(edit,Map.of("action","EDIT","version",queued.version(),"text","更改"),409);
            request(edit,Map.of("action","STEER","version",queued.version(),"targetTurnId",busy.turn().turnId()),409);
            var next=request(path+"/turns",input("沿用刚才的范围"),202);
            assertNotEquals(accepted.path("turnId"),next.path("turnId"));
            inputs.checkOrigin(OWNER,chat.id(),ref,UUID.fromString(next.path("messageId").asString()));
            assertThrows(ResponseStatusException.class,()->inputs.checkOrigin(OWNER,chat.id(),ref,busy.message()));

            var plain=new HashMap<>(input("排队核对"));
            plain.put("delivery","QUEUE");
            var original=request(path+"/turns",plain,202);
            var item=mapper.listQueue(List.of(chat.id())).getLast();
            var id=item.messageId();
            assertEquals(id.toString(),original.path("messageId").asString());
            var revise=path+"/queue/"+id;
            request(revise,Map.of("action","EDIT","version",item.version(),"text","按原口径复核"),204);
            inputs.checkOrigin(OWNER,chat.id(),ref,id);
            assertEquals(original,request(path+"/turns",plain,202));
            try (var otherLogin=HttpClient.newBuilder().cookieHandler(new CookieManager()).build()) {
                request(otherLogin,"/session",Map.of("username",OWNER,"password","alpha"),200);
                request(otherLogin,revise,Map.of("action","EDIT","version",item.version(),"text","不同口径"),409);
                inputs.checkOrigin(OWNER,chat.id(),ref,id);
                request(otherLogin,revise,Map.of("action","EDIT","version",item.version()+1,"text","重新核对"),204);
                assertThrows(ResponseStatusException.class,()->inputs.checkOrigin(OWNER,chat.id(),ref,id));
            }
            request(revise,Map.of("action","EDIT","version",item.version()+2,"text","重新核对"),204);
            assertThrows(ResponseStatusException.class,()->inputs.checkOrigin(OWNER,chat.id(),ref,id));
            request(revise,Map.of("action","EDIT","version",item.version()+3,"text","仅核对刚才的材料"),204);
            inputs.checkOrigin(OWNER,chat.id(),ref,id);
            assertEquals(0,db.queryForObject("SELECT count(*) FROM finance_private_binding WHERE message_id=?",Integer.class,id));
            tx.executeWithoutResult(status -> {
                status.setRollbackOnly();
                app.getBean(TurnJournal.class).endTurn(queued.turnId(),"INTERRUPTED","WORKER_INTERRUPTED");
                assertTrue(mapper.recoveryCandidates(item.turnId()).isEmpty());
                assertThrows(ResponseStatusException.class,
                        () -> app.getBean(TurnQueue.class).recover(OWNER,queued.turnId(),UUID.randomUUID()));
                assertTrue(mapper.findRecovery(queued.turnId()).isEmpty());
            });
            request(edit,Map.of("action","REMOVE","version",queued.version()),204);
            assertThrows(ResponseStatusException.class,()->inputs.checkOrigin(OWNER,chat.id(),ref,message));
        } finally {
            sessions.changeHistory(OWNER,chat.id(),"delete");
        }
    }

    @Test void rejectedBindingsLeaveNoTurnOrWebAuthority() throws Exception {
        var chat=sessions.create(OWNER);
        var path="/conversations/"+chat.id()+"/turns";
        var body=new HashMap<>(input("使用所选资料"));
        body.put("privateInputRefs",List.of(UUID.randomUUID()));
        request(path,body,404);
        body.remove("privateInputRefs");
        body.put("resultSelection",Map.of("resultId",UUID.randomUUID(),"rev",1));
        request(path,body,404);
        body.put("delivery","STEER");
        body.put("targetTurnId",UUID.randomUUID());
        request(path,body,400);
        assertEquals(0,db.queryForObject("SELECT count(*) FROM conversation_turn WHERE conversation_id=?",Integer.class,chat.id()));
        assertEquals(0,db.queryForObject("SELECT count(*) FROM conversation_web_input WHERE conversation_id=?",Integer.class,chat.id()));
        sessions.changeHistory(OWNER,chat.id(),"delete");
    }

    @Test void pauseResetAndRecreateRequireFreshOwnerActions() throws Exception {
        var chat=sessions.create(OWNER);
        UUID work=tx.execute(status -> accept(proposal(OWNER,chat,true,WorkTools.RECURRING)));
        var main=mapper.findMain(OWNER).id();
        assertEquals(1,sessions.list(OWNER).size());
        var clear=Map.of("revision",0,"confirmation","CLEAR_SHARED_MEMORY");
        request(PROFILE+"/delete",Map.of("revision",0,"confirmation","cancel"),400);
        request(PROFILE+"/reset",clear,409);
        request(PROFILE+"/pause",Map.of(),400);
        assertTrue(origins.enabled(OWNER));
        try (var pool=Executors.newFixedThreadPool(2)) {
            var responses=pool.invokeAll(Collections.nCopies(2,()->http.send(HttpRequest.newBuilder(URI.create(base+PROFILE+"/pause"))
                    .header("Origin",ORIGIN).header("Content-Type","application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"revision\":0}")).build(),HttpResponse.BodyHandlers.discarding()).statusCode()));
            assertEquals(Set.of(200,409),Set.of(responses.getFirst().get(),responses.getLast().get()));
        }
        assertFalse(origins.enabled(OWNER));
        assertEquals(2,origins.generation(OWNER));
        assertFalse(origins.capabilities(OWNER,main,null).orElseThrow().send());
        var rights=request("/conversations/"+chat.id()+"/access",null,200);
        assertTrue(rights.path("send").asBoolean());
        assertFalse(rights.path("delegate").asBoolean());
        request("/conversations/main",Map.of(),409);
        request("/conversations/"+main+"/turns",input("消息"),409);
        request("/conversations/"+main+"/messages",null,200);
        request("/conversations/"+chat.id()+"/access?messageId="+UUID.randomUUID(),null,404);
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            assertNotNull(sessions.submit(OWNER,chat.id(),JSON.convertValue(input("普通对话"),Session.Submission.class)));
        });
        db.update("UPDATE work_schedule SET next_at=now()-interval '1 second' WHERE work_id=?",work);
        assertTrue(works.due(OWNER).isEmpty());
        request(PROFILE+"/resume",Map.of("revision",1),200);
        assertEquals(3,origins.generation(OWNER));
        for (var due:works.due(OWNER)) app.getBean(WorkInbox.class).wake(OWNER,due);
        var renewed=service.viewWork(OWNER,work);
        assertTrue(renewed.deliveries().isEmpty());
        assertEquals("MISSED",renewed.schedule().lastStatus());
        service.controlWork(OWNER,work,new WorkView.WorkCommand(UUID.randomUUID(),renewed.version(),
                WorkView.WorkAction.PAUSE,null,null));
        request(PROFILE+"/delete",Map.of("revision",2,"confirmation","CLEAR_SHARED_MEMORY"),200);
        assertNull(mapper.findMain(OWNER));
        assertEquals("WITHDRAWN",works.find(work).orElseThrow().state());
        assertTrue(sessions.list(OWNER).stream().anyMatch(c -> c.id().equals(chat.id())));
        request("/conversations/main",Map.of(),409);
        request(PROFILE+"/resume",Map.of("revision",3),409);
        request(PROFILE+"/recreate",Map.of("revision",3),200);
        var fresh=request("/conversations/main",Map.of(),200).path("id").asString();
        assertNotEquals(main.toString(),fresh);
        request("/work/"+work,null,404);
        assertTrue(request("/activity/work",null,200).isEmpty());
        request(PROFILE+"/reset",Map.of("revision",4,"confirmation","CLEAR_SHARED_MEMORY"),200);
        assertNull(mapper.findMain(OWNER));
        assertTrue(origins.enabled(OWNER));
        assertEquals(6,origins.generation(OWNER));
        assertTrue(sessions.list(OWNER).stream().anyMatch(c -> c.id().equals(chat.id())));
        assertTrue(db.queryForObject("SELECT EXISTS(SELECT FROM conversation_message WHERE conversation_id=? AND role='user')",
                Boolean.class,chat.id()));
    }
}
