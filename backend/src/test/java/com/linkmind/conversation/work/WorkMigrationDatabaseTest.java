package com.linkmind.conversation.work;

import com.linkmind.conversation.ConversationSchema;
import com.linkmind.conversation.session.Session;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.io.IOException;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="LINKMIND_CONCURRENCY_TESTS",matches="1")
@EnabledIfEnvironmentVariable(named="LINKMIND_DB_PORT",matches="(?!5432$)[1-9][0-9]{3,4}")
class WorkMigrationDatabaseTest {
    private record Legacy(DriverManagerDataSource data,JdbcTemplate db,String schema,UUID main,UUID work) {}

    private void withLegacyWork(Consumer<Legacy> verify) {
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
            verify.accept(new Legacy(data,db,schema,main,work));
        } finally {
            db.execute("DROP SCHEMA "+schema+" CASCADE");
        }
    }

    @Test void standaloneImPreviewAddsOnlyMissingCalendarMigrations(@TempDir Path preview) throws IOException {
        // Recreate the actual IM distribution, without manufacturing Flyway history rows.
        try (var files=Files.list(Path.of("src/main/resources/db/migration"))) {
            for (var file:files.toList()) {
                String name=file.getFileName().toString();
                if (!name.matches("V[0-9]+(_[0-9]+)*__.*[.]sql")) continue;
                int version=Integer.parseInt(name.substring(1,name.indexOf("_")));
                if (version<=135 || version>=170 && version<=182) Files.copy(file,preview.resolve(name));
            }
        }
        withLegacyWork(seed->{
            var db=seed.db();
            Flyway.configure().dataSource(seed.data()).locations("filesystem:"+preview).load().migrate();
            assertEquals(0,db.queryForObject("SELECT count(*) FROM flyway_schema_history WHERE version='136'",Integer.class));
            var room=UUID.randomUUID();
            db.update("INSERT INTO im_room(id,kind,title) VALUES(?,'GROUP','升级保留')",room);
            new ConversationSchema(seed.data()).ensureReady();
            new ConversationSchema(seed.data()).ensureReady();
            assertEquals(6,db.queryForObject("""
                SELECT count(*) FROM flyway_schema_history WHERE version IN ('136','137','138','139','140','141') AND success
                """,Integer.class));
            assertEquals(1,db.queryForObject("SELECT count(*) FROM im_room WHERE id=?",Integer.class,room));
            assertEquals(1,db.queryForObject("SELECT count(*) FROM work_authorized WHERE id=?",Integer.class,seed.work()));
            Flyway.configure().dataSource(seed.data()).load().validate();
        });
    }

    @Test void upgradePreservesLegacyWorkWithoutGrantingNewWebAuthority() {
        withLegacyWork(seed->{
            var db=seed.db();
            var main=seed.main();
            var work=seed.work();
            new ConversationSchema(seed.data()).ensureReady();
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
        });
    }

    private UUID readAt140(Legacy seed,int sequence) {
        var db=seed.db();
        UUID turn=UUID.randomUUID(), question=UUID.randomUUID(), answer=UUID.randomUUID(), read=UUID.randomUUID();
        db.update("""
            INSERT INTO conversation_turn(id,conversation_id,entry,first_sequence,provider,model,configuration,state,call_sequence)
            VALUES(?,?,'MAIN',?,'fixture','fixture','{}','COMPLETED',1)
            """,turn,seed.main(),sequence);
        db.update("""
            INSERT INTO conversation_message(id,conversation_id,turn_id,sequence,role,client_message_id,text,model_step)
            VALUES(?,?,?,?,'user',gen_random_uuid(),'查看进展',1),(?,?,?,?,'assistant',NULL,'',NULL)
            """,question,seed.main(),turn,sequence,answer,seed.main(),turn,sequence+1);
        db.update("""
            INSERT INTO conversation_model_call(turn_id,sequence,purpose,input_cutoff,message_ids,assistant_message_id,accepted_at)
            VALUES(?,1,'INITIAL',?,jsonb_build_array(?::uuid),?,now())
            """,turn,sequence,question,answer);
        assertEquals(1,db.update("""
            INSERT INTO conversation_tool_call(turn_id,step,batch_index,call_id,tool,definition_version,
                    access_version,argument_hash,operation_id,state,receipt,settled_at)
            SELECT ?,1,0,'status','read_work',1,3,'fixture',?,'SUCCEEDED',
                jsonb_build_object('id',w.id,'version',w.version,'title',w.title,'state',w.state,'deliveries','[]'::jsonb,
                    'sources',coalesce((SELECT jsonb_agg(jsonb_build_object('id',s.id,'threadId',s.conversation_id,
                        'title',h.title,'available',h.available,'observeAll',h.observe_all))
                        FROM channel_subscription s JOIN channel_thread h ON h.conversation_id=s.conversation_id
                        WHERE s.work_id=w.id),'[]'::jsonb)),now()
            FROM delegated_work w WHERE w.id=?
            """,turn,read,seed.work()));
        return read;
    }

    @Test void upgradeKeepsBothReadReceiptsButHidesOneWhoseSubscriptionCanNoLongerBeProven() {
        withLegacyWork(seed->{
            var db=seed.db();
            Flyway.configure().dataSource(seed.data()).defaultSchema(seed.schema()).target("140").load().migrate();
            UUID connection=UUID.randomUUID(), thread=UUID.randomUUID(), subscription=UUID.randomUUID();
            db.update("""
                INSERT INTO channel_connection(id,owner_id,account_id,own_username,enabled,version,cursor,provider,model,
                        application,label,selected,receive_replies)
                VALUES(?,'synthetic','local','fixture',true,1,0,'fixture','fixture','test','合成渠道',true,true)
                """,connection);
            db.update("INSERT INTO conversation(id,owner_id,entry,title,fixture_tools_allowed) VALUES(?,'synthetic','EXTERNAL','旧群',false)",thread);
            db.update("""
                INSERT INTO channel_resource(owner_id,thread_id,conversation_id,title,kind,connection_id)
                VALUES('synthetic','room',?,'旧群','group',?)
                """,thread,connection);
            db.update("""
                INSERT INTO channel_subscription(id,work_id,conversation_id,account_id,bound_version)
                VALUES(?,?,?,'local',1)
                """,subscription,seed.work(),thread);
            UUID removed=readAt140(seed,3);
            assertEquals(subscription,db.queryForObject("""
                SELECT (receipt#>>'{sources,0,id}')::uuid FROM conversation_tool_call WHERE operation_id=?
                """,UUID.class,removed));
            assertEquals(1,db.update("DELETE FROM channel_subscription WHERE id=?",subscription));
            db.update("UPDATE delegated_work SET version=version+1 WHERE id=?",seed.work());
            UUID independent=readAt140(seed,5);
            assertEquals(0,db.queryForObject("""
                SELECT jsonb_array_length(receipt->'sources') FROM conversation_tool_call WHERE operation_id=?
                """,Integer.class,independent));
            String reads="SELECT operation_id,receipt::text FROM conversation_tool_call WHERE tool='read_work' AND state='SUCCEEDED' ORDER BY operation_id";
            var before=db.queryForList(reads);
            assertEquals(2,before.size());
            String readable="SELECT work_receipt_readable(?)";
            assertTrue(db.queryForObject(readable,Boolean.class,removed));
            assertTrue(db.queryForObject(readable,Boolean.class,independent));

            new ConversationSchema(seed.data()).ensureReady();
            assertEquals(before,db.queryForList(reads));
            assertTrue(db.queryForObject(readable,Boolean.class,independent));
            assertTrue(db.queryForObject("SELECT work_read_current(?)",Boolean.class,independent));
            assertFalse(db.queryForObject(readable,Boolean.class,removed));
            assertFalse(db.queryForObject("SELECT work_read_current(?)",Boolean.class,removed));
            assertEquals(2,db.queryForObject("SELECT count(*) FROM work_receipt_dependency WHERE work_id=?",Integer.class,seed.work()));
            assertFalse(db.queryForObject("SELECT resolved FROM work_receipt_dependency WHERE operation_id=?",Boolean.class,removed));
        });
    }
}
