package com.linkmind.channel;

import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.turn.TurnQueue;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Two database sessions, real mappers and synthetic owners in a private schema. */
@EnabledIfEnvironmentVariable(named="LINKMIND_CONCURRENCY_TESTS", matches="1")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ChannelConcurrencyDatabaseTest {
    private final String schema="concurrency_test_"+UUID.randomUUID().toString().replace("-","");
    private final AnnotationConfigApplicationContext context=new AnnotationConfigApplicationContext();
    private JdbcTemplate db;
    private TransactionTemplate transaction;
    private ChannelMapper channel;
    private ConversationMapper turns;

    @BeforeAll void connect() {
        var env=System.getenv();
        var data=new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:"+env.getOrDefault("LINKMIND_DB_PORT","5432")
                +"/linkmind_demo?currentSchema="+schema, env.getOrDefault("LINKMIND_DB_USER",System.getProperty("user.name")),
                env.getOrDefault("LINKMIND_DB_PASSWORD",""));
        var jdbc=new JdbcTemplate(data);
        jdbc.execute("CREATE SCHEMA "+schema);
        db=jdbc;
        Flyway.configure().dataSource(data).schemas(schema).load().migrate();
        context.registerBean(DataSource.class,()->data);
        context.scan("com.linkmind.persistence");
        context.refresh();
        channel=context.getBean(ChannelMapper.class);
        turns=context.getBean(ConversationMapper.class);
        transaction=new TransactionTemplate(new DataSourceTransactionManager(data));
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @AfterAll void close() {
        context.close();
        if (db!=null) db.execute("DROP SCHEMA "+schema+" CASCADE");
    }

    @Test void aSecondPollerCannotSpendAnExplorationReservationTwice() {
        var visits=context.getBean(ExplorationMapper.class);
        String owner="observer-"+UUID.randomUUID();
        var p=new ExplorationMapper.Preference(0,"IDLE",false,1,BigDecimal.ONE,false);
        assertEquals(1,visits.save(owner,p));
        assertEquals(0,visits.save(owner,p));
        var id=UUID.randomUUID();
        var target=new ExplorationMapper.Target(UUID.randomUUID(),UUID.randomUUID(),1,"wechat","peer","name",
                null,null,false,null,null,null);
        transaction.executeWithoutResult(first->{
            var current=visits.claim(owner).orElseThrow();
            transaction.executeWithoutResult(second->assertTrue(visits.claim(owner).isEmpty()));
            visits.reserve(id,owner,target,current,BigDecimal.ONE);
            visits.defer(owner,current.revision(),"RESERVED",180);
        });
        assertTrue(visits.claim(owner).isEmpty());
        assertEquals(1,visits.usage(owner).attempts());
        assertEquals(0,visits.usage(owner).used().compareTo(BigDecimal.ONE));
        assertEquals(1,visits.finish(id,null,"UNKNOWN_COST",0));
        assertEquals(0,visits.finish(id,BigDecimal.ZERO,"CANCELLED",0));
        assertEquals(0,visits.usage(owner).used().compareTo(BigDecimal.ONE));
    }

    @Test void admissionIsSharedAndFavorsTheOwnerWithFewerLiveTurns() {
        var owners=Set.of("busy","waiting");
        transaction.executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            assertTrue(turns.tryLockAdmission());
            transaction.executeWithoutResult(peer -> assertFalse(turns.tryLockAdmission()));
            for (int i=0;i<TurnQueue.CAPACITY;i++) chat("busy",true);
            chat("busy",false);
            var next=chat("waiting",false);
            assertTrue(turns.hasQueuedTurns());
            assertTrue(turns.lockNextQueuedConversation(owners,TurnQueue.CAPACITY).isEmpty());
            db.update("""
                    UPDATE conversation_turn SET worker_until=now()-interval '1 second'
                    WHERE id=(SELECT id FROM conversation_turn WHERE state='RUNNING' LIMIT 1)
                    """);
            assertEquals(next,turns.lockNextQueuedConversation(owners,TurnQueue.CAPACITY).orElseThrow());
        });
        transaction.executeWithoutResult(tx -> assertTrue(turns.tryLockAdmission()));
    }

    @Test void anUncommittedRenewalExcludesAdmissionAndAnExpiredLeaseCannotRevive() {
        transaction.executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            var conversation=chat("busy",true);
            var turn=db.queryForObject("SELECT id FROM conversation_turn WHERE conversation_id=?",UUID.class,conversation);
            var worker=db.queryForObject("SELECT worker_id FROM conversation_turn WHERE id=?",UUID.class,turn);
            turns.markSteer(turn, 7);
            assertEquals(7L, turns.renewWorker(turn,worker,10).orElseThrow());
            transaction.executeWithoutResult(peer -> assertFalse(turns.tryLockAdmission()));
            // Transaction time still predates expiry. A delayed heartbeat must use the actual time.
            db.update("UPDATE conversation_turn SET worker_until=clock_timestamp() WHERE id=?",turn);
            assertTrue(turns.renewWorker(turn,worker,10).isEmpty());
        });
        transaction.executeWithoutResult(peer -> assertTrue(turns.tryLockAdmission()));
    }

    private UUID chat(String owner, boolean running) {
        var id=UUID.randomUUID();
        db.update("INSERT INTO conversation(id,owner_id,entry,title) VALUES(?,?,'CHAT','test')",id,owner);
        db.update("""
                INSERT INTO conversation_turn(id,conversation_id,entry,first_sequence,provider,model,configuration,
                    state,worker_id,worker_until,created_at)
                VALUES(gen_random_uuid(),?,'CHAT',1,'fixture','test','{}',?,?,
                    CASE WHEN ? THEN now()+interval '1 minute' END,clock_timestamp())
                """,id,running?"RUNNING":"QUEUED",running?UUID.randomUUID():null,running);
        return id;
    }

    private ChannelMapper.Connection connect(String owner) {
        return connect(owner,owner);
    }

    private ChannelMapper.Connection connect(String owner,String account) {
        var c=new ChannelMapper.Connection(owner,account,account,true,1,0,"","","test","test",UUID.randomUUID());
        assertEquals(1,channel.enable(c));
        return channel.connection(owner,c.id()).orElseThrow();
    }

    private void queue(ChannelMapper.Connection c,String thread,int count) {
        var h=new ChannelMapper.Thread(c.ownerId(),thread,UUID.randomUUID(),thread,"direct","",null,true,null,0,c.id());
        channel.createConversation(h);
        channel.createThread(h);
        db.update("""
                INSERT INTO channel_event(id,owner_id,connection_id,thread_id,message_id,sender_id,grant_version,
                    text,decision,decision_text,decision_at,send_state)
                SELECT gen_random_uuid(),?,?,?,n::text,'sender',1,'input','REPLY','reply',
                       clock_timestamp()+n*interval '1 microsecond','QUEUED' FROM generate_series(1,?) n
                """,c.ownerId(),c.id(),thread,count);
    }

    @Test void differentApplicationsKeepIndependentRoutesDespiteIdenticalExternalIds() {
        transaction.executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            var wx=new ChannelMapper.Connection("one","same","self",true,1,0,"","","wechat","微信",UUID.randomUUID());
            var dy=new ChannelMapper.Connection("one","same","self",true,1,0,"","","douyin","抖音",UUID.randomUUID());
            assertEquals(1,channel.enable(wx));
            assertEquals(1,channel.enable(dy));
            assertEquals(2,channel.connections("one").size());
            var other=new ChannelMapper.Connection("one","other","self",true,1,0,"","","wechat","微信",UUID.randomUUID());
            assertEquals(0,channel.enable(other));
            assertTrue(channel.connection("other",dy.id()).isEmpty());
            for (var c:java.util.List.of(wx,dy)) {
                queue(c,"same",1);
                var h=channel.thread("one",c.id(),"same").orElseThrow();
                assertEquals(c.id(),channel.forThread("one",h.conversationId()).orElseThrow().id());
                var event=channel.message("one",c.id(),"same","1").orElseThrow();
                assertEquals(c.id(),event.connectionId());
                assertEquals(event.id(),channel.queued(c).getFirst().id());
                assertEquals(1,channel.advance(c,1));
            }
            var wxThread=channel.threads("one",wx.id()).getFirst().conversationId();
            assertEquals(0,channel.accessChange("one",dy.id(),new ChannelMapper.Access(wxThread,true,false,false,false,false,false)));
            assertEquals(1,channel.disable(dy));
            channel.cancelPending(dy.id(),null);
            assertTrue(channel.queued(dy).isEmpty());
            assertEquals(1,channel.queued(wx).size());
            assertTrue(channel.application("one","wechat").orElseThrow().enabled());
            assertEquals(1,channel.application("one","wechat").orElseThrow().cursor());
        });
    }

    @Test void switchingAccountsDoesNotTransferPendingRepliesOrControlOfTheCursor() {
        transaction.executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            var old=connect("one","old");
            queue(old,"same",1);
            var original=channel.queued(old).getFirst();
            db.update("UPDATE channel_connection SET selected=false WHERE id=?",old.id());
            var current=connect("one","current");
            queue(current,"same",1);
            assertTrue(channel.queued(old).isEmpty());
            assertEquals(0,channel.disable(old));
            assertEquals(0,channel.advance(old,1));
            assertEquals(1,channel.advance(current,1));
            assertEquals(0,channel.advance(current,2));
            channel.cancelPending(old.id(),null);
            var pending=channel.queued(current);
            assertEquals(1,pending.size());
            assertNotEquals(original.id(),pending.getFirst().id());
            assertEquals(current.id(),pending.getFirst().connectionId());
        });
    }

    @Test void aBacklogCannotHideAnotherAddressAndChecksRotateEvenWhenOffline() {
        transaction.executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            var c=connect("one");
            queue(c,"busy",12);
            queue(c,"other",1);
            var heads=channel.queued(c);
            assertEquals(2,heads.size());
            assertEquals("busy",heads.getFirst().threadId());
            assertEquals("1",heads.getFirst().messageId());
            assertEquals("other",heads.getLast().threadId());
            var first=heads.getFirst().id();
            assertEquals(1,channel.claimReply(first,c));
            assertEquals(java.util.List.of(heads.getLast()),channel.queued(c));
            channel.sendState(first,"UNKNOWN",null,null);
            assertEquals("2",channel.queued(c).getFirst().messageId());
            for (int i=0;i<9;i++) queue(c,"room"+i,1);
            var batch=channel.queued(c);
            assertEquals(10,batch.size());
            for (var item:batch) channel.checkReply(item.id(),item.sendState());
            assertEquals("room8",channel.queued(c).getFirst().threadId());
        });
    }

    @Test void aLatePreflightCannotEraseDispatchAndOnlyMatchingEvidenceCanSettleIt() {
        transaction.executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            var c=connect("one");
            var other=connect("two");
            queue(c,"same",1);
            queue(other,"same",1);
            var id=channel.queued(c).getFirst().id();
            assertEquals(0,channel.claimReply(id,other));
            assertEquals(1,channel.claimReply(id,c));
            assertEquals(0,channel.claimReply(id,c));
            channel.stopQueuedReply(id,"CANCELLED");
            channel.stopQueuedReply(id,"FAILED");
            assertEquals("DISPATCHED",channel.lockInbound(c.ownerId(),id).orElseThrow().sendState());
            channel.sendState(id,"UNKNOWN",null,null);
            db.update("UPDATE channel_event SET decision_at=now()-interval '2 hours',checked_at=now()-interval '6 minutes' WHERE id=?",id);
            assertEquals(id,channel.unsettled(c).getFirst().id());
            channel.sendState(id,"DISPATCHED","original",null);
            channel.sendState(id,"ACCEPTED","different","wrong");
            assertNull(channel.lockInbound(c.ownerId(),id).orElseThrow().serverId());
            channel.sendState(id,"ACCEPTED","original","proof");
            channel.sendState(id,"UNKNOWN",null,null);
            assertEquals("proof",channel.lockInbound(c.ownerId(),id).orElseThrow().serverId());
            assertTrue(channel.unsettled(c).isEmpty());
            assertEquals(1,channel.queued(other).size());
        });
    }
}
