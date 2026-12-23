package com.linkmind.finance.result;

import com.linkmind.Sha256;
import com.linkmind.agent.ExecutionBudget;
import com.linkmind.agent.tool.AgentTool;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.channel.ChannelTools;
import com.linkmind.channel.ChannelText;
import com.linkmind.conversation.notice.NoticeTools;
import com.linkmind.conversation.tool.LocalTool;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.context.ConversationContext;
import com.linkmind.conversation.context.InputGuard;
import com.linkmind.conversation.result.*;
import com.linkmind.conversation.notice.NoticeMapper;
import com.linkmind.conversation.notice.NoticeSharing;
import com.linkmind.conversation.tool.ToolExecution;
import com.linkmind.conversation.turn.*;
import com.linkmind.finance.input.PrivateInputFixture;
import com.linkmind.finance.data.evidence.*;
import com.linkmind.finance.data.instrument.Subject;
import com.linkmind.finance.data.source.*;
import com.linkmind.finance.data.source.Access.Purpose;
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

import java.time.*;
import java.net.URI;
import java.net.http.*;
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
        @Bean ChannelTools channelTools(ObjectMapper json) {
            return new ChannelTools(json,List.of(new ChannelTools.Features("synthetic",Set.of("TEXT"),Set.of(),ChannelText.MARKDOWN)));
        }
        @Bean TurnJournal journal(ConversationMapper db,ObjectMapper json,ChannelMapper channel,
                                  List<TurnJournal.ProtectedTool> tools) {
            return new TurnJournal(db,json,channel,null,60,tools);
        }
    }

    @Override protected void configure(AnnotationConfigWebApplicationContext web) throws Exception {
        web.register(Journal.class,InputGuard.class,ToolExecution.class,PortfolioTool.class,PortfolioResults.class,
                ResultBindings.class,CalculationResults.class,CalculationSharing.class,PortfolioQuotes.class,
                NoticeTools.class,Class.forName("com.linkmind.conversation.notice.NoticeAuthority"),
                Class.forName("com.linkmind.conversation.result.ResultSharing"),
                Class.forName("com.linkmind.finance.FinancialAnalysis"),Class.forName("com.linkmind.conversation.result.ResultController"));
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
        boolean legacy=json.readTree(args).has("entity");
        boolean calculation=legacy || json.readTree(args).has("method");
        String name=calculation?"financial_analysis":"portfolio_scenario";
        var tool=context.getBeansOfType(AgentTool.Provider.class).values().stream()
                .flatMap(p->p.tools(scope).stream()).filter(t->t.definition().name().equals(name)).findFirst().orElseThrow();
        var defs=List.of(tool.definition());
        db.insertModelCall(new ConversationMapper.ModelCall(id,"INITIAL",user.sequence(),json.writeValueAsString(List.of(user.id())),
                reply.id(),json.writeValueAsString(defs),"[]","[]",null,10,1,null,null));
        db.acceptInput(id,1,1);
        var op=UUID.randomUUID();
        var call=new Turn.Proposal("call",tool.definition().name(),"digest");
        db.insertTools(List.of(new ConversationMapper.ToolRow(conversation,op,id,1,0,call.id(),call.name(),tool.definition().version(),1,
                call.fingerprint(),"PROPOSED",null,null)));
        var audience=new ConversationContext.Snapshot(scope,List.of(),PersonalContext.EMPTY,null);
        var step=new Turn.Step(1,1,user.sequence(),List.of(user),reply,Turn.Inputs.EMPTY,defs,List.of(),Map.of(),Map.of(),List.of(),audience);
        var progress=tool.handler().execute(new AgentTool.Call(work,step,call,json.readTree(args),new ExecutionBudget(work)));
        assertEquals("SUCCEEDED",progress.state(),progress.reason());
        if (legacy) assertEquals(1000,progress.receipt().at("/enterpriseValues/0/value").asInt());
        else if (calculation) assertEquals("{\"delivery\":\"local_result\"}",progress.receipt().toString());
        else assertNull(progress.receipt());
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

    @Test void legacyArgumentsInTheNewDefinitionStillDeliverTheOriginalNumbers() throws Exception {
        var link=deliver("""
                {"entity":"anonymous","unit":"CNY","scope":"consolidated",
                 "dcf":{"fcff":[100,100],"wacc":0.10,"growth":0}}
                """,List.of());
        var result=read(first,link);
        assertEquals(new Projection.CurrentCell("case0","value"),result.datasets().get("sensitivity").currentCell());
        var rows=result.datasets().get("sensitivity").rows();
        assertEquals("1000.000000",rows.getFirst().cells().get("value"));
        assertEquals(9,rows.size());
        assertTrue(result.controls().isEmpty());
        assertFalse(json.writeValueAsString(result).contains("anonymous"));
    }

    private ResultLink publicCash(UUID grant,Map<Purpose,Map<String,SourceRights.Decision>> extra) throws Exception {
        var rights=context.getBean(SourceRights.class);
        var store=context.getBean(EvidenceStore.class);
        var issuer=UUID.randomUUID();
        var now=Instant.now().minusSeconds(3).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        var expiry=now.plusSeconds(1800);
        var permissions=new EnumMap<Purpose,Map<String,SourceRights.Decision>>(Purpose.class);
        for (var purpose:List.of(Purpose.READ,Purpose.DISPLAY,Purpose.CALCULATE,Purpose.REPLAY,Purpose.RETAIN,
                Purpose.RETAIN_RAW,Purpose.RETAIN_IDENTIFIER,Purpose.RETAIN_DERIVED))
            permissions.put(purpose,Map.of(Access.OWNER_WEB,SourceRights.Decision.ALLOW));
        permissions.putAll(extra);
        var policy=new SourceRights.Policy(Set.of("operatingCash"),permissions,"synthetic","synthetic",0L,
                "fixture",5,2,100,0,86400);
        rights.db().insert(new RightsMapper.Grant(owner,grant,1,"fixture","REST","CN","cash","local","test",
                null,null,now.minusSeconds(600),expiry,json.writeValueAsString(policy)));
        var operands=new ArrayList<Map<String,Object>>();
        for (int q=1;q<=2;q++) {
            var ref=new FactRef(UUID.randomUUID(),1,"cash/0","map1");
            var start=LocalDate.of(2025,1,1);
            var end=start.plusMonths(3*q).minusDays(1);
            var fact=new Fact(ref,new Subject(issuer,null,null,null,end),"CN","operatingCash","fixture","1",
                    "consolidated","all","original",Map.of(),new Fact.Period(start,end,"ytd",2025,null,null,
                    null,"Asia/Shanghai",null,null),q==1?"8":"12",q==1?"80000":"120000",null,"money",
                    "CNY","10000","reported",0,List.of(),new InformationTime(now,null,"UTC",now,now,now,false,null),
                    new Fact.Provenance("fixture",ref.documentId().toString(),"1","probe-secret",null,null,"1",null),
                    Quality.available(),grant,1,expiry,0L,List.of(),List.of());
            assertTrue(store.record(owner,List.of(fact)));
            operands.add(Map.of("role",q==1?"previous":"current","factRef",ref));
            var db=context.getBean(CalculationEvidence.class);
            assertThrows(IllegalArgumentException.class,()->db.resolve(json,owner,List.of(ref),now.minusSeconds(1),Purpose.DISPLAY));
            assertThrows(IllegalArgumentException.class,()->db.resolve(json,"other",List.of(ref),now,Purpose.DISPLAY));
        }
        return deliver(json.writeValueAsString(Map.of("method","quarter","version","2","operands",operands)),List.of());
    }

    @Test void currentLicensedPublicEvidenceIsQualifiedByOwnerTimePurposeAndRevision() throws Exception {
        var grant=UUID.randomUUID();
        var link=publicCash(grant,Map.of());
        var rights=context.getBean(SourceRights.class);
        var view=read(first,link);
        assertTrue(view.summaryMarkdown().contains("40000.00 CNY"),view.summaryMarkdown());
        send(first,"POST",route(link)+"/projections",json.writeValueAsString(Map.of(
                "revision",1,"privacyEpoch",0,"purpose","export","format","text")),404);
        assertTrue(rights.revoke(owner,grant,1));
        send(first,"GET",route(link)+"?revision=1","",404);
    }

    private record Destination(UUID route,UUID id,String key) {}

    private Destination destination(String kind) {
        var route=UUID.randomUUID();
        var target=UUID.randomUUID();
        sql.update("""
                INSERT INTO channel_connection(id,owner_id,account_id,own_username,enabled,version,cursor,
                    provider,model,application,label,selected,can_initiate)
                VALUES(?,?,?,'local',true,1,0,'fixture','test',?,?,true,true)
                """,route,owner,route.toString(),"direct".equals(kind) ? "synthetic" : route.toString(),route.toString());
        sql.update("INSERT INTO conversation(id,owner_id,entry,title,fixture_tools_allowed) VALUES(?,?,'EXTERNAL','test',false)",
                target,owner);
        sql.update("""
                INSERT INTO channel_resource(owner_id,thread_id,conversation_id,title,kind,connection_id,available)
                VALUES(?,'test',?,'test',?,?,true)
                """,owner,target,kind,route);
        var identity=json.writeValueAsString(List.of("calculation",target,route,1,route.toString(),"test",kind));
        return new Destination(route,target,kind+":"+Sha256.hex(identity));
    }

    private String share(HttpClient browser,ResultLink link,Destination destination,int status) throws Exception {
        var body=json.writeValueAsString(new Projection.Output(link.rev(),link.privacyEpoch(),"sharePreview","text",destination.id()));
        return json.readTree(send(browser,"POST",route(link)+"/projections",body,status)).path("copyText").asString("");
    }

    @Test void onlyTheAudienceApprovedForThisExactPublicCalculationCanReviewIt() throws Exception {
        var user=destination("direct");
        var team=destination("group");
        var grant=UUID.randomUUID();
        var allow=SourceRights.Decision.ALLOW;
        var link=publicCash(grant,Map.of(Purpose.SHARE,Map.of(user.key(),allow),
                Purpose.RETAIN,Map.of(Access.OWNER_WEB,allow,user.key(),allow),
                Purpose.RETAIN_DERIVED,Map.of(Access.OWNER_WEB,allow,user.key(),allow),
                Purpose.RETAIN_DIGEST,Map.of(Access.OWNER_WEB,allow,user.key(),allow)));
        var channels=context.getBean(ChannelMapper.class);
        assertEquals(user.key(),FinanceAudience.destination(channels,json,owner,user.id(),"calculation").orElseThrow());
        assertNotEquals(user.key(),FinanceAudience.destination(channels,json,owner,user.id(),"research").orElseThrow());
        assertTrue(FinanceAudience.destination(channels,json,owner,user.id(),"portfolio").isEmpty());
        share(stranger,link,user,404);
        share(first,link,team,404);
        var recipients=json.readTree(send(first,"GET",route(link)+"/recipients?revision=1","",200));
        assertEquals(1,recipients.size());
        assertEquals(user.id().toString(),recipients.get(0).path("id").asString());
        var text=share(first,link,user,200);
        assertTrue(text.contains("40000.00 CNY"));
        assertTrue(text.contains("synthetic"));
        for (var marker:List.of(owner,grant.toString(),user.id().toString(),"80000","120000","cash/0","probe-secret"))
            assertFalse(text.contains(marker));
        assertEquals(0,sql.queryForObject("SELECT count(*) FROM conversation_notice WHERE target=?",Integer.class,user.id()));

        // A proposal is a new Web turn. The actual V/P path must match the selection, route and text.
        var mapper=context.getBean(ConversationMapper.class);
        var sharing=context.getBean(NoticeSharing.class);
        var notices=context.getBean(NoticeMapper.class);
        var tx=context.getBean(TransactionTemplate.class);
        var turn=UUID.randomUUID();
        var op=UUID.randomUUID();
        sql.update("""
                INSERT INTO conversation_turn(id,conversation_id,entry,first_sequence,provider,model,configuration,state,worker_until)
                VALUES(?,?,'CHAT',?,'fixture','fixture','{}','RUNNING',now()+interval '1 hour')
                """,turn,conversation,++sequence);
        var message=mapper.insertMessage(UUID.randomUUID(),conversation,turn,sequence,"user",UUID.randomUUID(),"synthetic");
        sql.update("INSERT INTO conversation_web_input(owner_id,conversation_id,message_id,revision,assistant_generation) VALUES(?,?,?,?,1)",
                owner,conversation,message.id(),message.revision());
        var reply=mapper.insertMessage(UUID.randomUUID(),conversation,turn,++sequence,"assistant",null,"");
        sql.update("UPDATE conversation SET last_sequence=? WHERE id=?",sequence,conversation);
        mapper.insertModelCall(new ConversationMapper.ModelCall(turn,"INITIAL",message.sequence(),
                json.writeValueAsString(List.of(message.id())),reply.id(),"[]","[]","[]",null,10,1,null,null));
        mapper.acceptInput(turn,1,1);
        mapper.insertTools(List.of(new ConversationMapper.ToolRow(conversation,op,turn,1,0,"call","propose_message",1,1,
                "digest","PROPOSED",null,null)));
        String options="{\"kind\":\"TEXT\",\"auto\":false}";
        tx.executeWithoutResult(status->{
            assertFalse(sharing.permits(owner,turn,op,user.id(),"EXACT",text,options));
            context.getBean(ResultBindings.class).select(owner,conversation,message.id(),new ResultLink.Selection(link.resultId(),1,null));
            assertFalse(sharing.permits(owner,turn,op,user.id(),"EXACT",text+"!",options));
            assertFalse(sharing.permits(owner,turn,op,team.id(),"EXACT",text,options));
            var tool=context.getBean("noticeProposal",LocalTool.class);
            var work=new Turn(turn,conversation,owner,null,null,null);
            var scope=new AgentTool.Scope(work,"CHAT",1,false,true,false);
            assertTrue(tool.available(scope));
            assertTrue(NoticeTools.reviewOnly(tool.definition(scope)));
            var directory=context.getBean(NoticeTools.class);
            var matches=directory.read(scope,json.createObjectNode().put("query","test").put("offset",0)).orElseThrow();
            assertEquals(1,matches.path("conversations").size(),matches.toString());
            assertEquals(user.id().toString(),matches.at("/conversations/0/target").asString());
            assertFalse(matches.has("notices") || matches.at("/conversations/0").has("threadId"));
            var args=json.createObjectNode().put("target",user.id().toString());
            assertEquals("SKIPPED",tool.execute(scope,work,1,op,args.deepCopy().put("material",text)).state());
            assertFalse(sharing.permits(owner,turn,op,user.id(),"EXACT",text,options));
            var proposal=tool.execute(scope,work,1,op,args);
            assertEquals("SUCCEEDED",proposal.state(),proposal.reason());
            assertTrue(proposal.receipt().path("requiresApproval").asBoolean());
            assertFalse(proposal.receipt().toString().contains("40000"));
            assertEquals(text,notices.find(owner,op).orElseThrow().material());
            mapper.settleTool(op,"SUCCEEDED",null,null).orElseThrow();
        });
        assertEquals("REVIEW",notices.find(owner,op).orElseThrow().state());
        tx.executeWithoutResult(status->assertTrue(sharing.permits(owner,turn,op,user.id(),"EXACT",text,options)));
        assertTrue(context.getBean(SourceRights.class).revoke(owner,grant,1));
        tx.executeWithoutResult(status->assertFalse(sharing.permits(owner,turn,op,user.id(),"EXACT",text,options)));
        share(first,link,user,404);
        assertNull(sql.queryForObject("SELECT dispatch_payload FROM conversation_notice WHERE id=?",String.class,op));
        sql.update("UPDATE conversation_turn SET state='CANCELLED',reason='CANCELLED_BY_USER',worker_until=NULL WHERE id=?",turn);
    }

    @Test void previewOnlyCannotAuthorizeDeliveryOrFollowAReplacedGroupRoute() throws Exception {
        var team=destination("group");
        var grant=UUID.randomUUID();
        var link=publicCash(grant,Map.of(Purpose.SHARE,Map.of(team.key(),SourceRights.Decision.ALLOW),
                Purpose.RETAIN_DIGEST,Map.of(Access.OWNER_WEB,SourceRights.Decision.ALLOW)));
        share(first,link,team,200);
        var ref=new ResultProvider.ResultRef(owner,conversation,link.resultId(),link.rev(),null);
        var reader=new ResultProvider.ReaderContext("share",team.id(),null,false);
        assertTrue(context.getBean(CalculationResults.class).deliveryAccess(ref,reader).isEmpty());
        sql.update("UPDATE channel_connection SET version=version+1 WHERE id=?",team.route());
        share(first,link,team,404);
        assertTrue(read(first,link).summaryMarkdown().contains("40000.00 CNY"));
        var portfolio=material("portfolio",data("portfolio",false));
        var holdings=deliver("{\"kind\":\"show\"}",List.of(portfolio));
        command(first,read(first,holdings),"reveal");
        share(first,holdings,team,404);
        var privateRef=new ResultProvider.ResultRef(owner,conversation,holdings.resultId(),holdings.rev(),portfolio);
        assertTrue(context.getBean(PortfolioResults.class).deliveryAccess(privateRef,reader).isEmpty());
        send(first,"DELETE",path+"/"+portfolio,"",200);
    }

    @Test void calculateFromBoundFieldsThenRevokeEveryProjection() throws Exception {
        String table="""
                {"rows":[{"metric":"operatingCash","raw":"11.5","unit":"money","currency":"CNY","scale":"1000",
                  "sign":"reported","decimals":1,"period":{"start":"2026-01-01","end":"2026-03-31","basis":"ytd",
                  "fiscalYear":2026,"zone":"Asia/Shanghai"},"taxonomy":"local","taxonomyVersion":"1","scope":"consolidated",
                  "attribution":"all","comparabilityId":"baseline","dimensions":{},"locator":"probe-secret"}]}
                """;
        for (var retention:List.of("memory","saved")) {
            var ref=upload(json.writeValueAsString(Map.of("operationId",UUID.randomUUID(),"kind","filing",
                    "retention",retention,"purposes",List.of("display","calculate"),
                    "data",Map.of("format","json","contentBase64",Base64.getEncoder().encodeToString(
                            table.getBytes(java.nio.charset.StandardCharsets.UTF_8))))));
            confirm(ref);
            var link=deliver("""
                    {"method":"quarter","version":"2","operands":[{"role":"current",
                      "field":{"metric":"operatingCash","end":"2026-03-31"}}]}
                    """,List.of(ref));
            var view=read(first,link);
            assertTrue(view.summaryMarkdown().contains("11500.00 CNY"),view.summaryMarkdown());
            assertFalse(json.writeValueAsString(view).contains("probe-secret"));
            send(first,"POST",route(link)+"/projections",
                    json.writeValueAsString(Map.of("revision",1,"privacyEpoch",0,"purpose","export","format","text")),404);
            send(first,"DELETE",path+"/"+ref,"",200);
            send(first,"GET",route(link)+"?revision=1","",404);
        }
    }

    private Map<String,Object> assumption(String role,String value,String unit) {
        boolean forecast=role.equals("fcff1");
        var period=Map.of("start",forecast?"2026-01-01":"2025-12-31","end",forecast?"2026-12-31":"2025-12-31",
                "fiscalYear",forecast?2026:2025,"quarter",4,"basis",forecast?"forecast":"instant");
        var quantity=new LinkedHashMap<String,Object>(Map.of("value",value,"unit",unit,"scale",1,"period",period,
                "metric",forecast?"fcff":role,"subject","example","scope","consolidated","comparabilityId","synthetic"));
        quantity.put("currency",forecast?"USD":null);
        return Map.of("role",role,"literal",Map.of("author","assistant","basis","model assumption","quantity",quantity));
    }

    private String currentValue(Projection view) {
        var grid=view.datasets().get("sensitivity");
        var current=grid.currentCell();
        return grid.rows().stream().filter(row->row.id().equals(current.row()))
                .findFirst().orElseThrow().cells().get(current.column());
    }

    @Test void versionTwoDispatchPreviewApplyAndEndAreLocalAndReversible() throws Exception {
        var link=deliver(json.writeValueAsString(Map.of("method","dcf","version","2","operands",List.of(
                assumption("wacc","0.10","ratio"),assumption("growth","0","ratio"),assumption("stable","1","number"),
                assumption("fcff1","100","money")))),List.of());
        var base=read(first,link);
        assertTrue(base.summaryMarkdown().contains("1000.00 USD"));
        assertEquals("1000.00",currentValue(base));
        var preview=new Command.Preview(1,base.baseRef(),0,1,Map.of("growth","0.1000"));
        String body=send(first,"POST",route(link)+"/preview",json.writeValueAsString(preview),200);
        assertTrue(body.contains("折现率"));
        assertNull(json.readValue(body,Projection.Preview.class).projection().datasets().get("sensitivity").currentCell());
        assertEquals(base.baseRef(),read(first,link).baseRef());
        var request=new Command(UUID.randomUUID(),1,base.baseRef(),0,"apply",Map.of("wacc","0.1200"));
        send(first,"POST",route(link)+"/commands",json.writeValueAsString(request),200);
        var next=json.readValue(send(first,"GET",route(link)+"?revision=2","",200),Projection.class);
        assertTrue(next.summaryMarkdown().contains("833.33 USD"));
        assertEquals("833.33",currentValue(next));
        assertEquals("1000.00",currentValue(read(first,link)));
        assertEquals("scenario",next.link().status());
        command(first,next,"end");
        var ended=json.readValue(send(first,"GET",route(link)+"?revision=3","",200),Projection.class);
        assertTrue(ended.summaryMarkdown().contains("1000.00 USD"));
        assertEquals("1000.00",currentValue(ended));
        assertEquals("ended",ended.link().status());
    }

    private Command.Receipt refresh(Projection current,String policy,String expected) throws Exception {
        var link=current.link();
        var request=new Command(UUID.randomUUID(),link.rev(),current.baseRef(),link.privacyEpoch(),"refresh",
                policy==null?Map.of():Map.of("scenarioPolicy",policy));
        var url=route(link)+"/commands";
        send(first,"POST",url,json.writeValueAsString(request),202);
        for (int i=0;i<100;i++) {
            var poll=HttpRequest.newBuilder(URI.create(host+url+"/"+request.commandId())).header("Origin",ORIGIN).build();
            var response=first.send(poll,HttpResponse.BodyHandlers.ofString());
            assertFalse(response.body().contains("probe-secret"));
            // A simultaneous commit can change the lease during GET. Retry the status read only.
            if (response.statusCode()==409) continue;
            assertEquals(200,response.statusCode());
            var status=json.readValue(response.body(),Command.Receipt.class);
            if (!Set.of("registered","running").contains(status.state())) {
                assertEquals(expected,status.state());
                assertEquals(status,json.readValue(send(first,"POST",url,json.writeValueAsString(request),200),
                        Command.Receipt.class));
                return status;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("refresh_not_settled");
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
        refresh(read(first,b1),null,"failed"); // A timestamped owner snapshot is never a live quote.
        var sim=deliver("""
                {"kind":"apply","changes":[{"targetRef":"XHKG","factor":"price","change":"relative","value":"0.10","unit":"ratio"}]}
                """,List.of());
        var head=read(first,sim);
        var missing=new Command(UUID.randomUUID(),5,head.baseRef(),head.link().privacyEpoch(),"refresh",Map.of());
        send(first,"POST",route(sim)+"/commands",json.writeValueAsString(missing),409);
        PortfolioQuotesDatabaseTest.approve(context.getBean(EvidenceStore.class),context.getBean(SourceRights.class),
                owner,cn,hk);
        assertEquals(5,refresh(head,"keep","succeeded").rev());
        var inspected=read(first,sim);
        assertEquals(head.baseRef(),inspected.baseRef());
        assertTrue(inspected.summaryMarkdown().contains("另看"));
        assertEquals(6,refresh(inspected,"reapply","succeeded").rev());
        var latest=json.readValue(send(first,"GET",route(sim)+"?revision=6","",200),Projection.class);
        assertNotEquals(head.baseRef(),latest.baseRef());
        assertTrue(latest.hidden());
        assertTrue(latest.summaryMarkdown().contains("4.81%"));
        assertEquals("scenario",latest.link().status());
        command(first,latest,"reveal");
        assertTrue(send(first,"GET",route(sim)+"?revision=6","",200).contains("2021.02"));
        send(first,"POST",route(sim)+"/projections",
                json.writeValueAsString(Map.of("revision",6,"privacyEpoch",latest.link().privacyEpoch(),
                        "purpose","export","format","text")),404);
        assertEquals(before,sql.queryForObject(digest,String.class));
        assertFalse(sql.queryForObject("SELECT is_called FROM position_mutations",Boolean.class));
        sql.execute("DROP TRIGGER immutable_positions ON finance_portfolio_position");
        var newer=material("portfolio",data("portfolio",false));
        refresh(latest,"end","superseded");
        assertTrue(send(first,"GET",route(sim)+"?revision=6","",200).contains(latest.baseRef().toString()));
        send(first,"DELETE",path+"/"+newer,"",200);
        send(first,"DELETE",path+"/"+ref,"",200);
        send(first,"GET",route(b1)+"?revision=4","",404);
        assertEquals(0,count(b1.resultId(),"finance_result","result_id"));
        assertEquals(0,sql.queryForObject("SELECT count(*) FROM conversation_tool_call WHERE receipt IS NOT NULL",Integer.class));
    }
}
