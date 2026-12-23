package com.linkmind.finance.result;

import com.linkmind.agent.ExecutionBudget;
import com.linkmind.agent.tool.AgentTool;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.context.ConversationContext;
import com.linkmind.conversation.context.InputGuard;
import com.linkmind.conversation.result.*;
import com.linkmind.conversation.tool.ToolExecution;
import com.linkmind.conversation.turn.*;
import com.linkmind.finance.data.evidence.EvidenceStore;
import com.linkmind.finance.input.PrivateInputFixture;
import com.linkmind.memory.PersonalContext;
import com.linkmind.memory.dreaming.DreamingJobs;
import com.linkmind.model.ModelCatalog;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import tools.jackson.databind.ObjectMapper;

import java.net.http.HttpClient;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** Real local HTTP, owner sessions, source grants, tool dispatch, turn completion and result commands.
 * Only the upstream market data, user messages and model's proposed calls are synthetic. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named="LINKMIND_MEMORY_DATABASE_TESTS",matches="1")
@EnabledIfEnvironmentVariable(named="LINKMIND_DB_PORT",matches="[1-9][0-9]{3,4}")
class PortfolioResultsDatabaseTest extends PrivateInputFixture {
    @Profile("private-input-fixture")
    static class Journal {
        @Bean TurnJournal journal(ConversationMapper db,ObjectMapper json,ChannelMapper channel,
                                  List<TurnJournal.ProtectedTool> tools) {
            return new TurnJournal(db,json,channel,null,60,tools);
        }
    }

    @Override protected void configure(AnnotationConfigWebApplicationContext web) throws Exception {
        web.register(Journal.class,InputGuard.class,ToolExecution.class,PortfolioTool.class,PortfolioResults.class,
                ResultBindings.class,EvidenceStore.class,Class.forName("com.linkmind.conversation.result.ResultController"));
    }

    private final ObjectMapper json=new ObjectMapper();
    private final UUID cn=UUID.randomUUID(),hk=UUID.randomUUID();
    private int sequence;

    private UUID material(String kind,String body) throws Exception {
        var ref=upload("""
                {"operationId":"%s","retention":"saved","kind":"%s","purposes":["display","calculate","export"],
                 "data":%s}
                """.formatted(UUID.randomUUID(),kind,body));
        confirm(ref);
        return ref;
    }

    private String data(String kind,boolean latest) {
        String time=latest?"2026-06-10T10:05:00+08:00":"2026-06-10T10:00:00+08:00";
        String tick="""
                {"source":"probe-secret","observedAt":"%s","receivedAt":"%s","zone":"Asia/Hong_Kong",
                 "session":"regular","delayStatus":"snapshot"}
                """.formatted(time,time);
        String quote="""
                {"instrument":"%s","currency":"%s","price":"%s","multiplier":"1",
                 "corporateActionBasis":"2026-05-01T02:00:00Z","tick":%s}
                """;
        String position="""
                {"positionId":"%s","kind":"security","instrument":"%s","market":"%s","quantity":"10",
                 "currency":"%s","corporateActionBasis":"2026-05-01T02:00:00Z"}
                """;
        var fields=new ArrayList<String>();
        fields.add("\"asOf\":\""+time+"\"");
        if (kind.equals("portfolio")) fields.add("\"baseCurrency\":\"CNY\",\"positions\":["
                +position.formatted(UUID.randomUUID(),cn,"XSHG","CNY")+","+position.formatted(UUID.randomUUID(),hk,"XHKG","HKD")+"]");
        if (!kind.equals("fx")) fields.add("\"quotes\":["+quote.formatted(cn,"CNY","100",tick)+","
                +quote.formatted(hk,"HKD",latest?"102":"100",tick)+"]");
        if (!kind.equals("quote")) fields.add("\"fx\":[{\"from\":\"HKD\",\"to\":\"CNY\",\"rate\":\""
                +(latest?"0.91":"0.90")+"\",\"tick\":"+tick+"}]");
        return "{"+String.join(",",fields)+"}";
    }

