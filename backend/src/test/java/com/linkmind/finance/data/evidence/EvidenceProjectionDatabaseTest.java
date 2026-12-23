package com.linkmind.finance.data.evidence;

import com.linkmind.Sha256;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.conversation.result.*;
import com.linkmind.conversation.result.ResultProvider.*;
import com.linkmind.finance.data.source.*;
import com.linkmind.finance.data.source.Access.Purpose;
import com.linkmind.finance.input.PrivateInputFixture;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named="LINKMIND_MEMORY_DATABASE_TESTS",matches="1")
@EnabledIfEnvironmentVariable(named="LINKMIND_MEMORY_TEST_SCHEMA",matches="memory_test_[a-f0-9]{32}")
class EvidenceProjectionDatabaseTest extends PrivateInputFixture {
    private final ObjectMapper json=new ObjectMapper();

    @Override protected void configure(AnnotationConfigWebApplicationContext context) {
        context.register(SourceResults.class,ResultBindings.class);
    }

    private record Display(UUID file,ResultRef ref,Projection projection,List<Fact> facts) {}

    private Display display(SourceResults.Page page) throws Exception {
        var rows=json.createObjectNode();
        var table=rows.putArray("rows");
        for (int i=0;i<5;i++) {
            // Same amounts and captions on different source lines. Display text cannot identify the evidence.
            var row=table.addObject().put("metric",i<3?"revenue":i==3?"other":"absent")
                    .put("raw",i==4?"--":"13").put("unit","money").put("currency","CNY").put("scale","1000")
                    .put("sign","reported").put("decimals",0).put("taxonomy","supplied").put("taxonomyVersion","1")
                    .put("scope","consolidated").put("attribution","all").put("locator","sheet/row"+i);
            row.putObject("period").put("basis","ytd").put("start","2024-01-01").put("end","2024-03-31")
                    .put("zone","Asia/Shanghai");
            row.putObject("dimensions");
        }
        var body=json.writeValueAsString(Map.of("operationId",UUID.randomUUID(),"kind","filing","retention","saved",
                "purposes",List.of("display","calculate"),"data",Map.of("format","json","contentBase64",
                Base64.getEncoder().encodeToString(json.writeValueAsBytes(rows)))));
        UUID file=upload(body);
        confirm(file);
        var scope=bind(file);
        var facts=inputs.facts(scope);
        assertEquals(5,facts.size());
        var turn=scope.turn();
        var db=context.getBean(ConversationMapper.class);
        var bindings=context.getBean(ResultBindings.class);
        var views=context.getBean(SourceResults.class);
        var message=sql.queryForObject("SELECT id FROM conversation_message WHERE turn_id=?",UUID.class,turn.turnId());
        var seq=nextSequence();
        var reply=db.insertMessage(UUID.randomUUID(),conversation,turn.turnId(),seq,"assistant",null,"");
        sql.update("UPDATE conversation_turn SET worker_until=now()+interval '1 hour' WHERE id=?",turn.turnId());
        db.insertModelCall(new ConversationMapper.ModelCall(turn.turnId(),"INITIAL",seq-1,json.writeValueAsString(List.of(message)),
                reply.id(),"[]","[]","[]",null,10,1,null,null));
        db.acceptInput(turn.turnId(),1,1);
        var op=UUID.randomUUID();
        db.insertTools(List.of(new ConversationMapper.ToolRow(conversation,op,turn.turnId(),1,0,
                "call","read_financial_evidence",1,1,"test","PROPOSED",null,null)));
        assertTrue(db.dispatchTool(op).isPresent());
        var ref=new ResultRef(owner,conversation,UUID.randomUUID(),1,null);
        var receipt=new SourceResults.Receipt(Instant.now(),KnowledgeView.SYSTEM,Instant.now().plusSeconds(300),"核对",
                "本人提供",Set.of(facts.getFirst().rightsRef()),List.of(),List.of(file),List.of(),page);
        bindings.stage(owner,conversation,turn.turnId(),op,views.name(),ref.resultId(),null,null,views.opening(ref,receipt));
        assertTrue(db.settleTool(op,"SUCCEEDED",null,null).isPresent());
        db.finishCall(turn.turnId(),1,"STOP");
        var step=new Turn.Step(1,1,seq-1,List.of(),reply,Turn.Inputs.EMPTY,List.of(),List.of(),Map.of(),Map.of(),List.of(op),null);
        context.getBean(TransactionTemplate.class).executeWithoutResult(status->{
            bindings.finish(turn,step,true);
            sql.update("UPDATE conversation_turn SET state='COMPLETED' WHERE id=?",turn.turnId());
        });
        var link=bindings.links(owner,conversation,turn.turnId()).getFirst();
        return new Display(file,ref,views.project(ref,new ReaderContext("display",null,null,false),link),facts);
    }

    private long nextSequence() {
        return sql.queryForObject("UPDATE conversation SET last_sequence=last_sequence+1 WHERE id=? RETURNING last_sequence",
                Long.class,conversation);
    }

