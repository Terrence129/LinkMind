package com.linkmind.conversation.work;

import com.linkmind.conversation.ConversationSchema;
import com.linkmind.conversation.session.Session;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="LINKMIND_CONCURRENCY_TESTS",matches="1")
@EnabledIfEnvironmentVariable(named="LINKMIND_DB_PORT",matches="(?!5432$)[1-9][0-9]{3,4}")
class WorkMigrationDatabaseTest {
    @Test void upgradePreservesLegacyWorkWithoutGrantingNewWebAuthority() {
        String schema="work_upgrade_"+UUID.randomUUID().toString().replace("-","");
        var env=System.getenv();
        String url="jdbc:postgresql://127.0.0.1:"+env.get("LINKMIND_DB_PORT")+"/linkmind_demo?currentSchema="+schema;
        var data=new DriverManagerDataSource(url,env.getOrDefault("LINKMIND_DB_USER",System.getProperty("user.name")),
                env.getOrDefault("LINKMIND_DB_PASSWORD",""));
        var db=new JdbcTemplate(data);
        db.execute("CREATE SCHEMA "+schema);
        try {
            Flyway.configure().dataSource(data).defaultSchema(schema).target("126").load().migrate();
            UUID main=UUID.randomUUID(), worker=UUID.randomUUID(), origin=UUID.randomUUID(), last=UUID.randomUUID();
            UUID message=UUID.randomUUID(), reply=UUID.randomUUID(), operation=UUID.randomUUID(), work=UUID.randomUUID();
            db.update("""
                INSERT INTO conversation(id,owner_id,entry,title,fixture_tools_version)
                VALUES(?,'synthetic','MAIN','旧会话',3),(?,'synthetic','WORKER','旧工作',3)
                """,main,worker);
            db.update("""
                INSERT INTO conversation_turn(id,conversation_id,entry,first_sequence,provider,model,configuration,state)
                VALUES(?,?,'MAIN',1,'fixture','fixture','{}','COMPLETED'),(?,?,'WORKER',1,'fixture','fixture','{}','COMPLETED')
                """,origin,main,last,worker);
            db.update("""
                INSERT INTO conversation_message(id,conversation_id,turn_id,sequence,role,client_message_id,text)
                VALUES(?,?,?,1,'user',gen_random_uuid(),'旧委托'),(?,?,?,2,'assistant',NULL,'已受理')
                """,message,main,origin,reply,main,origin);
            db.update("""
                INSERT INTO conversation_model_call(turn_id,sequence,purpose,input_cutoff,message_ids,assistant_message_id,accepted_at)
                VALUES(?,1,'INITIAL',1,jsonb_build_array(?::uuid),?,now())
                """,origin,message,reply);
            db.update("""
                INSERT INTO conversation_tool_call(turn_id,step,batch_index,call_id,tool,definition_version,
                    access_version,argument_hash,operation_id,state)
                VALUES(?,1,0,'original','accept_work',1,3,'fixture',?,'SUCCEEDED')
                """,origin,operation);
            db.update("""
                INSERT INTO delegated_work(id,main_id,worker_id,accepted_operation,origin_message_id,title,goal,grant_version,state,last_turn_id)
                VALUES(?,?,?,?,?,'旧工作','保留原授权',3,'WAITING',?)
                """,work,main,worker,operation,message,last);
            new ConversationSchema(data).ensureReady();
            assertEquals(Session.digest("旧委托"),db.queryForObject("""
                SELECT origin_revision FROM work_authorized WHERE owner_id='synthetic' AND id=? AND origin_conversation_id=?
                AND destination_kind='OWNER_WEB' AND origin_grant_version=3 AND assistant_generation=1
                """,String.class,work,main));
            assertEquals(0,db.queryForObject("SELECT count(*) FROM conversation_web_input",Integer.class));
            assertThrows(DataIntegrityViolationException.class,()->db.update(
                    "UPDATE delegated_work SET scope_grant_rev=1 WHERE id=?",work));
            db.update("UPDATE conversation SET fixture_tools_version=4 WHERE id=?",main);
            assertEquals(0,db.queryForObject("SELECT count(*) FROM work_authorized",Integer.class));
            assertEquals(1,db.queryForObject("SELECT count(*) FROM delegated_work WHERE id=?",Integer.class,work));
        } finally {
            db.execute("DROP SCHEMA "+schema+" CASCADE");
        }
    }
}
