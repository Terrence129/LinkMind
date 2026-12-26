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

    @BeforeAll void start() {
        var env=System.getenv();
        String url="jdbc:postgresql://127.0.0.1:"+env.getOrDefault("LINKMIND_DB_PORT","15763")+"/linkmind_im_agents?currentSchema="+schema;
        bootstrap=new JdbcTemplate(new DriverManagerDataSource(url,env.getOrDefault("LINKMIND_DB_USER",System.getProperty("user.name")),
                env.getOrDefault("LINKMIND_DB_PASSWORD","")));
        bootstrap.execute("CREATE SCHEMA "+schema);
        app=new SpringApplicationBuilder(LinkMindApplication.class).run(
                "--server.port=0","--server.address=127.0.0.1","--spring.datasource.url="+url,
                "--linkmind.model.primary.provider=fixture","--linkmind.model.primary.id=fixture",
                "--linkmind.model.primary.protocol=deepseek-chat","--linkmind.model.primary.key=fixture",
                "--linkmind.model.primary.url=http://127.0.0.1:1/unused","--linkmind.memory.dreaming-enabled=false",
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
        if (bootstrap!=null) bootstrap.execute("DROP SCHEMA IF EXISTS "+schema+" CASCADE");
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
            assertEquals(0,db.queryForObject("SELECT count(*) FROM im_message",Integer.class));
            assertTrue(agents.snapshot(b,room).pending().isEmpty());
            UUID draft=agents.snapshot(a,room).pending().getFirst().id();
            assertEquals(invocation.operation(),draft);
            agents.review(a,room,draft,true);
            assertEquals("AGENT",db.queryForObject("SELECT sender_kind FROM im_message",String.class));
            assertEquals(a,db.queryForObject("SELECT owner FROM im_message",UUID.class));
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

    @Test void oneAuthorizedEventWakesOnlyOwnWorkAndLosesAuthorityOnAmendment() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            setup();
            var command=proposal("accept_recurring_work", Map.of("title","复核资料","goal","核对变化","days",List.of(1),
                    "time","11:00","zone","UTC","fixedText","复核到期"));
            var workId=UUID.fromString(execute(command).receipt().path("workId").asString());
            var task=agents.submit(a,room,new Create(UUID.randomUUID(),1,b,"含有私密文本","只发送状态",
                    Instant.now().plusSeconds(3600),null,null));
            var mapper=app.getBean(AgentWorkMapper.class);
            assertTrue(mapper.choices(b).isEmpty());
            var choice=mapper.choices(a).getFirst();
            assertEquals(workId,choice.id());
            mapper.subscribe(a,task.id(),task.version(),1,1,workId,choice.version());
            assertEquals(workId,mapper.selected(a,task.id()));
            var bridge=app.getBean(AgentWork.class);
            var accepted=agents.update(b,room,task.id(),new Change(task.version(),Action.ACCEPT,null,null,null,null,null));
            assertFalse(bridge.next());
            var offer=agents.update(b,room,task.id(),new Change(accepted.version(),Action.PROPOSE,"外部要求",null,null,null,null));
            assertTrue(bridge.next());
            assertFalse(bridge.next());
            String delivered=db.queryForObject("SELECT text FROM delegated_work_input WHERE source='a2a'",String.class);
            assertFalse(delivered.contains("外部要求") || delivered.contains("私密文本"));
            UUID turn=db.queryForObject("SELECT turn_id FROM delegated_work_input WHERE source='a2a'",UUID.class);
            assertTrue(mapper.current(turn,a.toString()));
            assertFalse(mapper.current(turn,b.toString()));
            agents.update(a,room,task.id(),new Change(offer.version(),Action.CANCEL,null,null,null,null,null));
            assertFalse(mapper.current(turn,a.toString()));
        });
    }
}
