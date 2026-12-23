package com.linkmind.finance;

import com.linkmind.agent.tool.AgentTool.Scope;
import com.linkmind.connector.ConnectorMapper;
import com.linkmind.conversation.turn.Turn;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/** Run with scripts/replay-finance/database.py. The current cluster must match the random run before any DDL. */
@EnabledIfEnvironmentVariable(named="LINKMIND_FINANCE_QA_RUN",matches="[a-f0-9]{32}")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FinanceReplayTest {
    private final String run=System.getenv("LINKMIND_FINANCE_QA_RUN");
    private final ObjectMapper json=new ObjectMapper();
    private final AnnotationConfigApplicationContext context=new AnnotationConfigApplicationContext();
    private final UUID operation=UUID.randomUUID(), connection=UUID.randomUUID();
    private final Turn turn=new Turn(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID().toString(),null,null,null);
    private final Scope scope=new Scope(turn,"CHAT",1,false,true,false);
    private final String schema="qa_"+run;
    private JdbcTemplate db;
    private TransactionTemplate transaction;
    private ConnectorMapper mapper;
    private FinancialAnalysis tool;
    private DriverManagerDataSource data;
    private boolean hasRights;

    @BeforeAll void isolate() {
        var env=System.getenv();
        int port=Integer.parseInt(env.get("LINKMIND_DB_PORT"));
        assertTrue(port>1023 && port<=65535 && port!=5432);
        assertEquals("finance_qa_"+run,env.get("LINKMIND_DB_USER"));
        data=new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:"+port+"/linkmind_demo?currentSchema="+schema,
                env.get("LINKMIND_DB_USER"),env.get("LINKMIND_DB_PASSWORD"));
        db=new JdbcTemplate(data);
        assertEquals("finance_qa_"+run,db.queryForObject("SHOW cluster_name",String.class));
        Flyway.configure().dataSource(data).schemas(schema).target("126").load().migrate();
        db.update("INSERT INTO conversation(id,owner_id,entry,title) VALUES(?,?,'CHAT','qa')",turn.conversationId(),turn.owner());
        db.update("""
                INSERT INTO conversation_turn(id,conversation_id,entry,first_sequence,provider,model,configuration,state)
                VALUES(?,?,'CHAT',1,'fixture','qa','{}','COMPLETED')
                """,turn.turnId(),turn.conversationId());
        db.update("""
                INSERT INTO conversation_message(id,conversation_id,turn_id,sequence,role,client_message_id,text)
                VALUES(gen_random_uuid(),?,?,1,'user',gen_random_uuid(),'legacy')
                """,turn.conversationId(),turn.turnId());
        Flyway.configure().dataSource(data).schemas(schema).load().migrate();
        hasRights=Boolean.TRUE.equals(db.queryForObject("SELECT to_regclass('finance_rights') IS NOT NULL",Boolean.class));
        context.registerBean(DataSource.class,()->data);
        context.scan("com.linkmind.persistence");
        context.refresh();
        mapper=context.getBean(ConnectorMapper.class);
        tool=new FinancialAnalysis(mapper,json);
        transaction=new TransactionTemplate(new DataSourceTransactionManager(data));
    }

    @AfterAll void close() { context.close(); }

    @Test void oldHistorySurvivesAndMigrationCanRerun() {
        assertEquals(0,Flyway.configure().dataSource(data).schemas(schema).load().migrate().migrationsExecuted);
        assertEquals("legacy",db.queryForObject("SELECT text FROM conversation_message WHERE turn_id=?",String.class,turn.turnId()));
        assertTrue(hasRights,"I1 finance migration absent");
        assertEquals(List.of("127","128","129","130","131","132","133"),db.queryForList("""
                SELECT version FROM flyway_schema_history
                WHERE success AND version IN ('127','128','129','130','131','132','133')
                ORDER BY installed_rank
                """,String.class),"I1 missing or out-of-order migration");
    }

    private void withReceipt(String body, boolean grant, Runnable check) {
        transaction.executeWithoutResult(status->{
            status.setRollbackOnly();
            db.update("""
                    INSERT INTO app_connection(id,owner_id,name,account,endpoint,auth,status)
                    VALUES(?,?,'Q','synthetic','https://fixture.invalid','NONE','READY')
                    """,connection,turn.owner());
            db.update("""
                    INSERT INTO conversation_model_call(turn_id,sequence,purpose,input_cutoff,message_ids)
                    VALUES(?,1,'INITIAL',1,'[]')
                    """,turn.turnId());
            String receipt=json.createObjectNode().put("requestId",operation.toString()).put("tool","statements")
                    .put("source","Q").set("data",json.readTree(body)).toString();
            db.update("""
                    INSERT INTO conversation_tool_call(turn_id,step,batch_index,call_id,tool,definition_version,
                        access_version,argument_hash,operation_id,state,receipt)
                    VALUES(?,1,0,'q','connector_call',1,1,'q',?,'SUCCEEDED',?::jsonb)
                    """,turn.turnId(),operation,receipt);
            db.update("""
                    INSERT INTO connector_operation(id,owner_id,conversation_id,source_turn,cutoff,connection_id,
                        revision,kind,payload,state,result)
                    VALUES(?,?,?,?,1,?,1,'CALL','{"name":"Q","tool":"statements","arguments":{}}','RETURNED',?)
                    """,operation,turn.owner(),turn.conversationId(),turn.turnId(),connection,body);
            if (hasRights && grant) db.update("""
                    INSERT INTO finance_rights(owner_id,id,rights_version,source_family,protocol,market,dataset,region,
                        policy_version,connection_id,connection_version,valid_from,expires_at,policy)
                    VALUES(?,gen_random_uuid(),1,'Q','MCP','CN','statements','local','1',?,1,
                        now()-interval '1 hour',now()+interval '1 hour',
                        '{"fields":["/rows/0/x","/data/rows/0/x"],"permissions":{"CALCULATE":{"OWNER_WEB":"ALLOW"},
                         "DISPLAY":{"OWNER_WEB":"ALLOW"},"MODEL":{"fixture/qa":"ALLOW"}}}')
                    """,turn.owner(),connection);
            check.run();
        });
        assertEquals(0,db.queryForObject("SELECT count(*) FROM connector_operation WHERE id=?",Integer.class,operation));
    }

    private JsonNode request(String pointer) {
        return json.readTree("""
                {"entity":"Q","scope":"consolidated","unit":"CNY","periods":[
                {"basis":"annual","end":"2025-12-31","operatingCash":"%s#%s"}]}
                """.formatted(operation,pointer));
    }

    private void accepted(String pointer) {
        var result=tool.read(scope,request(pointer)).orElseThrow();
        var input=result.at("/statements/2025-12-31/inputs/operatingCash");
        assertEquals(73,input.path("value").asInt());
        assertEquals(operation+"#"+pointer,input.path("reference").asString());
    }

    private void denied(String pointer) {
        assertTrue(tool.read(scope,request(pointer)).isEmpty(),"A13 receipt must not resolve "+pointer);
    }

    private static final String ONE="{\"rows\":[{\"x\":73,\"private\":91}]}";

    @Test void receiptPointersAreRelativeToDeliveredData() {
        withReceipt(ONE,true,()->{
            accepted("/rows/0/x");
            denied("/data/rows/0/x");
            denied("/rows/1/x");
        });
        withReceipt("{\"code\":0,\"data\":"+ONE+"}",true,()->{
            accepted("/data/rows/0/x");
            denied("/rows/0/x");
        });
    }

    @Test void turnAndOwnerAreNotInterchangeable() {
        withReceipt(ONE,true,()->{
            accepted("/rows/0/x");
            assertTrue(mapper.evidence(turn.owner(),UUID.randomUUID(),operation).isEmpty());
            assertTrue(mapper.evidence(UUID.randomUUID().toString(),turn.turnId(),operation).isEmpty());
        });
    }

    @Test void laterInputApprovalExpiryAndRotatedConnectionInvalidateReads() {
        Consumer<Runnable> mutate=change->withReceipt(ONE,true,()->{
            accepted("/rows/0/x");
            change.run();
            denied("/rows/0/x");
        });
        mutate.accept(()->db.update("UPDATE connector_operation SET state='PENDING' WHERE id=?",operation));
        mutate.accept(()->db.update("UPDATE connector_operation SET created_at=now()-interval '1 day' WHERE id=?",operation));
        mutate.accept(()->db.update("UPDATE app_connection SET version=2 WHERE id=?",connection));
        mutate.accept(()->db.update("UPDATE app_connection SET status='PAUSED' WHERE id=?",connection));
        mutate.accept(()->db.update("""
                INSERT INTO conversation_message(id,conversation_id,turn_id,sequence,role,client_message_id,text)
                VALUES(gen_random_uuid(),?,?,2,'user',gen_random_uuid(),'new input')
                """,turn.conversationId(),turn.turnId()));
    }

    @Test void businessFailureCannotBecomeEvidence() {
        withReceipt("{\"code\":4001,\"data\":"+ONE+"}",true,()->denied("/data/rows/0/x"));
    }

    @Test void noImplicitRightsForOrdinaryReceipts() {
        withReceipt(ONE,false,()->denied("/rows/0/x"));
    }

    @Test void fieldsAreAuthorizedIndividually() {
        withReceipt(ONE,true,()->{
            accepted("/rows/0/x");
            denied("/rows/0/private");
        });
    }

    @Test void cannotSubstituteDifferentSourceOrData() {
        withReceipt(ONE,true,()->{
            accepted("/rows/0/x");
            db.update("UPDATE connector_operation SET result='{}' WHERE id=?",operation);
            denied("/rows/0/x");
        });
    }

    @Test void currentRevocationAlsoAppliesToAlreadyDeliveredFields() {
        withReceipt(ONE,true,()->{
            accepted("/rows/0/x");
            assertTrue(hasRights,"D7 no source revocation gate");
            db.update("UPDATE finance_rights SET revoked_at=now() WHERE connection_id=?",connection);
            denied("/rows/0/x");
        });
    }

    @Test void separateAudienceAndModelRightsAreRequired() {
        withReceipt(ONE,true,()->{
            accepted("/rows/0/x");
            for (var audience:List.of(new Scope(turn,"WORKER",1,false,true,false),
                    new Scope(turn,"MAIN",1,true,true,false),new Scope(turn,"CHAT",1,true,true,false),
                    new Scope(turn,"CHAT",1,false,false,false))) {
                assertFalse(tool.available(audience));
                assertTrue(tool.read(audience,request("/rows/0/x")).isEmpty(),"A5 dispatch bypass");
            }
            assertTrue(hasRights,"D7 no model gate");
            db.update("UPDATE conversation_turn SET model='another' WHERE id=?",turn.turnId());
            denied("/rows/0/x");
        });
        for (String permission:List.of("DISPLAY","MODEL","CALCULATE")) withReceipt(ONE,true,()->{
            accepted("/rows/0/x");
            db.update("UPDATE finance_rights SET policy=policy #- ARRAY['permissions',?] WHERE connection_id=?",
                    permission,connection);
            denied("/rows/0/x");
        });
    }

    @Test void expiryAndFutureGrantsDoNotAuthorizeReads() {
        assertTrue(hasRights,"D7 no source expiry gate");
        for (boolean future:List.of(true,false)) withReceipt(ONE,true,()->{
            accepted("/rows/0/x");
            db.update(future ? "UPDATE finance_rights SET valid_from=now()+interval '1 min' WHERE connection_id=?"
                    : "UPDATE finance_rights SET expires_at=now() WHERE connection_id=?",connection);
            denied("/rows/0/x");
        });
    }

    @Test void sourceAndRequestMustMatchTheStoredProposal() {
        for (var key:List.of("source","tool","requestId")) withReceipt(ONE,true,()->{
            accepted("/rows/0/x");
            db.update("UPDATE conversation_tool_call SET receipt=jsonb_set(receipt,ARRAY[?],'\"foreign\"') WHERE operation_id=?",
                    key,operation);
            denied("/rows/0/x");
        });
    }

    @Test void errorTruncationAndNestedFailureCannotSupplyNumbers() {
        for (String error:List.of("\"code\":1","\"success\":false","\"error\":\"limited\"",
                "\"isError\":true","\"truncated\":true")) {
            String bad="{"+error+","+ONE.substring(1);
            withReceipt(bad,true,()->denied("/rows/0/x"));
            withReceipt("{\"code\":0,\"data\":"+bad+"}",true,()->denied("/data/rows/0/x"));
        }
    }

    private void workState(UUID work,UUID workerTurn,boolean visible,boolean authorized,boolean live) {
        assertEquals(visible,db.queryForObject("SELECT EXISTS(SELECT FROM work_visible WHERE id=?)",Boolean.class,work));
        assertEquals(authorized,db.queryForObject("SELECT EXISTS(SELECT FROM work_authorized WHERE id=?)",Boolean.class,work));
        assertEquals(live,db.queryForObject("SELECT EXISTS(SELECT FROM channel_active_turn WHERE id=?)",Boolean.class,workerTurn));
        assertEquals(0,db.queryForObject("SELECT count(*) FROM channel_work_target WHERE work_id=?",Integer.class,work));
    }

    @Test void scopedWorkPreservesHistoryButCannotOutliveAnyGrantOrGeneration() {
        assertTrue(db.queryForObject("SELECT to_regclass('work_authorized') IS NOT NULL",Boolean.class),"W7 no origin check");
        var main=UUID.randomUUID();
        var worker=UUID.randomUUID();
        var workerTurn=UUID.randomUUID();
        var grant=UUID.randomUUID();
        var work=UUID.randomUUID();
        transaction.executeWithoutResult(status->{
            status.setRollbackOnly();
            db.update("""
                    INSERT INTO assistant_preferences(owner_id,revision,display_name,avatar,style,instructions,introduced,generation)
                    VALUES(?,1,'','','','',true,11)
                    """,turn.owner());
            db.update("""
                    INSERT INTO conversation(id,owner_id,entry,title,fixture_tools_version)
                    VALUES(?,?,'MAIN','qa',8),(?,?,'WORKER','qa',8)
                    """,main,turn.owner(),worker,turn.owner());
            db.update("UPDATE conversation SET fixture_tools_version=3 WHERE id=?",turn.conversationId());
            db.update("""
                    INSERT INTO conversation_turn(id,conversation_id,entry,first_sequence,provider,model,configuration,state)
                    VALUES(?,?,'WORKER',1,'fixture','qa','{}','COMPLETED')
                    """,workerTurn,worker);
            assertEquals(11,db.queryForObject("SELECT assistant_generation FROM conversation_turn WHERE id=?",Integer.class,workerTurn));
            db.update("""
                    INSERT INTO work_scope_grant(owner_id,id,rev,conversation_id,origin_action,fingerprint,scope,expires_at)
                    VALUES(?,?,4,?,gen_random_uuid(),'synthetic','{"source":"local"}',now()+interval '1 day')
                    """,turn.owner(),grant,turn.conversationId());
            db.update("""
                    INSERT INTO delegated_work(id,main_id,worker_id,title,goal,grant_version,state,last_turn_id,owner_id,
                        origin_conversation_id,origin_grant_version,assistant_generation,destination_kind,scope_grant_id,scope_grant_rev)
                    VALUES(?,?,?,'q','test',8,'ACTIVE',?,?,?,3,11,'OWNER_WEB',?,4)
                    """,work,main,worker,workerTurn,turn.owner(),turn.conversationId(),grant);
            workState(work,workerTurn,true,true,true);
            db.execute("SAVEPOINT populated");
            for (String change:List.of("origin_revision=repeat('a',64)","scope_grant_rev=NULL",
                    "scope_grant_id=NULL,scope_grant_rev=NULL","destination_kind='CHANNEL'")) {
                assertThrows(DataIntegrityViolationException.class,()->db.update("UPDATE delegated_work SET "+change+" WHERE id=?",work));
                db.execute("ROLLBACK TO SAVEPOINT populated");
            }
            for (var source:List.of(main,worker,turn.conversationId())) {
                db.update("UPDATE conversation SET fixture_tools_version=fixture_tools_version+1 WHERE id=?",source);
                workState(work,workerTurn,false,false,true);
                db.execute("ROLLBACK TO SAVEPOINT populated");
            }
            for (String edit:List.of("revoked_at=now()","created_at=now()-interval '1 day',expires_at=now()")) {
                db.update("UPDATE work_scope_grant SET "+edit+" WHERE id=?",grant);
                workState(work,workerTurn,true,false,true);
                db.execute("ROLLBACK TO SAVEPOINT populated");
            }
            db.update("UPDATE work_scope_grant SET conversation_id=? WHERE id=?",main,grant);
            workState(work,workerTurn,true,false,true);
            db.execute("ROLLBACK TO SAVEPOINT populated");
            db.update("UPDATE assistant_preferences SET paused=true WHERE owner_id=?",turn.owner());
            workState(work,workerTurn,true,false,false);
            db.update("UPDATE assistant_preferences SET paused=false,generation=12 WHERE owner_id=?",turn.owner());
            workState(work,workerTurn,true,false,false);
            db.execute("ROLLBACK TO SAVEPOINT populated");
            db.update("UPDATE assistant_preferences SET deleted=true WHERE owner_id=?",turn.owner());
            workState(work,workerTurn,true,false,false);
            db.execute("ROLLBACK TO SAVEPOINT populated");
            db.update("UPDATE conversation SET deleted_at=now() WHERE id=?",turn.conversationId());
            workState(work,workerTurn,false,false,true);
        });
        assertEquals(0,db.queryForObject("SELECT count(*) FROM delegated_work WHERE id=?",Integer.class,work));
    }

    @Test void mutationGuardDetectsEvenRolledBackAndZeroRowWrites() throws Exception {
        assertTrue(hasRights,"P6 requires the private-input schema");
        String guard=Files.readString(Path.of("..","scripts","replay-finance","position_guard.sql"));
        var ref=UUID.randomUUID();
        transaction.executeWithoutResult(status->{
            status.setRollbackOnly();
            db.update("""
                    INSERT INTO finance_rights(owner_id,id,rights_version,source_family,protocol,market,dataset,region,
                        policy_version,valid_from,expires_at,policy)
                    VALUES(?,?,1,'q','LOCAL','CN','synthetic','local','1',now(),now()+interval '1 hour','{}')
                    """,turn.owner(),ref);
            db.update("""
                    INSERT INTO finance_private_input(owner_id,id,revision,conversation_id,grant_version,kind,import_id,
                        confirm_id,fingerprint,rights_ref,rights_version,allow_export,as_of,base_currency,received_at,confirmed_at,expires_at)
                    VALUES(?,?,1,?,1,'portfolio',gen_random_uuid(),gen_random_uuid(),'fixture',?,1,false,
                        now(),'CNY',now(),now(),now()+interval '1 hour')
                    """,turn.owner(),ref,turn.conversationId(),ref);
            db.update("""
                    INSERT INTO finance_portfolio_position(owner_id,portfolio_version,revision,ordinal,position_id,kind,cash,currency)
                    VALUES(?,?,1,1,gen_random_uuid(),'cash',1,'CNY')
                    """,turn.owner(),ref);
            db.execute(guard);
            var prior=db.queryForMap("SELECT * FROM qa_position_state");
            assertEquals(1L,prior.get("lots"));
            assertEquals(0L,prior.get("attempts"));
            assertNotNull(prior.get("digest"));
            db.execute("SAVEPOINT counted");
            long attempts=0;
            for (String mutation:List.of("UPDATE finance_portfolio_position SET cash=2",
                    "DELETE FROM finance_portfolio_position WHERE false","TRUNCATE finance_portfolio_position",
                    "INSERT INTO finance_portfolio_position SELECT * FROM finance_portfolio_position WHERE false")) {
                var thrown=assertThrows(DataAccessException.class,()->db.execute(mutation));
                assertTrue(thrown.getMostSpecificCause().getMessage().contains("Synthetic portfolio is read only"));
                db.execute("ROLLBACK TO SAVEPOINT counted");
                var after=db.queryForMap("SELECT * FROM qa_position_state");
                assertEquals(prior.get("digest"),after.get("digest"));
                assertEquals(prior.get("lots"),after.get("lots"));
                assertEquals(++attempts,after.get("attempts"));
            }
        });
        assertNull(db.queryForObject("SELECT to_regclass('qa_position_state')::text",String.class));
    }

    @Test void currentLossIsNotANegativeBaseYear() {
        var result=tool.read(scope,json.readTree("""
                {"entity":"Q","scope":"consolidated","unit":"CNY","periods":[
                 {"basis":"annual","end":"2025-12-31","netIncome":-5,"operatingCash":4},
                 {"basis":"annual","end":"2024-12-31","netIncome":10,"operatingCash":-1}]}
                """)).orElseThrow().at("/statements/2025-12-31");
        assertEquals(-150,result.at("/yearOverYear/netIncome/growthPct").asInt());
        assertFalse(result.has("operatingCashToNetIncome"));
        assertFalse(result.at("/yearOverYear/operatingCash").has("growthPct"));
        assertEquals(5,result.at("/yearOverYear/operatingCash/change").asInt());
    }

    @Test void eachDcfPointMatchesIndependentRationalBackwardsValuation() throws Exception {
        var vectors=json.readTree(Path.of("target","qa-"+run+".json").toFile());
        int count=0;
        for (var vector:vectors) {
            var args=json.createObjectNode().put("entity","Q").put("scope","consolidated").put("unit","CNY millions");
            var dcf=args.putObject("dcf");
            for (var key:new String[]{"wacc","growth"}) dcf.put(key,new BigDecimal(vector.at("/dcf/"+key).asString()));
            var flows=dcf.putArray("fcff");
            vector.get("flows").forEach(flow->flows.add(new BigDecimal(flow.asString())));
            var cells=tool.read(scope,args).orElseThrow().get("enterpriseValues");
            var wanted=new HashMap<String,JsonNode>();
            for (var row:vector.get("expected")) wanted.put(row.get(0).asString()+"/"+row.get(1).asString(),row);
            assertEquals(wanted.size(),cells.size());
            for (var cell:cells) {
                var point=cell.get("wacc").decimalValue().setScale(8).toPlainString()+"/"
                        +cell.get("growth").decimalValue().setScale(8).toPlainString();
                var row=wanted.remove(point);
                assertNotNull(row,point);
                int index=2;
                for (var field:new String[]{"pvExplicit","pvTerminal","value"}) {
                    assertTrue(cell.get(field).isNumber());
                    assertEquals(0,new BigDecimal(row.get(index++).asString()).compareTo(cell.get(field).decimalValue()),field);
                }
                count++;
            }
            assertTrue(wanted.isEmpty());
        }
        assertEquals(51,count);
    }
}
