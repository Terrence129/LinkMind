package com.linkmind.conversation.work;

import com.linkmind.LinkMindApplication;
import com.linkmind.agent.tool.AgentTool;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.channel.ChannelInbox;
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
        return propose(owner,source,receipt,name);
    }

    private Turn running(String owner, Session source, Session.Receipt receipt) {
        var turn=new Turn(receipt.turnId(),source.id(),owner,CHOICE,app.getBean(ModelCatalog.class).settings(CHOICE),null);
        db.update("""
                UPDATE conversation_turn SET state='RUNNING',execution_sequence=first_sequence,
                    worker_until=now()+interval '5 minutes' WHERE id=?
                """,turn.turnId());
        return turn;
    }

    private Proposal propose(String owner, Session source, Session.Receipt receipt, String name) {
        var turn=running(owner,source,receipt);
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

    private UUID observe(JsonNode args) {
        var p=proposal(OTHER,sessions.create(OTHER),true,WorkTools.RECURRING);
        return acceptScope(p,args);
    }

    private UUID acceptScope(Proposal p,JsonNode args) {
        var result=execute(p,args);
        assertEquals("SUCCEEDED",result.state(),result.reason());
        app.getBean(TurnJournal.class).endTurn(p.turn().turnId(),"COMPLETED","STOP");
        return UUID.fromString(result.receipt().path("workId").asString());
    }

    private JsonNode scoped(boolean follow) {
        return JSON.valueToTree(Map.of("title","确认变化","goal","发现变化后汇报","days",List.of(1),
                "time","11:00","zone","UTC","scope",Map.of("threads",List.of(),"reads",List.of(),"web",false,
                        "changesOnly",true,"followUp",follow,"until","2098-03-01T00:00:00Z")));
    }

    private List<WorkMapper.Alarm> due(String owner) {
        return works.due(null).stream().filter(a->owner.equals(a.owner())
                && works.find(a.workId()).map(w->works.authorized(w.id(),w.version())).orElse(false)).toList();
    }

    private WorkView action(UUID id, WorkSchedule.Action action) {
        var item=works.find(id).orElseThrow();
        return service.changeSchedule(OTHER,id,new WorkSchedule.Change(UUID.randomUUID(),item.version(),action,null,null,null));
    }

    private Proposal worker(UUID id,String name) {
        var item=works.find(id).orElseThrow();
        var source=new Session(item.workerId(),"WORKER","合成检查",OffsetDateTime.now());
        UUID turn=item.lastTurnId();
        UUID message=db.queryForObject("SELECT message_id FROM delegated_work_input WHERE turn_id=?",UUID.class,turn);
        return propose(OTHER,source,new Session.Receipt(message,turn),name);
    }

    private tools.jackson.databind.node.ObjectNode finding(String condition,String coverage,List<?> basis) {
        var args=JSON.createObjectNode().put("condition",condition).put("coverage",coverage).put("note","合成状态")
                .put("finish",false).put("text","MATCH".equals(condition) ? "已发生变化" : null);
        args.set("basis",JSON.valueToTree(basis));
        return args;
    }

    private WorkView check(UUID id,String condition,String coverage) {
        action(id,WorkSchedule.Action.RUN);
        var p=worker(id,WorkTools.CHECK);
        assertTrue(p.step().definitions().stream().noneMatch(d->Set.of(WorkTools.UPDATE,WorkTools.REPORT,
                WorkTools.SCHEDULE).contains(d.name())));
        var result=execute(p,finding(condition,coverage,List.of()));
        assertEquals("SUCCEEDED",result.state(),result.reason());
        return service.viewWork(OTHER,id);
    }

    @Test void independentChecksPreserveNotificationThroughIncompleteCoverageAndRearmOnClear() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            var id=observe(scoped(false));
            var policy=app.getBean(WorkTriggerMapper.class);
            assertTrue(service.viewWork(OTHER,id).scope().changesOnly());
            assertNull(works.find(id).orElseThrow().lastTurnId());
            assertNull(service.viewWork(OTHER,id).turnState());
            assertEquals(0,db.queryForObject("SELECT count(*) FROM conversation_turn WHERE conversation_id=?",
                    Integer.class,works.find(id).orElseThrow().workerId()));
            assertEquals(1,check(id,"MATCH","COMPLETE").deliveries().size());
            assertTrue(policy.notified(id));
            assertEquals(1,check(id,"MATCH","COMPLETE").deliveries().size());
            for (String coverage : List.of("NO_ACCESS","PARTIAL","FAILED")) {
                var view=check(id,"UNKNOWN",coverage);
                assertTrue(view.runs().stream().anyMatch(r->coverage.equals(r.status())));
                assertTrue(policy.notified(id));
            }
            assertEquals(1,check(id,"MATCH","COMPLETE").deliveries().size());
            assertEquals(1,check(id,"CLEAR","COMPLETE").deliveries().size());
            assertFalse(policy.notified(id));
            assertEquals(2,check(id,"MATCH","COMPLETE").deliveries().size());
            assertTrue(policy.notified(id));
            assertTrue(policy.context(id).orElseThrow().contains("合成状态"));
            action(id,WorkSchedule.Action.SKIP);
            assertFalse(policy.notified(id));
            assertFalse(policy.context(id).orElseThrow().contains("合成状态"));
        });
    }

    @Test void resumingNeverReplaysAnAlarmThatElapsedDuringAPause() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            var id=observe(scoped(true));
            action(id,WorkSchedule.Action.RUN);
            var trigger=worker(id,WorkTools.SCHEDULE);
            var result=execute(trigger,JSON.valueToTree(Map.of("at",OffsetDateTime.now().plusMinutes(10).toString(),
                    "reason","稍后复核")));
            assertEquals("SUCCEEDED",result.state(),result.reason());
            var pending=service.viewWork(OTHER,id);
            assertEquals("WAITING",pending.schedule().lastStatus());
            action(id,WorkSchedule.Action.PAUSE);
            assertEquals(pending.wakeAt(),action(id,WorkSchedule.Action.RESUME).wakeAt());
            action(id,WorkSchedule.Action.PAUSE);
            db.update("UPDATE work_alarm SET due_at=now()-interval '1 second' WHERE work_id=?",id);
            var resumed=action(id,WorkSchedule.Action.RESUME);
            assertNull(resumed.wakeAt());
            assertEquals("WAITING",resumed.state());
            assertTrue(resumed.runs().stream().anyMatch(r->r.source().equals("alarm") && r.status().equals("MISSED")));
            assertTrue(due(OTHER).stream().noneMatch(a->a.workId().equals(id)));
            assertEquals(0,db.queryForObject("SELECT count(*) FROM delegated_work_input WHERE work_id=? AND source='alarm'",
                    Integer.class,id));
        });
    }

    @Test void expiryAndStopCannotResurrectChecksOrExceedFollowUpWindow() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            var id=observe(scoped(true));
            action(id,WorkSchedule.Action.RUN);
            var policy=app.getBean(WorkTriggerMapper.class);
            assertFalse(policy.followUp(id,OffsetDateTime.now().plusSeconds(10)));
            assertFalse(policy.followUp(id,OffsetDateTime.parse("2098-03-01T00:00:00Z")));
            var turn=works.find(id).orElseThrow().lastTurnId();
            assertEquals("WAITING",action(id,WorkSchedule.Action.STOP).state());
            assertEquals("CANCELLED",db.queryForObject("SELECT state FROM conversation_turn WHERE id=?",String.class,turn));
            action(id,WorkSchedule.Action.RUN);
            var p=worker(id,WorkTools.SCHEDULE);
            var result=execute(p,JSON.valueToTree(Map.of("at",OffsetDateTime.now().plusMinutes(10).toString(),
                    "reason","稍候复核")));
            assertEquals("SUCCEEDED",result.state(),result.reason());
            assertNotNull(service.viewWork(OTHER,id).wakeAt());
            action(id,WorkSchedule.Action.PAUSE);
            db.update("UPDATE work_trigger_policy SET expires_at=now() WHERE work_id=?",id);
            assertFalse(policy.current(id));
            service.expireTriggers(OTHER);
            assertEquals("COMPLETED",works.find(id).orElseThrow().state());
            assertNull(works.find(id).orElseThrow().wakeAt());
        });
    }

    private record Incoming(String thread,String kind,String title,String id,String sender,String text,String quote,
            OffsetDateTime occurredAt,ChannelMapper.Trigger trigger,boolean verifiedSender) implements ChannelInbox.Incoming {}

    private UUID recordDiscovery(Proposal p,String name,JsonNode receipt) {
        var operation=UUID.randomUUID();
        mapper.insertTools(List.of(new ConversationMapper.ToolRow(p.turn().conversationId(),operation,
                p.turn().turnId(),1,1,"discovery",name,1,p.step().accessVersion(),"discovered","PROPOSED",null,null)));
        mapper.settleTool(operation,"SUCCEEDED",null,receipt.toString()).orElseThrow();
        return operation;
    }

    private UUID watch(UUID thread,boolean scheduled) {
        var p=proposal(OTHER,sessions.create(OTHER),true,WorkTools.RECURRING);
        recordDiscovery(p,"find_conversations",JSON.valueToTree(Map.of("conversations",List.of(
                Map.of("target",thread,"watchVersion",1)))));
        return acceptScope(p,JSON.valueToTree(Map.of("title","合成事件","goal","核对确认人","zone","UTC",
                "triggers",scheduled ? List.of(JSON.createObjectNode().put("start","2098-01-01T11:00:00Z").putNull("rrule").set("except",JSON.createArrayNode())) : List.of(),
                "scope",Map.of("threads",List.of(thread),"reads",List.of(),"followUp",false,"web",false,
                        "changesOnly",true,"until","2099-01-01T00:00:00Z"))));
    }

    private final class ConfirmationGroup {
        private final ChannelMapper.Connection connection;
        private final UUID room=UUID.randomUUID(),second=UUID.randomUUID();
        private int cursor;

        ConfirmationGroup() { this("test"); }

        ConfirmationGroup(String application) {
            connection=new ChannelMapper.Connection(OTHER,"synthetic","local",true,1,0,
                    "fixture","fixture",application,"test",UUID.randomUUID());
            var channels=app.getBean(ChannelMapper.class);
            assertEquals(1,channels.enable(connection));
            for (var id : List.of(room,second)) {
                var peer=new ChannelMapper.Thread(OTHER,id.toString(),id,id.toString(),"group","",null,true,null,0,connection.id());
                channels.createConversation(peer);
                channels.createThread(peer);
            }
        }

        UUID assignment() { return assignment(false); }

        Proposal deadline(UUID id) {
            db.update("UPDATE work_schedule SET next_at=clock_timestamp() WHERE work_id=?",id);
            var item=works.find(id).orElseThrow();
            app.getBean(WorkInbox.class).recordRun(OTHER,item,item.schedule().orElseThrow(),"TRIGGERED",OffsetDateTime.now());
            return worker(id,WorkTools.CHECK);
        }

        UUID assignment(boolean draft) {
            var p=proposal(OTHER,sessions.create(OTHER),true,WorkTools.RECURRING);
            return acceptScope(p,registration(p,draft,second,"b"));
        }

        JsonNode registration(Proposal p,boolean draft,UUID otherRoom,String sender) {
            recordDiscovery(p,"find_conversations",JSON.valueToTree(Map.of("conversations",List.of(
                    Map.of("target",room,"watchVersion",1),Map.of("target",otherRoom,"watchVersion",1)))));
            return JSON.valueToTree(Map.of("title","合成协作","goal","两位均同意当前安排后汇报","zone","UTC",
                    "triggers",List.of(JSON.createObjectNode().put("start","2098-02-02T11:00:00Z")
                            .putNull("rrule").set("except",JSON.createArrayNode())),
                    "scope",Map.of("threads",List.of(room,otherRoom),"reads",List.of(),"followUp",false,"web",false,
                            "changesOnly",false,"until","2099-01-01T00:00:00Z","remindIfMissing",draft,"confirmations",List.of(
                                    Map.of("thread",room,"senderId","a"),Map.of("thread",otherRoom,"senderId",sender)))));
        }

        Map<String,Object> message(UUID thread,String sender,String key) {
            var input=new Incoming(thread.toString(),"group",thread.toString(),key,sender,"合成消息",null,
                    OffsetDateTime.now(),ChannelMapper.Trigger.MENTION,true);
            app.getBean(ChannelInbox.class).receive(connection,cursor,++cursor,input,null);
            return Map.of("eventId",db.queryForObject("SELECT id FROM channel_event WHERE connection_id=? AND message_id=?",
                    UUID.class,connection.id(),key),"senderId",sender);
        }

        JsonNode context(UUID id) {
            return JSON.readTree(app.getBean(WorkTriggerMapper.class).context(id).orElseThrow());
        }

        void submit(UUID id,JsonNode context,List<?> facts,boolean finish,boolean success) {
            var p=worker(id,WorkTools.CHECK);
            assertTrue(p.step().definitions().stream().noneMatch(d->Set.of(WorkTools.REPORT,WorkTools.UPDATE,
                    WorkTools.HAND_BACK).contains(d.name())));
            var proposal=finding("MATCH","COMPLETE",facts).put("finish",finish);
            if (context!=null) proposal.put("revision",context.path("revision").asLong())
                    .put("instance",context.path("instance").asString());
            var result=execute(p,proposal);
            assertEquals(success ? "SUCCEEDED" : "SKIPPED",result.state(),result.reason());
            if (!success) {
                assertEquals("CHECK_CURRENT_EVIDENCE",result.reason());
                action(id,WorkSchedule.Action.STOP);
            }
        }
    }

    @Test void memberConfirmationCannotBeUpgradedToAChannelReplyByEditingItsSubscription() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            var g=new ConfirmationGroup();
            UUID id=g.assignment();
            var channels=app.getBean(com.linkmind.conversation.channel.ChannelTurns.class);
            var version=works.find(id).orElseThrow().version();
            var refusal=assertThrows(WorkView.WorkRejection.class,
                    ()->channels.saveChannelSource(OTHER,id,g.room,version,"允许直接回复"));
            assertEquals("等待成员确认的事项只接收消息，不能代为回复",refusal.getReason());
            assertEquals(version,works.find(id).orElseThrow().version());
            assertNull(app.getBean(ChannelMapper.class).watch(g.room,id).orElseThrow().replyScope());
        });
    }

    @Test void requiredMembersAreBoundToTheirThreadsAndOneConfirmationRound() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            var g=new ConfirmationGroup();
            UUID id=g.assignment();
            var current=g.context(id);
            assertEquals(2,current.path("confirmations").size());
            assertEquals(2,JSON.valueToTree(service.viewWork(OTHER,id)).path("scope").path("confirmations").size());
            var a=g.message(g.room,"a","first");
            g.submit(id,current,List.of(a),true,false);
            db.update("UPDATE channel_event SET sender_verified=false WHERE id=?",a.get("eventId"));
            var other=g.message(g.second,"b","other");
            g.submit(id,current,List.of(a,other),true,false);
            db.update("UPDATE channel_event SET sender_verified=true WHERE id=?",a.get("eventId"));
            var wrong=g.message(g.room,"b","wrong-room");
            g.submit(id,current,List.of(a,wrong),false,false);
            var b=g.message(g.second,"b","second");
            g.submit(id,null,List.of(a,b),true,false);
            action(id,WorkSchedule.Action.RUN);
            g.submit(id,current,List.of(a,b),false,true);
            assertEquals(1,service.viewWork(OTHER,id).deliveries().size());
            var next=g.context(id);
            assertNotEquals(current.path("instance"),next.path("instance"));
            assertEquals(current.path("revision"),next.path("revision"));
            g.message(g.room,"a","first");
            assertEquals("WAITING",works.find(id).orElseThrow().state());
            action(id,WorkSchedule.Action.RUN);
            g.submit(id,next,List.of(a,b),true,false);
            var freshA=g.message(g.room,"a","new-a");
            var p=worker(id,WorkTools.CHECK);
            assertEquals("SUCCEEDED",execute(p,finding("CLEAR","COMPLETE",List.of(freshA))
                    .put("revision",next.path("revision").asLong()).put("instance",next.path("instance").asString())).state());
            var freshB=g.message(g.second,"b","new-b");
            g.submit(id,current,List.of(freshA,freshB),true,false);
            action(id,WorkSchedule.Action.RUN);
            g.submit(id,next,List.of(freshA,freshB),true,true);
            assertEquals("COMPLETED",works.find(id).orElseThrow().state());
        });
    }

    @Test void movingThePlanRetiresMembersPriorEvidenceAndUngatedPathsCannotPublish() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            var g=new ConfirmationGroup();
            UUID id=g.assignment();
            var old=g.context(id);
            var a=g.message(g.room,"a","initial");
            g.submit(id,old,List.of(),true,false);
            action(id,WorkSchedule.Action.SKIP);
            var revised=g.context(id);
            assertNotEquals(old.path("revision"),revised.path("revision"));
            assertNotEquals(old.path("instance"),revised.path("instance"));
            var delayed=new Incoming(g.room.toString(),"group",g.room.toString(),"delayed","a","合成消息",null,
                    OffsetDateTime.now().minusMinutes(1),ChannelMapper.Trigger.MENTION,true);
            app.getBean(ChannelInbox.class).receive(g.connection,g.cursor,++g.cursor,delayed,null);
            var late=db.queryForObject("SELECT id FROM channel_event WHERE connection_id=? AND message_id='delayed'",
                    UUID.class,g.connection.id());
            var b1=worker(id,WorkTools.WAIT);
            assertEquals("SUCCEEDED",execute(b1,JSON.createObjectNode().putNull("question").putNull("eventKey")).state());
            var b=g.message(g.second,"b","after-edit");
            g.submit(id,revised,List.of(Map.of("eventId",late,"senderId","a"),b),true,false);
            action(id,WorkSchedule.Action.RUN);
            g.submit(id,revised,List.of(a,b),true,false);
            action(id,WorkSchedule.Action.RUN);
            var wait=worker(id,WorkTools.WAIT);
            var result=execute(wait,JSON.createObjectNode().putNull("eventKey").put("question","合成绕过"));
            assertEquals("SKIPPED",result.state());
            action(id,WorkSchedule.Action.STOP);
            assertTrue(service.viewWork(OTHER,id).deliveries().isEmpty());
            var latest=g.message(g.room,"a","after-edit-a");
            g.submit(id,revised,List.of(latest,b),true,true);
            assertEquals(1,service.viewWork(OTHER,id).deliveries().size());
            assertEquals("COMPLETED",works.find(id).orElseThrow().state());
        });
    }

    @Test void onlyAnAuthorizedDueSlotCanReportUncollectedRecordsAndItCannotCompleteTheTask() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            var g=new ConfirmationGroup();
            db.update("UPDATE channel_resource SET observe_all=true WHERE conversation_id IN (?,?)",g.room,g.second);
            var id=g.assignment(true);
            var policy=app.getBean(WorkTriggerMapper.class);
            var grant=g.context(id);
            var draft=finding("MISSING","COMPLETE",List.of()).put("revision",grant.path("revision").asLong())
                    .put("instance",grant.path("instance").asString()).put("text","合成草稿");
            action(id,WorkSchedule.Action.RUN);
            var early=worker(id,WorkTools.CHECK);
            assertFalse(policy.missingAtDeadline(id,early.turn().turnId()));
            assertEquals("CHECK_CURRENT_EVIDENCE",execute(early,draft).reason());
            action(id,WorkSchedule.Action.STOP);
            var due=g.deadline(id);
            var context=JSON.readTree(policy.workerContext(id,due.turn().turnId()).orElseThrow());
            assertEquals("UTC",context.path("currentSchedule").path("zone").asString());
            assertEquals("TRIGGERED",context.path("currentTriggers").path(0).path("outcome").asString());
            assertTrue(context.path("currentTriggers").path(0).hasNonNull("triggeredAt"));
            assertTrue(policy.missingAtDeadline(id,due.turn().turnId()));
            db.update("UPDATE channel_resource SET observe_all=false WHERE conversation_id=?",g.room);
            assertFalse(policy.missingAtDeadline(id,due.turn().turnId()));
            db.update("UPDATE channel_resource SET observe_all=true WHERE conversation_id=?",g.room);
            assertEquals("SUCCEEDED",execute(due,draft).state());
            var view=service.viewWork(OTHER,id);
            assertEquals("WAITING",view.state());
            assertEquals(1,view.deliveries().size());
            assertTrue(view.deliveries().getFirst().text().startsWith("这项委托尚未收齐"));
            assertEquals(grant.path("instance"),g.context(id).path("instance"));
            assertTrue(db.queryForObject("SELECT work_confirmation_sources_current(?)",Boolean.class,id));
            db.update("UPDATE channel_resource SET observe_all=false WHERE conversation_id=?",g.room);
            assertFalse(db.queryForObject("SELECT work_confirmation_sources_current(?)",Boolean.class,id));
            assertTrue(service.viewWork(OTHER,id).deliveries().isEmpty());
            assertTrue(g.context(id).path("previousCheck").isNull());
            db.update("UPDATE channel_resource SET observe_all=true WHERE conversation_id=?",g.room);
            db.update("UPDATE channel_subscription SET history_id=gen_random_uuid() WHERE work_id=? AND conversation_id=?",id,g.room);
            assertFalse(policy.current(id));
            assertFalse(db.queryForObject("SELECT work_confirmation_sources_current(?)",Boolean.class,id));
            assertTrue(JSON.valueToTree(service.viewWork(OTHER,id)).path("scope").path("confirmations").isEmpty());
        });
    }

    @Test void omittingRealRepliesCannotManufactureAnUncollectedDeadline() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            var g=new ConfirmationGroup();
            db.update("UPDATE channel_resource SET observe_all=true WHERE conversation_id IN (?,?)",g.room,g.second);
            var id=g.assignment(true);
            for (var fact : List.of(g.room,g.second)) {
                g.message(fact,fact.equals(g.room)?"a":"b","seen-"+fact);
                var p=worker(id,WorkTools.WAIT);
                assertEquals("SUCCEEDED",execute(p,JSON.createObjectNode().putNull("question").putNull("eventKey")).state());
            }
            var due=g.deadline(id);
            assertFalse(app.getBean(WorkTriggerMapper.class).missingAtDeadline(id,due.turn().turnId()));
            assertTrue(service.viewWork(OTHER,id).deliveries().isEmpty());
        });
    }

    @Test void anUnsignedWatchStillRequiresFreshEvidenceAndCannotReuseAnAlreadyReportedEvent() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            var g=new ConfirmationGroup();
            UUID id=watch(g.room,true);
            action(id,WorkSchedule.Action.SKIP);
            var sent=g.message(g.room,"a","new");
            var p=worker(id,WorkTools.CHECK);
            var policy=app.getBean(WorkTriggerMapper.class);
            var basis=JSON.writeValueAsString(List.of(sent));
            assertTrue(policy.validBasis(id,basis));
            var captured=db.queryForObject("SELECT channel_sent_at FROM delegated_work_input WHERE work_id=?",OffsetDateTime.class,id);
            db.update("UPDATE delegated_work_input i SET channel_sent_at=p.confirmation_started FROM work_trigger_policy p WHERE i.work_id=p.work_id AND p.work_id=?",id);
            assertFalse(policy.validBasis(id,basis));
            db.update("UPDATE delegated_work_input SET channel_sent_at=NULL WHERE work_id=?",id);
            assertFalse(policy.validBasis(id,basis));
            db.update("UPDATE delegated_work_input SET channel_sent_at=? WHERE work_id=?",captured,id);
            var claim=finding("MATCH","COMPLETE",List.of(sent));
            assertEquals("SUCCEEDED",execute(p,claim).state());
            action(id,WorkSchedule.Action.RUN);
            var retry=execute(worker(id,WorkTools.CHECK),claim.put("finish",true));
            assertEquals("CHECK_CURRENT_EVIDENCE",retry.reason());
            assertEquals(1,service.viewWork(OTHER,id).deliveries().size());
        });
    }

    @Test void eventOnlyAssignmentsRequireANonEmptyBasisToMatchButCanStayQuiet() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            var g=new ConfirmationGroup();
            var id=watch(g.room,false);
            action(id,WorkSchedule.Action.RUN);
            assertEquals("SUCCEEDED",execute(worker(id,WorkTools.CHECK),finding("CLEAR","COMPLETE",List.of())).state());
            action(id,WorkSchedule.Action.RUN);
            var denied=execute(worker(id,WorkTools.CHECK),finding("MATCH","COMPLETE",List.of()));
            assertEquals("CHECK_CURRENT_EVIDENCE",denied.reason());
            assertTrue(service.viewWork(OTHER,id).deliveries().isEmpty());
        });
    }

    @Test void eventIdentityIsBoundPerWorkAndRevocationPreventsAnInFlightReport() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            var channels=app.getBean(ChannelMapper.class);
            var inbox=app.getBean(ChannelInbox.class);
            var policy=app.getBean(WorkTriggerMapper.class);
            var connection=new ChannelMapper.Connection(OTHER,"synthetic","local",true,1,0,
                    "fixture","fixture","test","test",UUID.randomUUID());
            assertEquals(1,channels.enable(connection));
            var thread=UUID.randomUUID();
            var peer=new ChannelMapper.Thread(OTHER,"dm",thread,"dm","direct","",null,true,null,0,connection.id());
            channels.createConversation(peer);
            channels.createThread(peer);
            var events=watch(thread,false);
            var combined=watch(thread,true);
            assertTrue(policy.events(events));
            assertTrue(policy.events(combined));
            assertNull(works.find(events).orElseThrow().nextAt());
            assertNotNull(works.find(combined).orElseThrow().nextAt());
            var input=new Incoming("dm","direct","dm","msg-1","member-1","确认",null,
                    OffsetDateTime.now(),ChannelMapper.Trigger.DIRECT,true);
            inbox.receive(connection,0,1,input,null);
            inbox.receive(connection,1,2,input,null);
            var event=db.queryForObject("SELECT id FROM channel_event WHERE connection_id=?",UUID.class,connection.id());
            assertEquals(2,db.queryForObject("SELECT count(*) FROM channel_delivery WHERE event_id=?",Integer.class,event));
            assertEquals(2,db.queryForObject("SELECT count(*) FROM delegated_work_input WHERE source_id=?",Integer.class,event.toString()));
            var basis=List.of(Map.of("eventId",event,"senderId","member-1"));
            var finding=finding("MATCH","COMPLETE",basis);
            var worker=worker(events,WorkTools.CHECK);
            var archives=app.getBean(com.linkmind.channel.archive.ArchiveMapper.class);
            db.update("UPDATE channel_resource SET history_allowed=true WHERE conversation_id=?",thread);
            assertNull(archives.subscription(worker.turn().conversationId(),thread));
            assertFalse(archives.available(OTHER,connection.id(),"WORKER",worker.turn().conversationId()));
            assertTrue(policy.context(events).orElseThrow().contains("DIRECT"));
            assertFalse(policy.validBasis(events,JSON.writeValueAsString(List.of(Map.of("eventId",event,"senderId","member-2")))));
            assertTrue(policy.validBasis(events,JSON.writeValueAsString(basis)));
            assertFalse(policy.validBasis(combined,JSON.writeValueAsString(basis)));
            var done=execute(worker,finding);
            assertEquals("SUCCEEDED",done.state(),done.reason());
            assertEquals("WAITING",works.find(events).orElseThrow().state());
            action(events,WorkSchedule.Action.RUN);
            var reused=worker(events,WorkTools.CHECK);
            db.update("UPDATE conversation_model_call SET source_message_ids=jsonb_build_array(?::uuid) WHERE turn_id=?",
                    worker.message(),reused.turn().turnId());
            assertTrue(works.currentTrigger(reused.turn().turnId()));
            var other=worker(combined,WorkTools.CHECK);
            assertTrue(policy.validBasis(combined,JSON.writeValueAsString(basis)));
            assertTrue(works.currentTrigger(other.turn().turnId()));
            channels.disable(connection);
            assertFalse(policy.current(events));
            assertFalse(works.currentTrigger(other.turn().turnId()));
            assertFalse(policy.validBasis(combined,JSON.writeValueAsString(basis)));
            assertEquals(1,channels.enable(channels.connection(OTHER,connection.id()).orElseThrow()));
            assertFalse(policy.current(events));
            assertFalse(policy.validBasis(events,JSON.writeValueAsString(basis)));
            assertFalse(policy.validBasis(combined,JSON.writeValueAsString(basis)));
            db.update("DELETE FROM channel_subscription WHERE work_id=?",events);
            assertTrue(policy.current(events));
            assertFalse(works.currentTrigger(reused.turn().turnId()));
            assertFalse(works.currentTrigger(worker.turn().turnId()));
            assertEquals("SKIPPED",execute(other,finding).state());
            assertTrue(service.viewWork(OTHER,combined).deliveries().isEmpty());
        });
    }

    private record PublishedWatch(UUID work, UUID event, UUID report, ChannelMapper.Connection channel) {}

    private PublishedWatch publishWatch(String marker,boolean finish) {
        var channels=app.getBean(ChannelMapper.class);
        var connection=new ChannelMapper.Connection(OTHER,"synthetic","local",true,1,0,
                "fixture","fixture","test"+UUID.randomUUID().toString().substring(0,8),"test",UUID.randomUUID());
        assertEquals(1,channels.enable(connection));
        var thread=UUID.randomUUID();
        var peer=new ChannelMapper.Thread(OTHER,"group",thread,"group","group","",null,true,null,0,connection.id());
        channels.createConversation(peer);
        channels.createThread(peer);
        UUID id=watch(thread,true);
        var message=new Incoming("group","group","group","first","author","原文"+marker,null,
                OffsetDateTime.now(),ChannelMapper.Trigger.MENTION,true);
        app.getBean(ChannelInbox.class).receive(connection,0,1,message,null);
        UUID event=db.queryForObject("SELECT id FROM channel_event WHERE connection_id=?",UUID.class,connection.id());
        var p=worker(id,WorkTools.CHECK);
        assertTrue(mapper.appendMessageText(p.turn().turnId(),p.step().cutoff(),p.step().assistant().id(),"草稿"+marker));
        assertTrue(mapper.appendReasoning(p.turn().turnId(),p.step().cutoff(),1,"block","分析"+marker));
        var basis=List.of(Map.of("eventId",event,"senderId","author"));
        var done=execute(p,finding("MATCH","COMPLETE",basis).put("text","报告"+marker).put("finish",finish));
        assertEquals("SUCCEEDED",done.state(),done.reason());
        return new PublishedWatch(id,event,p.operation(),connection);
    }

    @Test void freshLoginCannotReadWithdrawnChannelReportOrRawEvent() throws Exception {
        // This probe must commit both changes before a new HTTP session reads them.
        // Other tests rely on a pristine account, so give it its own app and schema.
        var isolated=new WorkEntryDatabaseTest();
        try {
            isolated.start();
            isolated.checkCommittedWithdrawal();
        } finally {
            isolated.close();
        }
    }

    private String revokedDisclosure(UUID conversation) {
        String value=mapper.workDisclosure(conversation);
        assertNotNull(value);
        assertFalse(value.isBlank() || Set.of("none","clear").contains(value));
        return value;
    }

    private void checkCommittedWithdrawal() throws Exception {
        String marker="sensitive"+UUID.randomUUID().toString().substring(0,8);
        var sample=tx.execute(st->publishWatch(marker,false));
        UUID id=sample.work(), origin=works.find(id).orElseThrow().originConversationId();
        tx.executeWithoutResult(st->app.getBean(ChannelInbox.class).disable(OTHER,sample.channel().id(),sample.channel().version()));
        request("/work/"+id,null,404);
        try (var client=HttpClient.newBuilder().cookieHandler(new CookieManager()).build()) {
            request(client,"/session",Map.of("username",OTHER,"password","beta"),200);
            var disclosure=revokedDisclosure(origin);
            for (var resource:List.of("messages","work")) {
                var url=URI.create(base+"/conversations/"+origin+"/"+resource);
                var response=client.send(HttpRequest.newBuilder(url).header("Origin",ORIGIN).build(),HttpResponse.BodyHandlers.discarding());
                assertEquals(200,response.statusCode(),resource);
                assertEquals(disclosure,response.headers().firstValue("X-LinkMind-Work-Disclosure").orElseThrow(),resource);
            }
            for (var path:List.of("/work/"+id,"/activity/work","/conversations/"+origin+"/work","/activity/records",
                    "/activity/records?work="+id,"/activity/records/"+sample.report(),"/activity/records/"+sample.event())) {
                var response=request(client,path,null,200);
                assertFalse(response.toString().contains(marker),path);
            }
            var view=request(client,"/work/"+id,null,200);
            assertTrue(view.path("deliveries").isEmpty());
            assertFalse(view.path("scope").path("current").asBoolean());
            assertEquals("RESULT",view.path("runs").get(0).path("status").asString());
            assertEquals(1,db.queryForObject("SELECT count(*) FROM delegated_work_message WHERE id=?",Integer.class,sample.report()));
            request(client,"/work/"+id+"/schedule",Map.of("operationId",UUID.randomUUID(),"version",
                    view.path("version").asLong(),"action","RUN"),409);
            var channels=app.getBean(ChannelMapper.class);
            assertEquals(1,channels.enable(channels.connection(OTHER,sample.channel().id()).orElseThrow()));
            assertFalse(request(client,"/work/"+id,null,200).toString().contains(marker));
        }
    }

    private record SummaryRead(Proposal read, Turn.ToolProgress result, UUID answer, long sequence, String marker) {}

    private SummaryRead readAndSummarize(UUID id,String marker) {
        var work=works.find(id).orElseThrow();
        var chat=mapper.findOwnedConversation(OTHER,work.originConversationId(),false).orElseThrow();
        var read=proposal(OTHER,chat,true,WorkTools.READ);
        return summarize(read,execute(read,JSON.valueToTree(Map.of("workId",work.id()))),marker);
    }

    private SummaryRead summarize(Proposal read,Turn.ToolProgress result,String marker) {
        assertEquals("SUCCEEDED",result.state(),result.reason());
        assertTrue(result.receipt().toString().contains(marker));
        var reply=mapper.newReply(read.turn());
        UUID turn=read.turn().turnId();
        mapper.insertModelCall(new ConversationMapper.ModelCall(turn,"FOLLOW_UP",reply.sequence()-1,
                JSON.writeValueAsString(List.of(read.message())),reply.id(),"[]",
                JSON.writeValueAsString(List.of(read.operation())),"[]",null,100,2,null,null));
        mapper.acceptInput(turn,2,2);
        assertTrue(mapper.appendMessageText(turn,reply.sequence()-1,reply.id(),"摘要"+marker));
        assertTrue(mapper.appendReasoning(turn,reply.sequence()-1,2,"block","过程"+marker));
        return new SummaryRead(read,result,reply.id(),reply.sequence(),marker);
    }

    private SummaryRead completedSummary(UUID id,String marker) {
        var copy=readAndSummarize(id,marker);
        app.getBean(TurnJournal.class).endTurn(copy.read().turn().turnId(),"COMPLETED","STOP");
        checkSummary(copy,true,true);
        return copy;
    }

    private void checkSummary(SummaryRead copy,boolean visible,boolean reusable) {
        assertEquals(visible,db.queryForObject("SELECT work_receipt_readable(?)",Boolean.class,copy.read().operation()));
        assertEquals(reusable,db.queryForObject("SELECT work_read_current(?)",Boolean.class,copy.read().operation()));
        checkDerivedAnswer(copy,visible);
    }

    private void checkDerivedAnswer(SummaryRead copy,boolean visible) {
        var read=copy.read();
        var history=app.getBean(com.linkmind.conversation.session.ConversationHistory.class);
        var snapshot=history.history(OTHER,read.turn().conversationId());
        assertEquals(visible,JSON.writeValueAsString(history.view(OTHER,read.turn().turnId())).contains("过程"+copy.marker()));
        assertTrue(snapshot.messages().stream().anyMatch(m->m.id().equals(read.message()) && m.text().equals("检查公开版本")));
        assertEquals(visible,snapshot.messages().stream().anyMatch(m->m.id().equals(copy.answer()) && m.text().equals("摘要"+copy.marker())));
        if (!visible) {
            assertNull(history.checkedTools(List.of(copy.result())).getFirst().receipt());
            for (var projection:List.of(history.view(OTHER,read.turn().turnId()),history.events(OTHER,read.turn().turnId(),0),
                    mapper.listModelContext(read.turn().conversationId(),read.turn().turnId(),copy.sequence())))
                assertFalse(JSON.writeValueAsString(projection).contains("摘要"+copy.marker()));
        }
    }

    @Test void withdrawalFollowsTheReadIntoChatSearchReasoningAndReplayWithoutRemovingTheOwnersWords() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            String marker="retired"+UUID.randomUUID().toString().substring(0,8);
            var sample=publishWatch(marker,false);
            var copy=readAndSummarize(sample.work(),marker);
            var history=app.getBean(com.linkmind.conversation.session.ConversationHistory.class);
            var read=copy.read();
            var result=copy.result();
            var turn=read.turn().turnId();
            assertTrue(JSON.writeValueAsString(history.view(OTHER,turn)).contains(marker));
            var before=history.events(OTHER,turn,0);
            assertTrue(JSON.writeValueAsString(before).contains(marker));
            assertTrue(JSON.writeValueAsString(sessions.search(OTHER,marker,null,null)).contains(marker));
            app.getBean(ChannelInbox.class).disable(OTHER,sample.channel().id(),sample.channel().version());
            assertNull(history.checkedTools(List.of(result)).getFirst().receipt());
            assertFalse(app.getBean(com.linkmind.conversation.context.InputGuard.class)
                    .currentOperations(read.turn(),List.of(read.operation())));
            var after=history.events(OTHER,turn,0);
            assertEquals(before.stream().map(Turn.Event::sequence).toList(),after.stream().map(Turn.Event::sequence).toList());
            var snapshot=history.history(OTHER,read.turn().conversationId());
            assertTrue(snapshot.messages().stream().anyMatch(m->m.id().equals(read.message()) && m.text().equals("检查公开版本")));
            for (var projection:List.of(snapshot,history.view(OTHER,turn),after,sessions.search(OTHER,marker,null,null),
                    service.viewWork(OTHER,sample.work()),mapper.listModelContext(read.turn().conversationId(),turn,copy.sequence())))
                assertFalse(JSON.writeValueAsString(projection).contains(marker),projection.getClass().getName());
        });
    }

    @Test void disablingOneOfTwoMemberSourcesBeforeAnyEventRevokesEveryDerivedCopy() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            var left=new ConfirmationGroup();
            var right=new ConfirmationGroup("testalt");
            var chat=sessions.create(OTHER);
            assertEquals("none",mapper.workDisclosure(chat.id()));
            var marker="linkedMember17";
            var register=proposal(OTHER,chat,true,WorkTools.RECURRING);
            var grant=summarize(register,execute(register,left.registration(register,false,right.room,marker)),marker);
            app.getBean(TurnJournal.class).endTurn(register.turn().turnId(),"COMPLETED","STOP");
            var id=UUID.fromString(grant.result().receipt().path("workId").asString());
            assertEquals("clear",mapper.workDisclosure(chat.id()));
            var read=completedSummary(id,marker);
            var receipt=read.result().receipt();
            assertEquals(2,receipt.path("sources").size());
            assertEquals(2,receipt.path("scope").path("confirmations").size());
            assertTrue(receipt.path("deliveries").isEmpty());
            var edit=proposal(OTHER,chat,true,WorkTools.MANAGE);
            var paused=summarize(edit,execute(edit,JSON.valueToTree(Map.of("workId",id,
                    "version",works.find(id).orElseThrow().version(),"action","pause","text",""))),marker);
            app.getBean(TurnJournal.class).endTurn(edit.turn().turnId(),"COMPLETED","STOP");
            checkDerivedAnswer(grant,true);
            checkDerivedAnswer(paused,true);
            checkSummary(read,true,false);
            assertEquals("clear",mapper.workDisclosure(chat.id()));
            assertEquals(0,db.queryForObject("SELECT count(*) FROM delegated_work_input WHERE work_id=?",Integer.class,id));
            var channels=app.getBean(ChannelMapper.class);
            app.getBean(ChannelInbox.class).disable(OTHER,right.connection.id(),right.connection.version());
            var disabled=channels.connection(OTHER,right.connection.id()).orElseThrow();
            assertTrue(channels.connection(OTHER,left.connection.id()).orElseThrow().enabled());
            assertFalse(disabled.enabled());
            var revoked=revokedDisclosure(chat.id());
            assertFalse(revoked.contains(marker) || revoked.contains(read.result().operationId().toString()));
            checkSummary(read,false,false);
            checkDerivedAnswer(grant,false);
            checkDerivedAnswer(paused,false);
            assertEquals(1,channels.enable(disabled));
            assertTrue(channels.connection(OTHER,right.connection.id()).orElseThrow().version()>disabled.version());
            assertEquals(revoked,mapper.workDisclosure(chat.id()));
            checkSummary(read,false,false);
            checkDerivedAnswer(grant,false);
            checkDerivedAnswer(paused,false);
            assertFalse(JSON.writeValueAsString(sessions.search(OTHER,marker,null,null)).contains(marker));
            assertFalse(JSON.writeValueAsString(service.viewWork(OTHER,id)).contains(marker));
        });
    }

    @Test void historicalReadsRetainExactlyTheirOriginalSubscriptionsAcrossRemovalAndReplacement() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            var g=new ConfirmationGroup();
            var channel=app.getBean(com.linkmind.conversation.channel.ChannelTurns.class);
            var id=observe(scoped(false));
            var empty=completedSummary(id,"确认变化");
            assertTrue(empty.result().receipt().path("sources").isEmpty());
            var first=channel.saveChannelSource(OTHER,id,g.room,works.find(id).orElseThrow().version(),null);
            var one=completedSummary(id,g.room.toString());
            assertEquals(1,one.result().receipt().path("sources").size());
            var both=channel.saveChannelSource(OTHER,id,g.second,first.version(),null);
            var two=completedSummary(id,g.second.toString());
            assertEquals(2,two.result().receipt().path("sources").size());
            String history="SELECT history_id FROM channel_subscription WHERE work_id=? AND conversation_id=?";
            UUID old=db.queryForObject(history,UUID.class,id,g.second);
            var reduced=channel.removeChannelSource(OTHER,id,g.second,both.version());
            checkSummary(empty,true,false);
            checkSummary(one,true,false);
            checkSummary(two,false,false);
            channel.saveChannelSource(OTHER,id,g.second,reduced.version(),null);
            assertNotEquals(old,db.queryForObject(history,UUID.class,id,g.second));
            checkSummary(empty,true,false);
            checkSummary(one,true,false);
            checkSummary(two,false,false);
            var fresh=completedSummary(id,g.second.toString());
            assertEquals(2,fresh.result().receipt().path("sources").size());
        });
    }

    private UUID answerFromSummary(SummaryRead source) {
        var chat=mapper.findOwnedConversation(OTHER,source.read().turn().conversationId(),false).orElseThrow();
        var input=sessions.submit(OTHER,chat.id(),JSON.convertValue(input("汇总刚才的结论"),Session.Submission.class));
        var turn=running(OTHER,chat,input);
        var reply=mapper.newReply(turn);
        var evidence=JSON.writeValueAsString(List.of(source.answer()));
        int summaryCall=mapper.insertModelCall(new ConversationMapper.ModelCall(turn.turnId(),"SUMMARY",reply.sequence()-1,
                evidence,null,"[]","[]","[]",null,100,0,null,null));
        mapper.acceptInput(turn.turnId(),summaryCall,0);
        UUID summary=UUID.randomUUID();
        mapper.insertSummary(new ConversationMapper.SummaryRow(summary,chat.id(),turn.turnId(),summaryCall,evidence,
                "fixture",source.sequence(),source.sequence(),source.read().step().accessVersion(),"合成压缩"+source.marker()));
        int answer=mapper.insertModelCall(new ConversationMapper.ModelCall(turn.turnId(),"INITIAL",reply.sequence()-1,
                JSON.writeValueAsString(List.of(input.messageId())),reply.id(),"[]","[]",evidence,summary,100,1,null,null));
        mapper.acceptInput(turn.turnId(),answer,1);
        assertTrue(mapper.appendMessageText(turn.turnId(),reply.sequence()-1,reply.id(),"后续汇总"+source.marker()));
        app.getBean(TurnJournal.class).endTurn(turn.turnId(),"COMPLETED","STOP");
        return reply.id();
    }

    @Test void retractingALaterEventPreservesEarlierAndFreshIndependentReadsOfTheSameWork() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            var g=new ConfirmationGroup();
            UUID id=watch(g.room,true);
            app.getBean(com.linkmind.conversation.channel.ChannelTurns.class)
                    .saveChannelSource(OTHER,id,g.second,works.find(id).orElseThrow().version(),null);
            var a=g.message(g.room,"first","one");
            assertEquals("SUCCEEDED",execute(worker(id,WorkTools.CHECK),
                    finding("MATCH","COMPLETE",List.of(a)).put("text","verifiedFirst37")).state());
            var early=completedSummary(id,"verifiedFirst37");
            assertEquals(1,early.result().receipt().path("deliveries").size());
            check(id,"CLEAR","COMPLETE");
            var b=g.message(g.second,"second","two");
            assertEquals("SUCCEEDED",execute(worker(id,WorkTools.CHECK),
                    finding("MATCH","COMPLETE",List.of(b)).put("text","laterRemoved37")).state());
            var mixed=completedSummary(id,"laterRemoved37");
            assertEquals(2,mixed.result().receipt().path("deliveries").size());
            var history=app.getBean(com.linkmind.conversation.session.ConversationHistory.class);
            var chat=mixed.read().turn().conversationId();
            UUID derived=answerFromSummary(mixed);
            assertTrue(history.history(OTHER,chat).messages().stream()
                    .anyMatch(m->m.id().equals(derived) && m.text().equals("后续汇总laterRemoved37")));
            checkSummary(early,true,false);
            assertEquals("clear",mapper.workDisclosure(chat));
            app.getBean(ChannelInbox.class).changed(g.connection,g.cursor,++g.cursor,g.second.toString(),List.of("two"));
            var revoked=revokedDisclosure(chat);
            var reports=service.viewWork(OTHER,id).deliveries();
            assertEquals(List.of("verifiedFirst37"),reports.stream().map(WorkView.Delivery::text).toList());
            checkSummary(early,true,false);
            checkSummary(mixed,false,false);
            var hidden=db.queryForList("SELECT work_restricted_messages(?)",UUID.class,chat);
            assertFalse(hidden.contains(null));
            assertTrue(hidden.containsAll(List.of(mixed.answer(),derived)));
            assertFalse(hidden.contains(early.answer()));
            assertFalse(history.history(OTHER,chat).messages().stream()
                    .anyMatch(m->m.id().equals(derived) && m.text().contains("laterRemoved37")));
            assertFalse(JSON.writeValueAsString(sessions.search(OTHER,"laterRemoved37",null,null)).contains("laterRemoved37"));
            var fresh=completedSummary(id,"verifiedFirst37");
            assertEquals(1,fresh.result().receipt().path("deliveries").size());
            assertFalse(fresh.result().receipt().toString().contains("laterRemoved37"));
            assertEquals(revoked,mapper.workDisclosure(chat));
            app.getBean(ChannelInbox.class).changed(g.connection,g.cursor,++g.cursor,g.room.toString(),List.of("one"));
            assertNotEquals(revoked,revokedDisclosure(chat));
        });
    }

    private JsonNode workerGrant(UUID work,Proposal worker) {
        return JSON.readTree(app.getBean(WorkTriggerMapper.class).workerContext(work,worker.turn().turnId()).orElseThrow());
    }

    private void draftFromContext(Proposal worker,String marker) {
        UUID turn=worker.turn().turnId();
        assertTrue(mapper.appendMessageText(turn,worker.step().cutoff(),worker.step().assistant().id(),"草稿"+marker));
        assertTrue(mapper.appendReasoning(turn,worker.step().cutoff(),1,"context","推演"+marker));
    }

    private void assertDraft(UUID work,Proposal worker,String marker,boolean visible) {
        UUID turn=worker.turn().turnId();
        var view=service.viewWork(OTHER,work);
        assertEquals(visible,view.activity().stream().anyMatch(a->turn.equals(a.turnId()) && a.text().equals("草稿"+marker)));
        assertEquals(visible,view.reasoning().stream().anyMatch(r->turn.equals(r.turnId()) && r.text().equals("推演"+marker)));
        assertEquals(!visible,works.restrictedTurns(List.of(works.find(work).orElseThrow())).contains(turn));
    }

    @Test void previousCheckCarriesRevocationAcrossAnEmptyBasisAndAnOtherwiseValidLaterReport() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            var g=new ConfirmationGroup();
            var id=watch(g.room,true);
            var independent=g.message(g.room,"member","earlier");
            assertEquals("SUCCEEDED",execute(worker(id,WorkTools.CHECK),
                    finding("MATCH","COMPLETE",List.of(independent)).put("text","independent64")).state());
            var a=g.message(g.room,"member","revoked");
            var first=worker(id,WorkTools.CHECK);
            assertEquals("SUCCEEDED",execute(first,finding("CLEAR","COMPLETE",List.of(a)).put("note","sourceNote64")).state());

            action(id,WorkSchedule.Action.RUN);
            var manual=worker(id,WorkTools.CHECK);
            var previous=workerGrant(id,manual).path("previousCheck");
            assertEquals("sourceNote64",previous.path("note").asString());
            assertEquals(a.get("eventId").toString(),previous.path("basis").path(0).path("eventId").asString());
            draftFromContext(manual,previous.path("note").asString());
            assertEquals("SUCCEEDED",execute(manual,finding("CLEAR","COMPLETE",List.of()).put("note","copiedNote64")).state());
            assertDraft(id,manual,"sourceNote64",true);

            var b=g.message(g.room,"member","surviving");
            var later=worker(id,WorkTools.CHECK);
            var carried=workerGrant(id,later).path("previousCheck");
            assertEquals("copiedNote64",carried.path("note").asString());
            assertTrue(carried.path("basis").isEmpty());
            assertEquals("SUCCEEDED",execute(later,finding("MATCH","COMPLETE",List.of(b))
                    .put("note","derivedNote64").put("text","derivedReport64")).state());
            assertEquals(2,service.viewWork(OTHER,id).deliveries().size());
            var copy=completedSummary(id,"derivedReport64");
            app.getBean(ChannelInbox.class).changed(g.connection,g.cursor,++g.cursor,g.room.toString(),List.of("revoked"));

            assertTrue(db.queryForObject("SELECT work_event_readable(?,?)",Boolean.class,id,b.get("eventId")));
            assertDraft(id,manual,"sourceNote64",false);
            checkSummary(copy,false,false);
            var remaining=service.viewWork(OTHER,id).deliveries();
            assertEquals(List.of("independent64"),remaining.stream().map(WorkView.Delivery::text).toList());
            var next=g.context(id).path("previousCheck");
            assertFalse(Set.of("sourceNote64","copiedNote64","derivedNote64").contains(next.path("note").asString("")));
        });
    }

    @Test void workerContextAloneCanCarryAMemberIdentityBeforeAnyMessageArrives() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            var g=new ConfirmationGroup();
            var registration=proposal(OTHER,sessions.create(OTHER),true,WorkTools.RECURRING);
            var marker="pendingMember64";
            var id=acceptScope(registration,g.registration(registration,false,g.second,marker));
            action(id,WorkSchedule.Action.RUN);
            var p=worker(id,WorkTools.WAIT);
            var members=workerGrant(id,p).path("confirmations");
            var identity=members.valueStream().filter(m->g.second.toString().equals(m.path("thread").asString()))
                    .findFirst().orElseThrow().path("senderId").asString();
            assertEquals(marker,identity);
            draftFromContext(p,identity);
            assertEquals("SUCCEEDED",execute(p,JSON.createObjectNode().putNull("question").putNull("eventKey")).state());
            assertEquals(0,db.queryForObject("SELECT count(*) FROM channel_event WHERE connection_id=?",Integer.class,g.connection.id()));
            assertEquals(0,db.queryForObject("SELECT count(*) FROM work_check_note WHERE work_id=?",Integer.class,id));
            assertDraft(id,p,marker,true);
            app.getBean(ChannelInbox.class).disable(OTHER,g.connection.id(),g.connection.version());
            assertDraft(id,p,marker,false);
            var channels=app.getBean(ChannelMapper.class);
            assertEquals(1,channels.enable(channels.connection(OTHER,g.connection.id()).orElseThrow()));
            assertDraft(id,p,marker,false);
            assertFalse(JSON.writeValueAsString(service.viewWork(OTHER,id)).contains(marker));
        });
    }

    @Test void aReplyRotationOrDateChangePreservesPublicationButSourceEditsAndResubscriptionCannotRestoreIt() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            var sample=publishWatch("独立完成",true);
            UUID id=sample.work();
            assertEquals("COMPLETED",service.viewWork(OTHER,id).state());
            assertEquals("报告独立完成",service.viewWork(OTHER,id).deliveries().getFirst().text());
            var second=publishWatch("改期",false);
            action(second.work(),WorkSchedule.Action.SKIP);
            assertEquals("报告改期",service.viewWork(OTHER,second.work()).deliveries().getFirst().text());
            db.update("INSERT INTO channel_source_change(connection_id,thread_id,message_id,event_cursor) VALUES(?,'group','first',2)",
                    second.channel().id());
            assertTrue(service.viewWork(OTHER,second.work()).deliveries().isEmpty());
            assertEquals("报告独立完成",service.viewWork(OTHER,id).deliveries().getFirst().text());
            var channels=app.getBean(ChannelMapper.class);
            var thread=channels.watchSources(List.of(id)).getFirst().threadId();
            channels.removeWatch(id,thread);
            assertTrue(service.viewWork(OTHER,id).deliveries().isEmpty());
            assertEquals(1,channels.saveWatch(new ChannelMapper.Watch(UUID.randomUUID(),id,thread,sample.channel().accountId(),null)));
            assertTrue(service.viewWork(OTHER,id).deliveries().isEmpty());
        });
    }

    @Test void laterEvidenceStopsAnOutdatedFinalDecisionAndReschedulingRetiresConfirmations() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            var channels=app.getBean(ChannelMapper.class);
            var inbox=app.getBean(ChannelInbox.class);
            var policy=app.getBean(WorkTriggerMapper.class);
            var connection=new ChannelMapper.Connection(OTHER,"synthetic","local",true,1,0,
                    "fixture","fixture","test","test",UUID.randomUUID());
            assertEquals(1,channels.enable(connection));
            var thread=UUID.randomUUID();
            var peer=new ChannelMapper.Thread(OTHER,"group",thread,"group","group","",null,true,null,0,connection.id());
            channels.createConversation(peer);
            channels.createThread(peer);
            var id=watch(thread,true);
            var first=new Incoming("group","group","group","msg-a","member-a","确认第一版",null,
                    OffsetDateTime.now(),ChannelMapper.Trigger.MENTION,true);
            inbox.receive(connection,0,1,first,null);
            var event=db.queryForObject("SELECT id FROM channel_event WHERE connection_id=?",UUID.class,connection.id());
            var p=worker(id,WorkTools.CHECK);
            var basis=List.of(Map.of("eventId",event,"senderId","member-a"));
            assertTrue(policy.validBasis(id,JSON.writeValueAsString(basis)));
            var correction=new Incoming("group","group","group","msg-b","member-b","时间需调整",null,
                    OffsetDateTime.now(),ChannelMapper.Trigger.MENTION,true);
            inbox.receive(connection,1,2,correction,null);
            var result=execute(p,finding("MATCH","COMPLETE",basis).put("finish",true));
            assertEquals("SKIPPED",result.state());
            assertEquals("NEW_INPUT",result.reason());
            assertTrue(service.viewWork(OTHER,id).deliveries().isEmpty());
            assertEquals("WAITING",action(id,WorkSchedule.Action.STOP).state());
            assertEquals("WAITING",action(id,WorkSchedule.Action.SKIP).state());
            assertFalse(policy.validBasis(id,JSON.writeValueAsString(basis)));
            assertFalse(works.currentTrigger(p.turn().turnId()));
            assertTrue(policy.events(id));
            assertNull(works.find(id).orElseThrow().nextAt());
        });
    }

    @Test void goalRevisionKeepsItsCalendarButRetiresOldFactsAndRequiresTheExactNewOwnerMessage() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            var source=sessions.create(OTHER);
            var id=acceptScope(proposal(OTHER,source,true,WorkTools.RECURRING),scoped(false));
            var first=check(id,"MATCH","COMPLETE");
            var policy=app.getBean(WorkTriggerMapper.class);
            assertTrue(policy.notified(id));
            var change=proposal(OTHER,source,true,WorkTools.MANAGE);
            var update=JSON.valueToTree(Map.of("workId",id,"version",first.version(),"action","revise","text","改为另一项核验标准"));
            var progress=execute(change,update);
            assertEquals("SUCCEEDED",progress.state(),progress.reason());
            app.getBean(TurnJournal.class).endTurn(change.turn().turnId(),"COMPLETED","STOP");
            var saved=service.viewWork(OTHER,id);
            assertEquals(first.schedule().nextAt(),saved.schedule().nextAt());
            assertEquals(first.schedule().revision()+1,saved.schedule().revision());
            assertEquals("改为另一项核验标准",saved.goal());
            assertTrue(saved.scope().changesOnly());
            assertFalse(policy.notified(id));
            assertFalse(policy.context(id).orElseThrow().contains("合成状态"));
            assertEquals(2,check(id,"MATCH","COMPLETE").deliveries().size());
            db.update("UPDATE conversation_message SET text='登记之后修改' WHERE id=?",change.message());
            assertFalse(policy.current(id));
            assertThrows(WorkView.WorkRejection.class,()->action(id,WorkSchedule.Action.RUN));
        });
    }

    @Test void aQueuedThursdaySlotCannotWinAgainstAnIndependentTuesdayReplacement() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            var source=sessions.create(OTHER);
            var id=acceptScope(proposal(OTHER,source,true,WorkTools.RECURRING),JSON.valueToTree(Map.of(
                    "title","核对安排","goal","周四核对","days",List.of(4),"time","11:00","zone","UTC","fixedText","周四核对")));
            var first=works.find(id).orElseThrow();
            assertEquals(4,first.nextAt().withOffsetSameInstant(java.time.ZoneOffset.UTC).getDayOfWeek().getValue());
            db.update("UPDATE work_schedule SET next_at=now()-interval '20 seconds' WHERE work_id=?",id);
            var prior=due(OTHER).stream().filter(a->a.workId().equals(id)).findFirst().orElseThrow();
            var edit=proposal(OTHER,source,true,WorkTools.MANAGE);
            assertEquals("SUCCEEDED",execute(edit,JSON.valueToTree(Map.of("workId",id,"version",first.version(),
                    "action","revise","text","周二核对"))).state());
            app.getBean(TurnJournal.class).endTurn(edit.turn().turnId(),"COMPLETED","STOP");
            service.changeSchedule(OTHER,id,new WorkSchedule.Change(UUID.randomUUID(),works.find(id).orElseThrow().version(),
                    WorkSchedule.Action.EDIT,List.of(2),"11:00","UTC"));
            var current=works.find(id).orElseThrow();
            assertEquals(2,current.nextAt().withOffsetSameInstant(java.time.ZoneOffset.UTC).getDayOfWeek().getValue());
            db.update("UPDATE work_schedule SET next_at=now()-interval '5 seconds' WHERE work_id=?",id);
            var next=due(OTHER).stream().filter(a->a.workId().equals(id)).findFirst().orElseThrow();
            assertNotEquals(next.revision(),prior.revision());
            var inbox=app.getBean(WorkInbox.class);
            for (var alarm:List.of(prior,prior,next,prior,next)) assertTrue(inbox.wake(OTHER,alarm));
            assertEquals(List.of("周二核对"),db.queryForList(
                    "SELECT text FROM delegated_work_message WHERE work_id=? AND kind='RESULT'",String.class,id));
            assertTrue(db.queryForObject("""
                SELECT count(*)=1 AND bool_and(revision=? AND scheduled_for=? AND recorded_at>scheduled_for)
                FROM work_schedule_run WHERE work_id=?
                """,Boolean.class,next.revision(),next.dueAt(),id));
            assertEquals(0,db.queryForObject("SELECT count(*) FROM conversation_turn WHERE conversation_id=?",Integer.class,first.workerId()));
        });
    }

    @Test void initialPauseResumeAndFixedRevisionDoNotCreateWorkerTurns() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            var source=sessions.create(OTHER);
            var id=accept(proposal(OTHER,source,true,WorkTools.RECURRING));
            assertTrue(service.viewWork(OTHER,id).scope().fixed());
            assertNull(action(id,WorkSchedule.Action.PAUSE).turnState());
            var resumed=action(id,WorkSchedule.Action.RESUME);
            assertNull(resumed.turnState());
            var p=proposal(OTHER,source,true,WorkTools.MANAGE);
            var update=JSON.valueToTree(Map.of("workId",id,"version",resumed.version(),"action","revise","text","新的提醒内容"));
            var result=execute(p,update);
            assertEquals("SUCCEEDED",result.state(),result.reason());
            app.getBean(TurnJournal.class).endTurn(p.turn().turnId(),"COMPLETED","STOP");
            var fired=action(id,WorkSchedule.Action.RUN);
            assertEquals("新的提醒内容",fired.deliveries().getFirst().text());
            assertNull(fired.turnState());
            var item=works.find(id).orElseThrow();
            assertEquals(0,db.queryForObject("SELECT count(*) FROM conversation_turn WHERE conversation_id=?",
                    Integer.class,item.workerId()));
        });
    }

    @Test void onlyDiscoveredExactAutomaticReadsSurviveScopeAndPolicyChecks() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            var account=UUID.randomUUID();
            var toolId=account+":1:0";
            db.update("""
                    INSERT INTO app_connection(id,owner_id,name,account,endpoint,auth,status,tools,allowed,automatic)
                    VALUES(?,?,'合成来源','测试','https://test.invalid/unused','NONE','READY',
                      '[{"name":"read","description":"合成测试","inputSchema":{"type":"object"},"readOnly":true}]',
                      '["read"]','["read"]')
                    """,account,OTHER);
            var args=JSON.valueToTree(Map.of("title","观察","goal","观察变化","zone","UTC","days",List.of(2),"time","08:00",
                    "scope",Map.of("web",false,"followUp",false,"changesOnly",true,"until","2099-01-01T00:00:00Z",
                            "threads",List.of(),"reads",List.of(Map.of("id",toolId,"arguments","{\"key\":123,\"limit\":1}")))));
            var denied=proposal(OTHER,sessions.create(OTHER),true,WorkTools.RECURRING);
            assertEquals("CHECK_TRIGGER_SCOPE",execute(denied,args).reason());
            var p=proposal(OTHER,sessions.create(OTHER),true,WorkTools.RECURRING);
            recordDiscovery(p,"connector_describe",JSON.valueToTree(Map.of("id",toolId)));
            var id=acceptScope(p,args);
            var worker=works.find(id).orElseThrow().workerId();
            var policy=app.getBean(WorkTriggerMapper.class);
            assertTrue(policy.hasReads(worker));
            assertTrue(policy.permits(worker,toolId,"{\"limit\":1,\"key\":123}"));
            assertFalse(policy.permits(worker,toolId,"{\"limit\":2,\"key\":123}"));
            assertFalse(policy.permits(worker,toolId,"{\"key\":123}"));
            assertFalse(policy.permits(worker,account+":1:1","{\"limit\":1,\"key\":123}"));
            assertEquals(List.of("合成来源 · read"),service.viewWork(OTHER,id).scope().reads());
            action(id,WorkSchedule.Action.RUN);
            var check=worker(id,WorkTools.CHECK);
            var read=recordDiscovery(check,"connector_call",JSON.createObjectNode());
            db.update("INSERT INTO connector_read(operation_id,connection_id,revision) VALUES(?,?,1)",read,account);
            assertTrue(works.currentTrigger(check.turn().turnId()));
            action(id,WorkSchedule.Action.STOP);
            var connectors=app.getBean(com.linkmind.connector.ConnectorMapper.class);
            assertEquals(1,connectors.setApproval(OTHER,"account/"+account,"ASK",null));
            assertFalse(policy.current(id));
            assertFalse(policy.hasReads(worker));
            assertThrows(WorkView.WorkRejection.class,()->action(id,WorkSchedule.Action.RUN));
            db.update("UPDATE app_connection SET version=version+1 WHERE id=?",account);
            db.update("DELETE FROM connector_approval WHERE owner_id=?",OTHER);
            assertFalse(db.queryForObject("SELECT work_inputs_current(?)",Boolean.class,check.turn().turnId()));
            assertFalse(policy.current(id));
            assertTrue(policy.context(id).isEmpty());
        });
    }

    @Test void failedAutomaticChecksYieldToTheNextSlotAndNeverReplayAnUncertainDispatch() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            var id=observe(scoped(false));
            var inbox=app.getBean(WorkInbox.class);
            var journal=app.getBean(TurnJournal.class);
            for (int i=0;i<2;i++) {
                action(id,WorkSchedule.Action.RUN);
                var item=works.find(id).orElseThrow();
                journal.endTurn(item.lastTurnId(),"FAILED","UPSTREAM_UNAVAILABLE");
                assertTrue(works.endedChecks(OTHER).contains(id));
                assertTrue(works.maintenance().stream().anyMatch(m->OTHER.equals(m.owner())));
                inbox.settleEndedCheck(OTHER,id);
                assertEquals("WAITING",works.find(id).orElseThrow().state());
                assertEquals(i==0 ? Optional.empty() : Optional.of("BACKOFF"),
                        works.slotLimit(id,item.scheduleRevision(),OffsetDateTime.now(),false));
            }
            action(id,WorkSchedule.Action.RUN);
            var p=worker(id,WorkTools.CHECK);
            mapper.dispatchTool(p.operation()).orElseThrow();
            mapper.settleTool(p.operation(),"UNKNOWN","TOOL_RECEIPT_MISSING",null).orElseThrow();
            journal.endTurn(p.turn().turnId(),"INTERRUPTED","WORKER_INTERRUPTED");
            inbox.settleEndedCheck(OTHER,id);
            inbox.settleEndedCheck(OTHER,id);
            var item=works.find(id).orElseThrow();
            assertEquals("PAUSED",item.state());
            assertEquals("WAITING",item.pausedFrom());
            assertTrue(works.pendingEffect(p.turn().turnId()));
            assertTrue(works.liveTurns(item.workerId()).isEmpty());
            assertEquals(3,works.runs(List.of(item)).size());
        });
    }

    @Test void quietFixedReminderAndRollingLimitsDoNotQueueOrPublishAnything() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            var id=accept(proposal(OTHER,sessions.create(OTHER),true,WorkTools.RECURRING));
            db.update("""
                    UPDATE work_trigger_policy SET quiet_start=to_char(now() AT TIME ZONE 'UTC'-interval '1 hour','HH24:MI'),
                         quiet_end=to_char(now() AT TIME ZONE 'UTC'+interval '1 hour','HH24:MI') WHERE work_id=?
                    """,id);
            db.update("UPDATE work_schedule SET next_at=now()-interval '1 second' WHERE work_id=?",id);
            var due=due(OTHER).stream().filter(a -> a.workId().equals(id)).findFirst().orElseThrow();
            app.getBean(WorkInbox.class).wake(OTHER,due);
            var muted=service.viewWork(OTHER,id);
            assertTrue(muted.deliveries().isEmpty());
            assertEquals("MUTED",muted.schedule().lastStatus());
            var at=OffsetDateTime.now().withNano(0);
            works.recordRun(UUID.randomUUID(),id,1,at,"TRIGGERED");
            assertEquals(Optional.of("TOO_CLOSE"),works.slotLimit(id,1,at.plusSeconds(9),true));
            assertTrue(works.slotLimit(id,1,at.plusSeconds(10),true).isEmpty());
            assertEquals(Optional.of("TOO_CLOSE"),works.slotLimit(id,1,at.plusSeconds(59),false));
            db.update("""
                INSERT INTO work_schedule_run(id,work_id,revision,scheduled_for,outcome)
                SELECT gen_random_uuid(),?,1,now()-make_interval(mins=>n),'TRIGGERED'
                FROM generate_series(1,1439) n
                """,id);
            assertEquals(Optional.of("BUDGET"),works.slotLimit(id,1,at.plusMinutes(1),false));
            assertEquals(10,service.viewWork(OTHER,id).runs().size());
        });
    }

    @Test void claimOneCoalescedStaticSlotUnderConcurrentScansAndRedelivery() throws Exception {
        var chat=sessions.create(OWNER);
        var alarm=tx.execute(status -> {
            var p=proposal(OWNER,chat,true,WorkTools.RECURRING);
            var args=JSON.readTree("""
                {"title":"定点提醒","goal":"确认资料","fixedText":"到点复核","zone":"Asia/Shanghai","triggers":[
                  {"start":"2098-04-02T11:00:00+08:00","rrule":null,"except":[]},
                  {"start":"2098-04-02T11:00:00+08:00","rrule":"FREQ=DAILY;COUNT=1","except":[]}]}
                """);
            var result=execute(p,args);
            assertEquals("SUCCEEDED",result.state(),result.reason());
            app.getBean(TurnJournal.class).endTurn(p.turn().turnId(),"COMPLETED","STOP");
            UUID id=UUID.fromString(result.receipt().path("workId").asString());
            var view=service.viewWork(OWNER,id);
            assertEquals(1,view.schedule().upcoming().size());
            var rule=works.find(id).orElseThrow().schedule().orElseThrow().rule();
            var due=OffsetDateTime.now(java.time.ZoneOffset.UTC).minusSeconds(2).withNano(0);
            var once=new CalendarTrigger(due.toString(),null,List.of());
            works.changeSchedule(id,new WorkSchedule(null,null,rule.zone(),List.of(once,once),List.of()),due);
            return due(OWNER).stream().filter(a -> a.workId().equals(id)).findFirst().orElseThrow();
        });
        var inbox=app.getBean(WorkInbox.class);
        try (var pool=Executors.newFixedThreadPool(3)) {
            var calls=pool.invokeAll(Collections.nCopies(3,(Callable<Void>)()->{ inbox.wake(OWNER,alarm); return null; }));
            for (var call : calls) call.get();
            inbox.wake(OWNER,alarm);
            var view=service.viewWork(OWNER,alarm.workId());
            assertEquals("COMPLETED",view.state());
            assertNull(view.schedule().nextAt());
            assertEquals("RESULT",view.schedule().lastStatus());
            assertEquals(1,view.runs().size());
            assertEquals(1,view.deliveries().size());
            assertEquals("到点复核",view.deliveries().getFirst().text());
            assertEquals(0,db.queryForObject("SELECT count(*) FROM delegated_work_input WHERE work_id=?",Integer.class,view.id()));
        } finally {
            sessions.changeHistory(OWNER,chat.id(),"delete");
        }
    }

    @Test void workerSeesTheLiveCalendarAndActualTriggerAfterRetimingAnUnchangedGoal() {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            var original="原来约在周一 11:00 UTC。请复核更新。";
            var id=observe(JSON.valueToTree(Map.of("title","检查时间","goal",original,"days",List.of(1),"time","11:00","zone","UTC")));
            var rule=JSON.createObjectNode().put("start","2098-05-04T12:30:00+08:00").put("rrule","FREQ=DAILY");
            rule.putArray("except").add("2098-05-05");
            var edited=service.changeSchedule(OTHER,id,new WorkSchedule.Change(UUID.randomUUID(),works.find(id).orElseThrow().version(),
                    WorkSchedule.Action.EDIT,null,null,"Asia/Shanghai",JSON.createArrayNode().add(rule),null,null));
            var moved=service.changeSchedule(OTHER,id,new WorkSchedule.Change(UUID.randomUUID(),edited.version(),
                    WorkSchedule.Action.MOVE,null,null,null,null,"2098-05-04T15:15:00+08:00",null));
            action(id,WorkSchedule.Action.RUN);
            var p=worker(id,WorkTools.CHECK);
            var item=works.find(id).orElseThrow();
            assertEquals(original,item.goal());
            var state=JSON.readTree(app.getBean(WorkTriggerMapper.class).workerContext(id,p.turn().turnId()).orElseThrow());
            var current=state.path("currentSchedule");
            assertEquals(moved.schedule().revision(),current.path("revision").asLong());
            assertEquals("Asia/Shanghai",current.path("zone").asString());
            assertEquals("FREQ=DAILY",current.path("triggers").path(0).path("rrule").asString());
            assertEquals("2098-05-05",current.path("triggers").path(0).path("except").path(0).asString());
            assertTrue(moved.schedule().nextAt().isEqual(OffsetDateTime.parse(current.path("moves").path(0).path("to").asString())));
            var trigger=state.path("currentTriggers").path(0);
            assertEquals("MANUAL",trigger.path("outcome").asString());
            assertTrue(OffsetDateTime.parse(trigger.path("scheduledFor").asString()).isBefore(moved.schedule().nextAt()));
            var context=app.getBean(WorkContext.class).instructions(p.step().audience().scope(),
                    java.util.Optional.of(new ConversationContext.Assignment(id,item.title(),item.goal())));
            assertTrue(context.contains(original));
            assertTrue(context.contains("Asia/Shanghai") && context.contains("2098-05-05") && context.contains("MANUAL"));
        });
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
            assertFalse(due(OTHER).stream().anyMatch(a->a.workId().equals(id)));
            var resumed=service.changeSchedule(OTHER,id,new WorkSchedule.Change(UUID.randomUUID(),paused.version(),
                    WorkSchedule.Action.RESUME_TRIGGER,null,null,null));
            assertEquals("MISSED",resumed.schedule().lastStatus());
            assertTrue(resumed.deliveries().isEmpty());
            assertTrue(resumed.schedule().nextAt().isAfter(OffsetDateTime.now()));
        });
    }

    @Test void missedReadOnlyChecksCoalesceAndLoseAuthorityWithoutTheBoundScope() {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            var inbox=app.getBean(WorkInbox.class);
            for (boolean alarmFirst:List.of(true,false)) {
                var id=observe(scoped(true));
                db.update("UPDATE work_schedule SET next_at=now()-interval '2 days' WHERE work_id=?",id);
                db.update("""
                    INSERT INTO work_alarm(id,work_id,due_at,reason)
                    VALUES(gen_random_uuid(),?,now()-make_interval(days=>?),'expired instruction')
                    """,id,alarmFirst ? 3 : 1);
                var expired=due(OTHER).stream().filter(a->a.workId().equals(id)).toList();
                assertEquals(2,expired.size());
                for (var alarm:expired) inbox.wake(OTHER,alarm);
                var turn=works.find(id).orElseThrow().lastTurnId();
                assertTrue(works.currentTrigger(turn));
                assertFalse(works.missedTrigger(turn));
                assertEquals(1,db.queryForObject("SELECT count(*) FROM delegated_work_input WHERE work_id=?",Integer.class,id));
                var text=db.queryForObject("SELECT text FROM delegated_work_input WHERE work_id=?",String.class,id);
                assertEquals("read_only_recheck",JSON.readTree(text).path("trigger").asString());
                assertFalse(text.contains("expired instruction"));
                var view=service.viewWork(OTHER,id);
                assertEquals(1,view.runs().stream().filter(r->r.source().equals("recheck")).count());
                assertTrue(view.schedule().nextAt().isAfter(OffsetDateTime.now()));
                db.update("DELETE FROM work_trigger_policy WHERE work_id=?",id);
                assertFalse(works.currentTrigger(turn));
            }
            var fixed=accept(proposal(OTHER,sessions.create(OTHER),true,WorkTools.RECURRING));
            db.update("UPDATE work_schedule SET next_at=now()-interval '3 hours' WHERE work_id=?",fixed);
            inbox.wake(OTHER,due(OTHER).stream().filter(a->a.workId().equals(fixed)).findFirst().orElseThrow());
            assertEquals("MISSED",service.viewWork(OTHER,fixed).schedule().lastStatus());
            assertTrue(service.viewWork(OTHER,fixed).deliveries().isEmpty());
        });
    }

    // Count only statement preparation on the test thread. No SQL, argument or result capture.
    @org.apache.ibatis.plugin.Intercepts(@org.apache.ibatis.plugin.Signature(
            type=org.apache.ibatis.executor.statement.StatementHandler.class,method="prepare",
            args={java.sql.Connection.class,Integer.class}))
    private static final class Statements implements org.apache.ibatis.plugin.Interceptor {
        final Thread measured=Thread.currentThread();
        int count;
        public Object intercept(org.apache.ibatis.plugin.Invocation call) throws Throwable {
            if (Thread.currentThread()==measured) count++;
            return call.proceed();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named="LINKMIND_WAKEUP_BENCHMARK",matches="1")
    void countStatementsForSingleOwnerClaimsWithoutRunningAModel() {
        var statements=new Statements();
        app.getBean(org.apache.ibatis.session.SqlSessionFactory.class).getConfiguration().addInterceptor(statements);
        var inbox=app.getBean(WorkInbox.class);
        for (boolean fixed:new boolean[]{true,false}) {
            var times=new ArrayList<Long>();
            var queries=new TreeSet<Integer>();
            var sweep=new TreeSet<Integer>();
            for (int round=0;round<25;round++) {
                tx.executeWithoutResult(status -> {
                    status.setRollbackOnly();
                    UUID id=observe(fixed ? weekly() : scoped(false));
                    db.update("UPDATE work_schedule SET next_at=now()-interval '1 second' WHERE work_id=?",id);
                    statements.count=0;
                    works.maintenance();
                    var alarm=works.due(null).stream().filter(slot->slot.workId().equals(id)).findFirst().orElseThrow();
                    sweep.add(statements.count);
                    statements.count=0;
                    long start=System.nanoTime();
                    assertTrue(inbox.wake(OTHER,alarm));
                    times.add(System.nanoTime()-start);
                    queries.add(statements.count);
                    assertEquals(1,db.queryForObject("SELECT count(*) FROM work_schedule_run WHERE work_id=?",Integer.class,id));
                    assertEquals(fixed?1:0,db.queryForObject("SELECT count(*) FROM delegated_work_message WHERE work_id=?",Integer.class,id));
                    assertEquals(fixed?0:1,db.queryForObject("SELECT count(*) FROM delegated_work_input WHERE work_id=?",Integer.class,id));
                });
            }
            times.subList(0,5).clear();
            times.sort(Long::compare);
            assertEquals(Set.of(2),sweep);
            assertTrue(queries.first()>0);
            System.out.printf("WAKE_CLAIM fixed=%s sweepSql=%s claimSql=%s n=20 p50Ms=%.3f p95Ms=%.3f%n",
                    fixed,sweep,queries,times.get(9)/1e6,times.get(18)/1e6);
        }
    }

    @Test void queuedAutomaticInputExpiresAndScopeChangesWithItsRevision() {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            var source=sessions.create(OTHER);
            var id=accept(proposal(OTHER,source,true,WorkTools.RECURRING));
            db.update("UPDATE work_schedule SET fixed_text=NULL,next_at=now()-interval '1 second' WHERE work_id=?",id);
            var due=due(OTHER).stream().filter(a -> a.workId().equals(id)).findFirst().orElseThrow();
            var inbox=app.getBean(WorkInbox.class);
            inbox.wake(OTHER,due);
            var turn=works.find(id).orElseThrow().lastTurnId();
            assertTrue(works.currentTrigger(turn));
            db.update("UPDATE work_schedule_run SET scheduled_for=now()-interval '3 minutes' WHERE work_id=?",id);
            assertFalse(works.currentTrigger(turn));
            assertTrue(works.missedTrigger(turn));
            db.update("UPDATE work_schedule_run SET scheduled_for=now() WHERE work_id=?",id);
            assertTrue(works.currentTrigger(turn));
            assertTrue(db.queryForObject("SELECT work_inputs_current(?)",Boolean.class,turn));
            db.update("UPDATE work_schedule SET revision=revision+1 WHERE work_id=?",id);
            assertFalse(db.queryForObject("SELECT work_inputs_current(?)",Boolean.class,turn));
            assertFalse(works.currentTrigger(turn));
            db.update("UPDATE work_schedule SET revision=revision-1 WHERE work_id=?",id);
            db.update("UPDATE work_schedule_run SET scheduled_for=now()-interval '3 minutes' WHERE work_id=?",id);
            db.update("""
                    UPDATE conversation_turn SET state='RUNNING',execution_sequence=first_sequence,
                        worker_until=now()+interval '5 minutes' WHERE id=?
                    """,turn);
            var running=new Turn(turn,works.find(id).orElseThrow().workerId(),OTHER,CHOICE,
                    app.getBean(ModelCatalog.class).settings(CHOICE),null);
            var context=app.getBean(com.linkmind.conversation.context.StepContext.class);
            assertTrue(context.prepare(running,Map.of()).isEmpty());
            assertEquals("WORK_TRIGGER_MISSED",db.queryForObject("SELECT reason FROM conversation_turn WHERE id=?",String.class,turn));
        });
    }

    @Test void withdrawnMemoryHidesAssignmentAndReadReceiptsEvenAfterAFullReminderReplacement() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            var source=sessions.create(OTHER);
            var command=proposal(OTHER,source,true,WorkTools.RECURRING);
            var id=accept(command);
            var item=works.find(id).orElseThrow();
            var data=new HashMap<>(input("查看选中的任务"));
            data.put("workReference",new WorkReferences.Reference(id,item.version()));
            var receipt=sessions.submit(OTHER,source.id(),JSON.convertValue(data,Session.Submission.class));
            var read=propose(OTHER,source,receipt,WorkTools.READ);
            var args=JSON.valueToTree(Map.of("workId",id));
            var result=execute(read,args);
            assertEquals("SUCCEEDED",result.state(),result.reason());
            assertEquals(item.goal(),result.receipt().path("goal").asString());
            var references=app.getBean(WorkReferences.class);
            var scope=read.step().audience().scope();
            assertTrue(references.context(scope).contains(item.title()));
            var history=app.getBean(com.linkmind.conversation.session.ConversationHistory.class);
            var guard=app.getBean(com.linkmind.conversation.context.InputGuard.class);
            assertTrue(guard.currentOperations(read.turn(),List.of(read.operation())));
            assertNotNull(history.checkedTools(List.of(result)).getFirst().receipt());

            var answer=mapper.newReply(read.turn());
            mapper.insertModelCall(new ConversationMapper.ModelCall(read.turn().turnId(),"FOLLOW_UP",answer.sequence()-1,
                    JSON.writeValueAsString(List.of(read.message())),answer.id(),"[]",
                    JSON.writeValueAsString(List.of(read.operation())),"[]",null,100,2,null,null));
            mapper.acceptInput(read.turn().turnId(),2,2);
            db.update("UPDATE conversation_message SET text='来自旧授权的回复' WHERE id=?",answer.id());
            assertTrue(mapper.listModelContext(source.id(),read.turn().turnId(),answer.sequence()).stream()
                    .anyMatch(m -> answer.id().equals(m.id())));

            var previous=UUID.randomUUID();
            assertEquals(1,works.recordRun(previous,id,item.scheduleRevision(),OffsetDateTime.now(),"MANUAL"));
            works.publish(previous,id,item.version(),"RESULT","已交付的旧提醒");
            assertTrue(db.queryForObject("SELECT work_report_current(?,true)",Boolean.class,previous));

            // The instruction's original memory revision disappeared after a successful read.
            db.update("INSERT INTO conversation_background(message_id,item_id,revision) VALUES(?,?,1)",
                    command.step().assistant().id(),UUID.randomUUID());
            assertFalse(references.db().readable(id));
            assertTrue(references.matches(read.turn(),id));
            assertTrue(references.context(scope).contains(id.toString()));
            assertFalse(references.context(scope).contains(item.title()));
            assertFalse(guard.currentOperations(read.turn(),List.of(read.operation())));
            assertNull(history.projectTools(List.of(result),false).getFirst().receipt());
            assertNull(execute(read,args).receipt());
            assertTrue(works.discover(source.id(),item.originGrantVersion(),false,item.goal(),10,0).isEmpty());
            assertTrue(mapper.listModelContext(source.id(),read.turn().turnId(),answer.sequence()).stream()
                    .noneMatch(m -> answer.id().equals(m.id())));
            app.getBean(TurnJournal.class).endTurn(read.turn().turnId(),"COMPLETED","STOP");
            var denied=proposal(OTHER,source,true,WorkTools.READ);
            assertEquals("WORK_NOT_VISIBLE",execute(denied,args).reason());
            app.getBean(TurnJournal.class).endTurn(denied.turn().turnId(),"COMPLETED","STOP");

            var replace=proposal(OTHER,source,true,WorkTools.MANAGE);
            var change=JSON.valueToTree(Map.of("workId",id,"version",item.version(),"action","revise","text","新的独立提醒"));
            assertEquals("SUCCEEDED",execute(replace,change).state());
            app.getBean(TurnJournal.class).endTurn(replace.turn().turnId(),"COMPLETED","STOP");
            assertFalse(references.db().readable(id));
            var edited=service.changeSchedule(OTHER,id,new WorkSchedule.Change(UUID.randomUUID(),
                    works.find(id).orElseThrow().version(),WorkSchedule.Action.EDIT,List.of(3),"09:00","UTC"));
            assertTrue(references.db().readable(id));
            assertNotEquals(item.title(),edited.title());
            assertEquals("新的独立提醒",edited.goal());
            assertTrue(edited.deliveries().isEmpty());
            assertFalse(db.queryForObject("SELECT work_report_current(?,true)",Boolean.class,previous));
            assertEquals(1,db.queryForObject("SELECT count(*) FROM delegated_work_message WHERE id=?",Integer.class,previous));
            assertFalse(guard.currentOperations(read.turn(),List.of(read.operation())));
            assertNull(history.checkedTools(List.of(result)).getFirst().receipt());
            var fresh=execute(proposal(OTHER,source,true,WorkTools.READ),args);
            assertEquals("SUCCEEDED",fresh.state(),fresh.reason());
            assertFalse(fresh.receipt().toString().contains(item.title()));
            assertFalse(fresh.receipt().toString().contains(item.goal()));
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
            var ordinary=UUID.randomUUID();
            var later=OffsetDateTime.now().plusHours(5).withNano(0);
            assertEquals(1,works.schedule(ordinary,id,later,"普通跟进"));
            assertEquals(0,works.schedule(UUID.randomUUID(),id,later.plusHours(1),"重复跟进"));
            UUID op=UUID.randomUUID();
            assertFalse(delivery.publish(item,proposal.turn(),op,"不可补发旧内容"));
            assertFalse(delivery.publish(item,proposal.turn(),UUID.randomUUID(),"不可补发旧内容"));
            assertEquals(2,db.queryForObject("SELECT count(*) FROM work_alarm WHERE work_id=? AND NOT consumed",Integer.class,id));
            assertTrue(works.find(id).orElseThrow().wakeAt().isBefore(later));
            assertEquals(0,db.queryForObject("SELECT count(*) FROM delegated_work_message WHERE work_id=?",Integer.class,id));
            assertTrue(delivery.currentAlarm(op));
            db.update("UPDATE work_schedule SET revision=revision+1 WHERE work_id=?",id);
            assertFalse(delivery.currentAlarm(op));
            assertTrue(delivery.currentAlarm(ordinary));
            works.clearRecheck(id);
            assertTrue(works.find(id).orElseThrow().wakeAt().isEqual(later));
            assertFalse(delivery.repeatedEffect(UUID.randomUUID()));
            assertFalse(app.getBean(WorkDeliveryMapper.class).reported(id,proposal.turn().turnId(),"not delivered"));
        });
    }

    @Test void aSimultaneousFollowUpTakesPriorityOverTheQuietTimeRecheckEvenFromAReversedScan() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            var id=observe(scoped(true));
            db.update("""
                INSERT INTO work_alarm(id,work_id,due_at,reason,recheck_revision)
                SELECT gen_random_uuid(),?,now()-interval '1 second',reason,rev
                FROM (VALUES ('normal',NULL::bigint),('recheck',1)) a(reason,rev)
                """,id);
            var slots=due(OTHER).stream().filter(a->a.workId().equals(id)).toList();
            assertEquals(2,slots.size());
            assertEquals(0,slots.getFirst().kind());
            assertEquals(1,works.due(slots.getFirst()).getFirst().kind());
            var inbox=app.getBean(WorkInbox.class);
            inbox.wake(OTHER,slots.getLast());
            inbox.wake(OTHER,slots.getFirst());
            inbox.wake(OTHER,slots.getLast());
            assertNull(works.find(id).orElseThrow().wakeAt());
            assertEquals("normal",db.queryForObject("""
                SELECT text::jsonb->>'reason' FROM delegated_work_input WHERE work_id=? AND source='alarm'
                """,String.class,id));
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
            assertTrue(due(OTHER).isEmpty());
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
        assertTrue(due(OWNER).isEmpty());
        request(PROFILE+"/resume",Map.of("revision",1),200);
        assertEquals(3,origins.generation(OWNER));
        for (var due:due(OWNER)) app.getBean(WorkInbox.class).wake(OWNER,due);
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
