package com.linkmind.conversation.result;

import com.linkmind.agent.tool.AgentTool;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.assistant.OriginMapper;
import com.linkmind.conversation.context.ConversationContext;
import com.linkmind.conversation.notice.NoticeMapper;
import com.linkmind.conversation.notice.NoticeSharing;
import com.linkmind.conversation.session.ConversationHistory;
import com.linkmind.conversation.session.Session;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.conversation.turn.TurnCompletion;
import com.linkmind.conversation.turn.TurnJournal;
import com.linkmind.memory.PersonalContext;
import com.linkmind.memory.dreaming.DreamingJobs;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "LINKMIND_MEMORY_DATABASE_TESTS", matches = "1")
@EnabledIfEnvironmentVariable(named = "LINKMIND_MEMORY_TEST_SCHEMA", matches = "memory_test_[a-f0-9]{32}")
@EnabledIfEnvironmentVariable(named = "LINKMIND_DB_PORT", matches = "(?!5432$)[1-9][0-9]{0,4}")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ResultBindingsDatabaseTest {
    private final ObjectMapper json = new ObjectMapper();
    private final String schema = "memory_test_" + UUID.randomUUID().toString().replace("-","");
    private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
    private JdbcTemplate db;
    private TransactionTemplate tx;
    private ResultBindings results;
    private TurnCompletion completion;
    private TurnJournal journal;
    private ConversationMapper mapper;
    private Source source;
    private UUID conversation;
    private UUID result;
    private UUID policy;
    private String owner;
    private ResultBindings.Session session;
    private int sequence;

    @BeforeAll void start() {
        var ds = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:" + System.getenv("LINKMIND_DB_PORT")
                + "/linkmind_demo?currentSchema=" + schema,
                System.getenv().getOrDefault("LINKMIND_DB_USER",System.getProperty("user.name")),
                System.getenv().getOrDefault("LINKMIND_DB_PASSWORD", ""));
        db = new JdbcTemplate(ds);
        db.execute("CREATE SCHEMA " + schema);
        Flyway.configure().dataSource(ds).schemas(schema).load().migrate();
        db.execute("CREATE TABLE fixture_revision(id uuid,rev int,status text,base uuid,PRIMARY KEY(id,rev))");
        db.execute("CREATE TABLE fixture_policy(id uuid primary key,epoch int,device text,revoked boolean)");
        db.execute("CREATE TABLE fixture_receipt(operation uuid primary key, receipt text)");
        db.execute("CREATE TABLE fixture_comparison(result uuid, rev int, primary key(result,rev))");
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        context.registerBean(DataSource.class, () -> ds);
        context.registerBean(ResultProvider.class, () -> new Source());
        context.registerBean(ObjectMapper.class, () -> json);
        context.registerBean(TransactionTemplate.class, () -> tx);
        context.registerBean(DreamingJobs.class, () -> new DreamingJobs(null,json,false));
        context.registerBean(TurnJournal.class, () -> new TurnJournal(context.getBean(ConversationMapper.class),json,
                context.getBean(ChannelMapper.class),null,60,List.of(new TurnJournal.ProtectedTool("private_result"))));
        context.register(ResultBindings.class,ResultSharing.class,com.linkmind.memory.MemoryService.class,ConversationHistory.class);
        context.scan("com.linkmind.persistence");
        context.refresh();
        source = (Source)context.getBean(ResultProvider.class);
        mapper = context.getBean(ConversationMapper.class);
        journal = context.getBean(TurnJournal.class);
        restart();
    }

    private void restart() {
        if (results!=null) results.close();
        results = new ResultBindings(context.getBean(ResultMapper.class),context.getBean(OriginMapper.class),
                context.getBeanProvider(ResultProvider.class),tx,json);
        completion = new TurnCompletion(new DreamingJobs(null,json,false),mapper,null,null,journal.channel(),
                journal,null,tx,results);
    }

    @AfterAll void stop() {
        if (results!=null) results.close();
        context.close();
        if (db!=null) db.execute("DROP SCHEMA " + schema + " CASCADE");
    }

    @BeforeEach void begin() {
        conversation = UUID.randomUUID();
        result = UUID.randomUUID();
        policy = UUID.randomUUID();
        owner = UUID.randomUUID().toString();
        session = new ResultBindings.Session(owner,"browser-A",()->true);
        db.update("INSERT INTO conversation(id,owner_id,entry,title) VALUES(?,?,'CHAT','fixture')",conversation,owner);
        db.update("INSERT INTO fixture_policy VALUES(?,1,NULL,false)",policy);
        sequence=0;
        source.reset();
    }

    /** Synthetic business data only. The entire host boundary uses the production origin, turn, SQL,
     * transaction, plan, command, session and binding paths. The provider uses real transactional rows. */
    private class Source implements ResultProvider {
        Projection example;
        final OffsetDateTime expires = OffsetDateTime.now().plusHours(1);
        final AtomicInteger reads = new AtomicInteger();
        final AtomicInteger writer = new AtomicInteger();
        CountDownLatch dispatched;
        CountDownLatch release;
        boolean deliverable;
        boolean reject;
        boolean unknown;
        String deniedPurpose;
        OffsetDateTime previewExpiry;
        UUID recipient;
        Runnable duringPreview;

        void reset() {
            example = json.readValue(getClass().getResourceAsStream("projection.json"),Projection.class);
            reads.set(0);
            writer.set(0);
            dispatched = new CountDownLatch(1);
            release = new CountDownLatch(1);
            deliverable = unknown = reject = false;
            deniedPurpose = null;
            previewExpiry = expires;
            recipient = null;
            duringPreview = null;
        }

        public String name() { return "fixture"; }

        public Optional<Access> access(ResultRef ref, ReaderContext reader) {
            if (reader.purpose().equals(deniedPurpose)) return Optional.empty();
            boolean preview = reader.purpose().equals("preview");
            if ("sharePreview".equals(reader.purpose())
                    && (recipient==null || !recipient.equals(reader.destinationRef()))) return Optional.empty();
            return db.query("""
                    SELECT r.base,r.status,p.epoch,p.device FROM fixture_revision r CROSS JOIN fixture_policy p
                    WHERE r.id=? AND r.rev=? AND p.id=? AND NOT p.revoked
                    """ + (reader.write() ? " FOR UPDATE OF p" : ""), (rs,n) ->
                    new Access(rs.getObject(1,UUID.class),rs.getString(2),rs.getInt(3),preview ? "compute" : "v1",preview ? previewExpiry : expires,
                            reader.device()==null || !reader.device().equals(rs.getString(4))),
                    ref.resultId(),ref.rev(),ref.privacyRef()).stream().findFirst();
        }

        @Override public Optional<Access> deliveryAccess(ResultRef ref, ReaderContext reader) {
            return deliverable && "share".equals(reader.purpose()) && reader.device()==null
                    && recipient!=null && recipient.equals(reader.destinationRef()) ? access(ref,reader) : Optional.empty();
        }

        public Projection project(ResultRef ref, ReaderContext reader, ResultLink link) {
            var grant = access(ref,reader).orElseThrow();
            if (duringPreview!=null && "sharePreview".equals(reader.purpose())) duringPreview.run();
            boolean comparison = db.queryForObject("SELECT EXISTS(SELECT FROM fixture_comparison WHERE result=? AND rev=?)",
                    Boolean.class,ref.resultId(),ref.rev());
            return new Projection(1,link,grant.baseRef(),example.asOf(),example.freshness(),grant.hidden(),
                    example.sourceLabels(),comparison ? "已取得新快照，仍以原基准模拟" : grant.hidden() ? "合成摘要" : "仅本机可见", "forbidden-copy",
                    example.datasets(),example.controls(),example.evidence(),example.plan());
        }

        public Optional<Projection.Detail> evidence(ResultRef ref, ReaderContext reader, String item) {
            return Optional.of(new Projection.Detail(item,"合成来源"));
        }

        public Projection preview(ResultRef ref, Map<String,String> inputs, ReaderContext reader, ResultLink link) {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return project(ref,reader,link);
        }

        public Optional<Command> confirmedRefresh(ResultRef ref, UUID commandId, ReaderContext reader) {
            return db.query("SELECT receipt FROM fixture_receipt WHERE operation=?",
                    (rs,n) -> json.readValue(rs.getString(1),Command.class),commandId).stream().findFirst();
        }

        public void refresh(ResultRef ref, Command command, ReaderContext reader) {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            reads.incrementAndGet();
            dispatched.countDown();
            if (unknown) throw new IllegalStateException("private-marker");
            try { assertTrue(release.await(15,TimeUnit.SECONDS)); }
            catch (InterruptedException e) { throw new IllegalStateException(e); }
        }

        public void execute(ResultRef ref, Command command, ReaderContext reader) {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            switch (command.kind()) {
                case "hide" -> db.update("UPDATE fixture_policy SET epoch=epoch+1,device=NULL WHERE id=?",policy);
                case "reveal" -> db.update("UPDATE fixture_policy SET device=? WHERE id=?",reader.device(),policy);
                case "apply", "end", "refresh" -> {
                    if ("refresh".equals(command.kind()))
                        writer.set(db.queryForObject("SELECT pg_backend_pid()",Integer.class));
                    if ("keep".equals(command.inputs().get("scenarioPolicy"))) {
                        db.update("INSERT INTO fixture_comparison VALUES(?,?) ON CONFLICT DO NOTHING",ref.resultId(),ref.rev());
                        return;
                    }
                    String state = switch (command.kind()) {
                        case "apply" -> "scenario";
                        case "end" -> "ended";
                        default -> "reapply".equals(command.inputs().get("scenarioPolicy")) ? "scenario" : "base";
                    };
                    var base = "refresh".equals(command.kind()) ? UUID.randomUUID() : command.baseRef();
                    db.update("INSERT INTO fixture_revision VALUES(?,?,?,?)",ref.resultId(),ref.rev()+1,state,base);
                    if (reject) throw new IllegalArgumentException();
                }
                default -> fail();
            }
        }
    }

    private record Draft(Turn work, Turn.Step step, UUID operation, Session.Message user) {}

    private Draft draft(boolean web) {
        return draft(web,"private_result");
    }

    private Draft draft(boolean web, String name) {
        var id = UUID.randomUUID();
        var work = new Turn(id,conversation,owner,null,null,null);
        db.update("""
            INSERT INTO conversation_turn(id,conversation_id,entry,first_sequence,provider,model,configuration,state,worker_until)
            VALUES(?,?,'CHAT',?,'fixture','fixture','{}','RUNNING',now()+interval '1 hour')
            """,id,conversation,++sequence);
        var user = mapper.insertMessage(UUID.randomUUID(),conversation,id,sequence,"user",UUID.randomUUID(),"合成输入");
        if (web) db.update("INSERT INTO conversation_web_input(owner_id,conversation_id,message_id,revision,assistant_generation) VALUES(?,?,?,?,1)",
                owner,conversation,user.id(),user.revision());
        var reply = mapper.insertMessage(UUID.randomUUID(),conversation,id,++sequence,"assistant",null,"");
        db.update("UPDATE conversation SET last_sequence=? WHERE id=?",sequence,conversation);
        mapper.insertModelCall(new ConversationMapper.ModelCall(id,"INITIAL",user.sequence(),json.writeValueAsString(List.of(user.id())),
                reply.id(),"[]","[]","[]",null,10,1,null,null));
        mapper.acceptInput(id,1,1);
        UUID op = UUID.randomUUID();
        var tool = new ConversationMapper.ToolRow(conversation,op,id,1,0,"call",name,1,1,
                "digest","PROPOSED",null,null);
        mapper.insertTools(List.of(tool));
        var scope = new AgentTool.Scope(work,"CHAT",1,false,true,false);
        var audience = new ConversationContext.Snapshot(scope,List.of(),PersonalContext.EMPTY,null);
        var step = new Turn.Step(1,1,user.sequence(),List.of(user),reply,Turn.Inputs.EMPTY,List.of(),List.of(),
                Map.of(),Map.of(),List.of(),audience);
        return new Draft(work,step,op,user);
    }

    private void stage(Draft draft, Command change) {
        Command command = change==null ? null : new Command(draft.operation(),change.expectedRev(),change.baseRef(),
                change.privacyEpoch(),change.kind(),change.inputs());
        var id = draft.work().turnId();
        results.stage(owner,conversation,id,draft.operation(),"fixture",result,policy,command, change!=null ? null :
                () -> db.update("INSERT INTO fixture_revision VALUES(?,1,'base',?)",result,source.example.baseRef()));
        var row = mapper.findTool(id,"call").orElseThrow();
        journal.settle(row,new AgentTool.Outcome("SUCCEEDED",null,json.createObjectNode().put("secret","private-marker")));
    }

    private ResultLink deliver(Command command) {
        var draft = draft(true);
        stage(draft,command);
        completion.finish(draft.work(),draft.step(),"STOP");
        return results.active(owner,conversation).getFirst();
    }

    private Command command(ResultLink link, String kind, Map<String,String> inputs) {
        var base = results.read(session,link.turnId(),result,link.rev()).baseRef();
        return new Command(UUID.randomUUID(),link.rev(),base,link.privacyEpoch(),kind,inputs);
    }

    private Command change(ResultLink link) {
        return command(link,"apply",Map.of("hkPriceShock","0.10"));
    }

    private void denied(int status, Runnable call) {
        assertEquals(status,assertThrows(ResponseStatusException.class,call::run).getStatusCode().value());
    }

    private int revisions() {
        return db.queryForObject("SELECT count(*) FROM fixture_revision WHERE id=?",Integer.class,result);
    }

    @Test void workReportsResolveOnlyAnExplicitCurrentWebSelection() {
        var link = deliver(null);
        var request = draft(true, "accept_recurring_work");
        var main = UUID.randomUUID();
        var worker = UUID.randomUUID();
        var work = UUID.randomUUID();
        var delivery = UUID.randomUUID();
        var origin = request.user().id();
        db.update("INSERT INTO conversation(id,owner_id,entry,title) VALUES(?,?,'MAIN','main'),(?,?,'WORKER','worker')",
                main,owner,worker,owner);
        db.update("""
                INSERT INTO delegated_work(id,owner_id,main_id,worker_id,accepted_operation,origin_message_id,
                    origin_conversation_id,origin_grant_version,origin_revision,destination_kind,
                    title,goal,grant_version,state,last_turn_id)
                VALUES(?,?,?,?,?,?,?,1,?,'OWNER_WEB','test','test',1,'WAITING',?)
                """,work,owner,main,worker,request.operation(),origin,conversation,request.user().revision(),request.work().turnId());
        db.update("INSERT INTO delegated_work_message(id,work_id,version,kind,text) VALUES(?,?,2,'RESULT','summary')",delivery,work);
        var ids = List.of(delivery);
        assertTrue(results.workLinks(ids).isEmpty());
        results.select(owner,conversation,origin,new ResultLink.Selection(result,link.rev(),null));
        assertEquals(link.resultId(),results.workLinks(ids).get(delivery).resultId());
        db.update("UPDATE fixture_policy SET revoked=true WHERE id=?",policy);
        assertTrue(results.workLinks(ids).isEmpty());
        db.update("UPDATE fixture_policy SET revoked=false WHERE id=?",policy);
        db.update("UPDATE delegated_work SET state='WITHDRAWN' WHERE id=?",work);
        assertTrue(results.workLinks(ids).isEmpty());
        db.update("UPDATE delegated_work SET state='WAITING' WHERE id=?",work);
        db.update("UPDATE conversation_message SET text='changed' WHERE id=?",origin);
        assertTrue(results.workLinks(ids).isEmpty());
    }

    @Test void historyAndTurnReloadBindOnlyFinalRevisionsAndLeaveSseUnchanged() {
        var history = context.getBean(ConversationHistory.class);
        assertTrue(history.history(owner,conversation).results().isEmpty());
        var link = deliver(null);
        var snapshot = history.history(owner,conversation);
        assertTrue(snapshot.capabilities().send());
        assertEquals(link.messageId(),snapshot.results().getFirst().messageId());
        assertEquals(link.resultId(),history.view(owner,link.turnId()).results().getFirst().resultId());
        assertTrue(snapshot.tools().stream().allMatch(t -> t.receipt()==null));
        assertFalse(json.writeValueAsString(snapshot).contains("private-marker"));
        var events = history.events(owner,link.turnId(),0);
        assertEquals(List.of("tool","terminal"),events.stream().map(Turn.Event::kind).toList());
        assertFalse(json.writeValueAsString(events).contains(link.resultId().toString()));
        assertEquals(List.of("terminal"),history.events(owner,link.turnId(),events.getFirst().sequence())
                .stream().map(Turn.Event::kind).toList());
        db.update("UPDATE conversation_message SET text='changed' WHERE id=?",link.messageId());
        assertTrue(history.history(owner,conversation).results().isEmpty());
        assertTrue(history.view(owner,link.turnId()).results().isEmpty());
    }

    @Test void naturalLanguageCommitsFreezeEachMessageAndDoNotLeakReceipts() {
        var base = deliver(null);
        var simulation = deliver(change(base));
        var ended = deliver(command(simulation,"end",Map.of()));
        var links = results.links(owner,conversation,null);
        assertEquals(List.of(3,2,1),links.stream().map(ResultLink::rev).toList());
        assertEquals(List.of(true,false,false),links.stream().map(ResultLink::active).toList());
        assertEquals("ended",links.get(1).status());
        assertEquals(0,source.reads.get());
        assertEquals(3,revisions());
        assertTrue(mapper.listReplies(ended.turnId()).stream().noneMatch(m -> m.text().isBlank() || m.text().contains("private-marker")));
        assertTrue(mapper.listTurnTools(ended.turnId()).stream().allMatch(row -> row.receipt()==null));
        assertFalse(json.writeValueAsString(mapper.listEvents(ended.turnId(),0)).contains("private-marker"));
        assertEquals("terminal",mapper.listEvents(ended.turnId(),0).getLast().kind());
        denied(409,()->results.command(session,simulation.turnId(),result,change(simulation)));
        assertEquals(3,results.command(session,ended.turnId(),result,command(ended,"end",Map.of())).rev());
        assertEquals(3,revisions());
        restart();
        assertEquals(3,results.active(owner,conversation).getFirst().rev());
        var history = results.read(session,simulation.turnId(),result,2);
        assertFalse(history.link().active());
        assertTrue(history.controls().stream().allMatch(c -> c.id().equals("hide")));
    }

    @Test void replayAndConcurrentCasUseOneImmutableBusinessVersion() throws Exception {
        var first = deliver(null);
        var turn = first.turnId();
        var change = change(first);
        var run = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Callable<Command.Receipt> same = () -> { run.await(); return results.command(session,turn,result,change); };
            var a = pool.submit(same);
            var b = pool.submit(same);
            run.countDown();
            assertEquals(2,a.get(10,TimeUnit.SECONDS).rev());
            assertEquals(a.get(),b.get(10,TimeUnit.SECONDS));
            assertEquals(2,revisions());
            var mismatch = new Command(change.commandId(),1,change.baseRef(),1,"apply",Map.of("hkPriceShock","0.11"));
            denied(409,()->results.command(session,turn,result,mismatch));
            var link = results.active(owner,conversation).getFirst();
            var end = command(link,"end",Map.of());
            var apply = change(link);
            var futures = pool.invokeAll(List.<Callable<Integer>>of(() -> send(turn,end), () -> send(turn,apply)));
            assertEquals(Set.of(200,409),Set.of(futures.getFirst().get(),futures.getLast().get()));
        }
        assertEquals(3,revisions());
        restart();
        assertEquals(2,results.command(session,turn,result,change).rev());
        assertEquals(2,results.status(session,turn,result,change.commandId()).rev());
        assertEquals(3,revisions());
    }

    private int send(UUID turn,Command command) {
        try { results.command(session,turn,result,command); return 200; }
        catch (ResponseStatusException denied) { return denied.getStatusCode().value(); }
    }

    @Test void previewNeedsBothGrantsAndRetainsTheDisplayEpoch() {
        var initial = deliver(null);
        var change = change(initial);
        var request = new Command.Preview(1,change.baseRef(),1,9,change.inputs());
        source.previewExpiry = OffsetDateTime.now().plusSeconds(10);
        var view = results.preview(session,initial.turnId(),result,request).projection();
        assertEquals(initial.rightsEpoch(),view.link().rightsEpoch());
        assertEquals(source.previewExpiry,view.link().validUntil());
        for (var purpose : List.of("preview","display")) {
            source.deniedPurpose = purpose;
            denied(404,()->results.preview(session,initial.turnId(),result,request));
        }
        assertEquals(1,revisions());
    }

    @Test void previewUsesDeclaredDomainsAndRollbackIsAtomic() {
        var initial = deliver(null);
        var turn = initial.turnId();
        var change = change(initial);
        var preview = new Command.Preview(1,change.baseRef(),1,12,change.inputs());
        assertEquals(12,results.preview(session,turn,result,preview).requestSeq());
        for (var value : List.of("0.101","0.6","-0.51","1e100","NaN","00.1")) {
            denied(422,()->results.preview(session,turn,result,new Command.Preview(1,change.baseRef(),1,12,
                    Map.of("hkPriceShock",value))));
        }
        denied(422,()->results.preview(session,turn,result,new Command.Preview(1,change.baseRef(),1,12,Map.of("raw","0.1"))));
        denied(409,()->results.preview(session,turn,result,new Command.Preview(1,UUID.randomUUID(),1,12,change.inputs())));
        assertEquals(1,revisions());
        assertEquals(0,source.reads.get());
        source.reject=true;
        assertThrows(IllegalArgumentException.class,()->results.command(session,turn,result,change));
        assertEquals(1,revisions());
        assertEquals(1,results.active(owner,conversation).getFirst().rev());
        denied(404,()->results.status(session,turn,result,change.commandId()));
        source.reject=false;
        assertEquals(2,results.command(session,turn,result,change).rev());
    }

    @Test void lateRefreshCannotOverwriteAnInterveningChange() throws Exception {
        var initial = deliver(null);
        var turn = initial.turnId();
        var request = command(initial,"refresh",Map.of());
        assertEquals("registered",results.command(session,turn,result,request).state());
        assertTrue(source.dispatched.await(10,TimeUnit.SECONDS));
        assertEquals("running",results.command(session,turn,result,request).state());
        results.command(session,turn,result,change(initial));
        source.release.countDown();
        assertEquals("superseded",waitFor(turn,request).state());
        assertEquals(1,source.reads.get());
        assertEquals("scenario",results.active(owner,conversation).getFirst().status());
        assertEquals(2,revisions());
    }

    private Command.Receipt waitFor(UUID turn, Command request) throws Exception {
        for (int i=0;i<100;i++) {
            var receipt = results.status(session,turn,result,request.commandId());
            if (!Set.of("registered","running").contains(receipt.state())) return receipt;
            Thread.sleep(30);
        }
        throw new AssertionError("command not settled");
    }

    @Test void pollingDuringRefreshCommitReturnsOneCoherentReceiptAndNeverRedispatches() throws Exception {
        var initial = deliver(null);
        var turn = initial.turnId();
        var request = command(initial,"refresh",Map.of());
        results.command(session,turn,result,request);
        assertTrue(source.dispatched.await(10,TimeUnit.SECONDS));
        // Hold the poll between display checks until the real PostgreSQL writer reaches settlement.
        var polling = new ResultBindings.Session(owner,session.device(),()->{
            int reader = db.queryForObject("SELECT pg_backend_pid()",Integer.class);
            source.release.countDown();
            long deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
            while (System.nanoTime()<deadline) {
                int writer = source.writer.get();
                if (writer!=0 && (db.queryForObject("SELECT ? = ANY(pg_blocking_pids(?))",Boolean.class,reader,writer)
                        || revisions()==2)) return true;
                java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
            }
            throw new AssertionError("refresh did not reach settlement");
        });
        assertEquals("running",results.status(polling,turn,result,request.commandId()).state());
        var receipt = waitFor(turn,request);
        assertEquals(new Command.Receipt(request.commandId(),"succeeded",2),receipt);
        assertEquals(receipt,results.command(session,turn,result,request));
        assertEquals(receipt,results.reconcile(session,turn,result,request.commandId()));
        assertEquals(1,source.reads.get());
        assertEquals(2,revisions());
        denied(401,()->results.status(new ResultBindings.Session(owner,"other",()->false),turn,result,request.commandId()));
    }

    @Test void pollingDoesNotConcealAnUnrelatedRevisionConflict() {
        var initial = deliver(null);
        var turn = initial.turnId();
        var first = results.command(session,turn,result,change(initial));
        var next = command(results.active(owner,conversation).getFirst(),"end",Map.of());
        var polling = new ResultBindings.Session(owner,session.device(),()->{
            var competing = CompletableFuture.supplyAsync(()->results.command(session,turn,result,next));
            assertEquals(3,competing.orTimeout(10,TimeUnit.SECONDS).join().rev());
            return true;
        });
        denied(409,()->results.status(polling,turn,result,first.commandId()));
        assertEquals(first,results.status(session,turn,result,first.commandId()));

        var change = change(results.active(owner,conversation).getFirst());
        var revoked = new ResultBindings.Session(owner,session.device(),()->{
            var competing = CompletableFuture.supplyAsync(()->{
                var receipt = results.command(session,turn,result,change);
                db.update("UPDATE fixture_policy SET revoked=true WHERE id=?",policy);
                return receipt;
            });
            assertEquals(4,competing.orTimeout(10,TimeUnit.SECONDS).join().rev());
            return true;
        });
        denied(404,()->results.status(revoked,turn,result,first.commandId()));
        denied(404,()->results.status(session,turn,result,first.commandId()));
    }

    @Test void refreshRequiresExplicitPolicyAndLostReceiptDoesNotRedispatch() throws Exception {
        var initial = deliver(null);
        var scenario = deliver(change(initial));
        var turn = scenario.turnId();
        var missing = command(scenario,"refresh",Map.of());
        denied(409,()->results.command(session,turn,result,missing));
        source.release.countDown();
        var refresh = command(scenario,"refresh",Map.of("scenarioPolicy","reapply"));
        results.command(session,turn,result,refresh);
        assertEquals(3,waitFor(turn,refresh).rev());
        var current = results.active(owner,conversation).getFirst();
        assertEquals("scenario",current.status());
        assertNotEquals(refresh.baseRef(),results.read(session,turn,result,3).baseRef());
        var lost = command(current,"refresh",Map.of("scenarioPolicy","end"));
        source.unknown=true;
        results.command(session,turn,result,lost);
        assertEquals("unknown",waitFor(turn,lost).state());
        restart();
        assertEquals("unknown",results.command(session,turn,result,lost).state());
        assertEquals(2,source.reads.get());
        assertEquals(3,revisions());
    }

    @Test void confirmedReceiptCanRecoverAfterRestartWithoutAnotherDispatch() throws Exception {
        var initial = deliver(null);
        var turn = initial.turnId();
        var refresh = command(initial,"refresh",Map.of());
        source.unknown=true;
        results.command(session,turn,result,refresh);
        assertEquals("unknown",waitFor(turn,refresh).state());
        db.update("INSERT INTO fixture_receipt VALUES(?,?)",refresh.commandId(),json.writeValueAsString(refresh));
        restart();
        assertEquals("unknown",results.status(session,turn,result,refresh.commandId()).state());
        assertEquals(2,results.reconcile(session,turn,result,refresh.commandId()).rev());
        assertEquals(2,results.reconcile(session,turn,result,refresh.commandId()).rev());
        assertEquals(2,results.command(session,turn,result,refresh).rev());
        assertEquals(1,source.reads.get());
        assertEquals(2,revisions());
    }

    @Test void lostSettlementRollsBackAndOnlyAnExactReceiptCanFinishTheRefresh() throws Exception {
        var base = deliver(null);
        var turn = base.turnId();
        var request = command(base,"refresh",Map.of());
        source.reject = true;
        source.release.countDown();
        results.command(session,turn,result,request);
        assertEquals("unknown",waitFor(turn,request).state());
        assertEquals(1,revisions());
        source.reject = false;
        db.update("INSERT INTO fixture_receipt VALUES(?,?)",request.commandId(),json.writeValueAsString(request));
        assertEquals(2,results.command(session,turn,result,request).rev());
        assertEquals(1,source.reads.get());
        assertEquals(2,revisions());
    }

    @Test void reconciliationCannotDispatchOrChangeTheRegisteredPolicy() throws Exception {
        var active = deliver(change(deliver(null)));
        var turn = active.turnId();
        var refresh = command(active,"refresh",Map.of("scenarioPolicy","keep"));
        var id = refresh.commandId();
        denied(404,()->results.reconcile(session,turn,result,id));
        source.unknown = true;
        results.command(session,turn,result,refresh);
        assertEquals("unknown",waitFor(turn,refresh).state());
        var incorrect = new Command(id,refresh.expectedRev(),refresh.baseRef(),refresh.privacyEpoch(),
                "refresh",Map.of("scenarioPolicy","end"));
        db.update("INSERT INTO fixture_receipt VALUES(?,?)",id,json.writeValueAsString(incorrect));
        denied(409,()->results.reconcile(session,turn,result,id));
        db.update("UPDATE fixture_receipt SET receipt=? WHERE operation=?",json.writeValueAsString(refresh),id);
        db.update("UPDATE fixture_policy SET epoch=epoch+1 WHERE id=?",policy);
        assertEquals("unknown",results.reconcile(session,turn,result,id).state());
        assertEquals(1,source.reads.get());
        assertEquals(2,revisions());
    }

    @Test void keepShowsComparisonWithoutMovingTheScenarioBase() throws Exception {
        var initial = deliver(null);
        var active = deliver(change(initial));
        var request = command(active,"refresh",Map.of("scenarioPolicy","keep"));
        var turn = active.turnId();
        source.release.countDown();
        results.command(session,turn,result,request);
        assertEquals(2,waitFor(turn,request).rev());
        var view = results.read(session,turn,result,2);
        assertEquals(request.baseRef(),view.baseRef());
        assertEquals("scenario",view.link().status());
        assertTrue(view.summaryMarkdown().contains("已取得新快照"));
        assertEquals(2,revisions());
        var again = deliver(request);
        assertEquals(2,again.rev());
        assertEquals("scenario",again.status());
        assertEquals(2,revisions());
    }

    @Test void originCorrectionsAndFailedStepsNeverActivate() {
        var forged = draft(false);
        denied(404,()->stage(forged,null));
        journal.endTurn(forged.work().turnId(),"CANCELLED","CANCELLED_BY_USER");
        var stopped = draft(true);
        stage(stopped,null);
        completion.finish(stopped.work(),stopped.step(),"MODEL_SERVICE_UNAVAILABLE");
        var old = draft(true);
        stage(old,null);
        mapper.markSteer(old.work().turnId(),++sequence);
        assertEquals(Turn.StepFinish.STEERED,completion.finish(old.work(),old.step(),"STOP"));
        journal.endTurn(old.work().turnId(),"CANCELLED","CANCELLED_BY_USER");
        var changed = draft(true);
        stage(changed,null);
        db.update("UPDATE conversation_message SET text='changed' WHERE id=?",changed.user().id());
        completion.finish(changed.work(),changed.step(),"STOP");
        assertEquals(0,revisions());
        assertTrue(results.links(owner,conversation,null).isEmpty());
    }

    @Test void revokedReadsDoNotRevealObjectsAndSelectionIsConfined() {
        var link = deliver(null);
        var turn = link.turnId();
        var other = new ResultBindings.Session(UUID.randomUUID().toString(),"B",()->true);
        denied(404,()->results.read(other,turn,result,1));
        denied(404,()->results.read(session,UUID.randomUUID(),result,1));
        var detail = results.evidence(session,turn,result,1,"basis");
        assertEquals("合成来源",detail.text());
        denied(404,()->results.evidence(session,turn,result,1,"other"));
        var next = draft(true);
        var selected = new ResultLink.Selection(result,1,new ResultLink.Cell("weights","row1","baseWeight"));
        var user = next.user().id();
        denied(422,()->results.select(owner,conversation,user,
                new ResultLink.Selection(result,1,new ResultLink.Cell("weights","row1","hidden"))));
        tx.executeWithoutResult(ignored -> results.select(owner,conversation,user,selected));
        assertEquals(Optional.of(selected),results.selection(owner,conversation,user));
        var change = change(link);
        db.update("UPDATE fixture_policy SET revoked=true WHERE id=?",policy);
        assertTrue(results.active(owner,conversation).isEmpty());
        denied(404,()->results.read(session,turn,result,1));
        denied(404,()->results.read(session,turn,result,77));
        denied(404,()->results.command(session,turn,result,change));
        denied(404,()->results.selection(owner,conversation,user));
    }

    private void directory(UUID route, UUID target) {
        db.update("""
                INSERT INTO channel_connection(id,owner_id,account_id,own_username,enabled,version,cursor,
                    provider,model,application,label,selected,can_initiate)
                VALUES(?,?,?,'local',true,1,0,'fixture','test','fixture','fixture',true,true)
                """,route,owner,route.toString());
        db.update("INSERT INTO conversation(id,owner_id,entry,title,fixture_tools_allowed) VALUES(?,?,'EXTERNAL','test',false)",
                target,owner);
        db.update("""
                INSERT INTO channel_resource(owner_id,thread_id,conversation_id,title,kind,connection_id,available)
                VALUES(?,'test',?,'test','direct',?,true)
                """,owner,target,route);
    }

    @Test void selectingOneCellNeverGrantsDeliveryOfTheWholeResult() {
        deliver(null);
        var target = UUID.randomUUID();
        directory(UUID.randomUUID(),target);
        source.recipient = target;
        source.deliverable = true;
        var sharing = context.getBean(NoticeSharing.class);
        var proposal = draft(true,"propose_message");
        tx.executeWithoutResult(status -> {
            var user = proposal.user().id();
            results.select(owner,conversation,user,new ResultLink.Selection(result,1,
                    new ResultLink.Cell("weights","row1","baseWeight")));
            assertFalse(sharing.recipient(owner,conversation,user,target));
            assertTrue(sharing.prepare(owner,proposal.work().turnId(),proposal.operation(),target,
                    "{\"kind\":\"TEXT\",\"auto\":false}").isEmpty());
        });
    }

    @Test void protectedDeliveryPinsReviewedTextAndRechecksAuthorizationWithoutSending() {
        var link = deliver(null);
        var route = UUID.randomUUID();
        var target = UUID.randomUUID();
        directory(route,target);
        source.recipient = target;
        var text = results.output(session,link.turnId(),result,
                new Projection.Output(1,1,"sharePreview","text",target)).copyText();
        var sharing = context.getBean(NoticeSharing.class);
        var notices = context.getBean(NoticeMapper.class);
        var proposal = draft(true,"propose_message");
        var op = proposal.operation();
        var turn = proposal.work().turnId();
        var user = proposal.user().id();
        var options = "{\"kind\":\"TEXT\",\"auto\":false}";
        tx.executeWithoutResult(status -> {
            assertTrue(sharing.prepare(owner,turn,op,target,options).isEmpty());
            assertFalse(sharing.permits(owner,turn,op,target,"EXACT",text,options));
            results.select(owner,conversation,user,new ResultLink.Selection(result,1,null));
            assertFalse(sharing.recipient(owner,conversation,user,target));
            assertTrue(sharing.prepare(owner,turn,op,target,options).isEmpty());
            assertFalse(sharing.permits(owner,turn,op,target,"EXACT",text,options)); // Preview only.
            source.deliverable=true;
            assertTrue(sharing.recipient(owner,conversation,user,target));
            assertFalse(sharing.recipient("other",conversation,user,target));
            assertFalse(sharing.recipient(owner,conversation,user,UUID.randomUUID()));
            assertTrue(sharing.prepare(owner,turn,op,target,options.replace("false","true")).isEmpty());
            assertTrue(sharing.prepare(owner,turn,op,target,options.replace("TEXT","FILE")).isEmpty());
            assertTrue(sharing.prepare(owner,turn,op,target,options.replace("}",",\"mentions\":[]}")).isEmpty());
            assertTrue(sharing.prepare("other",turn,op,target,options).isEmpty());
            assertTrue(sharing.prepare(owner,turn,op,UUID.randomUUID(),options).isEmpty());
            assertTrue(sharing.prepare(owner,turn,UUID.randomUUID(),target,options).isEmpty());
            assertFalse(sharing.permits(owner,turn,op,target,"EXACT",null,options));
            assertFalse(sharing.permits(owner,turn,op,target,"EXACT",text,options)); // Caller text cannot create a pin.
            assertFalse(sharing.permits(owner,turn,op,target,"SEND",text,options));
            assertFalse(sharing.permits(owner,turn,op,target,"EXACT",text,options.replace("false","true")));
            assertFalse(sharing.permits(owner,turn,op,target,"EXACT",text,options.replace("TEXT","FILE")));
            assertFalse(sharing.permits(owner,turn,op,target,"EXACT",text+"extra",options));
            assertFalse(sharing.permits(owner,turn,op,UUID.randomUUID(),"EXACT",text,options));
            assertFalse(sharing.permits("other",turn,op,target,"EXACT",text,options));
            assertEquals(0,db.queryForObject("SELECT count(*) FROM conversation_result_command WHERE command_id=?",Integer.class,op));
            assertEquals(text,sharing.prepare(owner,turn,op,target,options).orElseThrow());
            assertEquals(text,sharing.prepare(owner,turn,op,target,options).orElseThrow());
            assertFalse(sharing.visible(owner,turn,op,target,"EXACT",text,options));
            assertFalse(sharing.permits(owner,turn,op,target,"EXACT",text+"extra",options));
            assertTrue(sharing.permits(owner,turn,op,target,"EXACT",text,options));
            assertEquals(1,notices.propose(op,owner,conversation,turn,user,null,null,target,"EXACT",text,options,false));
            mapper.settleTool(op,"SUCCEEDED",null,null).orElseThrow();
            completion.finish(proposal.work(),proposal.step(),"STOP");
        });
        var record = notices.find(owner,op).orElseThrow();
        assertEquals("REVIEW",record.state());
        assertTrue(notices.current(op,record.version()));
        assertTrue(sharing.visible(owner,turn,op,target,"EXACT",text,record.composition()));
        tx.executeWithoutResult(status -> {
            assertTrue(sharing.prepare(owner,turn,op,target,options).isEmpty());
            assertTrue(sharing.permits(owner,turn,op,target,"EXACT",text,record.composition()));
            assertEquals(1,notices.approveDispatch(op,record.version()));
            assertTrue(sharing.permits(owner,turn,op,target,"EXACT",text,options));
            source.deliverable=false;
            assertFalse(sharing.recipient(owner,conversation,user,target));
            assertFalse(sharing.permits(owner,turn,op,target,"EXACT",text,options));
            assertFalse(sharing.visible(owner,turn,op,target,"EXACT",text,record.composition()));
            source.deliverable=true;
            assertTrue(sharing.permits(owner,turn,op,target,"EXACT",text,options));
            db.update("UPDATE fixture_policy SET epoch=epoch+1 WHERE id=?",policy);
            assertFalse(sharing.permits(owner,turn,op,target,"EXACT",text,options));
            assertEquals(1,notices.cancel(op,record.version()+1));
        });
        assertFalse(sharing.visible(owner,turn,op,target,"EXACT",text,record.composition()));
        var fingerprint = db.queryForObject("SELECT fingerprint FROM conversation_result_command WHERE command_id=?",
                String.class,op);
        assertTrue(fingerprint.matches("[0-9a-f]{64}:[0-9a-f]{64}"));
        assertNull(db.queryForObject("SELECT dispatch_payload FROM conversation_notice WHERE id=?",String.class,op));
    }

    @Test void directoryReturnsOnlyAuthorizedTargetsForTheExactOwnerAndRevision() {
        var turn = deliver(null).turnId();
        var route = UUID.randomUUID();
        var target = UUID.randomUUID();
        var group = UUID.randomUUID();
        directory(route,target);
        db.update("INSERT INTO conversation(id,owner_id,entry,title,fixture_tools_allowed) VALUES(?,?,'EXTERNAL','other',false)",
                group,owner);
        db.update("""
                INSERT INTO channel_resource(owner_id,thread_id,conversation_id,title,kind,connection_id,available)
                VALUES(?,'private-route',?,'group title','group',?,true)
                """,owner,group,route);
        assertTrue(results.recipients(session,turn,result,1).isEmpty());
        source.recipient = target;
        var list = results.recipients(session,turn,result,1);
        assertEquals(List.of(new Projection.Recipient(target,"direct","test")),list);
        assertEquals(Set.of("id","kind","title"),json.valueToTree(list.getFirst()).propertyNames());
        assertFalse(json.writeValueAsString(list).contains("group title"));
        // A paired owner reply address has a separate ingress policy. A Web proposal cannot use it.
        db.update("INSERT INTO channel_owner_link(owner_id,connection_id,thread_id,subject_id) VALUES(?,?,'test','owner')",
                owner,route);
        assertTrue(results.recipients(session,turn,result,1).isEmpty());
        denied(404,()->results.output(session,turn,result,new Projection.Output(1,1,"sharePreview","text",target)));
        source.recipient = group;
        assertEquals(List.of(new Projection.Recipient(group,"group","group title")),results.recipients(session,turn,result,1));
        denied(404,()->results.output(session,turn,result,new Projection.Output(1,1,"sharePreview","text",target)));
        denied(409,()->results.recipients(session,turn,result,2));
        denied(404,()->results.recipients(new ResultBindings.Session("other","B",()->true),turn,result,1));
        denied(401,()->results.recipients(new ResultBindings.Session(owner,"B",()->false),turn,result,1));
        source.deniedPurpose = "display";
        denied(404,()->results.recipients(session,turn,result,1));
        denied(404,()->results.output(session,turn,result,new Projection.Output(1,1,"sharePreview","text",group)));
        source.deniedPurpose = null;
        db.update("UPDATE channel_connection SET can_initiate=false WHERE id=?",route);
        assertTrue(results.recipients(session,turn,result,1).isEmpty());
        denied(404,()->results.output(session,turn,result,new Projection.Output(1,1,"sharePreview","text",group)));
    }

    @Test void sharingRequiresBothCurrentDirectoryAndSpecificSourcePermission() {
        var link = deliver(null);
        var target = UUID.randomUUID();
        var route = UUID.randomUUID();
        var output = new Projection.Output(1,1,"sharePreview","text",target);
        Runnable share = () -> results.output(session,link.turnId(),result,output);
        source.recipient = target;
        denied(404,share); // Knowing a UUID cannot manufacture a directory entry.
        directory(route,target);
        source.recipient = null;
        denied(404,share); // The directory alone is insufficient.
        source.recipient = target;
        var text = results.output(session,link.turnId(),result,output).copyText();
        assertTrue(text.contains("金额已隐藏"));
        assertFalse(text.contains(target.toString()));
        source.duringPreview = () -> source.recipient = null;
        denied(404,share);
        source.recipient = target;
        source.duringPreview = () -> db.update("UPDATE channel_connection SET version=version+1 WHERE id=?",route);
        denied(404,share);
        source.duringPreview = null;
        db.update("UPDATE channel_resource SET available=false WHERE conversation_id=?",target);
        denied(404,share);
        assertEquals(0,db.queryForObject("SELECT count(*) FROM conversation_notice WHERE target=?",Integer.class,target));
    }

    @Test void batchCheckCannotRenewARevealedProjectionAfterTheGrantExpires() {
        var base = deliver(null);
        var turn = base.turnId();
        var command = command(base,"reveal",Map.of());
        results.command(session,turn,result,command);
        var open = results.read(session,turn,result,1).link();
        assertNotEquals(base.rightsEpoch(),open.rightsEpoch());
        var check = new ResultLink.Check(result,1,base.messageId(),base.messageRevision(),1,open.rightsEpoch());
        assertEquals(open.rightsEpoch(),results.check(session,conversation,List.of(check)).getFirst().rightsEpoch());
        db.update("UPDATE fixture_policy SET device=NULL WHERE id=?",policy);
        var closed = results.check(session,conversation,List.of(check)).getFirst();
        assertEquals(open.privacyEpoch(),closed.privacyEpoch());
        assertEquals(base.rightsEpoch(),closed.rightsEpoch());
        assertTrue(results.read(session,turn,result,1).hidden());
    }

    @Test void alreadyHiddenDeviceCanRevokeAnotherDevicesActiveGrantWithoutSeeingItsContents() {
        var link = deliver(null);
        var turn = link.turnId();
        var other = new ResultBindings.Session(owner,"browser-B",()->true);
        var reveal = command(link,"reveal",Map.of());
        results.command(session,turn,result,reveal);
        assertFalse(results.read(session,turn,result,1).hidden());
        var hidden = results.read(other,turn,result,1);
        assertTrue(hidden.hidden());
        assertTrue(hidden.controls().stream().anyMatch(c -> c.id().equals("hide") && c.enabled()));
        var hide = new Command(UUID.randomUUID(),1,hidden.baseRef(),hidden.link().privacyEpoch(),"hide",Map.of());
        var receipt = results.command(other,turn,result,hide);
        assertEquals("succeeded",receipt.state());
        assertEquals(receipt,results.command(other,turn,result,hide));
        results.command(session,turn,result,reveal);
        for (var device : List.of(session,other)) {
            var view = results.read(device,turn,result,1);
            assertTrue(view.hidden());
            assertEquals(2,view.link().privacyEpoch());
            assertFalse(json.writeValueAsString(view).contains("仅本机可见"));
            var copy = results.output(device,turn,result,new Projection.Output(1,2,"copy","text",null));
            assertTrue(copy.copyText().contains("金额已隐藏"));
            assertFalse(copy.copyText().contains("仅本机可见"));
        }
    }

    @Test void deviceGrantIsShortLivedAndOldHideWins() {
        var base = deliver(null);
        var a = base.turnId();
        var b = new ResultBindings.Session(owner,"browser-B",()->true);
        var reveal = command(base,"reveal",Map.of());
        var hide = command(base,"hide",Map.of());
        results.command(session,a,result,reveal);
        assertFalse(results.read(session,a,result,1).hidden());
        assertTrue(results.read(b,a,result,1).hidden());
        var live = deliver(change(base));
        assertTrue(results.read(session,a,result,1).hidden());
        results.command(b,a,result,hide);
        var after = results.read(session,live.turnId(),result,live.rev());
        assertTrue(after.hidden());
        assertEquals(2,after.link().privacyEpoch());
        results.command(session,a,result,reveal);
        assertTrue(results.read(session,live.turnId(),result,live.rev()).hidden());
        denied(409,()->results.output(session,a,result,new Projection.Output(1,1,"copy","text",null)));
        denied(404,()->results.output(session,a,result,new Projection.Output(1,2,"sharePreview","text",UUID.randomUUID())));
        var copy = results.output(session,a,result,new Projection.Output(1,2,"export","markdown",null));
        assertFalse(copy.copyText().contains("forbidden-copy"));
        assertFalse(copy.copyText().contains(result.toString()));
        assertTrue(copy.copyText().contains("47"));
        var check = new ResultLink.Check(result,1,base.messageId(),base.messageRevision(),1,"v1");
        assertEquals(2,results.check(session,conversation,List.of(check)).getFirst().privacyEpoch());
        db.update("UPDATE conversation_message SET text='changed' WHERE id=?",base.messageId());
        denied(404,()->results.read(session,a,result,1));
        assertTrue(results.check(session,conversation,List.of(check)).isEmpty());
        db.update("UPDATE conversation SET fixture_tools_version=2 WHERE id=?",conversation);
        assertTrue(results.links(owner,conversation,null).isEmpty());
    }
}