    private UUID select(ResultLink.Selection selection) {
        var id=UUID.randomUUID();
        var seq=nextSequence();
        sql.update("""
                INSERT INTO conversation_turn(id,conversation_id,entry,first_sequence,provider,model,configuration,state)
                VALUES(?,?,'CHAT',?,'fixture','snapshot','{}','COMPLETED')
                """,id,conversation,seq);
        var message=context.getBean(ConversationMapper.class).insertMessage(UUID.randomUUID(),conversation,id,seq,
                "user",UUID.randomUUID(),"查看这一格");
        sql.update("INSERT INTO conversation_web_input(owner_id,conversation_id,message_id,revision,assistant_generation) VALUES(?,?,?,?,1)",
                owner,conversation,message.id(),message.revision());
        context.getBean(ResultBindings.class).select(owner,conversation,message.id(),selection);
        return message.id();
    }

    private ResultLink.Selection selection(Display display,String row,String column) {
        return new ResultLink.Selection(display.ref.resultId(),1,new ResultLink.Cell("sources",row,column));
    }

    @Test void filteredPageCellsResolveExactlyOneOriginalAndNeverAnAdjacentOrWithdrawnRow() throws Exception {
        var d=display(new SourceResults.Page(1,2,"revenue","sheet/"));
        var views=context.getBean(SourceResults.class);
        var rows=d.projection.datasets().get("sources").rows();
        assertEquals(2,rows.size());
        var expected=d.facts.stream().filter(f->f.metric().equals("revenue")).toList();
        var ids=new ArrayList<UUID>();
        for (int i=0;i<rows.size();i++) {
            var row=rows.get(i);
            assertEquals("r"+i,row.id());
            var cell=selection(d,row.id(),i==0?"value":"field");
            var message=select(cell);
            ids.add(message);
            var original=expected.get(i+1);
            var selected=views.selectedFacts(owner,conversation,message,cell);
            assertEquals(List.of(original),selected);
            assertFalse(selected.getFirst().quality().verified());
            var detail=views.evidence(d.ref,new ReaderContext("evidence",null,null,false),row.evidence().get("value")).orElseThrow();
            assertTrue(detail.text().contains(original.evidence().locator()));
            var next=views.selected(owner,conversation,message,cell,new SourceResults.Page(0,60,"",""));
            assertEquals(original.ref(),next.page().focus());
            assertEquals(1,next.page().limit());
            assertEquals(i+1,next.page().offset());
            var zoom=new ResultRef(owner,conversation,UUID.randomUUID(),1,null);
            context.getBean(TransactionTemplate.class).executeWithoutResult(status->views.opening(zoom,next).run());
            var focused=views.project(zoom,new ReaderContext("display",null,null,false),null).datasets().get("sources");
            assertEquals(1,focused.rows().size());
            var zoomed=views.evidence(zoom,new ReaderContext("evidence",null,null,false),
                    focused.rows().getFirst().evidence().get("value")).orElseThrow();
            assertEquals(detail.text(),zoomed.text());
            assertThrows(IllegalArgumentException.class,()->views.selectedFacts(owner,UUID.randomUUID(),message,cell));
            assertThrows(IllegalArgumentException.class,()->views.selectedFacts("other",conversation,message,cell));
            assertThrows(IllegalArgumentException.class,()->views.selectedFacts(owner,conversation,message,selection(d,"r00","value")));
        }
        var firstCell=selection(d,rows.getFirst().id(),"value");
        assertThrows(IllegalArgumentException.class,()->views.selectedFacts(owner,conversation,ids.getLast(),firstCell));
        for (var invalid:List.of(selection(d,"r2","value"),selection(d,"r0","bogus"),
                new ResultLink.Selection(d.ref.resultId(),1,new ResultLink.Cell("other","r0","value"))))
            assertThrows(ResponseStatusException.class,()->select(invalid));
        var now=Instant.now();
        context.getBean(EvidenceStore.class).event(owner,expected.get(1).ref(),false,UUID.randomUUID(),
                EvidenceStore.Event.WITHDRAW,null,new InformationTime(null,null,"UTC",null,now,now,true,now));
        assertThrows(IllegalArgumentException.class,()->views.selectedFacts(owner,conversation,ids.getFirst(),firstCell));
        send(first,"DELETE",path+"/"+d.file,"",200);
    }

    @Test void noFactForAMissingValueAStatusCellOrAWholeResult() throws Exception {
        var d=display(new SourceResults.Page(0,60,"",""));
        var views=context.getBean(SourceResults.class);
        var rows=d.projection.datasets().get("sources").rows();
        var absent=rows.stream().filter(r->r.missing().containsKey("value")).findFirst().orElseThrow();
        assertThrows(ResponseStatusException.class,()->select(selection(d,absent.id(),"value")));
        for (var item:List.of(selection(d,absent.id(),"field"),selection(d,rows.getFirst().id(),"status"),
                new ResultLink.Selection(d.ref.resultId(),1,null))) {
            var message=select(item);
            assertTrue(views.selectedFacts(owner,conversation,message,item).isEmpty());
        }
        var available=rows.stream().filter(r->r.cells().containsKey("value")).findFirst().orElseThrow();
        var cell=selection(d,available.id(),"value");
        UUID edited=select(cell);
        sql.update("UPDATE conversation_message SET text='edited' WHERE id=?",edited);
        assertThrows(IllegalArgumentException.class,()->views.selectedFacts(owner,conversation,edited,cell));
        UUID revoked=select(cell);
        send(first,"DELETE",path+"/"+d.file,"",200);
        assertThrows(ResponseStatusException.class,()->views.selectedFacts(owner,conversation,revoked,cell));
    }

