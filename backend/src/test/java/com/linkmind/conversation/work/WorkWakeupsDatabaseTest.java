package com.linkmind.conversation.work;

import com.linkmind.LinkMindApplication;
import com.linkmind.conversation.ConversationSchema;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.function.IntSupplier;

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

    private void scheduleAll() {
        db.update("""
            INSERT INTO work_schedule(work_id,day_mask,local_time,zone,next_at,fixed_text)
            SELECT id,127,'07:00','UTC',now()+interval '1 day','fixture' FROM delegated_work
            """);
    }

    @Test void aLockedPageCannotBlockTheNextOwnerOrTheNextWorker() throws Exception {
        new ConversationSchema(db.getDataSource()).ensureReady();
        seed("replay-a",56);
        seed("replay-b",1);
        scheduleAll();
        db.update("""
            UPDATE work_schedule s SET next_at=now()-CASE w.owner_id
                WHEN 'replay-a' THEN interval '2 seconds' ELSE interval '1 second' END
            FROM delegated_work w WHERE w.id=s.work_id
            """);
        try (var locks=db.getDataSource().getConnection();var statement=locks.createStatement()) {
            locks.setAutoCommit(false);
            statement.execute("""
                SELECT c.id FROM delegated_work w JOIN conversation c ON c.id=w.worker_id
                WHERE w.owner_id='replay-a' ORDER BY w.id LIMIT 55 FOR UPDATE OF c
                """);
            try (var app=start()) {
                waitForResults(2);
                assertEquals(2,db.queryForObject("""
                    SELECT count(DISTINCT w.owner_id) FROM delegated_work_message m JOIN delegated_work w ON w.id=m.work_id
                    """,Integer.class));
                // Competing redeliveries of the same page remain idempotent.
                var pending=app.getBean(WorkMapper.class).due(null);
                assertEquals(48,pending.size());
                var blocked=pending.getFirst();
                try (var client=db.getDataSource().getConnection();
                     var set=client.createStatement();
                     var lock=client.prepareStatement("SELECT id FROM conversation WHERE id=? FOR UPDATE")) {
                    client.setAutoCommit(false);
                    set.execute("SET LOCAL lock_timeout='250ms'");
                    lock.setObject(1,blocked.workId()); // synthetic worker_id equals work_id
                    long started=System.nanoTime();
                    var timeout=assertThrows(SQLException.class,lock::executeQuery);
                    assertEquals("55P03",timeout.getSQLState());
                    long elapsed=System.nanoTime()-started;
                    client.rollback();
                    started=System.nanoTime();
                    assertFalse(app.getBean(WorkMapper.class).tryLock(blocked.owner(),blocked.workId()));
                    System.out.printf("WAKE_LOCK priorTimeoutMs=%.1f skippedMs=%.1f%n",elapsed/1e6,(System.nanoTime()-started)/1e6);
                }
                locks.rollback();
                var inbox=app.getBean(WorkInbox.class);
                long start=System.nanoTime();
                try (var pool=Executors.newFixedThreadPool(3)) {
                    var scans=pool.invokeAll(Collections.nCopies(3,()->{
                        for (var slot:pending) inbox.wake(slot.owner(),slot);
                        return true;
                    }));
                    for (var scan:scans) assertEquals(Boolean.TRUE,scan.get());
                }
                waitForResults(57);
                assertEquals(57,db.queryForObject("SELECT count(*) FROM work_schedule_run",Integer.class));
                System.out.printf("WAKE_LOCK simultaneousScans=3 unique=57 elapsedMs=%.1f%n",(System.nanoTime()-start)/1e6);
            }
        }
    }

    private void waitForResults(int expected) throws Exception {
        long deadline=System.nanoTime()+Duration.ofSeconds(20).toNanos();
        while (System.nanoTime()<deadline) {
            if (db.queryForObject("SELECT count(*) FROM delegated_work_message",Integer.class)==expected) return;
            Thread.sleep(100);
        }
        assertEquals(expected,db.queryForObject("SELECT count(*) FROM delegated_work_message",Integer.class));
    }

    @Test @EnabledIfEnvironmentVariable(named="LINKMIND_WAKEUP_BENCHMARK",matches="1")
    void compareDiscoveryOnIdenticalRows() throws Exception {
        String[] sql;
        try (var file=getClass().getResourceAsStream("/work-wakeups-baseline.sql")) {
            sql=new String(file.readAllBytes(),StandardCharsets.UTF_8).split(";");
        }
        var bootstrap=db;
        try (var app=start()) {
            new ConversationSchema(db.getDataSource()).ensureReady();
            db=app.getBean(JdbcTemplate.class);
            var work=app.getBean(WorkMapper.class);
            var factory=app.getBean(org.apache.ibatis.session.SqlSessionFactory.class);
            var query=factory.getConfiguration().getMappedStatement(WorkMapper.class.getName()+".due");
            String page=query.getBoundSql(Collections.singletonMap("cursor",null)).getSql();
            String maintenance=factory.getConfiguration().getMappedStatement(WorkMapper.class.getName()+".maintenance")
                    .getBoundSql(null).getSql();
            // Uncommitted fixtures are invisible to background jobs. Use the same connection, rows,
            // planner statistics and bind parameters. Do not count a cached MyBatis query as a sample.
            app.getBean(TransactionTemplate.class).executeWithoutResult(tx->{
                tx.setRollbackOnly();
                seed("replay-a",4000);
                seed("replay-b",1000);
                scheduleAll();
                for (String name: new String[]{"conversation","work_scope_grant","delegated_work"}) db.execute("ANALYZE "+name);
                for (int count:new int[]{0,5,500,5000}) {
                    db.update("""
                        UPDATE work_schedule SET next_at=now()-interval '1 second'
                        WHERE work_id IN (SELECT work_id FROM work_schedule ORDER BY work_id LIMIT ?)
                        """,count);
                    db.execute("ANALYZE work_schedule");
                    assertEquals(Math.min(48,count),work.due(null).size());
                    IntSupplier before=()->db.queryForList(sql[0],String.class,"replay-a","replay-b").stream()
                            .mapToInt(owner->db.queryForList(sql[1],owner,owner).size()).sum();
                    IntSupplier after=()->db.queryForList(maintenance,new Object[0]).size()+db.queryForList(page,new Object[3]).size();
                    long[][] elapsed=new long[2][25];
                    int[] rows=new int[2];
                    for (int i=-5;i<25;i++) {
                        for (int step=0;step<2;step++) {
                            int variant=(i+step)&1;
                            long start=System.nanoTime();
                            rows[variant]=(variant==0 ? before : after).getAsInt();
                            if (i>=0) elapsed[variant][i]=System.nanoTime()-start;
                        }
                    }
                    for (int variant=0;variant<2;variant++) {
                        long[] times=elapsed[variant];
                        Arrays.sort(times);
                        System.out.printf("WAKE_SCAN due=%d variant=%s rows=%d p50=%.3fms p95=%.3fms%n",
                                count,variant==0 ? "prior" : "page",rows[variant],times[12]/1e6,times[23]/1e6);
                    }
                    for (String line:db.queryForList("EXPLAIN (ANALYZE, BUFFERS) "+page,String.class,null,null,null))
                        if (line.contains("work_schedule") || line.contains("work_alarm") || line.contains("Execution Time"))
                            System.out.println("WAKE_PLAN "+line);
                }
            });
        } finally { db=bootstrap; }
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
