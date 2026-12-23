package com.linkmind.finance;

import com.linkmind.agent.tool.AgentTool.Scope;
import com.linkmind.connector.ConnectorMapper;
import com.linkmind.conversation.turn.Turn;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.HashMap;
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
