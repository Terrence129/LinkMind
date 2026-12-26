package com.linkmind.conversation.notice;

import com.linkmind.LinkMindApplication;
import com.linkmind.agent.tool.AgentTool;
import com.linkmind.channel.activity.ActivityMapper;
import com.linkmind.channel.ChannelInbox;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.channel.ChannelText;
import com.linkmind.channel.ChannelTools;
import com.linkmind.channel.DeliveryReceipt;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.ConversationSchema;
import com.linkmind.conversation.channel.ChannelTurns;
import com.linkmind.conversation.context.ConversationContext;
import com.linkmind.conversation.result.Projection;
import com.linkmind.conversation.result.ResultBindings;
import com.linkmind.conversation.result.ResultLink;
import com.linkmind.conversation.result.ResultProvider;
import com.linkmind.conversation.session.Session;
import com.linkmind.conversation.session.SessionService;
import com.linkmind.conversation.tool.LocalTool;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.conversation.turn.TurnCompletion;
import com.linkmind.conversation.turn.TurnJournal;
import com.linkmind.conversation.work.WorkAccess;
import com.linkmind.conversation.work.WorkService;
import com.linkmind.conversation.work.WorkSearch;
import com.linkmind.memory.PersonalContext;
import com.linkmind.model.ModelCatalog;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/** Real Web admission, local tools, database grants, approval and receipt processing.
 * The synthetic transport has no endpoint. No adapter, credential or real recipient is used. */
