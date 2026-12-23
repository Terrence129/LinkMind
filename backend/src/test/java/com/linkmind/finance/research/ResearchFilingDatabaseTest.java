package com.linkmind.finance.research;

import com.linkmind.agent.tool.AgentTool;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.result.ResultBindings;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.finance.data.evidence.SourceResults;
import com.linkmind.finance.data.source.Access.Purpose;
import com.linkmind.finance.input.PrivateInputFixture;
import com.linkmind.model.ModelCatalog;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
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

    private void exercise(boolean saved) throws Exception {
        var body = json.writeValueAsString(Map.of("operationId",UUID.randomUUID(),"kind","filing",
                "retention",saved ? "saved" : "memory","purposes",List.of("display","calculate"),
                "data",Map.of("format","json","contentBase64",Base64.getEncoder().encodeToString(TABLE.getBytes(StandardCharsets.UTF_8)))));
        var file = upload(body);
        confirm(file);
        var turnId = bind(file).turn().turnId();
        var mapper = context.getBean(ConversationMapper.class);
        var message = sql.queryForObject("SELECT id FROM conversation_message WHERE turn_id=?",UUID.class,turnId);
        var seq = sql.queryForObject("UPDATE conversation SET last_sequence=last_sequence+1 WHERE id=? RETURNING last_sequence",
                Long.class,conversation);
        var reply = mapper.insertMessage(UUID.randomUUID(),conversation,turnId,seq,"assistant",null,"");
        mapper.insertModelCall(new ConversationMapper.ModelCall(turnId,"INITIAL",seq-1,json.writeValueAsString(List.of(message)),
                reply.id(),"[]","[]","[]",null,10,1,null,null));
        mapper.acceptInput(turnId,1,1);
        var operation = UUID.randomUUID();
        mapper.insertTools(List.of(new ConversationMapper.ToolRow(conversation,operation,turnId,1,0,
                "call","save_research",1,1,"digest","PROPOSED",null,null)));
        var turn = new Turn(turnId,conversation,owner,new ModelCatalog.Choice("fixture","snapshot"),
                new ModelCatalog.Settings("http://127.0.0.1:1",10,ModelCatalog.Protocol.DEEPSEEK_CHAT,false,5,60),null);
        var scope = new AgentTool.Scope(turn,"CHAT",1,false,true,false);
        var archive = context.getBean(ResearchArchive.class);
        var origin = archive.origin(turn,operation);
        var request = """
                {"expectedHead":0,"subject":"匿名样本","asOf":"%s","view":"system","method":"cash","change":"查原表",
                "claims":[{"kind":"statement","evidence":[{"role":"support","field":{"metric":"operatingCash","end":"2024-03-31"}}]}]}
                """.formatted(Instant.now());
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