    private ResultLink deliver(String args,List<UUID> refs) throws Exception {
        var db=context.getBean(ConversationMapper.class);
        var results=context.getBean(ResultBindings.class);
        var settings=new ModelCatalog.Settings("https://example.invalid",30,ModelCatalog.Protocol.OPENAI_RESPONSES,false,10,60);
        var id=UUID.randomUUID();
        var work=new Turn(id,conversation,owner,new ModelCatalog.Choice("fixture","snapshot"),settings,null);
        sql.update("""
                INSERT INTO conversation_turn(id,conversation_id,entry,first_sequence,provider,model,configuration,state,worker_until)
                VALUES(?,?,'CHAT',?,'fixture','snapshot','{}','QUEUED',null)
                """,id,conversation,++sequence);
        var user=db.insertMessage(UUID.randomUUID(),conversation,id,sequence,"user",UUID.randomUUID(),"synthetic");
        sql.update("INSERT INTO conversation_web_input(owner_id,conversation_id,message_id,revision,assistant_generation) VALUES(?,?,?,?,1)",
                owner,conversation,user.id(),user.revision());
        send(first,"POST","/api/test/"+conversation+"/"+user.id(),json.writeValueAsString(refs),200);
        sql.update("UPDATE conversation_turn SET state='RUNNING',worker_until=now()+interval '1 hour' WHERE id=?",id);
        var reply=db.insertMessage(UUID.randomUUID(),conversation,id,++sequence,"assistant",null,"");
        sql.update("UPDATE conversation SET last_sequence=? WHERE id=?",sequence,conversation);
        var scope=new AgentTool.Scope(work,"CHAT",1,false,true,false);
        var tool=context.getBean(PortfolioTool.class).tools(scope).getFirst();
        var defs=List.of(tool.definition());
        db.insertModelCall(new ConversationMapper.ModelCall(id,"INITIAL",user.sequence(),json.writeValueAsString(List.of(user.id())),
                reply.id(),json.writeValueAsString(defs),"[]","[]",null,10,1,null,null));
        db.acceptInput(id,1,1);
        var op=UUID.randomUUID();
        var call=new Turn.Proposal("call",tool.definition().name(),"digest");
        db.insertTools(List.of(new ConversationMapper.ToolRow(conversation,op,id,1,0,call.id(),call.name(),1,1,
                call.fingerprint(),"PROPOSED",null,null)));
        var audience=new ConversationContext.Snapshot(scope,List.of(),PersonalContext.EMPTY,null);
        var step=new Turn.Step(1,1,user.sequence(),List.of(user),reply,Turn.Inputs.EMPTY,defs,List.of(),Map.of(),Map.of(),List.of(),audience);
        var progress=tool.handler().execute(new AgentTool.Call(work,step,call,json.readTree(args),new ExecutionBudget(work)));
        assertEquals("SUCCEEDED",progress.state(),progress.reason());
        assertNull(progress.receipt());
        var journal=context.getBean(TurnJournal.class);
        var finish=new TurnCompletion(new DreamingJobs(null,json,false),db,null,null,journal.channel(),
                journal,null,context.getBean(TransactionTemplate.class),results);
        assertEquals(Turn.StepFinish.STOP,finish.finish(work,step,"STOP"));
        return results.active(owner,conversation).stream().filter(l->id.equals(l.turnId())).findFirst().orElseThrow();
    }

    private String route(ResultLink link) { return "/api/turns/"+link.turnId()+"/results/"+link.resultId(); }

    private Projection read(HttpClient browser,ResultLink link) throws Exception {
        var body=send(browser,"GET",route(link)+"?revision="+link.rev(),"",200);
        var value=json.readValue(body,Projection.class);
        if (value.hidden()) {
            assertFalse(body.contains("\"amount\""));
            assertFalse(body.contains("\"quantity\""));
            assertFalse(body.contains("\"price\""));
            assertFalse(body.contains("1900.00"));
        }
        return value;
    }

    private void command(HttpClient browser,Projection view,String kind) throws Exception {
        var request=new Command(UUID.randomUUID(),view.link().rev(),view.baseRef(),view.link().privacyEpoch(),kind,Map.of());
        String url=route(view.link())+"/commands";
        var body=json.writeValueAsString(request);
        String reply=send(browser,"POST",url,body,200);
        assertEquals("succeeded",json.readTree(reply).path("state").asString());
        assertEquals(reply,send(browser,"POST",url,body,200));
    }