    @Test void licensedCandidatesStayInTheAdmittedSessionAndCannotBecomeFacts() throws Exception {
        verify(false);
    }

    @Test void savedReviewReadsOnlyTheGrantedInputRevisionAndAllowsApprovedExport() throws Exception {
        verify(true);
    }

    private void verify(boolean saved) throws Exception {
        var rights=context.getBean(SourceRights.class);
        var views=context.getBean(SourceResults.class);
        var tx=context.getBean(TransactionTemplate.class);
        String xml=FilingImportTest.SOURCE+"<!--"+UUID.randomUUID()+"-->";
        UUID grant=UUID.randomUUID();
        var allow=Map.of(com.linkmind.finance.data.source.Access.OWNER_WEB,SourceRights.Decision.ALLOW);
        var uses=new EnumMap<Purpose,Map<String,SourceRights.Decision>>(Purpose.class);
        for (var use:List.of(Purpose.READ,Purpose.DISPLAY,Purpose.CALCULATE)) uses.put(use,allow);
        if (saved) for (var use:List.of(Purpose.RETAIN,Purpose.RETAIN_DIGEST,Purpose.RETAIN_RAW,
                Purpose.RETAIN_DERIVED,Purpose.RETAIN_IDENTIFIER,Purpose.REPLAY,Purpose.EXPORT)) uses.put(use,allow);
        var p=new SourceRights.Policy(Set.of("filing","sha256:"+Sha256.hex(xml)),uses,"test","synthetic",0L,
                null,0,0,0,-1,saved?600:0);
        Instant now=Instant.now();
        rights.db().insert(new RightsMapper.Grant(owner,grant,1,"licensed","LOCAL","US","filing","local","test",
                null,null,now.minusSeconds(10),now.plusSeconds(3600),json.writeValueAsString(p)));
        var data=json.writeValueAsString(Map.of("operationId",UUID.randomUUID(),"kind","filing","retention",saved?"saved":"memory",
                "purposes",saved?List.of("display","calculate","export"):List.of("display","calculate"),"data",Map.of("format","ixbrl","contentBase64",
                        Base64.getEncoder().encodeToString(xml.getBytes(StandardCharsets.UTF_8)))));
        UUID id=upload(data);
        confirm(id);
        var scope=bind(id);
        assertTrue(inputs.facts(scope).isEmpty());
        var receipt=new SourceResults.Receipt(Instant.now(),KnowledgeView.SYSTEM,now.plusSeconds(300),"核对","提取候选",
                Set.of(grant),List.of(),List.of(id),List.of(),new SourceResults.Page(0,1,"CustomSales","fact/0/"));
        var ref=new ResultRef(owner,conversation,UUID.randomUUID(),1,null);
        var reader=new ReaderContext("display",null,null,false);
        tx.executeWithoutResult(status->{ views.opening(ref,receipt).run(); status.setRollbackOnly(); });
        assertTrue(views.access(ref,reader).isEmpty());
        tx.executeWithoutResult(status->views.opening(ref,receipt).run());
        assertTrue(views.access(ref,reader).isPresent());
        if (!saved) assertTrue(views.access(ref,new ReaderContext("display",null,"other",false)).isEmpty());
        var export=new ReaderContext("export",null,null,false);
        assertEquals(saved,views.access(ref,export).isPresent());
        if (saved) assertEquals(1,views.project(ref,export,null).datasets().get("sources").rows().size());
        assertTrue(views.access(ref,new ReaderContext("display",UUID.randomUUID(),null,false)).isEmpty());
        assertTrue(views.access(new ResultRef(owner,UUID.randomUUID(),ref.resultId(),1,null),reader).isEmpty());
        var projection=views.project(ref,reader,null);
        assertEquals(1,projection.datasets().get("sources").rows().size());
        var row=projection.datasets().get("sources").rows().getFirst();
        assertEquals("1,234",row.cells().get("value"));
        assertEquals("e0",row.evidence().get("value"));
        assertTrue(row.cells().get("status").contains("待核对"));
        var detail=views.evidence(ref,new ReaderContext("evidence",null,null,false),"e0").orElseThrow();
        assertTrue(detail.text().contains("fact/0/context/c/unit/u"));
        assertTrue(detail.text().contains("1000"));
        assertEquals(0,count(id,"finance_fact","document_id"));
        send(first,"DELETE",path+"/"+id,"",200);
        assertTrue(views.access(ref,reader).isEmpty());
        assertTrue(rights.db().current(owner,grant).isPresent());
    }
}
