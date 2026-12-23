package com.linkmind.finance.research;

import com.linkmind.agent.tool.AgentTool;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.result.ResultBindings;
import com.linkmind.conversation.result.ResultLink;
import com.linkmind.conversation.result.ResultProvider.ReaderContext;
import com.linkmind.conversation.result.ResultProvider.ResultRef;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.finance.data.evidence.SourceResults;
import com.linkmind.finance.data.evidence.EvidenceStore;
import com.linkmind.finance.data.source.KnowledgeView;
import com.linkmind.finance.data.source.Access.Purpose;
import com.linkmind.finance.input.PrivateInputFixture;
import com.linkmind.model.ModelCatalog;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="LINKMIND_MEMORY_DATABASE_TESTS",matches="1")
@EnabledIfEnvironmentVariable(named="LINKMIND_MEMORY_TEST_SCHEMA",matches="memory_test_[a-f0-9]{32}")
@EnabledIfEnvironmentVariable(named="LINKMIND_DB_PORT", matches="(?!5432$)[1-9][0-9]{3,4}")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ResearchFilingDatabaseTest extends PrivateInputFixture {
    private final ObjectMapper json = new ObjectMapper();
    private static final String TABLE = """
            {"rows":[{"metric":"operatingCash","raw":"15.72","unit":"money","currency":"CNY","scale":"1000",
            "sign":"reported","decimals":2,"period":{"start":"2024-01-01","end":"2024-03-31","basis":"ytd",
            "fiscalYear":2024,"zone":"Asia/Shanghai"},"taxonomy":"local","taxonomyVersion":"1","scope":"consolidated",
            "attribution":"all","comparabilityId":"baseline","dimensions":{},"locator":"probe-secret"}]}
            """;

    @Override protected void configure(AnnotationConfigWebApplicationContext context) {
        context.register(ResearchArchive.class,ResearchEvidence.class,ResearchResults.class,ResearchContext.class,ResearchSharing.class,
                SourceResults.class,ResultBindings.class);
    }

    @Test void aConfirmedTableRemainsAnUnverifiedStatementAndDisappearsOnRevoke() throws Exception {
        exercise(true);
    }

    @Test void aMemoryOnlyInputCannotBackAStoredResearchRevision() throws Exception {
        exercise(false);
    }

    private UUID uploadTable(String table, boolean saved) throws Exception {
        var body = json.writeValueAsString(Map.of("operationId",UUID.randomUUID(),"kind","filing",
                "retention",saved ? "saved" : "memory","purposes",List.of("display","calculate"),
                "data",Map.of("format","json","contentBase64",Base64.getEncoder().encodeToString(table.getBytes(StandardCharsets.UTF_8)))));
        var file = upload(body);
        confirm(file);
        return file;
    }

    private long nextSequence() {
        return sql.queryForObject("UPDATE conversation SET last_sequence=last_sequence+1 WHERE id=? RETURNING last_sequence",
                Long.class,conversation);
    }

    private record Call(Turn turn, Turn.Step step, UUID operation) {}

    private Call begin(UUID turnId, String tool) {
        var mapper = context.getBean(ConversationMapper.class);
        var message = sql.queryForObject("SELECT id FROM conversation_message WHERE turn_id=?",UUID.class,turnId);
        var seq = nextSequence();
        sql.update("UPDATE conversation_turn SET worker_until=now()+interval '1 hour' WHERE id=?",turnId);
        var reply = mapper.insertMessage(UUID.randomUUID(),conversation,turnId,seq,"assistant",null,"");
        mapper.insertModelCall(new ConversationMapper.ModelCall(turnId,"INITIAL",seq-1,json.writeValueAsString(List.of(message)),
                reply.id(),"[]","[]","[]",null,10,1,null,null));
        mapper.acceptInput(turnId,1,1);
        var operation = UUID.randomUUID();
        mapper.insertTools(List.of(new ConversationMapper.ToolRow(conversation,operation,turnId,1,0,
                "call",tool,1,1,"digest","PROPOSED",null,null)));
        var turn = new Turn(turnId,conversation,owner,new ModelCatalog.Choice("fixture","snapshot"),
                new ModelCatalog.Settings("http://127.0.0.1:1",10,ModelCatalog.Protocol.DEEPSEEK_CHAT,false,5,60),null);
        var step = new Turn.Step(1,1,seq-1,List.of(),reply,Turn.Inputs.EMPTY,List.of(),List.of(),Map.of(),Map.of(),
                List.of(operation),null);
        return new Call(turn,step,operation);
    }

    private void finish(Call call) {
        var mapper = context.getBean(ConversationMapper.class);
        mapper.settleTool(call.operation(),"SUCCEEDED",null,null).orElseThrow();
        mapper.finishCall(call.turn().turnId(),1,"STOP");
        context.getBean(TransactionTemplate.class).executeWithoutResult(status -> {
            context.getBean(ResultBindings.class).finish(call.turn(),call.step(),true);
            sql.update("UPDATE conversation_turn SET state='COMPLETED' WHERE id=?",call.turn().turnId());
        });
    }

    private String request() {
        return """
                {"expectedHead":0,"subject":"匿名样本","asOf":"%s","view":"system","method":"cash","change":"查原表",
                "claims":[{"kind":"statement","evidence":[{"role":"support","field":{"metric":"operatingCash","end":"2024-03-31"}}]}]}
                """.formatted(Instant.now());
    }

    @Test void selectedValueOnAFilteredPageBindsOnlyItsOriginalSourceLine() throws Exception {
        var table = json.createObjectNode();
        var rows = table.putArray("rows");
        for (var locator : List.of("first","second","third"))
            rows.add(json.readTree(TABLE.replace("probe-secret",locator)).at("/rows/0"));
        var file = uploadTable(json.writeValueAsString(table),true);
        var sourceScope = bind(file);
        var facts = inputs.facts(sourceScope);
        assertEquals(3,facts.size());
        var mapper = context.getBean(ConversationMapper.class);
        var bindings = context.getBean(ResultBindings.class);
        var sources = context.getBean(SourceResults.class);
        var call = begin(sourceScope.turn().turnId(),"read_financial_evidence");
        mapper.dispatchTool(call.operation()).orElseThrow();
        var ref = new ResultRef(owner,conversation,UUID.randomUUID(),1,null);
        var receipt = new SourceResults.Receipt(Instant.now(),KnowledgeView.SYSTEM,Instant.now().plusSeconds(300),
                "核对","本人提供",Set.of(facts.getFirst().rightsRef()),List.of(),List.of(file),List.of(),
                new SourceResults.Page(1,1,"operatingCash",""));
        bindings.stage(owner,conversation,call.turn().turnId(),call.operation(),sources.name(),ref.resultId(),null,null,
                sources.opening(ref,receipt));
        finish(call);
        var link = bindings.links(owner,conversation,call.turn().turnId()).getFirst();
        var view = sources.project(ref,new ReaderContext("display",null,null,false),link);
        var row = view.datasets().get("sources").rows().getFirst();
        var original = sources.evidence(ref,new ReaderContext("evidence",null,null,false),
                row.evidence().get("value")).orElseThrow();
        assertTrue(original.text().contains(facts.get(1).evidence().locator()));
        var archive = context.getBean(ResearchArchive.class);
        var research = context.getBean(ResearchMapper.class);
        var tools = new ResearchTools(null,archive,research,context.getBean(ResearchResults.class),bindings,inputs,
                sources,context.getBean(EvidenceStore.class),json);

        for (String column : List.of("status","value")) {
            var id = UUID.randomUUID();
            var seq = nextSequence();
            sql.update("""
                    INSERT INTO conversation_turn(id,conversation_id,entry,first_sequence,provider,model,configuration,state)
                    VALUES(?,?,'CHAT',?,'fixture','snapshot','{}','RUNNING')
                    """,id,conversation,seq);
            var message = mapper.insertMessage(UUID.randomUUID(),conversation,id,seq,"user",UUID.randomUUID(),"引用选中资料");
            sql.update("INSERT INTO conversation_web_input(owner_id,conversation_id,message_id,revision,assistant_generation) VALUES(?,?,?,?,1)",
                    owner,conversation,message.id(),message.revision());
            bindings.select(owner,conversation,message.id(),new ResultLink.Selection(ref.resultId(),1,
                    new ResultLink.Cell("sources",row.id(),column)));
            var edit = begin(id,"save_research");
            mapper.dispatchTool(edit.operation()).orElseThrow();
            var scope = new AgentTool.Scope(edit.turn(),"CHAT",1,false,true,false);
            var origin = archive.origin(edit.turn(),edit.operation());
            if ("status".equals(column)) {
                var denied = assertThrows(IllegalArgumentException.class,()->tools.propose(scope,origin,json.readTree(request())));
                assertEquals("RESEARCH_UNAVAILABLE",denied.getMessage());
                assertTrue(research.written(owner,edit.operation()).isEmpty());
                mapper.settleTool(edit.operation(),"SKIPPED",denied.getMessage(),null).orElseThrow();
                mapper.finishCall(id,1,"STOP");
                sql.update("UPDATE conversation_turn SET state='COMPLETED' WHERE id=?",id);
                continue;
            }
            var wrongPeriod = json.readTree(request().replace("2024-03-31","2024-06-30"));
            assertEquals("SOURCE_UNAVAILABLE",assertThrows(IllegalArgumentException.class,
                    () -> tools.propose(scope,origin,wrongPeriod)).getMessage());
            tools.propose(scope,origin,json.readTree(request()));
            assertTrue(research.written(owner,edit.operation()).isEmpty());
            finish(edit);
            var written = research.written(owner,edit.operation()).orElseThrow();
            var page = archive.page(owner,written.researchId(),1,null,Purpose.DISPLAY).orElseThrow();
            assertEquals(1,page.visible().size());
            var claim = page.visible().getFirst();
            assertEquals(Research.State.insufficient,claim.state());
            assertEquals(facts.get(1).ref(),claim.evidence().getFirst().fact());
            assertEquals(Set.of(facts.get(1).ref()),page.checked().facts().keySet());
            send(first,"DELETE",path+"/"+file,"",200);
            assertTrue(archive.page(owner,written.researchId(),1,null,Purpose.DISPLAY).orElseThrow().visible().isEmpty());
        }
    }

    private void exercise(boolean saved) throws Exception {
        var file = uploadTable(TABLE,saved);
        var call = begin(bind(file).turn().turnId(),"save_research");
        var turn = call.turn();
        var operation = call.operation();
        var scope = new AgentTool.Scope(turn,"CHAT",1,false,true,false);
        var archive = context.getBean(ResearchArchive.class);
        var origin = archive.origin(turn,operation);
        var request = request();
        var edit = ResearchRequest.edit(json.readTree(request),origin,List.of(),() -> inputs.facts(scope));
        var promote = ResearchRequest.edit(json.readTree(request.replace("statement","fact")),origin,List.of(),() -> inputs.facts(scope));
        assertThrows(IllegalArgumentException.class,()->archive.preview(turn,operation,promote));
        if (saved) {
            var change = archive.append(turn,operation,edit);
            var page = archive.open(origin,change.researchId(),1,null).orElseThrow();
            assertEquals(Research.State.insufficient,page.visible().getFirst().state());
            assertTrue(archive.page(owner,change.researchId(),1,null,Purpose.EXPORT).orElseThrow().visible().isEmpty());
            var stored = sql.queryForObject("SELECT claims::text FROM finance_revision WHERE operation_id=?",String.class,operation);
            assertFalse(stored.contains("15720"));
            assertFalse(stored.contains("probe-secret"));
            send(first,"DELETE",path+"/"+file,"",200);
            assertTrue(archive.open(origin,change.researchId(),1,null).orElseThrow().visible().isEmpty());
            assertFalse(archive.command(owner,conversation,page.revision(),"save"));
            assertTrue(archive.command(owner,conversation,page.revision(),"deleteResearch"));
        } else {
            assertThrows(IllegalArgumentException.class,()->archive.append(turn,operation,edit));
            assertEquals(0,count(operation,"finance_revision","operation_id"));
            send(first,"DELETE",path+"/"+file,"",200);
        }
    }
}