    @Test void fourWebTurnsBindDistinctVersionsAndNeverMutateCustodyRows() throws Exception {
        var ref=material("portfolio",data("portfolio",false));
        var digest="SELECT md5(string_agg(p::text,',' ORDER BY ordinal)) FROM finance_portfolio_position p";
        String before=sql.queryForObject(digest,String.class);
        sql.execute("CREATE SEQUENCE position_mutations");
        sql.execute("""
                CREATE FUNCTION reject_position_change() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN PERFORM nextval('position_mutations'); RAISE EXCEPTION 'read-only portfolio'; END $$;
                CREATE TRIGGER immutable_positions BEFORE INSERT OR UPDATE OR DELETE ON finance_portfolio_position
                FOR EACH ROW EXECUTE FUNCTION reject_position_change()
                """);
        var b0=deliver("{\"kind\":\"show\"}",List.of(ref));
        var v1=read(first,b0);
        assertTrue(v1.summaryMarkdown().contains("47.37%"));
        var preview=new Command.Preview(1,v1.baseRef(),b0.privacyEpoch(),4,Map.of("price_XHKG","0.10"));
        String body=send(first,"POST",route(b0)+"/preview",json.writeValueAsString(preview),200);
        assertTrue(body.contains("4.74%"));
        assertEquals(1,read(first,b0).link().rev());
        var simulated=deliver("""
                {"kind":"apply","changes":[{"targetRef":"XHKG","factor":"price","change":"relative","value":"0.10","unit":"ratio"}]}
                """,List.of());
        var v2=read(first,simulated);
        assertEquals(v1.baseRef(),v2.baseRef());
        assertTrue(v2.summaryMarkdown().contains("4.74%"));
        assertTrue(v2.summaryMarkdown().contains("49.75%"));
        var ended=deliver("{\"kind\":\"end\"}",List.of());
        assertEquals(v1.baseRef(),read(first,ended).baseRef());
        assertEquals("ended",read(first,simulated).link().status());
        assertFalse(read(first,simulated).link().active());
        command(first,read(first,ended),"end");
        var b1=deliver("{\"kind\":\"refresh\"}",List.of(material("quote",data("quote",true)),material("fx",data("fx",true))));
        assertEquals(List.of(1,2,3,4),List.of(b0.rev(),simulated.rev(),ended.rev(),b1.rev()));
        for (var link:List.of(b0,simulated,ended,b1)) assertEquals(b0.resultId(),link.resultId());
        var v4=read(first,b1);
        assertNotEquals(v1.baseRef(),v4.baseRef());
        assertTrue(v4.summaryMarkdown().contains("48.14%"));
        assertTrue(v4.summaryMarkdown().contains("1.48%"));
        assertEquals(before,sql.queryForObject(digest,String.class));
        assertEquals(2,count(ref,"finance_portfolio_position","portfolio_version"));
        assertFalse(sql.queryForObject("SELECT is_called FROM position_mutations",Boolean.class));
        sql.execute("DROP TRIGGER immutable_positions ON finance_portfolio_position");
        command(first,v4,"reveal");
        var revealed=read(first,b1);
        assertFalse(revealed.hidden());
        assertTrue(revealed.summaryMarkdown().contains("1928.20"));
        assertTrue(read(second,b1).hidden());
        for (String purpose:List.of("copy","export","print","speech")) {
            String output=send(first,"POST",route(b1)+"/projections",
                    json.writeValueAsString(Map.of("revision",4,"privacyEpoch",b1.privacyEpoch(),"purpose",purpose,"format","text")),200);
            assertTrue(output.contains("48.14%"));
            assertFalse(output.contains("1928"));
            assertFalse(output.contains(ref.toString()));
        }
        send(first,"POST",route(b1)+"/projections",json.writeValueAsString(Map.of("revision",4,"privacyEpoch",b1.privacyEpoch(),
                "purpose","sharePreview","format","text","destinationRef",UUID.randomUUID())),404);
        command(second,read(second,b0),"hide");
        assertTrue(read(first,b1).hidden());
        send(stranger,"GET",route(b1)+"?revision=4","",404);
        send(first,"DELETE",path+"/"+ref,"",200);
        send(first,"GET",route(b1)+"?revision=4","",404);
        assertEquals(0,sql.queryForObject("SELECT count(*) FROM conversation_tool_call WHERE receipt IS NOT NULL",Integer.class));
    }
}
