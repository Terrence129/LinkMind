package com.linkmind.finance.research;

import com.linkmind.agent.tool.AgentTool;
import com.linkmind.agent.context.RequestContext;
import com.linkmind.agent.context.GuardedWindow;
import com.linkmind.agent.tool.ToolRegistry;
import com.linkmind.conversation.RuntimeSettings;
import com.linkmind.model.ModelClient;
import com.linkmind.model.ModelFailure;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.ConversationSchema;
import com.linkmind.conversation.context.ConversationContext;
import com.linkmind.conversation.result.*;
import com.linkmind.conversation.notice.NoticeMapper;
import com.linkmind.conversation.notice.NoticeSharing;
import com.linkmind.conversation.result.ResultProvider.ReaderContext;
import com.linkmind.conversation.result.ResultProvider.ResultRef;
import com.linkmind.conversation.turn.TurnJournal;
import com.linkmind.conversation.turn.TurnCompletion;
import com.linkmind.finance.result.FinanceResult;
import com.linkmind.memory.PersonalContext;
import com.linkmind.conversation.assistant.OriginMapper;
import com.linkmind.conversation.session.Session;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.finance.calculation.CalcInput;
import com.linkmind.finance.calculation.Operand;
import com.linkmind.finance.data.evidence.*;
import com.linkmind.finance.data.instrument.Subject;
import com.linkmind.finance.data.source.*;
import com.linkmind.finance.data.source.Access.Purpose;
import com.linkmind.finance.research.Research.*;
import com.linkmind.memory.dreaming.DreamingJobs;
import com.linkmind.memory.dreaming.DreamingJobsMapper;
import com.linkmind.model.ModelCatalog;
import com.linkmind.model.ModelDisclosure;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="LINKMIND_MEMORY_DATABASE_TESTS", matches="1")
@EnabledIfEnvironmentVariable(named="LINKMIND_MEMORY_TEST_SCHEMA", matches="memory_test_[a-f0-9]{32}")
@EnabledIfEnvironmentVariable(named="LINKMIND_DB_PORT", matches="(?!5432$)[1-9][0-9]{3,4}")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ResearchDatabaseTest {
    private final String namespace = "memory_test_" + UUID.randomUUID().toString().replace("-","");
    private final ObjectMapper json = new ObjectMapper();
    private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
    private final Instant asOf = Instant.parse("2024-03-10T00:00:00Z");
    private final Instant expires = Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.SECONDS);
    private final UUID issuer = UUID.randomUUID();
    private JdbcTemplate db;
    private ConversationMapper mapper;
    private ResearchMapper research;
    private SourceRights rights;
    private EvidenceStore filings;
    private ResearchArchive archive;
    private TransactionTemplate tx;
    private Session.Message user, reply;
    private ResearchResults results;
    private ResultBindings bindings;
    private AgentTool.Scope scope;
    private TurnJournal journal;
    private Turn turn;
    private int proposals;

    @BeforeAll void connect() throws ClassNotFoundException {
        var env = System.getenv();
        var ds = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:" + env.get("LINKMIND_DB_PORT")
                + "/linkmind_demo?currentSchema=" + namespace, env.getOrDefault("LINKMIND_DB_USER", System.getProperty("user.name")),
                env.getOrDefault("LINKMIND_DB_PASSWORD",""));
        db = new JdbcTemplate(ds);
        db.execute("CREATE SCHEMA " + namespace);
        context.register(ConversationSchema.class);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        context.registerBean(DataSource.class, () -> ds);
        context.registerBean(ObjectMapper.class,() -> json);
        context.registerBean(TransactionTemplate.class,() -> tx);
        context.registerBean(SourceRights.class,() -> new SourceRights(context.getBean(RightsMapper.class),json));
        context.register(ResearchContext.class,ResearchEvidence.class,ResearchArchive.class,ResearchResults.class,
                ResearchSharing.class,ResultBindings.class,Class.forName("com.linkmind.conversation.result.ResultSharing"));
        context.scan("com.linkmind.persistence");
        context.refresh();
        // A premature scheduler invocation must not touch the still-empty schema.
        context.getBean(ResearchArchive.class).purgeExpired();
        var schema = context.getBean(ConversationSchema.class);
        assertFalse(schema.isReady());
        schema.ensureReady();
        mapper = context.getBean(ConversationMapper.class);
        research = context.getBean(ResearchMapper.class);
        rights = context.getBean(SourceRights.class);
        filings = new EvidenceStore(context.getBean(EvidenceMapper.class), rights, json, tx);
        archive = context.getBean(ResearchArchive.class);
        results = context.getBean(ResearchResults.class);
        bindings = context.getBean(ResultBindings.class);
        journal = new TurnJournal(mapper,json,context.getBean(ChannelMapper.class),null,60,
                context.getBeanProvider(TurnJournal.ProtectedTool.class).stream().toList());
    }

    @AfterAll void close() {
        context.close();
        if (db != null) db.execute("DROP SCHEMA IF EXISTS " + namespace + " CASCADE");
    }

    @BeforeEach void start() {
        turn = new Turn(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID().toString(),
                new ModelCatalog.Choice("fixture", "snapshot"),
                new ModelCatalog.Settings("http://127.0.0.1:1/model", 10,
                        ModelCatalog.Protocol.DEEPSEEK_CHAT, false, 5, 60), null);
        db.update("INSERT INTO conversation(id,owner_id,entry,title) VALUES(?,?,'CHAT','test')",
                turn.conversationId(), turn.owner());
        begin(1);
    }

    private void begin(int first) {
        proposals = 0;
        db.update("""
                INSERT INTO conversation_turn(id,conversation_id,entry,first_sequence,provider,model,configuration,state,worker_until)
                VALUES(?,?,'CHAT',?,'fixture','snapshot','{}','RUNNING',now()+interval '1 hour')
                """, turn.turnId(), turn.conversationId(),first);
        user = mapper.insertMessage(UUID.randomUUID(),turn.conversationId(),turn.turnId(),first,"user",UUID.randomUUID(),"我认为仍需核实预付。");
        db.update("INSERT INTO conversation_web_input(owner_id,conversation_id,message_id,revision,assistant_generation) VALUES(?,?,?,?,1)",
                turn.owner(),turn.conversationId(),user.id(),user.revision());
        scope = new AgentTool.Scope(turn,"CHAT",1,false,true,false);
        reply = mapper.insertMessage(UUID.randomUUID(),turn.conversationId(),turn.turnId(),first+1,"assistant",null,"");
        db.update("UPDATE conversation SET last_sequence=? WHERE id=?",first+1,turn.conversationId());
        mapper.insertModelCall(new ConversationMapper.ModelCall(turn.turnId(),"INITIAL",first,json.writeValueAsString(List.of(user.id())),
                reply.id(),"[]","[]","[]",null,10,1,null,null));
        mapper.acceptInput(turn.turnId(),1,1);
    }

    private UUID proposal(String name) {
        UUID op = UUID.randomUUID();
        mapper.insertTools(List.of(new ConversationMapper.ToolRow(turn.conversationId(),op,turn.turnId(),1,
                proposals++,"call"+proposals,name,1,1,"digest","PROPOSED",null,null)));
        return op;
    }

    private Claim missing(String text) {
        return new Claim(UUID.randomUUID(), Kind.unknown, text, Author.assistant, null, State.insufficient,
                List.of(new Claim.Evidence(Role.gap,null,null,"缺少账龄明细")),List.of(),null,null,null,null);
    }

    private ResearchArchive.Edit edit(UUID id, int expected, List<Claim> claims) {
        return new ResearchArchive.Edit(id,expected,"合成公司",asOf,KnowledgeView.SYSTEM,
                ResearchMethod.cash,"核对回款",claims);
    }

    private ResearchArchive.Page read(Change change) {
        return archive.page(turn.owner(),change.researchId(),change.rev(),null,Purpose.DISPLAY).orElseThrow();
    }

    private Turn.Step step() {
        var audience = new ConversationContext.Snapshot(scope,List.of(),PersonalContext.EMPTY,null);
        return new Turn.Step(1,1,user.sequence(),List.of(user),reply,Turn.Inputs.EMPTY,List.of(),List.of(),
                Map.of(),Map.of(),List.of(),audience);
    }

    private void complete(String reason) {
        var completion = new TurnCompletion(new DreamingJobs(null,json,false),mapper,null,null,journal.channel(),
                journal,null,tx,bindings);
        completion.finish(turn,step(),reason);
    }

    private UUID propose(String plan) {
        var args = json.readTree("""
                {"expectedHead":0,"subject":"合成公司","asOf":"2024-03-10T00:00:00Z","view":"system",
                 "method":"cash","change":"核对回款","claims":[{"kind":"unknown","text":"缺少账龄明细",
                 "evidence":[{"role":"gap","gap":"待调阅原件"}]}]}
                """).deepCopy();
        if (plan != null) ((tools.jackson.databind.node.ObjectNode)args).put("plan",plan);
        var op = proposal("save_research");
        new ResearchTools(null,archive,research,results,bindings,null,null,null,json).propose(scope,archive.origin(turn,op),args);
        journal.settle(mapper.findTool(turn.turnId(),"call1").orElseThrow(),
                new AgentTool.Outcome("SUCCEEDED",null,json.createObjectNode().put("probe","must-not-land")));
        assertNull(mapper.findTool(turn.turnId(),"call1").orElseThrow().receipt());
        assertTrue(research.written(turn.owner(),op).isEmpty());
        return op;
    }

    @Test void onlyOnTerminalStopAndTrustedProjectionPlan() {
        var op = propose("""
                {"root":"one","nodes":[{"id":"one","kind":"table","dataset":"claims","label":"kind",
                  "columns":["finding","state"]}]}
                """);
        complete("STOP");
        var link = bindings.active(turn.owner(),turn.conversationId()).getFirst();
        var ref = new ResultRef(turn.owner(),turn.conversationId(),link.resultId(),1,null);
        var display = new ReaderContext("display",null,null,false);
        var view = results.project(ref,display,link);
        var draft = research.head(turn.owner(),view.research().researchId()).orElseThrow();
        assertEquals(draft.draftUntil(),link.expiresAt().toInstant());
        assertEquals(research.written(turn.owner(),op).orElseThrow().researchId(),view.research().researchId());
        assertEquals(1,view.research().expectedHead());
        assertNotNull(ResultPlan.validate(json.writeValueAsString(view.plan()),view));
        assertEquals(List.of("save","deleteResearch"),view.controls().stream().map(Projection.Control::id).toList());
        assertEquals("缺少账龄明细",view.datasets().get("claims").rows().getFirst().cells().get("finding"));
        assertTrue(results.evidence(ref,display,"basis1").orElseThrow().text().contains("待调阅原件"));
        assertTrue(results.access(ref,new ReaderContext("sharePreview",UUID.randomUUID(),null,false)).isEmpty());
        assertTrue(results.access(new ResultRef(turn.owner(),UUID.randomUUID(),link.resultId(),1,null),display).isEmpty());
        var stored = context.getBean(FinanceResult.class).read(turn.owner(),link.resultId(),1,results.name()).orElseThrow();
        assertFalse(stored.payload().contains("账龄"));
        var command = Map.of("researchId",view.research().researchId().toString(),"expectedHead","1");
        var before = link.rightsEpoch();
        tx.executeWithoutResult(s -> results.execute(ref,new Command(UUID.randomUUID(),1,link.resultId(),0,"save",command),
                new ReaderContext("save",null,null,true)));
        var fresh = bindings.active(turn.owner(),turn.conversationId()).getFirst();
        assertNotEquals(before,fresh.rightsEpoch());
        assertTrue(fresh.expiresAt().isAfter(link.expiresAt()));
        assertEquals(List.of("deleteResearch"),results.project(ref,display,fresh).controls().stream().map(Projection.Control::id).toList());
        tx.executeWithoutResult(s -> results.execute(ref,new Command(UUID.randomUUID(),1,link.resultId(),0,"deleteResearch",command),
                new ReaderContext("deleteResearch",null,null,true)));
        assertTrue(bindings.active(turn.owner(),turn.conversationId()).isEmpty());
        assertTrue(results.access(ref,display).isEmpty());
        assertTrue(context.getBean(FinanceResult.class).read(turn.owner(),link.resultId(),1,results.name()).isEmpty());
    }

    @Test void rejectedPlanNeverStoredAndLostResultCannotRevealClaimText() {
        propose("{\"root\":\"one\",\"nodes\":[{\"id\":\"one\",\"kind\":\"html\",\"data\":\"INJECTED\"}]}");
        complete("STOP");
        var link = bindings.active(turn.owner(),turn.conversationId()).getFirst();
        var stored = context.getBean(FinanceResult.class).read(turn.owner(),link.resultId(),1,results.name()).orElseThrow();
        assertFalse(stored.payload().contains("INJECTED"));
        db.update("UPDATE finance_research SET draft_until=now()-interval '1 second' WHERE owner_id=?",turn.owner());
        assertTrue(bindings.active(turn.owner(),turn.conversationId()).isEmpty());
        archive.purgeExpired();
        assertTrue(context.getBean(FinanceResult.class).read(turn.owner(),link.resultId(),1,results.name()).isEmpty());
        assertEquals(0,db.queryForObject("SELECT count(*) FROM finance_revision WHERE owner_id=?",Integer.class,turn.owner()));
    }

    @Test void failedGenerationDiscardsProposal() {
        var op = propose(null);
        complete("MODEL_SERVICE_UNAVAILABLE");
        assertTrue(research.written(turn.owner(),op).isEmpty());
        assertTrue(bindings.active(turn.owner(),turn.conversationId()).isEmpty());
    }

    @Test void onlyOriginalWebInputsAndExactAuthorship() {
        UUID op = proposal("save_research");
        var quote = new Claim.Quotation(user.id(), user.revision());
        var spoof = new Claim(UUID.randomUUID(),Kind.hypothesis,"模型推测",Author.user,"两年",State.untested,
                List.of(new Claim.Evidence(Role.gap,null,null,"未披露")),List.of("预付款增加"),null,"预付未变",null,quote);
        assertThrows(IllegalArgumentException.class, () -> archive.append(turn,op,edit(null,0,List.of(spoof))));
        db.update("DELETE FROM conversation_web_input WHERE message_id=?", user.id());
        assertThrows(IllegalArgumentException.class, () -> archive.append(turn,op,edit(null,0,List.of(missing("缺资料")))));
        assertTrue(research.written(turn.owner(),op).isEmpty());
    }

    @Test void saveAppendCasConflictReadAtAndDeletion() throws Exception {
        UUID op = proposal("save_research");
        var request = edit(null,0,List.of(missing("初次核查")));
        var first = archive.append(turn,op,request);
        assertEquals("draft", first.state());
        assertEquals(first, archive.append(turn,op,request));
        var revision = new Rev(first.researchId(),1);
        assertFalse(archive.active(turn.owner(), turn.conversationId(),revision));
        var then = read(first).edition().capturedAt();
        assertTrue(archive.page(turn.owner(),first.researchId(),null,then.minusMillis(1),Purpose.DISPLAY).isEmpty());
        assertTrue(archive.command(turn.owner(),turn.conversationId(),revision,"save"));
        assertTrue(archive.active(turn.owner(),turn.conversationId(),revision));
        assertFalse(archive.active("another",turn.conversationId(),revision));
        assertFalse(archive.active(turn.owner(),UUID.randomUUID(),revision));
        var secondOp = proposal("save_research");
        var thirdOp = proposal("save_research");
        var barrier = new CyclicBarrier(2);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var writes = List.of(secondOp,thirdOp).stream().map(id -> executor.submit(() -> {
                barrier.await(8,TimeUnit.SECONDS);
                return archive.append(turn,id,edit(first.researchId(),1,List.of(missing("修订"+id))));
            })).toList();
            var a = writes.getFirst().get(12,TimeUnit.SECONDS);
            var b = writes.getLast().get(12,TimeUnit.SECONDS);
            assertEquals(Set.of("saved","conflict"),Set.of(a.state(),b.state()));
            assertEquals(2, a.rev());
            assertEquals(Set.copyOf(a.changedClaimIds()),Set.copyOf(b.changedClaimIds()));
        }
        assertEquals(1,archive.page(turn.owner(),first.researchId(),null,then,Purpose.DISPLAY).orElseThrow().edition().rev());
        assertFalse(archive.command(turn.owner(),turn.conversationId(),revision,"deleteResearch"));
        assertTrue(archive.command(turn.owner(),turn.conversationId(),new Rev(first.researchId(),2),"deleteResearch"));
        assertFalse(archive.active(turn.owner(),turn.conversationId(),revision));
        assertTrue(research.edition(turn.owner(),first.researchId(),1,null).isEmpty());
        assertEquals(0,db.queryForObject("SELECT count(*) FROM finance_evidence WHERE owner_id=?",Integer.class,turn.owner()));
    }

    private UUID issue() { return issue(null); }

    private UUID issue(String destination) { return issue(destination,null,Set.of()); }

    private UUID issue(String destination, String audience, Set<Purpose> approval) {
        var policy = new EnumMap<Purpose,Map<String, SourceRights.Decision>>(Purpose.class);
        for (var p : List.of(Purpose.READ,Purpose.DISPLAY,Purpose.RETAIN,Purpose.RETAIN_IDENTIFIER,
                Purpose.RETAIN_RAW,Purpose.RETAIN_DERIVED,Purpose.REPLAY,Purpose.CALCULATE,Purpose.OBSERVE))
            policy.put(p,Map.of(Access.OWNER_WEB,SourceRights.Decision.ALLOW));
        if (destination != null) policy.put(Purpose.MODEL,Map.of(destination,SourceRights.Decision.ALLOW));
        for (var purpose : approval) {
            var grants = new HashMap<>(policy.getOrDefault(purpose,Map.of()));
            grants.put(audience,SourceRights.Decision.ALLOW);
            policy.put(purpose,grants);
        }
        var terms = new SourceRights.Policy(Set.of("operatingCash"),policy,"test","synthetic",0L,
                "fixture",5,2,10,0,1_000_000_000L);
        var id = UUID.randomUUID();
        rights.db().insert(new RightsMapper.Grant(turn.owner(),id,1,"synthetic","REST","CN","filing","local","test",
                null,null,asOf.minusSeconds(86400),expires,json.writeValueAsString(terms)));
        return id;
    }

    private Fact record(UUID grant, int month, String amount, String comparable) {
        var start = LocalDate.of(2023,1,1);
        var end = start.plusMonths(month).minusDays(1);
        var instant = asOf.minusSeconds(60);
        var fact = new Fact(new FactRef(UUID.randomUUID(),1,"operatingCash","v1"),
                new Subject(issuer,null,null,null,end),"CN","operatingCash","GAAP","1","consolidated",
                "group",comparable,Map.of(),new Fact.Period(start,end,"ytd",2023,null,null,null,
                "Asia/Shanghai",null,null),amount,amount,null,"money","CNY","1","signed",0,List.of(),
                new InformationTime(instant,null,"Asia/Shanghai",instant,instant,instant,false,null),
                new Fact.Provenance("synthetic",UUID.randomUUID().toString(),"1","p3/table2/r1",null,null,"1",null),
                Quality.available(),grant,1,expires,null,List.of(),List.of());
        assertTrue(filings.record(turn.owner(),List.of(fact)));
        return fact;
    }

    private UUID directory(UUID route) {
        var target = UUID.randomUUID();
        db.update("""
                INSERT INTO channel_connection(id,owner_id,account_id,own_username,enabled,version,cursor,
                    provider,model,application,label,selected,can_initiate)
                VALUES(?,?,?,'local',true,1,0,'fixture','test','fixture','fixture',true,true)
                """,route,turn.owner(),route.toString());
        db.update("INSERT INTO conversation(id,owner_id,entry,title,fixture_tools_allowed) VALUES(?,?,'EXTERNAL','test',false)",
                target,turn.owner());
        db.update("""
                INSERT INTO channel_resource(owner_id,thread_id,conversation_id,title,kind,connection_id,available)
                VALUES(?,'test',?,'test','direct',?,true)
                """,turn.owner(),target,route);
        return target;
    }

    private ResultRef bindPublicFact(UUID target, UUID grant) {
        var fact = record(grant,3,"86123","group1");
        var claim = new Claim(UUID.randomUUID(),Kind.fact,null,Author.system,null,State.supported,
                List.of(new Claim.Evidence(Role.support,fact.ref(),null,null)),List.of(),null,null,null,null);
        var op = proposal("save_research");
        var origin = archive.origin(turn,op);
        var result = UUID.randomUUID();
        var edit = edit(null,0,List.of(claim,missing("private-note-777777")));
        bindings.stage(turn.owner(),turn.conversationId(),turn.turnId(),op,results.name(),result,null,null,() -> {
            var change = archive.append(turn,op,edit);
            var rev = new Rev(change.researchId(),change.rev());
            results.append(origin,result,new ResearchResults.Target(rev,null,null),null);
        });
        journal.settle(mapper.findTool(turn.turnId(),"call1").orElseThrow(),new AgentTool.Outcome("SUCCEEDED",null,null));
        complete("STOP");
        var ref = new ResultRef(turn.owner(),turn.conversationId(),result,1,null);
        assertTrue(results.access(ref,new ReaderContext("sharePreview",target,null,false)).isEmpty());
        var row = research.written(turn.owner(),op).orElseThrow();
        assertTrue(archive.command(turn.owner(),turn.conversationId(),new Rev(row.researchId(),row.rev()),"save"));
        return ref;
    }

    @Test void namedPreviewDoesNotImplyPermissionToRetainNoticeOrDigest() {
        var route = UUID.randomUUID();
        var target = directory(route);
        var destination = results.sharing().destination(turn.owner(),target).orElseThrow();
        var identity = json.writeValueAsString(List.of("research",target,route,1,route.toString(),"test","direct"));
        assertEquals("direct:"+com.linkmind.Sha256.hex(identity),destination);
        var grant = issue(null,destination,Set.of(Purpose.SHARE,Purpose.RETAIN,Purpose.RETAIN_RAW));
        var ref = bindPublicFact(target,grant);
        var preview = new ReaderContext("sharePreview",target,null,false);
        var delivery = new ReaderContext("share",target,null,true);
        assertTrue(results.access(ref,preview).isPresent());
        var display = new ReaderContext("display",null,null,false);
        assertEquals(expires,results.access(ref,display).orElseThrow().expiresAt().toInstant());
        assertEquals(expires,bindings.active(turn.owner(),turn.conversationId()).getFirst().expiresAt().toInstant());
        tx.executeWithoutResult(s -> assertTrue(results.deliveryAccess(ref,delivery).isEmpty()));
        db.update("UPDATE channel_resource SET kind='group' WHERE conversation_id=?",target);
        assertTrue(results.access(ref,preview).isEmpty());
        db.update("UPDATE channel_resource SET kind='direct' WHERE conversation_id=?",target);
        assertTrue(results.access(ref,preview).isPresent());
        db.update("UPDATE channel_connection SET version=version+1 WHERE id=?",route);
        assertTrue(results.access(ref,preview).isEmpty());
    }

    @Test void derivedOnlyRecipientCannotRetainDirectValues() {
        var target = directory(UUID.randomUUID());
        var destination = results.sharing().destination(turn.owner(),target).orElseThrow();
        var grant = issue(null,destination,Set.of(Purpose.SHARE,Purpose.RETAIN,Purpose.RETAIN_DERIVED,Purpose.RETAIN_DIGEST));
        var ref = bindPublicFact(target,grant);
        var delivery = new ReaderContext("share",target,null,true);
        tx.executeWithoutResult(s -> assertTrue(results.deliveryAccess(ref,delivery).isEmpty()));
    }

    @Test void namedProjectionBindsExactReviewedTextAndRevocationStopsDeliveryWithoutSending() {
        var target = directory(UUID.randomUUID());
        var owner = turn.owner();
        var conversation = turn.conversationId();
        var destination = results.sharing().destination(owner,target).orElseThrow();
        var grant = issue(null,destination,Set.of(Purpose.SHARE,Purpose.RETAIN,Purpose.RETAIN_RAW,Purpose.RETAIN_DIGEST));
        var ref = bindPublicFact(target,grant);
        var preview = new ReaderContext("sharePreview",target,null,false);
        var link = bindings.active(owner,conversation).getFirst();
        assertTrue(results.access(ref,new ReaderContext("sharePreview",target,"device",false)).isEmpty());
        assertTrue(results.access(ref,new ReaderContext("sharePreview",target,null,true)).isEmpty());
        var view = results.project(ref,preview,link);
        assertTrue(view.evidence().isEmpty());
        assertTrue(view.controls().isEmpty());
        assertNull(view.research());
        assertNull(view.plan());
        assertTrue(results.evidence(ref,preview,"basis1").isEmpty());
        assertFalse(json.writeValueAsString(view).contains("777777"));
        assertTrue(results.access(ref,new ReaderContext("share",target,null,false)).isEmpty());
        assertTrue(results.deliveryAccess(ref,new ReaderContext("share",target,null,true)).isEmpty());
        var text = "公开财务记录\n2024-03-10T00:00Z · 按当时公开资料 · synthetic\n\n"
                +"指标  期间  口径  数值  单位  \noperatingCash  2023-01-01 至 2023-03-31  consolidated ytd  86123  CNY money";
        var sharing = context.getBean(NoticeSharing.class);
        var notices = context.getBean(NoticeMapper.class);
        var work = UUID.randomUUID();
        turn = new Turn(work,conversation,owner,turn.choice(),turn.settings(),null);
        begin(3);
        var boundary = context.getBean(ResearchContext.class);
        assertFalse(boundary.available(scope,"propose_message"));
        var op = proposal("propose_message");
        var options = "{\"kind\":\"TEXT\",\"auto\":false}";
        tx.executeWithoutResult(status -> {
            assertFalse(sharing.permits(owner,work,op,target,"EXACT",text,options));
            bindings.select(owner,conversation,user.id(),new ResultLink.Selection(link.resultId(),1,null));
            assertTrue(notices.usesResult(owner,work,op));
            assertTrue(boundary.available(scope,"propose_message"));
            assertTrue(boundary.available(scope,"find_conversations"));
            assertFalse(boundary.available(scope,"propose_channel_action"));
            assertFalse(boundary.available(new AgentTool.Scope(turn,"CHAT",1,true,true,false),"propose_message"));
            assertFalse(sharing.permits(owner,work,op,target,"EXACT",text+"私有附言",options));
            assertFalse(sharing.permits(owner,work,op,target,"SEND",text,options));
            assertFalse(sharing.permits(owner,work,op,target,"EXACT",text,options.replace("false","true")));
            assertFalse(sharing.permits(owner,work,op,UUID.randomUUID(),"EXACT",text,options));
            assertEquals(text,sharing.prepare(owner,work,op,target,options).orElseThrow());
            assertEquals(1,notices.propose(op,owner,conversation,work,user.id(),null,null,target,"EXACT",text,options,false));
            mapper.settleTool(op,"SUCCEEDED",null,null).orElseThrow();
            complete("STOP");
        });
        var review = notices.find(owner,op).orElseThrow();
        assertEquals("REVIEW",review.state());
        assertEquals("分享草稿已提交本人审核，尚未发送。",boundary.summary(step()));
        assertTrue(sharing.visible(owner,work,op,target,"EXACT",text,review.composition()));
        tx.executeWithoutResult(s -> {
            assertTrue(sharing.permits(owner,work,op,target,"EXACT",text,review.composition()));
            assertEquals(1,notices.approveDispatch(op,review.version()));
            assertTrue(sharing.permits(owner,work,op,target,"EXACT",text,review.composition()));
        });
        assertTrue(rights.revoke(owner,grant,1));
        assertTrue(results.access(ref,preview).isEmpty());
        tx.executeWithoutResult(s -> assertFalse(sharing.permits(owner,work,op,target,"EXACT",text,review.composition())));
        assertFalse(sharing.visible(owner,work,op,target,"EXACT",text,review.composition()));
        assertEquals(1,notices.cancel(op,review.version()+1));
        assertNull(db.queryForObject("SELECT dispatch_payload FROM conversation_notice WHERE id=?",String.class,op));
    }

    private Claim quarter(UUID id, Fact half, Fact first) {
        var input = new CalcInput("quarter","2",List.of(new Operand("current",half.ref(),null,null),
                new Operand("previous",first.ref(),null,null)),List.of());
        return new Claim(id,Kind.derived,null,Author.system,null,State.supported,
                List.of(new Claim.Evidence(Role.input,half.ref(),null,null),new Claim.Evidence(Role.input,first.ref(),null,null)),
                List.of(),null,null,new Claim.Formula(input,"singleQuarter"),null);
    }

    @Test void originalRestatementIncompatibleAndPartialWithdrawal() {
        var q1 = record(issue(),3,"80000","group1");
        var half = record(issue(),6,"120000","group1");
        UUID key = UUID.randomUUID();
        var inference = new Claim(UUID.randomUUID(),Kind.hypothesis,"回款可能变慢",Author.assistant,
                "两季",State.untested,List.of(new Claim.Evidence(Role.support,null,key,null),
                new Claim.Evidence(Role.gap,null,null,"应收账龄")),List.of("供应商预付"),null,"账龄结构未变",null,null);
        var unrelated = missing("其他业务尚无资料");
        var first = archive.append(turn,proposal("save_research"),edit(null,0,List.of(quarter(key,half,q1),inference,unrelated)));
        assertEquals("40000",read(first).checked().nodes().get(key).value());
        assertEquals(State.untested,read(first).claims().get(1).state());
        var corrected = record(issue(),6,"110000","group1");
        var next = archive.append(turn,proposal("save_research"),edit(first.researchId(),1,
                List.of(quarter(key,corrected,q1),inference,unrelated)));
        assertEquals("30000",read(next).checked().nodes().get(key).value());
        assertEquals(Set.of(key,inference.id()),Set.copyOf(next.changedClaimIds()));
        assertEquals("40000",read(first).checked().nodes().get(key).value());
        var incompatible = record(issue(),6,"110000","group2");
        var bad = proposal("save_research");
        assertThrows(IllegalArgumentException.class, () -> archive.append(turn,bad,edit(first.researchId(),2,
                List.of(quarter(key,incompatible,q1),inference,unrelated))));
        assertTrue(rights.revoke(turn.owner(),q1.rightsRef(),1));
        assertEquals(List.of(unrelated),read(first).visible());
        assertEquals(List.of(unrelated),read(next).visible());
        assertTrue(read(next).checked().nodes().isEmpty());
    }

    @Test void v2ProtectsEvenLegacyGrammarBecauseCProvidesLocalDelivery() {
        var boundary = context.getBean(ResearchContext.class);
        var operation = proposal("financial_analysis");
        assertFalse(boundary.guards(scope));
        assertFalse(boundary.protects("financial_analysis",1));
        db.update("UPDATE conversation_tool_call SET definition_version=2 WHERE operation_id=?",operation);
        var data = json.createObjectNode().put("entity","fixture").put("unit","unit").put("scope","group");
        data.putObject("statements").put("raw","never-forward-this");
        var legacy = new Turn.ToolProgress(operation,turn.turnId(),1,"financial_analysis","SUCCEEDED",null,data);
        assertTrue(boundary.guards(scope));
        assertTrue(boundary.protects("financial_analysis",2));
        assertNull(boundary.project(step(),legacy).receipt());
        assertFalse(boundary.available(scope,"memory_save"));
        assertFalse(boundary.available(scope,"send_message"));
    }

    @Test void rereadUsesSpecificModelDestinationAndRechecksWithdrawal() {
        var endpoint = "https://model.invalid/v1/chat";
        turn = new Turn(turn.turnId(),turn.conversationId(),turn.owner(),turn.choice(),
                new ModelCatalog.Settings(endpoint,10,ModelCatalog.Protocol.DEEPSEEK_CHAT,false,5,60),null);
        scope = new AgentTool.Scope(turn,"CHAT",1,false,true,false);
        var permitted = record(issue(endpoint),3,"86123","group1");
        var another = record(issue(endpoint+"/elsewhere"),6,"777777","group1");
        var claims = List.of(permitted,another).stream().map(f -> new Claim(UUID.randomUUID(),Kind.fact,null,
                Author.system,null,State.supported,List.of(new Claim.Evidence(Role.support,f.ref(),null,null)),
                List.of(),null,null,null,null)).toList();
        var draft = archive.append(turn,proposal("save_research"),edit(null,0,claims));
        var op = proposal("read_research");
        var refs = new ResearchTools(null,archive,research,results,bindings,null,null,null,json)
                .find(archive.origin(turn,op),json.createObjectNode().put("display",false));
        assertFalse(refs.toString().contains("86123"));
        var boundary = context.getBean(ResearchContext.class);
        var raw = new Turn.ToolProgress(op,turn.turnId(),1,"read_research","SUCCEEDED",null,refs);
        var safe = boundary.project(step(),raw);
        assertEquals("86123",safe.receipt().at("/revisions/0/observations/0/value").asString());
        assertFalse(safe.receipt().toString().contains("777777"));
        assertFalse(safe.receipt().toString().contains("table2"));
        assertFalse(safe.receipt().toString().contains(permitted.ref().documentId().toString()));
        assertTrue(boundary.current(scope,safe));
        var audience = new ConversationContext.Snapshot(scope,List.of(),PersonalContext.EMPTY,null,boundary);
        var sent = new Turn.Step(1,1,user.sequence(),List.of(user),reply,Turn.Inputs.EMPTY,List.of(),List.of(),
                Map.of(),Map.of(),List.of(op),audience);
        var manifest = new ModelDisclosure.Manifest("DEEPSEEK_CHAT",
                List.of(new ModelDisclosure.FieldSet(op,1,List.of("receipt.revisions[].observations[].value"))),2,0);
        assertFalse(boundary.allow(sent,java.net.URI.create(endpoint+"/elsewhere"),manifest));
        assertTrue(boundary.allow(sent,java.net.URI.create(endpoint),manifest));
        assertFalse(boundary.allow(sent,java.net.URI.create(endpoint),manifest));
        var audit = db.queryForObject("SELECT fields::text FROM finance_model_dispatch WHERE turn_id=?",String.class,turn.turnId());
        assertTrue(audit.contains("observations[].value"));
        assertFalse(audit.contains("86123"));
        assertTrue(rights.revoke(turn.owner(),permitted.rightsRef(),1));
        assertFalse(boundary.current(scope,safe));
        assertFalse(boundary.project(step(),raw).receipt().toString().contains("86123"));
        assertTrue(archive.command(turn.owner(),turn.conversationId(),new Rev(draft.researchId(),1),"deleteResearch"));
        assertFalse(boundary.current(scope,safe));
    }

    @Test void realCompactedRequestsCannotReuseTheFormerAuthorizationOnRetry() throws Exception {
        for (var protocol : List.of(ModelCatalog.Protocol.DEEPSEEK_CHAT,ModelCatalog.Protocol.OPENAI_RESPONSES)) {
            if (protocol == ModelCatalog.Protocol.OPENAI_RESPONSES) start();
            var sent = new CopyOnWriteArrayList<String>();
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            server.createContext("/model",request -> {
                sent.add(new String(request.getRequestBody().readAllBytes(),StandardCharsets.UTF_8));
                request.sendResponseHeaders(503,-1);
                request.close();
            });
            server.start();
            try (var clients = new AnnotationConfigApplicationContext()) {
                var endpoint = "http://127.0.0.1:"+server.getAddress().getPort()+"/model";
                var env = new StandardEnvironment();
                env.setActiveProfiles("replay");
                env.getPropertySources().addFirst(new MapPropertySource("fixture",Map.of(
                        "linkmind.model.primary.url",endpoint,"linkmind.model.primary.provider","fixture",
                        "linkmind.model.primary.protocol",protocol.name(),"linkmind.model.primary.id","snapshot",
                        "linkmind.model.primary.thinking","false","linkmind.model.primary.key","",
                        "linkmind.model.secondary.url","","linkmind.model.secondary.provider","","linkmind.model.secondary.id","")));
                var catalog = new ModelCatalog(env,null,"","",10,4,30);
                clients.registerBean(ModelClient.class,()->new ModelClient(json,catalog,null,true));
                clients.refresh();
                var client = clients.getBean(ModelClient.class);
                var settings = new ModelCatalog.Settings(endpoint,10,protocol,false,5,60,2,java.math.BigDecimal.ZERO,
                        new RuntimeSettings.Context(true,75,30,512,500,1024,0,1),
                        new RuntimeSettings.Capacity(8192,1024,null,null,null,null,null),null,List.of(),null);
                turn = new Turn(turn.turnId(),turn.conversationId(),turn.owner(),turn.choice(),settings,null);
                scope = new AgentTool.Scope(turn,"CHAT",1,false,true,false);
                var change = archive.append(turn,proposal("save_research"),edit(null,0,List.of(missing("private-unshared-text"))));
                var tool = new ResearchTools(null,archive,research,results,bindings,null,null,null,json);
                var operation = proposal("read_research");
                var receipt = tool.find(archive.origin(turn,operation),json.createObjectNode().put("display",false));
                var raw = new Turn.ToolProgress(operation,turn.turnId(),1,"read_research","SUCCEEDED",null,receipt);
                var boundary = context.getBean(ResearchContext.class);
                var registry = new ToolRegistry(List.of(tool)).snapshot(scope);
                var audience = new ConversationContext.Snapshot(scope,List.of(),PersonalContext.EMPTY,registry,boundary);
                var call = new Turn.Step(1,1,user.sequence(),List.of(user),reply,Turn.Inputs.EMPTY,registry.definitions(),
                        List.of(),Map.of(),Map.of(),List.of(operation),audience);
                var request = new RequestContext(null,null,json,new ConversationContext(List.of(boundary),null,null,json),null,client);
                var response = new ModelClient.Result("TOOL_CALLS",null,
                        List.of(new ModelClient.Call("call2","read_research","{}")),List.of());
                var exchange = request.continuation(turn,call,response,List.of(raw));
                var prompt = GuardedWindow.compact(client,json,turn,call,exchange.input());
                prompt.verifyBeforeSend((uri,manifest) -> boundary.allow(call,uri,manifest));
                client.begin(turn.turnId());
                try {
                    var failure = client.generate(turn.turnId(),1,prompt,5000,()->true,t->true,null,null,()->true);
                    assertEquals("MODEL_SERVICE_UNAVAILABLE",failure.reason());
                    assertEquals(1,sent.size());
                    assertFalse(sent.getFirst().contains("old-private-marker"));
                    assertFalse(sent.getFirst().contains("private-unshared-text"));
                    assertTrue(sent.getFirst().contains(change.researchId().toString()));
                    var fields = db.queryForObject("SELECT fields::text FROM finance_model_dispatch WHERE turn_id=?",String.class,turn.turnId());
                    assertTrue(fields.contains("revisions[].claimIds[]"));
                    assertFalse(fields.contains(change.researchId().toString()));
                    assertTrue(archive.command(turn.owner(),turn.conversationId(),new Rev(change.researchId(),1),"deleteResearch"));
                    var revoked = assertThrows(ModelFailure.class,()->client.generate(turn.turnId(),1,prompt.withoutTools(),
                            5000,()->true,t->true,null,null,()->true));
                    assertEquals("MATERIAL_UNAVAILABLE",revoked.getMessage());
                    assertEquals(1,sent.size());
                } finally { client.end(turn.turnId()); }
            } finally { server.stop(0); }
        }
    }

    @Test void isolationFromHistoryAndAutomaticMemory() {
        var ledger = context.getBean(ResearchContext.Ledger.class);
        assertFalse(ledger.guarded(turn.turnId()));
        proposal("save_research");
        assertTrue(ledger.guarded(turn.turnId()));
        var protection = context.getBean(ResearchContext.class);
        for (var entry : List.of("CHAT","MAIN","EXTERNAL","WORKER")) {
            var scope = new AgentTool.Scope(turn,entry,1,true,true,false);
            assertTrue(protection.visible(scope,List.of(user)).isEmpty());
        }
        var write = proposal("memory_save");
        try (var session = context.getBean(org.apache.ibatis.session.SqlSessionFactory.class).openSession()) {
            boolean allowed = session.selectOne("com.linkmind.memory.MemoryMapper.mayRemember",
                    java.util.Map.of("owner",turn.owner(),"turn",turn.turnId(),"operation",write,
                            "source",user.id().toString(),"statement","助手的推测","quote",user.text()));
            assertFalse(allowed);
            assertTrue(session.<Boolean>selectOne("com.linkmind.memory.MemoryMapper.mayRemember",
                    Map.of("owner",turn.owner(),"turn",turn.turnId(),"operation",write,
                            "source",user.id().toString(),"statement",user.text(),"quote",user.text())));
            assertFalse(session.<Boolean>selectOne("com.linkmind.memory.MemoryMapper.mayRemember",
                    Map.of("owner",turn.owner(),"turn",turn.turnId(),"operation",write,
                            "source",reply.id().toString(),"statement",user.text(),"quote",user.text())));
        }
        db.update("UPDATE conversation_turn SET state='COMPLETED' WHERE id=?",turn.turnId());
        new DreamingJobs(context.getBean(DreamingJobsMapper.class),json,true).enqueue(turn.turnId());
        assertEquals(0,db.queryForObject("SELECT count(*) FROM memory_job WHERE turn_id=?",Integer.class,turn.turnId()));
    }
}
