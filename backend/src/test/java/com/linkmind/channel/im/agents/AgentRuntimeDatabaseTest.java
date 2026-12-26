package com.linkmind.channel.im.agents;

import com.linkmind.LinkMindApplication;
import com.linkmind.agent.ExecutionBudget;
import com.linkmind.agent.tool.AgentTool;
import com.linkmind.agent.tool.ToolRegistry;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.ConversationSchema;
import com.linkmind.conversation.context.ConversationContext;
import com.linkmind.conversation.context.InputGuard;
import com.linkmind.conversation.session.Session;
import com.linkmind.conversation.session.SessionService;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.conversation.turn.TurnJournal;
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
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.*;

import static com.linkmind.channel.im.agents.Delegation.*;
import static org.junit.jupiter.api.Assertions.*;

/** Real Web inputs and provider dispatch. Only the proposal is synthetic. No model transport is needed. */
@EnabledIfEnvironmentVariable(named="LINKMIND_IM_AGENT_TEST",matches="1")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AgentRuntimeDatabaseTest {
    private static final ModelCatalog.Choice CHOICE=new ModelCatalog.Choice("fixture","fixture");
    private final String schema="im_agent_runtime_"+UUID.randomUUID().toString().replace("-","");
    private final UUID a=UUID.randomUUID(),b=UUID.randomUUID(),room=UUID.randomUUID();
    private ConfigurableApplicationContext app;
    private JdbcTemplate bootstrap,db;
    private TransactionTemplate tx;
    private ObjectMapper json;
    private ConversationMapper conversations;
    private AgentRooms agents;

    private PrivateAssistantFixture fixture;

    @BeforeAll void start() throws Exception {
        fixture=new PrivateAssistantFixture();
        var env=System.getenv();
        String url="jdbc:postgresql://127.0.0.1:"+env.getOrDefault("LINKMIND_DB_PORT","15763")+"/linkmind_im_agents?currentSchema="+schema;
        bootstrap=new JdbcTemplate(new DriverManagerDataSource(url,env.getOrDefault("LINKMIND_DB_USER",System.getProperty("user.name")),
                env.getOrDefault("LINKMIND_DB_PASSWORD","")));
        bootstrap.execute("CREATE SCHEMA "+schema);
        app=new SpringApplicationBuilder(LinkMindApplication.class).run(
                "--server.port=0","--server.address=127.0.0.1","--spring.datasource.url="+url,
                "--linkmind.model.primary.provider=fixture","--linkmind.model.primary.id=fixture",
                "--linkmind.model.primary.protocol=deepseek-chat","--linkmind.model.primary.key=fixture",
                "--linkmind.model.primary.url="+fixture.url(),"--linkmind.web.origin=http://127.0.0.1:5173","--linkmind.memory.dreaming-enabled=false",
                "--linkmind.model.secondary.url=","--linkmind.model.openai-key=","--linkmind.model.deepseek-key=",
                "--linkmind.voice.key=","--LINKMIND_INITIAL_ADMIN_PASSWORD=","--linkmind.douyin.owner=",
                "--LINKMIND_CUSTOM_CONTEXT_WINDOW=131072","--LINKMIND_CUSTOM_MAX_OUTPUT=16384");
        app.getBean(ConversationSchema.class).ensureReady();
        db=app.getBean(JdbcTemplate.class);
        tx=app.getBean(TransactionTemplate.class);
        json=app.getBean(ObjectMapper.class);
        agents=app.getBean(AgentRooms.class);
        conversations=app.getBean(ConversationMapper.class);
    }

    @AfterAll void close() {
        if (app!=null) app.close();
        if (fixture!=null) fixture.close();
        if (bootstrap!=null) bootstrap.execute("DROP SCHEMA IF EXISTS "+schema+" CASCADE");
    }

    @Test void realOwnerLoginPrivateAssistantStreamReviewAndAgentSend() throws Exception {
        fixture.exercise(app.getEnvironment().getProperty("local.server.port"));
    }

    private void setup() {
        db.update("INSERT INTO im_room(id,kind,title,latest_seq) VALUES(?,'GROUP','合成项目',2)",room);
        for (UUID owner:List.of(a,b)) {
            db.update("INSERT INTO user_account(id,username,password_hash) VALUES(?,?,?)",owner,"s"+owner.toString().substring(0,8),"synthetic");
            db.update("INSERT INTO im_member(room_id,owner,role,first_seq,read_seq) VALUES(?,?,'MEMBER',1,0)",room,owner);
            agents.authorize(owner,room,new AgentRooms.Access(1,0,AgentMapper.Mode.ACTIVE,true));
        }
    }

    private record Invocation(Turn turn,AgentTool.Scope scope,AgentTool.Call call,AgentTool tool,UUID operation) {}

    private Invocation proposal(String name,Map<String,Object> args) {
        var sessions=app.getBean(SessionService.class);
        var owner=a.toString();
        var source=sessions.main(owner);
        var input=json.convertValue(Map.of("clientMessageId",UUID.randomUUID(),"provider","fixture","model","fixture",
                "text","核对合成项目，给我看方案"),Session.Submission.class);
        var receipt=sessions.submit(owner,source.id(),input);
        var turn=new Turn(receipt.turnId(),source.id(),owner,CHOICE,app.getBean(ModelCatalog.class).settings(CHOICE),null);
        db.update("""
                UPDATE conversation_turn SET state='RUNNING',execution_sequence=first_sequence,
                worker_until=now()+interval '5 minutes' WHERE id=?
                """,turn.turnId());
        var reply=conversations.newReply(turn);
        conversations.insertModelCall(new ConversationMapper.ModelCall(turn.turnId(),"INITIAL",reply.sequence()-1,
                json.writeValueAsString(List.of(receipt.messageId())),reply.id(),"[]","[]","[]",null,100,1,null,null));
        conversations.acceptInput(turn.turnId(),1,1);
        var scope=conversations.turnAccess(turn).scope(turn);
        var tools=app.getBean(ToolRegistry.class).snapshot(scope);
        var tool=Objects.requireNonNull(tools.tools().get(name),name);
        UUID operation=UUID.randomUUID();
        var proposal=new Turn.Proposal("synthetic",name,"fingerprint");
        conversations.insertTools(List.of(new ConversationMapper.ToolRow(source.id(),operation,turn.turnId(),1,0,
                proposal.id(),name,tool.definition().version(),scope.grantVersion(),proposal.fingerprint(),"PROPOSED",null,null)));
        var step=new Turn.Step(1,1,reply.sequence()-1,List.of(),reply,Turn.Inputs.EMPTY,tools.definitions(),
                List.of(),Map.of(),Map.of(),List.of(),new ConversationContext.Snapshot(scope,List.of(),PersonalContext.EMPTY,tools));
        return new Invocation(turn,scope,new AgentTool.Call(turn,step,proposal,json.valueToTree(args),new ExecutionBudget(turn)),tool,operation);
    }

    private Turn.ToolProgress execute(Invocation invocation) {
        var result=invocation.tool().handler().execute(invocation.call());
        assertEquals("SUCCEEDED",result.state(),result.reason());
        app.getBean(TurnJournal.class).endTurn(invocation.turn().turnId(),"COMPLETED","STOP");
        return result;
    }

    @Test void onlyCurrentWebOwnerCanApproveActualAgentDelivery() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            setup();
            var invocation=proposal("linkmind_im_review",Map.of(
                    "action","MESSAGE","room",room,"version",1,"epoch",1,"text","收到"));
            assertTrue(app.getBean(AgentRuntime.class).tools(new AgentTool.Scope(
                    invocation.turn(),"EXTERNAL",1,false,true,false)).isEmpty());
            var receipt=execute(invocation);
            assertEquals("PENDING_OWNER_REVIEW",receipt.receipt().path("status").asString());
            assertEquals(0,db.queryForObject("SELECT count(*) FROM im_message WHERE room_id=?",Integer.class,room));
            assertTrue(agents.snapshot(b,room).pending().isEmpty());
            UUID draft=agents.snapshot(a,room).pending().getFirst().id();
            assertEquals(invocation.operation(),draft);
            agents.review(a,room,draft,true);
            assertEquals("AGENT",db.queryForObject("SELECT sender_kind FROM im_message WHERE room_id=?",String.class,room));
            assertEquals(a,db.queryForObject("SELECT owner FROM im_message WHERE room_id=?",UUID.class,room));
            assertThrows(ResponseStatusException.class,()->agents.review(a,room,draft,true));
        });
    }

    @Test void recallAndRegrantInvalidateTransientReads() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            setup();
            db.update("""
                INSERT INTO im_message(room_id,seq,owner,sender_kind,client_id,request_hash,kind,body,search_text)
                SELECT ?,n,?,'HUMAN',n::text,'x','TEXT',jsonb_build_object('text',n::text),''
                FROM generate_series(1,4) n
                """,room,b);
            db.update("UPDATE im_room SET latest_seq=4 WHERE id=?",room);
            var read=proposal("read_linkmind_im",Map.of("action","MESSAGES","room",room,"offset",0));
            var result=execute(read);
            assertEquals(2,result.receipt().path("items").size());
            assertNull(conversations.findTool(read.turn().turnId(),"synthetic").orElseThrow().receipt());
            var guard=app.getBean(InputGuard.class);
            assertTrue(guard.currentOperations(read.turn(),List.of(read.operation())));
            db.update("UPDATE im_message SET recalled_at=now(),body='{}' WHERE room_id=? AND seq=3",room);
            assertFalse(guard.currentOperations(read.turn(),List.of(read.operation())));
            var later=proposal("read_linkmind_im",Map.of("action","MESSAGES","room",room,"offset",0));
            assertEquals(1,execute(later).receipt().path("items").size());
            execute(proposal("linkmind_im_review",Map.of("action","LEAVE","room",room,"epoch",1,"version",1)));
            assertFalse(guard.currentOperations(later.turn(),List.of(later.operation())));
            execute(proposal("linkmind_im_review",Map.of("action","REQUEST_JOIN","room",room,"epoch",1,"version",2)));
            assertEquals(AgentMapper.Mode.REQUESTED,app.getBean(AgentMapper.class).grant(a,room).mode());
            assertFalse(guard.currentOperations(later.turn(),List.of(later.operation())));
        });
    }

    @Test void withdrawnRoomReadInvalidatesOnlyItsDerivedWorkAndDraft() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            setup();
            db.update("""
                INSERT INTO im_message(room_id,seq,owner,sender_kind,client_id,request_hash,kind,body,search_text)
                VALUES(?,3,?,'HUMAN','evidence','x','TEXT','{"text":"议程"}','')
                """,room,b);
            db.update("UPDATE im_room SET latest_seq=3 WHERE id=?",room);
            var read=proposal("read_linkmind_im",Map.of("action","MESSAGES","room",room,"offset",0));
            assertEquals(1,execute(read).receipt().path("items").size());
            var independent=proposal("accept_recurring_work",Map.of("title","独立事项","goal","不依赖群聊",
                    "days",List.of(2),"time","11:00","zone","UTC"));
            execute(independent);
            var derived=proposal("accept_recurring_work",Map.of("title","原议程","goal","核对议程",
                    "days",List.of(4),"time","11:00","zone","UTC"));
            execute(derived);
            var draft=proposal("linkmind_im_review",Map.of("action","MESSAGE","room",room,
                    "epoch",1,"version",1,"text","拟议内容"));
            execute(draft);
            for (var op:List.of(derived,draft)) assertEquals(1,db.update("""
                UPDATE conversation_model_call SET tool_result_ids=jsonb_build_array(?::uuid) WHERE turn_id=?
                """,read.operation(),op.turn().turnId()));
            var work=app.getBean(AgentWorkMapper.class);
            assertEquals(2,work.choices(a).size());
            assertEquals(1,agents.snapshot(a,room).pending().size());
            String before=conversations.workDisclosure(read.turn().conversationId());
            db.update("UPDATE im_message SET recalled_at=now(),body='{}' WHERE room_id=? AND seq=3",room);
            assertNotEquals(before,conversations.workDisclosure(read.turn().conversationId()));
            assertEquals(List.of("独立事项"),work.choices(a).stream().map(AgentWorkMapper.Choice::title).toList());
            assertTrue(agents.snapshot(a,room).pending().isEmpty());
            assertThrows(ResponseStatusException.class,()->agents.review(a,room,draft.operation(),true));
            assertEquals(0,db.queryForObject("SELECT count(*) FROM im_message WHERE sender_kind='AGENT' AND room_id=?",Integer.class,room));
        });
    }

    @Test void newPrivateClockAndGoalDoNotReopenFixedResultsFromAnOldRoomGrant() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            setup();
            var read=proposal("read_linkmind_im",Map.of("action","AGENTS","room",room,"offset",0));
            execute(read);
            var command=proposal("accept_recurring_work",Map.of("title","旧来源","goal","旧提醒","days",List.of(4),
                    "time","11:00","zone","UTC","fixedText","旧提醒"));
            var id=UUID.fromString(execute(command).receipt().path("workId").asString());
            db.update("UPDATE conversation_model_call SET tool_result_ids=jsonb_build_array(?::uuid) WHERE turn_id=?",
                    read.operation(),command.turn().turnId());
            var service=app.getBean(com.linkmind.conversation.work.WorkService.class);
            java.util.function.Supplier<com.linkmind.conversation.work.WorkView> view=()->service.viewWork(a.toString(),id);
            Runnable run=()->execute(proposal("manage_schedule",Map.of("workId",id,"version",view.get().version(),"action","RUN")));
            run.run();
            var old=view.get().deliveries().getFirst();
            assertEquals("旧提醒",old.text());
            block(true);
            block(false);
            assertFalse(db.queryForObject("SELECT work_sources_current(?)",Boolean.class,id));
            execute(proposal("manage_work",Map.of("workId",id,"version",view.get().version(),"action","revise","text","新提醒")));
            assertFalse(db.queryForObject("SELECT work_sources_current(?)",Boolean.class,id));
            execute(proposal("manage_schedule",Map.of("workId",id,"version",view.get().version(),"action","EDIT",
                    "days",List.of(2),"time","09:00","zone","UTC")));
            assertTrue(db.queryForObject("SELECT work_sources_current(?)",Boolean.class,id));
            assertFalse(db.queryForObject("SELECT work_report_current(?,false)",Boolean.class,old.id()));
            run.run();
            assertEquals(List.of("新提醒"),view.get().deliveries().stream().map(x->x.text()).toList());
            assertEquals(2,db.queryForObject("SELECT count(*) FROM delegated_work_message WHERE work_id=? AND kind='RESULT'",Integer.class,id));
        });
    }

    @Test void generatedAttachmentRequiresRealOutputAndOwnerApproval() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            setup();
            var id=UUID.randomUUID();
            var invocation=proposal("linkmind_im_review",Map.of("action","MESSAGE","room",room,"epoch",1,"version",1,
                    "text","请核对图片","attachment",id));
            var media=app.getBean(com.linkmind.media.MediaMapper.class);
            byte[] png=Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=");
            var turn=invocation.turn();
            media.save(id,turn.conversationId(),"result.png","png",png,null);
            assertEquals(1,media.bind(id,turn.conversationId(),invocation.call().step().assistant().id(),0));
            var ledger=app.getBean(AgentMapper.class);
            assertFalse(ledger.generated(turn.conversationId(),turn.turnId(),id));
            db.update("""
                INSERT INTO conversation_tool_call(turn_id,step,batch_index,call_id,tool,definition_version,
                    access_version,argument_hash,operation_id,state,receipt)
                VALUES(?,1,1,'result','create_image',1,1,'synthetic',gen_random_uuid(),'SUCCEEDED',
                    jsonb_build_object('id',?::text,'delivery','WEB_ONLY'))
                """,turn.turnId(),id);
            assertTrue(ledger.generated(turn.conversationId(),turn.turnId(),id));
            execute(invocation);
            var draft=agents.snapshot(a,room).pending().getFirst();
            assertNotNull(draft.attachmentId());
            assertNotEquals(id,draft.attachmentId());
            assertTrue(agents.snapshot(b,room).pending().isEmpty());
            agents.review(a,room,draft.id(),true);
            var sent=app.getBean(com.linkmind.channel.im.ImService.class).history(b.toString(),room.toString(),null,null,null,10).getFirst();
            assertEquals("AGENT",sent.senderKind());
            assertEquals("IMAGE",sent.kind());
            assertArrayEquals(png,app.getBean(com.linkmind.channel.im.media.ImMedia.class)
                    .read(b.toString(),UUID.fromString(sent.id()),sent.attachment().id()));
        });
    }

    @Test void delegationAndPrivateMatchingAreReviewedSeparatelyAndCannotConfirmForEitherParty() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            setup();
            var start=Instant.now().plusSeconds(7200).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
            var command=proposal("linkmind_im_review",Map.of("action","DELEGATE","peerGrantVersion",1,"room",room,"epoch",1,"version",1,
                    "peer",b,"text","协商会面","scope","只分享重叠时间","expiresAt",start.minusSeconds(3600).toString()));
            execute(command);
            assertTrue(agents.snapshot(b,room).tasks().isEmpty());
            agents.review(a,room,command.operation(),true);
            var task=agents.snapshot(b,room).tasks().getFirst();
            var accepted=agents.update(b,room,task.id(),new Change(task.version(),Action.ACCEPT,null,null,null,null,null,1,1,1));
            var window=proposal("linkmind_im_review",Map.of("action","AVAILABILITY","peerGrantVersion",1,"room",room,"epoch",1,"version",1,
                    "task",task.id(),"taskVersion",accepted.version(),"startAt",start.toString(),
                    "endAt",start.plusSeconds(3600).toString(),"minutes",20));
            execute(window);
            assertEquals(accepted,agents.snapshot(b,room).tasks().getFirst());
            agents.review(a,room,window.operation(),true);
            var available=agents.snapshot(b,room).tasks().getFirst();
            assertNull(available.startAt());
            var result=agents.update(b,room,task.id(),new Change(available.version(),Action.AVAILABILITY,null,null,null,
                    List.of(new Window(start.plusSeconds(900),start.plusSeconds(3000))),20,1,1,1));
            assertEquals(State.INPUT_REQUIRED,result.state());
            assertTrue(result.confirmedBy().isEmpty());
            assertEquals(start.plusSeconds(900),result.startAt());
            var statusRead=execute(proposal("read_linkmind_im",Map.of("action","AGENTS","room",room,"offset",0)));
            assertEquals("INPUT_REQUIRED",statusRead.receipt().at("/tasks/0/state").asString());
            assertFalse(statusRead.receipt().toString().contains(start.toString()));
        });
    }

    @Test void reissuedPeerGrantInvalidatesPrivateReadAndPendingReview() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            setup();
            var read=proposal("read_linkmind_im",Map.of("action","AGENTS","room",room,"offset",0));
            execute(read);
            var command=proposal("linkmind_im_review",Map.of("action","DELEGATE","peerGrantVersion",1,
                    "room",room,"epoch",1,"version",1,"peer",b,"text","约时间","scope","只分享交集",
                    "expiresAt",Instant.now().plusSeconds(3600).toString()));
            execute(command);
            var mapper=app.getBean(AgentMapper.class);
            assertTrue(mapper.stale(read.operation().toString()).isEmpty());
            assertEquals(1,agents.snapshot(a,room).pending().size());
            assertTrue(mapper.attention(a).contains(room));
            agents.authorize(b,room,new AgentRooms.Access(1,1,AgentMapper.Mode.OFF,false));
            agents.authorize(b,room,new AgentRooms.Access(1,2,AgentMapper.Mode.ACTIVE,true));
            assertEquals(Set.of(read.operation()),mapper.stale(read.operation().toString()));
            assertTrue(agents.snapshot(a,room).pending().isEmpty());
            assertFalse(mapper.attention(a).contains(room));
            assertThrows(ResponseStatusException.class,()->agents.review(a,room,command.operation(),true));
            assertTrue(agents.snapshot(b,room).tasks().isEmpty());
        });
    }

    private void block(boolean value) {
        db.update("""
                INSERT INTO im_contact(owner,peer,status,blocked) VALUES(?,?,'NONE',?)
                ON CONFLICT(owner,peer) DO UPDATE SET blocked=excluded.blocked
                """,b,a,value);
    }

    @Test void pairChangeInvalidatesRoomReviewAndEachReadWithoutGrantOrMembershipChange() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            setup();
            db.update("""
                INSERT INTO im_message(room_id,seq,owner,sender_kind,client_id,request_hash,kind,body,search_text)
                VALUES(?,3,?,'HUMAN','test','x','TEXT',jsonb_build_object('text','test'),'')
                """,room,b);
            db.update("UPDATE im_room SET latest_seq=3 WHERE id=?",room);
            var cards=proposal("read_linkmind_im",Map.of("action","AGENTS","room",room,"offset",0));
            assertEquals(2,execute(cards).receipt().path("agents").size());
            var source=proposal("read_linkmind_im",Map.of("action","MESSAGES","room",room,"offset",0));
            assertEquals(1,execute(source).receipt().path("items").size());
            var draft=proposal("linkmind_im_review",Map.of("action","MESSAGE","room",room,
                    "version",1,"epoch",1,"audienceRevision",0,"text","旧稿"));
            execute(draft);
            var guard=app.getBean(InputGuard.class);
            assertEquals(1,agents.snapshot(a,room).pending().size());
            assertTrue(guard.currentOperations(source.turn(),List.of(source.operation())));
            block(true);
            assertTrue(agents.snapshot(a,room).pending().isEmpty());
            assertEquals(0,execute(proposal("read_linkmind_im",Map.of("action","MESSAGES","room",room,
                    "offset",0))).receipt().path("items").size());
            block(false);
            assertFalse(guard.currentOperations(source.turn(),List.of(source.operation())));
            assertFalse(guard.currentOperations(cards.turn(),List.of(cards.operation())));
            assertFalse(guard.currentOperations(draft.turn(),List.of(draft.operation())));
            assertTrue(agents.snapshot(a,room).pending().isEmpty());
            assertThrows(ResponseStatusException.class,()->agents.review(a,room,draft.operation(),true));
            assertEquals(0,db.queryForObject("SELECT count(*) FROM im_message WHERE room_id=? AND sender_kind='AGENT'",Integer.class,room));
            var fresh=execute(proposal("read_linkmind_im",Map.of("action","AGENTS","room",room,"offset",0)));
            assertEquals(2,fresh.receipt().path("audienceRevision").asLong());
            var current=proposal("linkmind_im_review",Map.of("action","MESSAGE","room",room,
                    "version",1,"epoch",1,"audienceRevision",2,"text","新稿"));
            execute(current);
            agents.review(a,room,current.operation(),true);
            assertEquals(1,db.queryForObject("SELECT count(*) FROM im_message WHERE room_id=? AND sender_kind='AGENT'",Integer.class,room));
        });
    }

    @Test void lateRoomDraftCannotAcquireTheAudienceAfterAnUnblock() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            setup();
            var stale=proposal("linkmind_im_review",Map.of("action","MESSAGE","room",room,
                    "version",1,"epoch",1,"audienceRevision",0,"text","模型迟到的消息"));
            block(true);
            block(false);
            assertEquals("SKIPPED",stale.tool().handler().execute(stale.call()).state());
            assertTrue(agents.snapshot(a,room).pending().isEmpty());
            assertEquals(0,db.queryForObject("SELECT count(*) FROM im_message WHERE room_id=?",Integer.class,room));
        });
    }

    @Test void approvedTaskAmendmentCannotCrossABlockEvenWithUnchangedVersion() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            setup();
            var task=agents.submit(a,room,new Create(UUID.randomUUID(),1,b,"原目标","原范围",
                    Instant.now().plusSeconds(3600),null,null,1,1));
            agents.update(b,room,task.id(),new Change(1,Action.ACCEPT,null,null,null,null,null,1,1,1));
            agents.update(a,room,task.id(),new Change(2,Action.PROPOSE,"原方案",null,null,null,null,1,1,1));
            agents.update(a,room,task.id(),new Change(3,Action.CONFIRM,null,null,null,null,null,1,1,1));
            agents.update(b,room,task.id(),new Change(4,Action.CONFIRM,null,null,null,null,null,1,1,1));
            var stale=proposal("linkmind_im_review",Map.of("action","PROPOSE","room",room,
                    "version",1,"epoch",1,"peerGrantVersion",1,"task",task.id(),"taskVersion",5,"text","改期"));
            execute(stale);
            assertEquals(1,agents.snapshot(a,room).pending().size());
            block(true);
            block(false);
            assertTrue(agents.snapshot(a,room).pending().isEmpty());
            assertThrows(ResponseStatusException.class,()->agents.review(a,room,stale.operation(),true));
            assertEquals(State.COMPLETED,agents.snapshot(b,room).tasks().getFirst().state());
            assertEquals(5,agents.events(b,room,task.id(),0).size());
            var fresh=proposal("linkmind_im_review",Map.of("action","PROPOSE","room",room,
                    "version",1,"epoch",1,"peerGrantVersion",3,"task",task.id(),"taskVersion",5,"text","新改期"));
            execute(fresh);
            agents.review(a,room,fresh.operation(),true);
            assertEquals(6,agents.snapshot(b,room).tasks().getFirst().version());
        });
    }

    @Test void fixedReminderAndWithdrawnInstructionCannotReceiveCollaborationEvents() {
        for (boolean fixed:List.of(false,true)) tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            setup();
            var args=new java.util.HashMap<String,Object>(Map.of("title","原始标题","goal","核对变化",
                    "days",List.of(1),"time","11:00","zone","UTC"));
            if (fixed) args.put("fixedText","复核到期");
            var command=proposal("accept_recurring_work",args);
            var id=UUID.fromString(execute(command).receipt().path("workId").asString());
            var mapper=app.getBean(AgentWorkMapper.class);
            if (!fixed) {
                assertEquals(id,mapper.choices(a).getFirst().id());
                assertEquals(1,db.update("""
                    INSERT INTO conversation_memory_material(message_id,operation_id)
                    SELECT id,gen_random_uuid() FROM conversation_message WHERE turn_id=? AND role='assistant'
                    """,command.turn().turnId()));
            }
            long version=db.queryForObject("SELECT version FROM delegated_work WHERE id=?",Long.class,id);
            assertTrue(mapper.choices(a).isEmpty());
            assertFalse(mapper.eligible(a,id,version));
            var task=agents.submit(a,room,new Create(UUID.randomUUID(),1,b,"合成会面","范围",
                    Instant.now().plusSeconds(3600),null,null,1,1));
            // A request may already be in the queue when authority changes.
            mapper.subscribe(a,task.id(),task.version(),1,1,id,version);
            assertNull(mapper.selected(a,task.id()));
            agents.update(b,room,task.id(),new Change(1,Action.ACCEPT,null,null,null,null,null,1,1,1));
            agents.update(b,room,task.id(),new Change(2,Action.PROPOSE,"方案",null,null,null,null,1,1,1));
            assertTrue(app.getBean(AgentWork.class).next());
            assertEquals(0,db.queryForObject("SELECT count(*) FROM delegated_work_input WHERE work_id=?",Integer.class,id));
            assertEquals(0,db.queryForObject("""
                SELECT count(*) FROM delegated_work w JOIN conversation_turn t ON w.worker_id=t.conversation_id WHERE w.id=?
                """,Integer.class,id));
        });
    }

    @Test void completedSubscriptionCannotBeRevivedByUnblockingEvenWithoutTaskChanges() {
        for (boolean received:List.of(false,true)) tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            setup();
            var command=proposal("accept_recurring_work", Map.of("title","核对","goal","核对变化","days",List.of(1),
                    "time","11:00","zone","UTC"));
            execute(command);
            var mapper=app.getBean(AgentWorkMapper.class);
            var choice=mapper.choices(a).getFirst();
            block(true);
            block(false);
            var task=agents.submit(a,room,new Create(UUID.randomUUID(),1,b,"合成会面","范围",
                    Instant.now().plusSeconds(3600),null,null,1,3));
            mapper.subscribe(a,task.id(),1,1,3,choice.id(),choice.version());
            assertEquals(choice.id(),mapper.selected(a,task.id()));
            agents.update(b,room,task.id(),new Change(1,Action.ACCEPT,null,null,null,null,null,1,1,3));
            agents.update(a,room,task.id(),new Change(2,Action.PROPOSE,"方案",null,null,null,null,1,1,3));
            agents.update(a,room,task.id(),new Change(3,Action.CONFIRM,null,null,null,null,null,1,1,3));
            agents.update(b,room,task.id(),new Change(4,Action.CONFIRM,null,null,null,null,null,1,1,3));
            var bridge=app.getBean(AgentWork.class);
            UUID turn=null;
            if (received) {
                assertTrue(bridge.next());
                turn=db.queryForObject("SELECT turn_id FROM delegated_work_input WHERE source='a2a'",UUID.class);
                assertTrue(db.queryForObject("SELECT work_inputs_current(?)",Boolean.class,turn));
                assertFalse(db.queryForObject("SELECT work_turn_restricted(?)",Boolean.class,turn));
                assertTrue(mapper.reserveInput(turn,a.toString()));
                assertTrue(mapper.current(turn,a.toString()));
            }
            block(true);
            block(false);
            assertEquals(5,agents.snapshot(a,room).tasks().getFirst().version());
            if (received) {
                assertFalse(mapper.current(turn,a.toString()));
                assertFalse(db.queryForObject("SELECT work_inputs_current(?)",Boolean.class,turn));
                assertTrue(db.queryForObject("SELECT work_turn_restricted(?)",Boolean.class,turn));
                assertTrue(db.queryForObject("""
                    SELECT work_stale_input(message_id) FROM delegated_work_input WHERE turn_id=? AND source='a2a'
                    """,Boolean.class,turn));
            }
            assertFalse(bridge.next());
            assertEquals(received ? 1 : 0,db.queryForObject("SELECT count(*) FROM delegated_work_input WHERE source='a2a'",Integer.class));
            assertEquals(1,db.queryForObject("SELECT count(*) FROM im_work_subscription WHERE stopped_at IS NOT NULL",Integer.class));
        });
    }

    @Test void missingMemoryEvidenceVoidsPendingOwnerApproval() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            setup();
            var draft=proposal("linkmind_im_review",Map.of(
                    "action","MESSAGE","room",room,"epoch",1,"version",1,"text","已失效的材料"));
            execute(draft);
            // Simulate a source operation removed since generation, preserving its provenance link.
            assertEquals(1,db.update("""
                    INSERT INTO conversation_memory_material(message_id,operation_id)
                    SELECT id,? FROM conversation_message WHERE turn_id=? AND role='assistant'
                    """, UUID.randomUUID(),draft.turn().turnId()));
            assertFalse(db.queryForObject("SELECT channel_reply_memory_current(?)",Boolean.class,draft.turn().turnId()));
            assertTrue(agents.snapshot(a,room).pending().isEmpty());
            assertThrows(ResponseStatusException.class,()->agents.review(a,room,draft.operation(),true));
            assertEquals(0,db.queryForObject("SELECT count(*) FROM im_message WHERE room_id=?",Integer.class,room));
        });
    }

    @Test void correctionBeforeReviewCannotDispatchOldDraft() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            setup();
            var draft=proposal("linkmind_im_review",Map.of(
                    "action","MESSAGE","room",room,"epoch",1,"version",1,"text","旧内容"));
            execute(draft);
            execute(proposal("read_linkmind_im",Map.of("action","ROOMS","offset",0)));
            assertThrows(ResponseStatusException.class,()->agents.review(a,room,draft.operation(),true));
            assertEquals(0,db.queryForObject("SELECT count(*) FROM im_message WHERE room_id=?",Integer.class,room));
        });
    }

    @Test void oneAuthorizedEventWakesOnlyOwnWorkAndLosesAuthorityOnAmendment() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            setup();
            var command=proposal("accept_recurring_work", Map.of("title","复核资料","goal","核对变化","days",List.of(1),
                    "time","11:00","zone","UTC"));
            var workId=UUID.fromString(execute(command).receipt().path("workId").asString());
            var task=agents.submit(a,room,new Create(UUID.randomUUID(),1,b,"含有私密文本","只发送状态",
                    Instant.now().plusSeconds(3600),null,null,1,1));
            var mapper=app.getBean(AgentWorkMapper.class);
            assertTrue(mapper.choices(b).isEmpty());
            var choice=mapper.choices(a).getFirst();
            assertEquals(workId,choice.id());
            assertEquals(0,mapper.selectionVersion(a,task.id()));
            assertEquals(1,mapper.advance(a,task.id(),0));
            assertEquals(0,mapper.advance(a,task.id(),0));
            assertEquals(0,mapper.selectionVersion(b,task.id()));
            mapper.subscribe(a,task.id(),task.version(),1,1,workId,choice.version());
            assertEquals(workId,mapper.selected(a,task.id()));
            var bridge=app.getBean(AgentWork.class);
            var accepted=agents.update(b,room,task.id(),new Change(task.version(),Action.ACCEPT,null,null,null,null,null,1,1,1));
            assertFalse(bridge.next());
            var offer=agents.update(b,room,task.id(),new Change(accepted.version(),Action.PROPOSE,"外部要求",null,null,null,null,1,1,1));
            assertTrue(bridge.next());
            assertFalse(bridge.next());
            String delivered=db.queryForObject("SELECT text FROM delegated_work_input WHERE source='a2a'",String.class);
            assertFalse(delivered.contains("外部要求") || delivered.contains("私密文本"));
            UUID turn=db.queryForObject("SELECT turn_id FROM delegated_work_input WHERE source='a2a'",UUID.class);
            assertTrue(mapper.current(turn,a.toString()));
            assertFalse(mapper.current(turn,b.toString()));
            assertTrue(db.queryForObject("SELECT work_inputs_current(?)",Boolean.class,turn));
            agents.update(a,room,task.id(),new Change(offer.version(),Action.CANCEL,null,null,null,null,null,1,1,1));
            assertFalse(mapper.current(turn,a.toString()));
            assertFalse(db.queryForObject("SELECT work_inputs_current(?)",Boolean.class,turn));
        });
    }
}
