package com.linkmind.finance;

import com.linkmind.agent.tool.AgentTool.Scope;
import com.linkmind.connector.ConnectorMapper;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.finance.result.FinanceResult;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="LINKMIND_MEMORY_DATABASE_TESTS",matches="1")
@EnabledIfEnvironmentVariable(named="LINKMIND_MEMORY_TEST_SCHEMA",matches="memory_test_[a-f0-9]{32}")
@EnabledIfEnvironmentVariable(named="LINKMIND_DB_PORT",matches="[0-9]{4,5}")
class FinancialAnalysisDatabaseTest {
    private void database(BiConsumer<AnnotationConfigApplicationContext,JdbcTemplate> test) {
        var env=System.getenv();
        var schema="memory_test_"+UUID.randomUUID().toString().replace("-","");
        var data=new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:"+env.get("LINKMIND_DB_PORT")
                +"/linkmind_demo?currentSchema="+schema,env.getOrDefault("LINKMIND_DB_USER",System.getProperty("user.name")),
                env.getOrDefault("LINKMIND_DB_PASSWORD",""));
        var sql=new JdbcTemplate(data);
        sql.execute("CREATE SCHEMA "+schema);
        try (var context=new AnnotationConfigApplicationContext()) {
            Flyway.configure().dataSource(data).schemas(schema).load().migrate();
            context.registerBean(DataSource.class,()->data);
            context.scan("com.linkmind.persistence");
            context.refresh();
            new TransactionTemplate(new DataSourceTransactionManager(data)).executeWithoutResult(tx->{
                tx.setRollbackOnly();
                test.accept(context,sql);
            });
        } finally {
            sql.execute("DROP SCHEMA "+schema+" CASCADE");
        }
    }

    @Test void onlyCurrentDeliveredOperationCanSupplyEitherDataShape() {
        database((context,jdbc)->{
            var turn=new Turn(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID().toString(),null,null,null);
            var scope=new Scope(turn,"CHAT",1,false,true,false);
            var json=new ObjectMapper();
            var db=context.getBean(ConnectorMapper.class);
            var mapper=context.getBean(ConversationMapper.class);
            var tool=new FinancialAnalysis(db,json);
            var id=turn.turnId();
            var chat=turn.conversationId();
            var owner=turn.owner();
            var connection=UUID.randomUUID();
            jdbc.update("INSERT INTO conversation(id,owner_id,entry,title) VALUES(?,?,'CHAT','fixture')",chat,owner);
            jdbc.update("""
                    INSERT INTO conversation_turn(id,conversation_id,entry,first_sequence,provider,model,configuration,state)
                    VALUES(?,?,'CHAT',1,'fixture','fixture','{}','RUNNING')
                    """,id,chat);
            jdbc.update("""
                    INSERT INTO app_connection(id,owner_id,name,account,endpoint,auth,status)
                    VALUES(?,?,'fixture','fixture','https://example.invalid','NONE','READY')
                    """,connection,owner);
            var grant=UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO finance_rights(owner_id,id,rights_version,source_family,protocol,market,dataset,
                        region,policy_version,connection_id,connection_version,valid_from,expires_at,policy)
                    VALUES(?,?,1,'fixture','MCP','CN','statement','local','1',?,1,now()-interval '1 hour',
                      now()+interval '1 hour','{"fields":["/rows/0/x","/data/rows/0/x"],"permissions":{
                       "READ":{"OWNER_WEB":"ALLOW"},"CALCULATE":{"OWNER_WEB":"ALLOW"},
                       "DISPLAY":{"OWNER_WEB":"ALLOW"},
                       "MODEL":{"fixture/fixture":"ALLOW"}}}')
                    """,owner,grant,connection);
            var reply=mapper.insertMessage(UUID.randomUUID(),chat,id,1,"assistant",null,"");
            mapper.insertModelCall(new ConversationMapper.ModelCall(id,"INITIAL",1,"[]",reply.id(),
                    "[]","[]","[]",null,100,1,null,null));
            for (int i=0;i<2;i++) {
                var request=UUID.randomUUID();
                mapper.insertTools(List.of(new ConversationMapper.ToolRow(chat,request,id,1,i,"read-"+i,
                        "connector_call",1,1,"hash","PROPOSED",null,null)));
                mapper.dispatchTool(request).orElseThrow();
                jdbc.update("""
                        INSERT INTO connector_operation(id,owner_id,conversation_id,source_turn,cutoff,connection_id,
                            revision,kind,payload,state) VALUES(?,?,?,?,1,?,1,'CALL','{"tool":"statement","name":"fixture"}','RETURNED' )
                        """,request,owner,chat,id,connection);
                assertTrue(db.evidence(owner,id,request).isEmpty());
                var data=json.createObjectNode();
                (i==0?data:data.putObject("data")).putArray("rows").addObject().put("x",55).put("restricted",999);
                jdbc.update("UPDATE connector_operation SET result=? WHERE id=?",data.toString(),request);
                var receipt=json.createObjectNode().put("source","fixture").put("tool","statement")
                        .put("requestId",request.toString());
                receipt.set("data",data);
                mapper.settleTool(request,"SUCCEEDED",null,receipt.toString()).orElseThrow();
                assertTrue(db.evidence("another",id,request).isEmpty());
                assertTrue(db.evidence(owner,UUID.randomUUID(),request).isEmpty());
                var ref=request+(i==0?"#/rows/0/x":"#/data/rows/0/x");
                var args=json.readTree("""
                        {"entity":"fixture","unit":"CNY","scope":"consolidated",
                        "periods":[{"end":"2025-12-31","basis":"annual","operatingCash":"%s"}]}
                        """.formatted(ref));
                assertEquals(55,tool.read(scope,args).orElseThrow()
                        .at("/statements/2025-12-31/inputs/operatingCash/value").asInt());
                assertTrue(tool.read(scope,json.readTree(args.toString().replace("/0/x","/0/restricted"))).isEmpty());
                jdbc.execute("SAVEPOINT missing_read");
                jdbc.update("UPDATE finance_rights SET policy=policy #- '{permissions,READ}' WHERE id=?",grant);
                assertTrue(tool.read(scope,args).isEmpty());
                jdbc.execute("ROLLBACK TO SAVEPOINT missing_read");
                jdbc.execute("SAVEPOINT revoke_source");
                jdbc.update("UPDATE finance_rights SET revoked_at=now() WHERE id=?",grant);
                assertTrue(tool.read(scope,args).isEmpty());
                jdbc.execute("ROLLBACK TO SAVEPOINT revoke_source");
                data.put("code",4001);
                jdbc.update("UPDATE connector_operation SET result=? WHERE id=?",data.toString(),request);
                jdbc.update("UPDATE conversation_tool_call SET receipt=?::jsonb WHERE operation_id=?",receipt.toString(),request);
                assertTrue(tool.read(scope,args).isEmpty());
                data.remove("code");
                jdbc.update("UPDATE connector_operation SET result=? WHERE id=?",data.toString(),request);
                jdbc.update("UPDATE conversation_tool_call SET receipt=?::jsonb WHERE operation_id=?",receipt.toString(),request);
                assertTrue(db.evidence(owner,id,request).isPresent());
                assertTrue(tool.read(new Scope(turn,"CHAT",1,true,true,false),args).isEmpty());
                jdbc.execute("SAVEPOINT version_change");
                jdbc.update("UPDATE app_connection SET version=2 WHERE id=?",connection);
                assertTrue(db.evidence(owner,id,request).isEmpty());
                jdbc.execute("ROLLBACK TO SAVEPOINT version_change");
                jdbc.update("UPDATE connector_operation SET created_at=now()-interval '1 day' WHERE id=?",request);
                assertTrue(tool.read(scope,args).isEmpty());
                jdbc.update("UPDATE connector_operation SET created_at=now() WHERE id=?",request);
                if(i==1) {
                    mapper.insertMessage(UUID.randomUUID(),chat,id,2,"user",UUID.randomUUID(),"new instructions");
                    assertTrue(db.evidence(owner,id,request).isEmpty());
                }
            }
        });
    }

    @Test void financePayloadRequiresOwnerProviderRevisionAndUnexpiredRights() {
        database((context,jdbc)->{
            var db=context.getBean(FinanceResult.class);
            var result=UUID.randomUUID();
            db.append(new FinanceResult.Revision("owner",result,1,"research",null,"2","{}",OffsetDateTime.now().plusHours(1)));
            assertEquals("{}",db.read("owner",result,1,"research").orElseThrow().payload());
            assertTrue(db.read("another",result,1,"research").isEmpty());
            assertTrue(db.read("owner",result,1,"portfolio").isEmpty());
            assertTrue(db.read("owner",result,2,"research").isEmpty());
            db.append(new FinanceResult.Revision("owner",result,2,"research",null,"2","{}",OffsetDateTime.now().minusHours(1)));
            assertTrue(db.read("owner",result,2,"research").isEmpty());
        });
    }
}
