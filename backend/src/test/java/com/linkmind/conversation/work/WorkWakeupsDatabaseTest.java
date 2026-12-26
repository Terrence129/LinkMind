package com.linkmind.conversation.work;

import com.linkmind.LinkMindApplication;
import com.linkmind.conversation.ConversationSchema;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Duration;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Dedicated random schema. No HTTP session, configured channel or online model. */
@EnabledIfEnvironmentVariable(named="LINKMIND_CONCURRENCY_TESTS",matches="1")
@EnabledIfEnvironmentVariable(named="LINKMIND_DB_PORT",matches="(?!5432$)[1-9][0-9]{3,4}")
class WorkWakeupsDatabaseTest {
    private final String schema="wake_test_"+UUID.randomUUID().toString().replace("-","");
    private final String url="jdbc:postgresql://127.0.0.1:"+System.getenv("LINKMIND_DB_PORT")+"/linkmind_demo?currentSchema="+schema;
    private JdbcTemplate db;

    @BeforeEach void open() {
        var env=System.getenv();
        db=new JdbcTemplate(new DriverManagerDataSource(url,env.getOrDefault("LINKMIND_DB_USER",System.getProperty("user.name")),
                env.getOrDefault("LINKMIND_DB_PASSWORD","")));
        db.execute("CREATE SCHEMA "+schema);
    }

    @AfterEach void close() { db.execute("DROP SCHEMA "+schema+" CASCADE"); }

    private ConfigurableApplicationContext start() {
        return new SpringApplicationBuilder(LinkMindApplication.class).profiles("replay").run(
                "--server.port=0","--server.address=127.0.0.1","--spring.datasource.url="+url,
                "--linkmind.replay.password-a=alpha","--linkmind.replay.password-b=beta",
                "--linkmind.model.primary.provider=fixture","--linkmind.model.primary.id=fixture",
                "--linkmind.model.primary.protocol=deepseek-chat","--linkmind.model.primary.key=fixture",
                "--linkmind.model.primary.url=http://127.0.0.1:1/unused",
                "--LINKMIND_CUSTOM_CONTEXT_WINDOW=131072","--LINKMIND_CUSTOM_MAX_OUTPUT=16384");
    }

    private void seed(String owner,int count) {
        db.update("""
            INSERT INTO conversation(id,owner_id,entry,title,fixture_tools_allowed,fixture_tools_version)
            SELECT gen_random_uuid(),?,CASE WHEN n=0 THEN 'MAIN' ELSE 'WORKER' END,'fixture',true,1
            FROM generate_series(0,?) n
            """,owner,count);
        db.update("""
            INSERT INTO work_scope_grant(owner_id,id,rev,conversation_id,origin_action,fingerprint,scope,expires_at)
            SELECT c.owner_id,c.id,1,m.id,gen_random_uuid(),'fixture','{}',now()+interval '1 day'
            FROM conversation c JOIN conversation m ON c.owner_id=m.owner_id AND m.entry='MAIN'
            WHERE c.owner_id=? AND c.entry='WORKER'
            """,owner);
        db.update("""
            INSERT INTO delegated_work(id,main_id,worker_id,title,goal,grant_version,state,owner_id,
                    origin_conversation_id,origin_grant_version,destination_kind,scope_grant_id,scope_grant_rev)
            SELECT id,conversation_id,id,'fixture','fixture',1,'WAITING',owner_id,conversation_id,1,'OWNER_WEB',id,rev
            FROM work_scope_grant WHERE owner_id=?
            """,owner);
    }

    @Test void coldStartConsumesOnlyAlarmBeforeAnyLogin() throws Exception {
        try (var first=start()) {
            var schema=first.getBean(ConversationSchema.class);
            first.getBean(WorkWakeups.class).initialize();
            assertFalse(schema.isReady(),"a new installation must remain lazy");
            schema.ensureReady();
            seed("replay-a",1);
            // Preserve the unanswered question. The due input must be buffered, not sent to a model.
            db.update("UPDATE delegated_work SET question='fixture'");
            db.update("INSERT INTO work_alarm SELECT gen_random_uuid(),id,now()+interval '1 day','fixture' FROM delegated_work");
        }
        assertEquals(0,db.queryForObject("SELECT count(*) FROM work_schedule",Integer.class));
        db.update("UPDATE work_alarm SET due_at=now()-interval '1 second'");
        try (var restarted=start()) {
            long deadline=System.nanoTime()+Duration.ofSeconds(12).toNanos();
            while (System.nanoTime()<deadline && !db.queryForObject("SELECT consumed FROM work_alarm",Boolean.class))
                Thread.sleep(100);
            assertTrue(restarted.getBean(ConversationSchema.class).isReady());
            assertTrue(db.queryForObject("SELECT consumed FROM work_alarm",Boolean.class));
            restarted.getBean(WorkWakeups.class).poll();
            assertEquals(1,db.queryForObject("SELECT count(*) FROM delegated_work_input WHERE source='alarm'",Integer.class));
            assertEquals(0,db.queryForObject("SELECT count(*) FROM conversation_turn",Integer.class));
        }
    }

    @Test void onlyMatchingWorkspaceBootstrapsAndInitCanRetry() {
        try (var app=start()) {
            var jobs=app.getBean(WorkWakeups.class);
            var readiness=app.getBean(ConversationSchema.class);
            new ConversationSchema(db.getDataSource()).ensureReady();
            seed("other-replay-namespace",1);
            jobs.initialize();
            assertFalse(readiness.isReady());
            readiness.beforeReady(new Runnable() {
                boolean first=true;
                @Override public void run() {
                    if (first) {
                        first=false;
                        throw new IllegalStateException("simulated transient failure");
                    }
                }
            });
            seed("replay-a",1);
            jobs.initialize();
            assertFalse(readiness.isReady());
            jobs.initialize();
            assertTrue(readiness.isReady());
        }
    }
}