@EnabledIfEnvironmentVariable(named="LINKMIND_CONCURRENCY_TESTS",matches="1")
@EnabledIfEnvironmentVariable(named="LINKMIND_DB_PORT",matches="(?!5432$)[1-9][0-9]{3,4}")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class NoticeAuthorizationDatabaseTest {
    static class Transport {
        @Bean ChannelTools.Features noticeFixture() {
            return new ChannelTools.Features("notice-fixture",Set.of("TEXT","FAVORITE"),Set.of(),ChannelText.PLAIN_TEXT);
        }

        @Bean ResultProvider noticeFixtureResults(JdbcTemplate db) {
            return new ResultProvider() {
                public String name() { return "noticeFixture"; }
                public Optional<Access> access(ResultRef ref, ReaderContext reader) {
                    if (ref.rev()!=1 || !Set.of("display","sharePreview").contains(reader.purpose())) return Optional.empty();
                    return grant(ref,reader);
                }
                public Optional<Access> deliveryAccess(ResultRef ref, ReaderContext reader) {
                    if (!"share".equals(reader.purpose()) || reader.destinationRef()==null || reader.device()!=null)
                        return Optional.empty();
                    return grant(ref,reader);
                }
                private Optional<Access> grant(ResultRef ref, ReaderContext reader) {
                    return db.query("""
                            SELECT expires FROM notice_fixture_grant WHERE owner_id=? AND result_id=?
                              AND (?='display' OR (target=? AND (?='sharePreview' OR can_deliver)))
                            """ + (reader.write() ? " FOR UPDATE" : ""),
                            (rs,i) -> new Access(ref.resultId(),"base",1,"v1",rs.getObject(1,OffsetDateTime.class),false),
                            ref.owner(),ref.resultId(),reader.purpose(),reader.destinationRef(),reader.purpose())
                            .stream().findFirst();
                }
                public Projection project(ResultRef ref, ReaderContext reader, ResultLink link) {
                    access(ref,reader).orElseThrow();
                    return new Projection(1,link,ref.resultId(),OffsetDateTime.parse("2026-06-10T00:00Z"),"合成资料",
                            false,List.of(),reader.destinationRef()==null ? "仅本人可见" : "指定受众摘要",
                            null,Map.of(),List.of(),List.of(),null);
                }
            };
        }
    }

    private static final String OWNER="replay-a";
    private static final ModelCatalog.Choice MODEL=new ModelCatalog.Choice("fixture","fixture");
    private static final ObjectMapper JSON=new ObjectMapper();
    private final String schema="notice_test_"+UUID.randomUUID().toString().replace("-","");
    private ConfigurableApplicationContext context;
    private JdbcTemplate bootstrap, db;
    private ConversationMapper conversations;
    private SessionService sessions;
    private ChannelMapper channels;
    private NoticeMapper notices;
    private NoticeService service;
    private LocalTool proposal;
    private ChannelMapper.Connection connection;
    private UUID target;

    @BeforeAll void start() {
        var env=System.getenv();
        var url="jdbc:postgresql://127.0.0.1:"+env.get("LINKMIND_DB_PORT")+"/linkmind_demo?currentSchema="+schema;
        var jdbc=new JdbcTemplate(new DriverManagerDataSource(url,env.getOrDefault("LINKMIND_DB_USER",System.getProperty("user.name")),
                env.getOrDefault("LINKMIND_DB_PASSWORD","")));
        jdbc.execute("CREATE SCHEMA "+schema);
        bootstrap=jdbc;
        context=new SpringApplicationBuilder(LinkMindApplication.class,Transport.class).profiles("replay").run(
                "--server.port=0","--spring.datasource.url="+url,
                "--linkmind.replay.password-a=first","--linkmind.replay.password-b=second",
                "--linkmind.model.primary.provider=fixture","--linkmind.model.primary.id=fixture",
                "--linkmind.model.primary.protocol=deepseek-chat","--linkmind.model.primary.key=fixture",
                "--linkmind.model.primary.url=http://127.0.0.1:1/unused",
                "--LINKMIND_CUSTOM_CONTEXT_WINDOW=131072","--LINKMIND_CUSTOM_MAX_OUTPUT=16384");
        context.getBean(ConversationSchema.class).ensureReady();
        db=context.getBean(JdbcTemplate.class);
        conversations=context.getBean(ConversationMapper.class);
        sessions=context.getBean(SessionService.class);
        channels=context.getBean(ChannelMapper.class);
        notices=context.getBean(NoticeMapper.class);
        service=context.getBean(NoticeService.class);
        proposal=context.getBean("noticeProposal",LocalTool.class);
    }

    @AfterAll void close() {
        if (context!=null) context.close();
        if (bootstrap!=null) bootstrap.execute("DROP SCHEMA "+schema+" CASCADE");
    }

    private void within(Consumer<ChannelInbox> check) {
        context.getBean(TransactionTemplate.class).executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            connection=new ChannelMapper.Connection(OWNER,"synthetic","local",true,1,0,"fixture","fixture",
                    "notice-fixture","测试",UUID.randomUUID());
            assertEquals(1,channels.enable(connection));
            db.update("UPDATE channel_connection SET direct_send=true WHERE id=?",connection.id());
            target=peer("recipient");
            check.accept(context.getBean(ChannelInbox.class));
        });
    }

    private UUID peer(String id) {
        var peer=new ChannelMapper.Thread(OWNER,id,UUID.randomUUID(),id,"direct","",null,true,null,0,connection.id());
        channels.createConversation(peer);
        channels.createThread(peer);
        return peer.conversationId();
    }

    private record Request(AgentTool.Scope scope, UUID message, UUID operation, UUID source) {}

    private Request request(Session source,boolean submitted) {
        var key=UUID.randomUUID();
        var receipt=submitted ? sessions.submit(OWNER,source.id(),JSON.convertValue(Map.of(
                "clientMessageId",key,"text","请把确定的正文发给指定联系人","provider","fixture","model","fixture"),
                Session.Submission.class))
                : sessions.deliver(new Session.Input(source.id(),source.entry(),OWNER,MODEL,"后台回执",key),
                        null,Turn.WebSearch.OFF);
        return stage(source.id(),receipt,source.id(),receipt.messageId());
    }

    private Session.Message begin(Turn turn,UUID message) {
        db.update("""
                UPDATE conversation_turn SET state='RUNNING',execution_sequence=first_sequence,
                    worker_until=now()+interval '5 minutes' WHERE id=?
                """,turn.turnId());
        var assistant=conversations.newReply(turn);
        var ids=JSON.writeValueAsString(List.of(message));
        conversations.insertModelCall(new ConversationMapper.ModelCall(turn.turnId(),"INITIAL",assistant.sequence()-1,ids,
                assistant.id(),"[]","[]","[]",null,100,1,null,null));
        conversations.acceptInput(turn.turnId(),1,1);
        return assistant;
    }

    private Request stage(UUID conversation,Session.Receipt receipt,UUID source,UUID message) {
        var turn=new Turn(receipt.turnId(),conversation,OWNER,MODEL,null,null);
        begin(turn,receipt.messageId());
        var scope=conversations.turnAccess(turn).scope(turn);
        var operation=UUID.randomUUID();
        conversations.insertTools(List.of(new ConversationMapper.ToolRow(conversation,operation,turn.turnId(),1,0,
                "proposal",NoticeTools.PROPOSE,proposal.definition(scope).version(),scope.grantVersion(),"fingerprint","PROPOSED",null,null)));
        return new Request(scope,message,operation,source);
    }

    private NoticeMapper.Notice propose(Request request,boolean review) {
        return propose(request,review,"EXACT");
    }

    private NoticeMapper.Notice propose(Request request,boolean review,String mode) {
        return propose(request,review,mode,"限定正文");
    }

    private NoticeMapper.Notice propose(Request request,boolean review,String mode,String text) {
        var scope=request.scope();
        assertTrue(proposal.available(scope));
        assertFalse(NoticeTools.reviewOnly(proposal.definition(scope)));
        var args=JSON.createObjectNode().put("target",target.toString()).put("mode",mode).put("material",text)
                .putNull("replyTo").put("review",review);
        args.putArray("mentions");
        proposal.lockResource(OWNER);
        var result=proposal.execute(scope,scope.turn(),1,request.operation(),args);
        assertEquals("SUCCEEDED",result.state(),result.reason());
        assertEquals(review,result.receipt().path("requiresApproval").asBoolean());
        conversations.settleTool(request.operation(),result.state(),null,result.receipt().toString()).orElseThrow();
        assertFalse(notices.automatic(request.operation(),1));
        db.update("UPDATE conversation_turn SET state='COMPLETED' WHERE id=?",scope.turn().turnId());
        var notice=notices.find(OWNER,request.operation()).orElseThrow();
        assertEquals(request.source(),notice.mainId());
        assertEquals(request.message(),notice.sourceMessage());
        return notice;
    }

    @Test void chatUsesItsOwnGrantAndHasOneReceiptEvenAcrossPause() {
        within(inbox -> {
            var main=sessions.main(OWNER);
            var chat=sessions.create(OWNER);
            db.update("UPDATE conversation SET fixture_tools_version=9 WHERE id=?",chat.id());
            var request=request(chat,true);
            var notice=propose(request,false);
            assertTrue(notices.automatic(notice.id(),1));
            assertEquals(9,db.queryForObject("SELECT main_version FROM conversation_notice WHERE id=?",Integer.class,notice.id()));
            assertTrue(notices.find("replay-b",notice.id()).isEmpty());
            assertTrue(notices.list(OWNER,main.id()).isEmpty());
            assertEquals(1,notices.webDeliveries(chat.id(),notice.sourceTurn()).size());
            service.activate(OWNER,notice);
            var ready=notices.find(OWNER,notice.id()).orElseThrow();
            assertEquals("READY",ready.state());
            String body="{\"text\":\"限定正文\"}";
            assertTrue(service.claim(connection,ready,body));
            assertFalse(service.claim(connection,ready,body));
            pause();
            var accepted=new DeliveryReceipt("ACCEPTED","synthetic-send","synthetic-server",null);
            service.receipt(ready.id(),accepted);
            service.receipt(ready.id(),accepted);
            assertEquals("ACCEPTED",notices.find(OWNER,ready.id()).orElseThrow().state());
            assertEquals(1,db.queryForObject("SELECT count(*) FROM conversation_message WHERE conversation_id=? AND role='assistant'",
                    Integer.class,target));
            assertTrue(notices.pending(OWNER).isEmpty());
        });
    }

    private Turn.ToolProgress workTool(Session source,Session.Receipt submission,String tool,tools.jackson.databind.JsonNode args) {
        var turn=new Turn(submission.turnId(),source.id(),OWNER,MODEL,context.getBean(ModelCatalog.class).settings(MODEL),null);
        var reply=begin(turn,submission.messageId());
        var scope=conversations.turnAccess(turn).scope(turn);
        var definitions=context.getBean("workCapabilities",AgentTool.Provider.class).tools(scope)
                .stream().map(AgentTool::definition).toList();
        var version=definitions.stream().filter(d -> tool.equals(d.name())).findFirst().orElseThrow().version();
        conversations.insertTools(List.of(new ConversationMapper.ToolRow(source.id(),UUID.randomUUID(),turn.turnId(),
                1,0,"work",tool,version,scope.grantVersion(),"fixture","PROPOSED",null,null)));
        var step=new Turn.Step(1,1,reply.sequence()-1,List.of(),reply,Turn.Inputs.EMPTY,definitions,List.of(),
                Map.of(),Map.of(),List.of(),new ConversationContext.Snapshot(scope,List.of(),PersonalContext.EMPTY,null));
        var result=context.getBean(WorkService.class).executeWorkTool(turn,step,tool,"work",args,()->null);
        context.getBean(TurnJournal.class).endTurn(turn.turnId(),"COMPLETED","STOP");
        return result;
    }

    private UUID accept(Session source,Session.Receipt submission,String title) {
        var result=workTool(source,submission,"accept_work",JSON.createObjectNode().put("title",title).put("goal","发出前检查"));
        assertEquals("SUCCEEDED",result.state(),result.reason());
        return UUID.fromString(result.receipt().path("workId").asString());
    }

    private UUID watchRecipient(String purpose) {
        var chat=sessions.create(OWNER);
        var input=sessions.submit(OWNER,chat.id(),JSON.convertValue(Map.of(
                "clientMessageId",UUID.randomUUID(),"text",purpose,"provider","fixture","model","fixture"),
                Session.Submission.class));
        var work=accept(chat,input,purpose);
        var worker=db.queryForObject("SELECT worker_id FROM delegated_work WHERE id=?",UUID.class,work);
        var item=context.getBean(WorkAccess.class).worker(worker).orElseThrow();
        context.getBean(ChannelTurns.class).saveChannelSource(OWNER,work,target,item.version(),"先审核再回复");
        var first=db.queryForObject("SELECT id FROM conversation_message WHERE turn_id=? AND role='user'",
                UUID.class,item.lastTurnId());
        var result=workTool(new Session(worker,"WORKER",purpose,OffsetDateTime.now()),new Session.Receipt(first,item.lastTurnId()),
                "report_work_update",JSON.createObjectNode().put("text","已开始跟进"));
        assertEquals("SUCCEEDED",result.state(),result.reason());
        return worker;
    }

    private NoticeMapper.Notice reviewedReply(UUID worker,String text) {
        var work=context.getBean(WorkAccess.class).worker(worker).orElseThrow();
        var input=db.queryForObject("SELECT message_id FROM delegated_work_input WHERE source='channel' AND turn_id=?",
                UUID.class,work.lastTurnId());
        var request=stage(worker,new Session.Receipt(input,work.lastTurnId()),work.originConversationId(),work.originMessageId());
        var notice=propose(request,true,"EXACT",text);
        assertEquals(work.id(),notice.workId());
        var ready=service.review(OWNER,notice.id(),new NoticeService.Action(notice.version(),"APPROVE",null));
        assertEquals("READY",ready.state());
        return notices.find(OWNER,notice.id()).orElseThrow();
    }

    @Test void sharedEventAllowsDistinctRepliesButOnlyOneDispatchOfTheSameEffect() {
        within(inbox -> {
            var first=watchRecipient("确认收件");
            var duplicate=watchRecipient("同样确认收件");
            var distinct=watchRecipient("另行确认时间");
            var revoked=watchRecipient("汇报安排");
            var event=new Incoming("shared",OffsetDateTime.now(),"recipient");
            inbox.receive(connection,0,1,event,null);
            var ready=reviewedReply(first,"收到资料");
            var payload=JSON.writeValueAsString(Map.of("text",ready.material()));
            assertTrue(service.claim(connection,ready,payload));
            assertTrue(service.currentDispatch(connection,ready));
            service.receipt(ready.id(),DeliveryReceipt.UNKNOWN);
            assertFalse(service.currentDispatch(connection,ready));
            assertFalse(service.claim(connection,ready,payload));
            db.update("UPDATE conversation_notice SET checked_at=now()-interval '1 minute' WHERE id=?",ready.id());
            var lookup=notices.outbox(OWNER,connection.id()).stream().filter(n -> n.id().equals(ready.id())).findFirst().orElseThrow();
            assertEquals("UNKNOWN",lookup.state());
            assertFalse(service.claim(connection,lookup,payload));
            assertFalse(service.currentDispatch(connection,lookup));
            var accepted=new DeliveryReceipt("ACCEPTED","first-send","first-server","{\"matchingOutgoing\":true}");
            service.receipt(ready.id(),accepted);
            service.receipt(ready.id(),accepted);
            var same=reviewedReply(duplicate,ready.material());
            assertFalse(service.claim(connection,same,payload));
            assertEquals("CANCELLED",notices.find(OWNER,same.id()).orElseThrow().state());
            var different=reviewedReply(distinct,"确认时间");
            assertTrue(service.claim(connection,different,JSON.writeValueAsString(Map.of("text",different.material()))));
            assertTrue(service.currentDispatch(connection,different));
            service.receipt(different.id(),new DeliveryReceipt("ACCEPTED","other-send","other-server",null));
            inbox.receive(connection,1,2,event,null);
            assertEquals(4,db.queryForObject("SELECT count(*) FROM delegated_work_input WHERE source='channel'",Integer.class));
            assertEquals(2,db.queryForObject("SELECT count(*) FROM conversation_message WHERE conversation_id=? AND role='assistant'",
                    Integer.class,target));
            var stop=reviewedReply(revoked,"安排说明");
            assertTrue(service.claim(connection,stop,JSON.writeValueAsString(Map.of("text",stop.material()))));
            assertTrue(service.currentDispatch(connection,stop));
            var work=context.getBean(WorkAccess.class).worker(revoked).orElseThrow();
            context.getBean(ChannelTurns.class).removeChannelSource(OWNER,work.id(),target,work.version());
            assertFalse(service.currentDispatch(connection,stop));
            service.receipt(stop.id(),new DeliveryReceipt("CANCELLED",null,null,null));
            assertEquals("CANCELLED",notices.find(OWNER,stop.id()).orElseThrow().state());
        });
    }

    @Test void workerNeedsAnExplicitWatchAndBothWebGrantsThroughReview() {
        within(inbox -> {
            paired();
            var main=sessions.main(OWNER);
            var chat=sessions.create(OWNER);
            db.update("UPDATE conversation SET fixture_tools_version=4 WHERE id=?",main.id());
            db.update("UPDATE conversation SET fixture_tools_version=8 WHERE id=?",chat.id());
            var submission=sessions.submit(OWNER,chat.id(),JSON.convertValue(Map.of(
                    "clientMessageId",UUID.randomUUID(),"text","跟进这个联系人的回复，发出前让我检查",
                    "provider","fixture","model","fixture"),Session.Submission.class));
            var work=accept(chat,submission,"跟进回复");
            assertEquals(0,db.queryForObject("SELECT count(*) FROM channel_work_target WHERE work_id=?",Integer.class,work));
            var worker=db.queryForObject("SELECT worker_id FROM delegated_work WHERE id=?",UUID.class,work);
            var item=context.getBean(WorkAccess.class).worker(worker).orElseThrow();
            var message=db.queryForObject("SELECT id FROM conversation_message WHERE turn_id=? AND role='user'",
                    UUID.class,item.lastTurnId());
            var request=stage(worker,new Session.Receipt(message,item.lastTurnId()),chat.id(),submission.messageId());
            assertFalse(proposal.available(request.scope()));
            context.getBean(ChannelTurns.class).saveChannelSource(OWNER,work,target,item.version(),"只拟定回复");
            var notice=propose(request,true);
            assertEquals(work,notice.workId());
            assertTrue(notices.current(notice.id(),notice.version()));
            assertFalse(notices.automatic(notice.id(),notice.version()));
            assertTrue(notices.list(OWNER,main.id()).isEmpty());
            assertEquals(List.of(notice),notices.list(OWNER,chat.id()));
            assertFalse(notices.usesResult(OWNER,notice.sourceTurn(),notice.id()));
            bindPrivate(submission.messageId());
            assertTrue(notices.usesResult(OWNER,notice.sourceTurn(),notice.id()));
            assertFalse(context.getBean(NoticeAuthority.class).permits(OWNER,notice));
            db.update("UPDATE conversation SET fixture_tools_version=5 WHERE id=?",main.id());
            assertFalse(notices.current(notice.id(),notice.version()));
            assertFalse(proposal.available(request.scope()));
            assertTrue(notices.find(OWNER,notice.id()).isEmpty());
            assertTrue(notices.outbox(OWNER,connection.id()).isEmpty());
        });
    }

    @Test void roleAloneDoesNotAuthorizeAndEditingTheOriginalRevokesApproval() {
        within(inbox -> {
            var fake=request(sessions.create(OWNER),false);
            assertFalse(proposal.available(fake.scope()));
            assertFalse(notices.directInput(fake.scope().turn().turnId(),fake.message()));
            var request=request(sessions.main(OWNER),true);
            var notice=propose(request,true);
            assertFalse(notices.automatic(notice.id(),1));
            db.update("UPDATE conversation_message SET text='修改' WHERE id=?",request.message());
            assertFalse(notices.current(notice.id(),notice.version()));
            var response=service.review(OWNER,notice.id(),new NoticeService.Action(1,"APPROVE",null));
            assertEquals("CANCELLED",response.state());
            assertEquals(response,service.review(OWNER,notice.id(),new NoticeService.Action(1,"APPROVE",null)));
            assertTrue(notices.outbox(OWNER,connection.id()).isEmpty());
        });
    }

    @Test void laterInputAndConnectionRevocationBlockReadySends() {
        within(inbox -> {
            var chat=sessions.create(OWNER);
            var notice=propose(request(chat,true),false);
            service.activate(OWNER,notice);
            var ready=notices.find(OWNER,notice.id()).orElseThrow();
            assertTrue(notices.current(ready.id(),ready.version()));
            request(chat,true);
            assertFalse(notices.current(ready.id(),ready.version()));
            assertFalse(service.claim(connection,ready,"{\"text\":\"限定正文\"}"));
            var another=propose(request(sessions.create(OWNER),true),true);
            channels.disable(connection);
            assertFalse(notices.current(another.id(),another.version()));
            assertFalse(notices.automatic(another.id(),another.version()));
        });
    }

    @Test void deletionInvalidatesTheDetailLinkAndAnyQueuedDispatch() {
        within(inbox -> {
            var chat=sessions.create(OWNER);
            var notice=propose(request(chat,true),false);
            service.activate(OWNER,notice);
            var ready=notices.find(OWNER,notice.id()).orElseThrow();
            assertEquals("READY",ready.state());
            var activity=context.getBean(ActivityMapper.class);
            assertTrue(activity.entry(OWNER,notice.id()).isPresent());
            sessions.changeHistory(OWNER,chat.id(),"archive");
            assertTrue(notices.find(OWNER,notice.id()).isPresent());
            sessions.changeHistory(OWNER,chat.id(),"delete");
            assertTrue(activity.entry(OWNER,notice.id()).isEmpty());
            assertEquals(0,activity.noticeAttention(OWNER));
            assertTrue(notices.list(OWNER,chat.id()).isEmpty());
            assertTrue(notices.find(OWNER,notice.id()).isEmpty());
            assertTrue(notices.outbox(OWNER,connection.id()).isEmpty());
            assertFalse(notices.current(ready.id(),ready.version()));
            assertFalse(service.claim(connection,ready,"{\"text\":\"限定正文\"}"));
            assertTrue(notices.pending(OWNER).isEmpty());
        });
    }

    private Session.Receipt submit(UUID chat,String text,Session.Quote reference) {
        return sessions.submit(OWNER,chat,new Session.Submission(UUID.randomUUID(),text,"fixture","fixture",
                null,reference,null,null,null,null,null,null,null,null));
    }

    private Session.Quote answer(UUID chat,Session.Receipt request,String text) {
        var turn=new Turn(request.turnId(),chat,OWNER,MODEL,null,null);
        var answer=begin(turn,request.messageId());
        assertEquals(1,db.update("UPDATE conversation_message SET text=? WHERE id=?",text,answer.id()));
        conversations.finishCall(turn.turnId(),1,"STOP",true);
        context.getBean(TurnJournal.class).endTurn(turn.turnId(),"COMPLETED","STOP");
        return new Session.Quote(answer.id(),Session.digest(text),0,text.length(),true);
    }

    private void bindPrivate(UUID message) {
        assertEquals(1,db.update("""
                INSERT INTO finance_private_binding(owner_id,conversation_id,message_id,message_revision,ordinal,slot)
                SELECT owner_id,conversation_id,message_id,revision,0,gen_random_uuid() FROM conversation_web_input
                WHERE owner_id=? AND message_id=?
                """,OWNER,message));
    }

    private void denied(Request request) {
        var scope=request.scope();
        assertTrue(notices.usesResult(OWNER,scope.turn().turnId(),request.operation()));
        var args=JSON.createObjectNode().put("target",target.toString()).put("mode","EXACT")
                .put("material","修订摘要").putNull("replyTo").put("review",true);
        args.putArray("mentions");
        proposal.lockResource(OWNER);
        var result=proposal.execute(scope,scope.turn(),1,request.operation(),args);
        assertEquals("SHARE_NOT_AUTHORIZED",result.reason());
        assertTrue(notices.find(OWNER,request.operation()).isEmpty());
        assertTrue(notices.outbox(OWNER,connection.id()).isEmpty());
    }

    private void independentAfterDenied(Request blocked) {
        denied(blocked);
        var turn=blocked.scope().turn();
        conversations.settleTool(blocked.operation(),"SKIPPED","SHARE_NOT_AUTHORIZED",null).orElseThrow();
        db.update("UPDATE conversation_turn SET state='COMPLETED' WHERE id=?",turn.turnId());
        var next=submit(turn.conversationId(),"通知大家周五照常开会",null);
        var clean=stage(turn.conversationId(),next,turn.conversationId(),next.messageId());
        var ids=conversations.listModelContext(turn.conversationId(),next.turnId(),Long.MAX_VALUE).stream()
                .filter(m -> !m.text().isEmpty()).map(Session.Message::id).toList();
        assertTrue(ids.contains(next.messageId()));
        assertFalse(ids.contains(blocked.message()));
        db.update("UPDATE conversation_model_call SET message_ids=?::jsonb WHERE turn_id=?",
                JSON.writeValueAsString(ids),next.turnId());
        assertFalse(notices.usesResult(OWNER,next.turnId(),clean.operation()));
        assertTrue(proposal.available(clean.scope()));
    }

    @Test void recoveryInheritsProtectionWithoutTaintingIndependentFollowUps() {
        within(inbox -> {
            var chat=sessions.create(OWNER);
            var input=submit(chat.id(),"私密材料",null);
            bindPrivate(input.messageId());
            answer(chat.id(),input,"私密内容");
            db.update("UPDATE conversation_turn SET state='INTERRUPTED' WHERE id=?",input.turnId());
            var recovery=request(chat,true);
            db.update("INSERT INTO conversation_recovery_request VALUES(?,gen_random_uuid(),?,?)",
                    chat.id(),input.turnId(),recovery.scope().turn().turnId());
            independentAfterDenied(recovery);
        });
    }

    @Test void correctedAnswerAndEditedFeedbackKeepOriginalAudience() {
        within(inbox -> {
            var chat=sessions.create(OWNER).id();
            var first=submit(chat,"整理受限材料",null);
            bindPrivate(first.messageId());
            var original=answer(chat,first,"初稿");
            var feedback=submit(chat,"按本季度口径订正",original);
            var corrected=answer(chat,feedback,"修订摘要");

            var change=new Session.ForkRequest(UUID.randomUUID(),feedback.messageId(),Session.digest("按本季度口径订正"),
                    "fixture","fixture","按全年口径订正",null,null);
            var edited=sessions.fork(OWNER,chat,change);
            assertEquals(edited,sessions.fork(OWNER,chat,change));
            var revised=db.queryForObject("SELECT id FROM conversation_message WHERE turn_id=? AND role='user'",
                    UUID.class,edited.turnId());
            independentAfterDenied(stage(edited.conversationId(),new Session.Receipt(revised,edited.turnId()),edited.conversationId(),revised));

            var next=submit(chat,"将订正的摘要发给指定联系人，先让我审核",corrected);
            var referenced=stage(chat,next,chat,next.messageId());
            assertTrue(conversations.listModelContext(chat,next.turnId(),Long.MAX_VALUE).stream()
                    .anyMatch(m -> m.id().equals(next.messageId())));
            independentAfterDenied(referenced);
            assertEquals(original.messageId(),db.queryForObject(
                    "SELECT source_id FROM conversation_feedback WHERE message_id=?",UUID.class,feedback.messageId()));
            assertEquals(1,db.queryForObject(
                    "SELECT count(*) FROM finance_private_binding WHERE message_id=?",Integer.class,first.messageId()));
        });
    }

    @Test void anOrdinaryCorrectionStillAllowsTheOwnersReviewedMessage() {
        within(inbox -> {
            var chat=sessions.create(OWNER).id();
            var original=submit(chat,"拟一条普通通知",null);
            var draft=answer(chat,original,"通知初稿");
            // A prior attempt without a result or any disclosed field carries no protected material.
            db.update("""
                    INSERT INTO finance_model_dispatch(owner_id,turn_id,step,protocol,message_count,image_count,fields)
                    VALUES(?,?,1,'fixture',1,0,'[]')
                    """,OWNER,original.turnId());
            var instruction=submit(chat,"改成限定正文，发给指定联系人，先让我审核",draft);
            var request=stage(chat,instruction,chat,instruction.messageId());
            assertFalse(notices.usesResult(OWNER,instruction.turnId(),request.operation()));
            var notice=propose(request,true);
            var ready=service.review(OWNER,notice.id(),new NoticeService.Action(notice.version(),"APPROVE",null));
            assertEquals("READY",ready.state());
            assertEquals("限定正文",ready.output());
            assertEquals("限定正文",context.getBean(ActivityMapper.class).entry(OWNER,notice.id()).orElseThrow().text());
            assertNull(db.queryForObject("SELECT dispatch_payload FROM conversation_notice WHERE id=?",String.class,notice.id()));
        });
    }

    @Test void editingAQueuedCorrectionKeepsTheOriginalSourceAndChangesOnlyTheInputRevision() {
        within(inbox -> {
            var chat=sessions.create(OWNER).id();
            var first=submit(chat,"本机整理",null);
            bindPrivate(first.messageId());
            var original=answer(chat,first,"仅本人可见");
            var queued=sessions.submit(OWNER,chat,new Session.Submission(UUID.randomUUID(),"修订说明","fixture","fixture",
                    null,original,Session.Delivery.QUEUE,null,null,null,null,null,null,null));
            var item=conversations.listQueue(List.of(chat)).getFirst();
            assertEquals(queued.messageId(),item.messageId());
            var text="修订说明，请我确认后再发送";
            sessions.changeQueue(OWNER,chat,item.messageId(),
                    new Session.QueueChange(Session.QueueAction.EDIT,item.version(),text,null,null));
            assertEquals(original.messageId(),db.queryForObject("""
                    SELECT f.source_id FROM conversation_feedback f JOIN conversation_web_input w USING(message_id)
                    WHERE f.message_id=? AND f.revision=? AND w.revision=?
                    """,UUID.class,item.messageId(),original.revision(),Session.digest(text)));
            denied(stage(chat,queued,chat,item.messageId()));
        });
    }

    @Test void protectedInputsCannotBePassedOffAsFreeFormSends() {
        within(inbox -> {
            var chat=sessions.create(OWNER);
            var request=request(chat,true);
            var scope=request.scope();
            var action=context.getBean("channelAction",LocalTool.class);
            assertTrue(action.available(scope));
            bindPrivate(request.message());
            assertTrue(notices.usesResult(OWNER,scope.turn().turnId(),request.operation()));
            var args=JSON.createObjectNode().put("target",target.toString()).put("mode","SEND").put("material","不可外发")
                    .putNull("replyTo").put("review",false);
            args.putArray("mentions");
            proposal.lockResource(OWNER);
            var result=proposal.execute(scope,scope.turn(),1,request.operation(),args);
            assertEquals("SHARE_NOT_AUTHORIZED",result.reason());
            assertTrue(notices.list(OWNER,chat.id()).isEmpty());

            assertEquals("NOT_SENT",result.receipt().path("state").asString());
            assertEquals("LOCAL_AUTHORIZATION",result.receipt().path("stage").asString());
            assertFalse(result.receipt().path("retryable").asBoolean(true));
            conversations.settleTool(request.operation(),result.state(),result.reason(),result.receipt().toString()).orElseThrow();
            assertFalse(proposal.available(scope));
            assertFalse(action.available(scope));
            db.update("UPDATE conversation_turn SET state='COMPLETED' WHERE id=?",scope.turn().turnId());
            var derived=request(chat,true);
            assertTrue(proposal.available(derived.scope()));
            assertTrue(action.available(derived.scope()));
            assertFalse(notices.usesResult(OWNER,derived.scope().turn().turnId(),derived.operation()));
            db.update("UPDATE conversation_model_call SET source_message_ids=jsonb_build_array(?::text) WHERE turn_id=?",
                    request.message(),derived.scope().turn().turnId());
            assertTrue(notices.usesResult(OWNER,derived.scope().turn().turnId(),derived.operation()));

            var next=request(sessions.create(OWNER),true);
            var notice=propose(next,true);
            bindPrivate(next.message());
            var reviewed=service.review(OWNER,notice.id(),new NoticeService.Action(1,"APPROVE",null));
            assertEquals("CANCELLED",reviewed.state());
            assertFalse(JSON.writeValueAsString(reviewed).contains("限定正文"));
            assertEquals(reviewed,service.find(OWNER,notice.id()).orElseThrow());
            assertEquals(List.of(reviewed),service.list(OWNER,notice.mainId()));
            assertTrue(notices.outbox(OWNER,connection.id()).isEmpty());
        });
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"APPROVE","CANCEL"})
    void exactResultPreviewNeedsSeparateDeliveryPermissionUntilTransportSubmission(String decision) {
        within(inbox -> {
            db.execute("""
                    CREATE TEMP TABLE notice_fixture_grant(owner_id text, result_id uuid, target uuid,
                        expires timestamptz, can_deliver boolean) ON COMMIT DROP
                    """);
            var chat=sessions.create(OWNER);
            var input=sessions.submit(OWNER,chat.id(),JSON.convertValue(Map.of("clientMessageId",UUID.randomUUID(),
                    "text","合成结果","provider","fixture","model","fixture"),Session.Submission.class));
            var turn=new Turn(input.turnId(),chat.id(),OWNER,MODEL,null,null);
            var reply=begin(turn,input.messageId());
            var scope=conversations.turnAccess(turn).scope(turn);
            var op=UUID.randomUUID();
            var result=UUID.randomUUID();
            conversations.insertTools(List.of(new ConversationMapper.ToolRow(chat.id(),op,turn.turnId(),1,0,
                    "source","fixture_result",1,scope.grantVersion(),"fixture","PROPOSED",null,null)));
            var bindings=context.getBean(ResultBindings.class);
            bindings.stage(OWNER,chat.id(),turn.turnId(),op,"noticeFixture",result,null,null,() ->
                    db.update("INSERT INTO notice_fixture_grant VALUES(?,?,?,now()+interval '1 hour',false)",OWNER,result,target));
            conversations.settleTool(op,"SUCCEEDED",null,null).orElseThrow();
            var step=new Turn.Step(1,1,reply.sequence()-1,List.of(),reply,Turn.Inputs.EMPTY,List.of(),
                    List.of(),Map.of(),Map.of(),List.of(),new ConversationContext.Snapshot(scope,List.of(),PersonalContext.EMPTY,null));
            context.getBean(TurnCompletion.class).finish(turn,step,"STOP");
            bindings.discard(turn.turnId());
            assertEquals(result,bindings.active(OWNER,chat.id()).getFirst().resultId());
            var choice=sessions.submit(OWNER,chat.id(),JSON.convertValue(Map.of("clientMessageId",UUID.randomUUID(),
                    "text","请按预览提议，先给我审阅","provider","fixture","model","fixture",
                    "resultSelection",new ResultLink.Selection(result,1,null)),Session.Submission.class));
            var request=stage(chat.id(),choice,chat.id(),choice.messageId());
            var source=request.scope().turn();
            assertTrue(notices.usesResult(OWNER,source.turnId(),request.operation()));
            String text="指定受众摘要\n2026-06-10T00:00Z · 合成资料";
            var args=JSON.createObjectNode().put("target",target.toString());
            var directory=context.getBean(NoticeTools.class);
            assertTrue(NoticeTools.reviewOnly(directory.definition(request.scope())));
            assertTrue(NoticeTools.reviewOnly(proposal.definition(request.scope())));
            assertEquals(Set.of("target"),proposal.definition(request.scope()).parameters().path("properties").propertyNames());
            var query=JSON.createObjectNode().put("query","recipient").put("offset",0);
            assertEquals("SHARE_NOT_AUTHORIZED",directory.execute(request.scope(),source,1,UUID.randomUUID(),query).reason());
            proposal.lockResource(OWNER);
            assertEquals("SHARE_NOT_AUTHORIZED",proposal.execute(request.scope(),source,1,request.operation(),args).reason());
            assertTrue(notices.list(OWNER,chat.id()).isEmpty());
            db.update("UPDATE notice_fixture_grant SET can_deliver=true");
            var matches=directory.read(request.scope(),query).orElseThrow();
            assertEquals(target.toString(),matches.at("/conversations/0/target").asString());
            assertFalse(matches.has("notices"));
            var supplied=args.deepCopy().put("mode","EXACT").put("material",text).put("review",true);
            assertEquals("SKIPPED",proposal.execute(request.scope(),source,1,request.operation(),supplied).state());
            assertTrue(notices.list(OWNER,chat.id()).isEmpty());
            var outcome=proposal.execute(request.scope(),source,1,request.operation(),args);
            assertEquals("SUCCEEDED",outcome.state(),outcome.reason());
            assertTrue(outcome.receipt().path("requiresApproval").asBoolean());
            assertEquals("REVIEW",outcome.receipt().path("state").asString());
            assertFalse(outcome.receipt().toString().contains("指定受众摘要"));
            conversations.settleTool(request.operation(),outcome.state(),null,outcome.receipt().toString()).orElseThrow();
            db.update("UPDATE conversation_turn SET state='COMPLETED' WHERE id=?",source.turnId());
            var review=notices.find(OWNER,request.operation()).orElseThrow();
            assertEquals(text,service.find(OWNER,review.id()).orElseThrow().material());
            service.activate(OWNER,review);
            assertEquals("REVIEW",service.find(OWNER,review.id()).orElseThrow().state());
            assertTrue(notices.outbox(OWNER,connection.id()).isEmpty());
            var reviewed=service.review(OWNER,review.id(),new NoticeService.Action(1,decision,null));
            if ("CANCEL".equals(decision)) {
                assertEquals("CANCELLED",reviewed.state());
                assertTrue(notices.outbox(OWNER,connection.id()).isEmpty());
                return;
            }
            assertEquals("READY",reviewed.state());
            var ready=notices.find(OWNER,review.id()).orElseThrow();
            assertTrue(service.claim(connection,ready,JSON.writeValueAsString(Map.of("text",text))));
            assertTrue(service.currentDispatch(connection,ready));
            var pending=channels.uncertain(connection.id(),ready.threadId()).getFirst();
            assertEquals(ready.id(),pending.id());
            assertNull(pending.text());
            var activity=context.getBean(ActivityMapper.class).entry(OWNER,ready.id()).orElseThrow();
            assertFalse(JSON.writeValueAsString(activity).contains("指定受众摘要"));
            db.update("UPDATE notice_fixture_grant SET can_deliver=false");
            assertFalse(service.currentDispatch(connection,ready));
            var denied=service.find(OWNER,review.id()).orElseThrow();
            assertTrue(JSON.readTree(denied.composition()).path("withheld").asBoolean());
            assertFalse(JSON.writeValueAsString(denied).contains("指定受众摘要"));
        });
    }

    private UUID bindResult(Request request) {
        var turn=request.scope().turn().turnId();
        var result=UUID.randomUUID();
        var operation=UUID.randomUUID();
        conversations.insertTools(List.of(new ConversationMapper.ToolRow(request.source(),operation,turn,1,1,
                "result","fixture_result",1,request.scope().grantVersion(),"fixture","PROPOSED",null,null)));
        conversations.settleTool(operation,"SUCCEEDED",null,"{}").orElseThrow();
        var assistant=db.queryForObject("""
                SELECT assistant_message_id FROM conversation_model_call WHERE turn_id=? AND sequence=1
                """,UUID.class,turn);
        assertEquals(1,db.update("UPDATE conversation_message SET text='受限分析' WHERE id=?",assistant));
        assertEquals(1,db.update("""
                INSERT INTO conversation_result(owner_id,result_id,conversation_id,provider,head_rev,
                    active_message,expires_at,creation_operation)
                VALUES(?,?,?,'fixture',1,?,now()+interval '1 hour',?)
                """,OWNER,result,request.source(),assistant,operation));
        assertEquals(1,db.update("""
                INSERT INTO conversation_result_binding(owner_id,result_id,turn_id,message_id,message_revision,
                    bound_rev,rev,origin_message,origin_revision,operation_id)
                SELECT owner_id,?,?,?,?,1,1,message_id,revision,? FROM conversation_web_input WHERE message_id=?
                """,result,turn,assistant,Session.digest("受限分析"),operation,request.message()));
        return result;
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void ambientResultsDoNotBlockUnrelatedMessagesOrEnterTheirSummaries(boolean main) {
        within(inbox -> {
            var chat=main ? sessions.main(OWNER) : sessions.create(OWNER);
            var ordinary=answer(chat.id(),submit(chat.id(),"明天几点开会？",null),"下午两点。");
            var prior=request(chat,true);
            var result=bindResult(prior);
            conversations.settleTool(prior.operation(),"SKIPPED","NEW_INPUT",null).orElseThrow();
            db.update("UPDATE conversation_turn SET state='COMPLETED' WHERE id=?",prior.scope().turn().turnId());
            var local=db.queryForObject("SELECT message_id FROM conversation_result_binding WHERE result_id=?",UUID.class,result);
            // Earlier clients included the card in passive history, including through compaction.
            var previous=submit(chat.id(),"旧问题",null);
            var derived=answer(chat.id(),previous,"旧回答");
            db.update("UPDATE conversation_model_call SET source_message_ids=jsonb_build_array(?::text) WHERE turn_id=?",
                    local,previous.turnId());
            var privateInput=submit(chat.id(),"私密输入",null);
            bindPrivate(privateInput.messageId());
            var restricted=answer(chat.id(),privateInput,"仅供本人");
            var choice=submit(chat.id(),"在本机打开这份结果",null);
            db.update("INSERT INTO conversation_result_selection(message_id,owner_id,result_id,rev) VALUES(?,?,?,1)",
                    choice.messageId(),OWNER,result);
            var selected=answer(chat.id(),choice,"选中结果");
            var input=submit(chat.id(),main ? "通知他们明天下午两点开会" : "把活动安排发给联系人，先给我看看",null);
            var next=stage(chat.id(),input,chat.id(),input.messageId());
            var messages=conversations.listModelContext(chat.id(),input.turnId(),Long.MAX_VALUE);
            var prefix=messages.stream().filter(m -> !m.text().isEmpty()).toList();
            var ids=prefix.stream().map(Session.Message::id).toList();
            assertTrue(ids.containsAll(List.of(ordinary.messageId(),input.messageId())));
            assertTrue(java.util.Collections.disjoint(ids,List.of(local,derived.messageId(),
                    privateInput.messageId(),restricted.messageId(),choice.messageId(),selected.messageId())));
            var guard=context.getBean(com.linkmind.conversation.context.InputGuard.class);
            assertTrue(guard.current(next.scope().turn(),Long.MAX_VALUE,guard.versions(prefix),true));
            db.update("UPDATE conversation_model_call SET message_ids=?::jsonb WHERE turn_id=?",
                    JSON.writeValueAsString(ids),input.turnId());
            assertFalse(notices.usesResult(OWNER,input.turnId(),next.operation()));
            var notice=propose(next,!main,main ? "SEND" : "EXACT");
            assertEquals(main,notices.automatic(notice.id(),1));
            assertTrue(notices.outbox(OWNER,connection.id()).isEmpty());
        });
    }

    @Test void approvalWaitsForCommitAndDispatchRechecksTheResultBinding() {
        within(inbox -> {
            var request=request(sessions.create(OWNER),true);
            var notice=propose(request,true);
            var turn=notice.sourceTurn();
            var action=new NoticeService.Action(notice.version(),"APPROVE",null);
            db.update("UPDATE conversation_turn SET state='RUNNING' WHERE id=?",turn);
            var denied=assertThrows(org.springframework.web.server.ResponseStatusException.class,
                    () -> service.review(OWNER,notice.id(),action));
            assertEquals(409,denied.getStatusCode().value());
            assertTrue(notices.outbox(OWNER,connection.id()).isEmpty());
            db.update("UPDATE conversation_turn SET state='COMPLETED' WHERE id=?",turn);
            var ready=service.review(OWNER,notice.id(),action);
            assertEquals("READY",ready.state());
            assertFalse(notices.usesResult(OWNER,turn,notice.id()));

            var result=bindResult(request);
            var assistant=db.queryForObject("SELECT message_id FROM conversation_result_binding WHERE result_id=?",UUID.class,result);
            assertTrue(notices.usesResult(OWNER,turn,notice.id()));
            var activity=context.getBean(ActivityMapper.class);
            var row=activity.entry(OWNER,notice.id()).orElseThrow();
            assertEquals("READY",row.sendState());
            assertFalse(JSON.writeValueAsString(row).contains("限定正文"));
            assertEquals(row,activity.records(OWNER,null,target,null,false,null,null,10).getFirst());
            assertFalse(service.claim(connection,ready,"{\"text\":\"限定正文\"}"));
            assertEquals("CANCELLED",notices.find(OWNER,notice.id()).orElseThrow().state());
            assertTrue(notices.outbox(OWNER,connection.id()).isEmpty());

            var feedback=new Session.Quote(assistant,Session.digest("受限分析"),0,"受限分析".length(),true);
            var revision=submit(notice.mainId(),"修订原摘要",feedback);
            var revised=answer(notice.mainId(),revision,"修订摘要");
            var send=submit(notice.mainId(),"请审核这份修订稿再发送",revised);
            denied(stage(notice.mainId(),send,notice.mainId(),send.messageId()));

            var next=request(sessions.create(OWNER),true);
            assertEquals(1,db.update("""
                    INSERT INTO conversation_result_selection(message_id,owner_id,result_id,rev) VALUES(?,?,?,1)
                    """,next.message(),OWNER,result));
            assertTrue(notices.usesResult(OWNER,next.scope().turn().turnId(),next.operation()));
        });
    }

    private void pause() {
        db.update("""
                INSERT INTO assistant_preferences(owner_id,revision,display_name,avatar,style,instructions,introduced,
                    paused,generation,generation_started_at) VALUES(?,1,'','','','',true,true,2,clock_timestamp())
                """,OWNER);
        notices.cancelPending(OWNER);
    }

    private record Incoming(String id, OffsetDateTime occurredAt,String thread) implements ChannelInbox.Incoming {
        Incoming(String id, OffsetDateTime occurredAt) { this(id,occurredAt,"paired"); }
        public String kind() { return "direct"; }
        public String title() { return thread; }
        public String sender() { return "paired".equals(thread) ? "owner" : "peer"; }
        public boolean verifiedSender() { return true; }
        public String text() { return "来件"; }
        public String quote() { return null; }
        public ChannelMapper.Trigger trigger() { return ChannelMapper.Trigger.DIRECT; }
    }

    private void paired() {
        peer("paired");
        channels.challenge(connection,"paired","fixture",OffsetDateTime.now().plusMinutes(1));
        channels.link(connection.id(),"paired","owner");
    }

    @Test void pauseDiscardsBacklogAndOldReviewWithoutRecreatingMain() {
        within(inbox -> {
            paired();
            var notice=propose(request(sessions.create(OWNER),true),true);
            var before=OffsetDateTime.now().minusMinutes(1);
            pause();
            assertEquals("CANCELLED",notices.find(OWNER,notice.id()).orElseThrow().state());
            inbox.receive(connection,0,1,new Incoming("1",before),null);
            db.update("UPDATE assistant_preferences SET paused=false,deleted=true,generation=3");
            inbox.receive(connection,1,2,new Incoming("2",before),null);
            db.update("UPDATE assistant_preferences SET deleted=false,generation=4,generation_started_at=clock_timestamp()");
            inbox.receive(connection,2,3,new Incoming("3",before),null);
            assertEquals(0,db.queryForObject("SELECT count(*) FROM conversation WHERE entry='MAIN'",Integer.class));
            assertEquals(3,channels.connection(OWNER,connection.id()).orElseThrow().cursor());
            assertFalse(notices.current(notice.id(),notice.version()));
            assertTrue(notices.pending(OWNER).isEmpty());
        });
    }

    private Session.Receipt incoming(ChannelInbox inbox,long cursor) {
        String id="event-"+cursor;
        inbox.receive(connection,cursor,cursor+1,new Incoming(id,OffsetDateTime.now()),null);
        var event=channels.message(OWNER,connection.id(),"paired",id).orElseThrow();
        var message=db.queryForObject("SELECT id FROM conversation_message WHERE turn_id=? AND role='user'",UUID.class,event.turnId());
        return new Session.Receipt(message,event.turnId());
    }

    @Test void privateReportChecksCurrentAuthorityBeforeTransportAndNeverReclaimsAnUnknownSend() {
        within(inbox -> {
            paired();
            var main=sessions.main(OWNER);
            var work=accept(main,incoming(inbox,0),"私聊回报");
            var worker=db.queryForObject("SELECT worker_id FROM delegated_work WHERE id=?",UUID.class,work);
            var item=context.getBean(WorkAccess.class).worker(worker).orElseThrow();
            var input=db.queryForObject("SELECT id FROM conversation_message WHERE turn_id=? AND role='user'",
                    UUID.class,item.lastTurnId());
            var result=workTool(new Session(worker,"WORKER",item.title(),OffsetDateTime.now()),
                    new Session.Receipt(input,item.lastTurnId()),"report_work",JSON.createObjectNode().put("text","结果就绪"));
            assertEquals("SUCCEEDED",result.state(),result.reason());
            var report=channels.workNotices(connection).stream().filter(n -> item.lastTurnId().equals(n.sourceTurn()))
                    .findFirst().orElseThrow();
            assertTrue(inbox.claimWorkNotice(connection,report.id()));
            assertTrue(inbox.currentReply(connection,report.id(),true));
            channels.workNoticeState(report.id(),"UNKNOWN",null,null);
            assertFalse(inbox.claimWorkNotice(connection,report.id()));
            pause();
            assertFalse(inbox.currentReply(connection,report.id(),true));
            channels.workNoticeState(report.id(),"ACCEPTED","synthetic-send","synthetic-server");
            channels.workNoticeState(report.id(),"UNKNOWN",null,null);
            assertEquals("ACCEPTED",db.queryForObject("SELECT state FROM channel_work_notice WHERE id=?",String.class,report.id()));
            assertFalse(inbox.claimWorkNotice(connection,report.id()));
        });
    }

    @Test void pairedInputFindsOnlyWorkAcceptedForThatSameDestination() {
        within(inbox -> {
            paired();
            var main=sessions.main(OWNER);
            var web=sessions.submit(OWNER,main.id(),JSON.convertValue(Map.of("clientMessageId",UUID.randomUUID(),
                    "text","跟进个人资料","provider","fixture","model","fixture"),Session.Submission.class));
            var hidden=accept(main,web,"Web 私密事项");
            var visible=accept(main,incoming(inbox,0),"渠道跟进");
            var read=incoming(inbox,1);
            var turn=new Turn(read.turnId(),main.id(),OWNER,MODEL,context.getBean(ModelCatalog.class).settings(MODEL),null);
            var scope=conversations.turnAccess(turn).scope(turn);
            assertTrue(scope.ownerIngress());
            var contextMessages=conversations.listModelContext(main.id(),read.turnId(),conversations.lastMessageSequence(main.id()));
            assertTrue(contextMessages.stream().noneMatch(m -> m.id().equals(web.messageId())));
            assertTrue(contextMessages.stream().anyMatch(m -> m.id().equals(read.messageId())));
            var page=context.getBean(WorkSearch.class).read(scope,JSON.createObjectNode().put("query","").put("offset",0)).orElseThrow();
            assertEquals(1,page.path("items").size());
            assertEquals(visible.toString(),page.path("items").get(0).path("workId").asString());
            assertFalse(page.toString().contains("Web 私密事项"));
            assertEquals("SUCCEEDED",workTool(main,read,"read_work",JSON.createObjectNode().put("workId",visible.toString())).state());
            assertEquals("WORK_NOT_VISIBLE",workTool(main,incoming(inbox,2),"read_work",
                    JSON.createObjectNode().put("workId",hidden.toString())).reason());
        });
    }

    @Test void pairedOwnerCannotBrowseWebReceipts() {
        within(inbox -> {
            paired();
            var main=sessions.main(OWNER);
            var notice=propose(request(main,true),true);
            assertEquals(1,notices.recent(OWNER,main.id(),notice.sourceTurn(),null).size());
            inbox.receive(connection,0,1,new Incoming("owner-event",OffsetDateTime.now()),null);
            var event=channels.message(OWNER,connection.id(),"paired","owner-event").orElseThrow();
            assertTrue(channels.ownerTurnAllowed(event.turnId()));
            assertTrue(notices.directTextInput(event.turnId(),null));
            assertTrue(notices.recent(OWNER,main.id(),event.turnId(),null).isEmpty());
            assertFalse(notices.currentWorkDelivery(OWNER,event.id()));
            pause();
            assertFalse(channels.ownerTurnAllowed(event.turnId()));
        });
    }
}
