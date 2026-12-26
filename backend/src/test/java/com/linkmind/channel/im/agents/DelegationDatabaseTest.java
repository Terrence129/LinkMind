package com.linkmind.channel.im.agents;

import com.linkmind.channel.im.ImService;
import com.linkmind.channel.im.media.ImMedia;
import com.linkmind.conversation.ConversationSchema;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;

import static com.linkmind.channel.im.agents.AgentMapper.Mode;
import static com.linkmind.channel.im.agents.Delegation.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="LINKMIND_IM_AGENT_TEST",matches="1")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DelegationDatabaseTest {
    private final String schema="im_agents_"+UUID.randomUUID().toString().replace("-","");
    private final AnnotationConfigApplicationContext context=new AnnotationConfigApplicationContext();
    private UUID a,b,c;
    private UUID room;
    private AgentRooms agents;
    private AgentMapper db;
    private JdbcTemplate sql;
    private TransactionTemplate tx;

    @BeforeAll void prepare() throws Exception {
        var env=System.getenv();
        var data=new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:"+env.getOrDefault("LINKMIND_DB_PORT","15763")
                +"/linkmind_im_agents?currentSchema="+schema,env.getOrDefault("LINKMIND_DB_USER",System.getProperty("user.name")),
                env.getOrDefault("LINKMIND_DB_PASSWORD",""));
        sql=new JdbcTemplate(data);
        sql.execute("CREATE SCHEMA "+schema);
        Flyway.configure().dataSource(data).schemas(schema).load().migrate();
        context.registerBean(DataSource.class,()->data);
        context.registerBean(ObjectMapper.class,()->new ObjectMapper());
        tx=new TransactionTemplate(new DataSourceTransactionManager(data));
        context.registerBean(TransactionTemplate.class,()->tx);
        context.scan("com.linkmind.persistence");
        context.register(ConversationSchema.class,ImMedia.class,ImService.class,AgentRooms.class,
                Class.forName("com.linkmind.channel.im.ImMessages"));
        context.refresh();
        agents=context.getBean(AgentRooms.class);
        db=context.getBean(AgentMapper.class);
    }

    @AfterAll void cleanup() {
        context.close();
        if (sql!=null) sql.execute("DROP SCHEMA IF EXISTS "+schema+" CASCADE");
    }

    @BeforeEach void room() {
        // Pair revisions intentionally span rooms. Each test therefore uses its own accounts.
        a=UUID.randomUUID();
        b=UUID.randomUUID();
        c=UUID.randomUUID();
        for (var owner:List.of(a,b,c))
            sql.update("INSERT INTO user_account(id,username,password_hash) VALUES(?,?,?)",owner,"s"+owner.toString().substring(0,8),"synthetic");
        room=UUID.randomUUID();
        sql.update("INSERT INTO im_room(id,kind,title,latest_seq) VALUES(?,'GROUP','合成测试',7)",room);
        for (var owner:List.of(a,b,c))
            sql.update("INSERT INTO im_member(room_id,owner,role,first_seq,read_seq) VALUES(?,?,'MEMBER',1,0)",room,owner);
        authorize(a,Mode.ACTIVE,0);
        authorize(b,Mode.ACTIVE,0);
    }

    private <T> T call(Supplier<T> run) { return tx.execute(status -> run.get()); }
    private AgentRooms.Snapshot authorize(UUID who,Mode mode,long version) {
        return call(()->agents.authorize(who,room,new AgentRooms.Access(1,version,mode,true)));
    }
    private Create create() {
        var snapshot=call(()->agents.snapshot(a,room));
        return new Create(UUID.randomUUID(),snapshot.epoch(),b,"安排会面","仅共享候选时间",
                Instant.now().plusSeconds(3600),null,null,grant(snapshot,a),grant(snapshot,b));
    }
    private long grant(AgentRooms.Snapshot snapshot,UUID owner) {
        return snapshot.grants().stream().filter(g->g.owner().equals(owner)).findFirst().orElseThrow().version();
    }
    private Task submit(Create req) { return call(()->agents.submit(a,room,req)); }
    private Task change(UUID who,Task task,Action action) {
        return call(()->agents.update(who,room,task.id(),new Change(task.version(),action,"新方案",null,null,null,null,1,1,1)));
    }
    private Task schedule(UUID who,Task task,Window window) {
        return call(()->agents.update(who,room,task.id(),new Change(task.version(),Action.AVAILABILITY,null,null,null,List.of(window),30,1,1,1)));
    }
    private Task view(UUID who) { return call(()->agents.snapshot(who,room).tasks().getFirst()); }

    private Task agreement() {
        var working=change(b,submit(create()),Action.ACCEPT);
        var offered=change(a,working,Action.PROPOSE);
        return change(b,change(a,offered,Action.CONFIRM),Action.CONFIRM);
    }

    @Test void inFlightCreationBindsBothGrantsEvenWhenOnlyMediaScopeChanged() {
        var sender=create();
        authorize(a,Mode.OFF,1);
        authorize(a,Mode.ACTIVE,2);
        assertThrows(ResponseStatusException.class,()->submit(sender));
        var recipient=create();
        authorize(b,Mode.OFF,1);
        authorize(b,Mode.ACTIVE,2);
        assertThrows(ResponseStatusException.class,()->submit(recipient));
        var media=create();
        call(()->agents.authorize(b,room,new AgentRooms.Access(1,3,Mode.ACTIVE,false)));
        assertThrows(ResponseStatusException.class,()->submit(media));
        assertTrue(call(()->agents.snapshot(b,room)).tasks().isEmpty());
        assertEquals(0,sql.queryForObject("""
                SELECT count(*) FROM im_delegation_event e JOIN im_delegation d ON d.id=e.task_id
                WHERE d.room_id=?""",Integer.class,room));
        var fresh=create();
        assertThrows(ResponseStatusException.class,()->submit(new Create(UUID.randomUUID(),1,b,fresh.goal(),
                fresh.scope(),fresh.expiresAt(),null,null,0,4)));
        var accepted=submit(fresh);
        assertEquals(accepted,submit(fresh));
        assertEquals(4,view(b).myGrantVersion());
        assertEquals(3,view(b).peerGrantVersion());
        var event=call(()->agents.events(b,room,accepted.id(),0)).getFirst();
        assertEquals(1,event.path("membership_epoch").asLong());
        assertEquals(3,event.path("initiator_grant_version").asLong());
        assertEquals(4,event.path("peer_grant_version").asLong());
    }

    @Test void staleAmendmentCannotChangeCompletedTaskButFreshApprovalCan() {
        var complete=agreement();
        authorize(b,Mode.OFF,1);
        authorize(b,Mode.ACTIVE,2);
        assertThrows(ResponseStatusException.class,()->change(a,complete,Action.PROPOSE));
        assertThrows(ResponseStatusException.class,()->change(b,complete,Action.CANCEL));
        var visible=view(a);
        assertEquals(State.COMPLETED,visible.state());
        assertEquals(5,visible.version());
        assertEquals(Set.of(a,b),Set.copyOf(visible.confirmedBy()));
        assertEquals(5,call(()->agents.events(a,room,complete.id(),0)).size());
        var fresh=new Change(visible.version(),Action.PROPOSE,"新批准",null,null,null,null,
                1,visible.myGrantVersion(),visible.peerGrantVersion());
        assertEquals(6,call(()->agents.update(a,room,complete.id(),fresh)).version());
    }

    private void block(UUID owner,UUID peer,boolean value) {
        sql.update("""
                INSERT INTO im_contact(owner,peer,status,blocked) VALUES(?,?,'NONE',?)
                ON CONFLICT(owner,peer) DO UPDATE SET blocked=excluded.blocked
                """,owner,peer,value);
    }

    @Test void pairRevisionRejectsSingleDelayedRequestsInBothDirectionsAndPreservesThirdParty() {
        authorize(c,Mode.ACTIVE,0);
        var completed=agreement();
        var delayed=create();
        var reverse=new Create(UUID.randomUUID(),1,a,"乙邀请甲","只提供交集",delayed.expiresAt(),null,null,1,1);
        var unrelated=new Create(UUID.randomUUID(),1,c,"甲邀请丙","只提供交集",delayed.expiresAt(),null,null,1,1);
        block(b,a,true);
        for (var g:call(()->agents.snapshot(c,room)).grants()) {
            assertEquals(g.owner().equals(c),g.canAddress());
            assertEquals(1,g.version());
        }
        assertFalse(view(a).canRevise());
        assertEquals(0,view(b).peerGrantVersion());
        assertTrue(call(()->agents.snapshot(a,room)).grants().stream().noneMatch(g->g.owner().equals(b)));
        assertEquals(403,assertThrows(ResponseStatusException.class,()->submit(new Create(UUID.randomUUID(),1,b,
                "阻止期间","只提供交集",delayed.expiresAt(),null,null,1,1))).getStatusCode().value());
        block(b,a,false);
        assertEquals(409,assertThrows(ResponseStatusException.class,()->submit(delayed)).getStatusCode().value());
        assertThrows(ResponseStatusException.class,()->call(()->agents.submit(b,room,reverse)));
        for (UUID actor:List.of(a,b)) {
            assertThrows(ResponseStatusException.class,()->change(actor,completed,Action.PROPOSE));
            assertThrows(ResponseStatusException.class,()->change(actor,completed,Action.CANCEL));
            var current=view(actor);
            assertEquals(State.COMPLETED,current.state());
            assertEquals(5,current.version());
            assertEquals(1,current.myGrantVersion());
            assertEquals(3,current.peerGrantVersion());
            assertEquals(5,call(()->agents.events(actor,room,completed.id(),0)).size());
            assertEquals(1,call(()->agents.snapshot(actor,room)).tasks().size());
        }
        var third=call(()->agents.snapshot(c,room));
        for (var g:third.grants()) {
            assertEquals(1,g.version()); // C still has an unchanged relationship with both A and B.
            assertEquals(g.owner().equals(c) ? 0 : 2,g.audienceRevision());
            assertTrue(g.canAddress());
        }
        var fresh=new Change(5,Action.PROPOSE,"重新批准",null,null,null,null,1,1,3);
        assertEquals(6,call(()->agents.update(a,room,completed.id(),fresh)).version());
        var event=call(()->agents.events(b,room,completed.id(),5)).getFirst();
        assertEquals(2,event.path("pair_revision").asLong());
        assertEquals(1,event.path("peer_grant_version").asLong());
        var duplicate=create();
        var approved=submit(duplicate);
        assertEquals(approved,submit(duplicate));
        block(a,b,true);
        block(a,b,false);
        assertThrows(ResponseStatusException.class,()->submit(duplicate));
        assertEquals(5,create().peerGrantVersion());
        assertEquals(1,submit(unrelated).peerGrantVersion());
        assertEquals(List.of(unrelated.id()),call(()->agents.snapshot(c,room)).tasks().stream().map(Task::id).toList());
    }

    @Test void concurrentPairMutationCannotSlipBetweenScopeValidationAndCommit() throws Exception {
        var pending=create();
        var acquired=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        try (var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            var mutation=executor.submit(()->call(()->{
                assertTrue(db.reservePair(b,a));
                block(b,a,true);
                acquired.countDown();
                try { assertTrue(release.await(5,TimeUnit.SECONDS)); }
                catch (InterruptedException ex) { throw new AssertionError(ex); }
                return true;
            }));
            try {
                assertTrue(acquired.await(5,TimeUnit.SECONDS));
                assertEquals(409,assertThrows(ResponseStatusException.class,()->submit(pending)).getStatusCode().value());
            } finally { release.countDown(); }
            assertTrue(mutation.get(5,TimeUnit.SECONDS));
        }
        block(b,a,false);
        assertThrows(ResponseStatusException.class,()->submit(pending));
        assertTrue(call(()->agents.snapshot(b,room)).tasks().isEmpty());
        assertEquals(State.SUBMITTED,submit(create()).state());
    }

    @Test void repeatedMembershipCannotReadOrReopenOldHistoryFromEitherSide() {
        var old=agreement();
        var canceled=change(a,submit(create()),Action.CANCEL);
        sql.update("DELETE FROM im_member WHERE room_id=? AND owner=?",room,b);
        sql.update("UPDATE im_room SET membership_epoch=2,latest_seq=8 WHERE id=?",room);
        sql.update("INSERT INTO im_member(room_id,owner,role,first_seq,read_seq) VALUES(?,?,'MEMBER',9,8)",room,b);
        sql.update("UPDATE im_room SET membership_epoch=3,latest_seq=9 WHERE id=?",room);
        assertTrue(call(()->agents.snapshot(b,room)).tasks().isEmpty());
        assertTrue(call(()->agents.events(b,room,old.id(),0)).isEmpty());
        assertTrue(call(()->agents.events(b,room,canceled.id(),0)).isEmpty());
        for (var who:List.of(a,b))
            call(()->agents.authorize(who,room,new AgentRooms.Access(3,2,Mode.ACTIVE,true)));
        assertThrows(ResponseStatusException.class,()->change(b,old,Action.PROPOSE));
        var replacement=new Change(5,Action.PROPOSE,"旧成员的修改",null,null,null,null,3,3,3);
        for (var who:List.of(a,b))
            assertThrows(ResponseStatusException.class,()->call(()->agents.update(who,room,old.id(),replacement)));
        assertFalse(db.attention(b).contains(room));
        assertTrue(call(()->agents.snapshot(b,room)).tasks().isEmpty());
        assertTrue(call(()->agents.events(b,room,old.id(),0)).isEmpty());
        assertTrue(context.getBean(DelegationMapper.class).forAgent(b,room).isEmpty());
        var kept=call(()->agents.snapshot(a,room)).tasks().stream().filter(t->t.id().equals(old.id())).findFirst().orElseThrow();
        assertFalse(kept.canRevise());
        assertEquals(5,kept.version());
        assertEquals(State.COMPLETED,kept.state());
        assertEquals(Set.of(a,b),Set.copyOf(kept.confirmedBy()));
        assertEquals(5,call(()->agents.events(a,room,old.id(),0)).size());
        var current=submit(create());
        assertTrue(current.canRevise());
        assertEquals(List.of(current.id()),call(()->agents.snapshot(b,room)).tasks().stream().map(Task::id).toList());
    }

    @Test void progressAndEvidenceIdentifyTheInviteeForBothReaders() {
        for (var action:List.of(Action.ACCEPT,Action.REJECT)) {
            var result=change(b,submit(create()),action);
            for (var who:List.of(a,b)) {
                var item=call(()->agents.snapshot(who,room)).tasks().stream()
                        .filter(t->t.id().equals(result.id())).findFirst().orElseThrow();
                assertEquals(action.name(),item.action());
                assertEquals(action==Action.ACCEPT ? "受邀方已接受协作，等待方案" : "受邀方已拒绝协作",item.progress());
                assertEquals(b.toString(),call(()->agents.events(who,room,item.id(),1)).getFirst().path("actor").asString());
            }
        }
    }

    @Test void privateSlotsMatchOnceAndOldAcceptanceCannotAuthorizeAnotherSlot() {
        var request=create();
        var submitted=submit(request);
        assertEquals(submitted,submit(request));
        assertThrows(ResponseStatusException.class,()->change(a,submitted,Action.ACCEPT));
        assertThrows(ResponseStatusException.class,()->change(c,submitted,Action.ACCEPT));
        assertTrue(call(()->agents.snapshot(c,room)).tasks().isEmpty());
        assertEquals(List.of(),call(()->agents.events(c,room,submitted.id(),0)));
        var accepted=change(b,submitted,Action.ACCEPT);
        var start=Instant.now().plusSeconds(7200).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        var first=schedule(a,accepted,new Window(start,start.plusSeconds(5400)));
        assertNull(view(b).startAt());
        assertNull(view(b).result());
        var proposed=schedule(b,first,new Window(start.plusSeconds(900),start.plusSeconds(4500)));
        assertEquals(start.plusSeconds(900),proposed.startAt());
        assertEquals(proposed.startAt().plusSeconds(1800),proposed.endAt());
        assertEquals(State.INPUT_REQUIRED,proposed.state());
        assertEquals(0,sql.queryForObject("SELECT count(*) FROM im_free_window WHERE task_id=?",Integer.class,first.id()));
        var partial=change(a,proposed,Action.CONFIRM);
        assertEquals(List.of(a),partial.confirmedBy());
        assertThrows(ResponseStatusException.class,()->change(a,partial,Action.CONFIRM));
        var revised=call(()->agents.update(b,room,partial.id(),new Change(partial.version(),Action.PROPOSE,"改期",
                start.plusSeconds(7200),start.plusSeconds(9000),null,null,1,1,1)));
        assertTrue(revised.confirmedBy().isEmpty());
        assertThrows(ResponseStatusException.class,()->change(b,partial,Action.CONFIRM));
        var once=change(b,revised,Action.CONFIRM);
        var completed=change(a,once,Action.CONFIRM);
        assertEquals(State.COMPLETED,completed.state());
        assertEquals("改期",completed.result());
        var amended=change(a,completed,Action.PROPOSE);
        assertNotEquals(completed.episode(),amended.episode());
        var canceled=change(a,amended,Action.CANCEL);
        assertEquals(State.CANCELED,canceled.state());
        assertThrows(ResponseStatusException.class,()->change(b,amended,Action.CONFIRM));
        assertEquals(canceled.version(),call(()->agents.events(a,room,submitted.id(),0)).size());
        assertEquals(0,sql.queryForObject("SELECT count(*) FROM im_message WHERE room_id=?",Integer.class,room));
    }

    @Test void activeGrantStartsAfterHistoryAndRevocationIsFinal() {
        var grant=call(()->db.grant(a,room));
        assertEquals(8,grant.fromSeq());
        assertTrue(db.directory(a,0).stream().anyMatch(row->row.id().equals(room)));
        var task=submit(create());
        assertTrue(db.attention(b).contains(room));
        authorize(b,Mode.OFF,1);
        authorize(b,Mode.ACTIVE,2);
        assertEquals(State.CANCELED,view(a).state());
        assertThrows(ResponseStatusException.class,()->change(b,task,Action.ACCEPT));
        var next=submit(create());
        sql.update("UPDATE im_room SET membership_epoch=membership_epoch+1 WHERE id=?",room);
        assertEquals(State.CANCELED,view(a).state());
        assertEquals(Mode.OFF,call(()->db.grant(a,room)).mode());
        assertThrows(ResponseStatusException.class,()->change(b,next,Action.ACCEPT));
    }

    @Test void noMatchConsumesPrivateWindowsAndBlockingInsideAGroupEndsThePair() {
        var task=change(b,submit(create()),Action.ACCEPT);
        var time=Instant.now().plusSeconds(7200);
        var first=schedule(a,task,new Window(time,time.plusSeconds(1800)));
        var second=schedule(b,first,new Window(time.plusSeconds(2000),time.plusSeconds(4000)));
        assertEquals(State.WORKING,second.state());
        assertEquals(0,sql.queryForObject("SELECT count(*) FROM im_free_window WHERE task_id=?",Integer.class,task.id()));
        var probe=schedule(b,second,new Window(time,time.plusSeconds(1800)));
        assertNull(probe.startAt());
        assertEquals(State.WORKING,probe.state());
        var attempt=create();
        sql.update("INSERT INTO im_contact(owner,peer,status,blocked) VALUES(?,?,'NONE',true)",a,b);
        try {
            assertEquals(State.CANCELED,view(a).state());
            assertThrows(ResponseStatusException.class,()->submit(attempt));
        } finally {
            sql.update("DELETE FROM im_contact WHERE owner=? AND peer=?",a,b);
        }
        assertEquals(State.CANCELED,view(b).state());
        assertTrue(call(()->agents.events(a,room,task.id(),0)).stream()
                .allMatch(e->e.path("artifact_digest").asString("").length()==64));
    }

    @Test void expiredTaskNeverRevivesAndDuplicateResponseWinsOnlyOnce() throws Exception {
        var expired=submit(create());
        sql.update("UPDATE im_delegation SET expires_at=now()-interval '1 minute',version=version+1 WHERE id=?",expired.id());
        assertEquals(State.EXPIRED,view(a).state());
        assertThrows(ResponseStatusException.class,()->change(b,expired,Action.ACCEPT));
        var task=submit(create());
        try (var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            Callable<Boolean> attempt=()-> {
                try { change(b,task,Action.ACCEPT);return true; }
                catch(ResponseStatusException conflict) { assertEquals(409,conflict.getStatusCode().value());return false; }
            };
            var one=executor.submit(attempt);
            var two=executor.submit(attempt);
            assertNotEquals(one.get(5,TimeUnit.SECONDS),two.get(5,TimeUnit.SECONDS));
        }
        var working=view(a);
        assertEquals(State.WORKING,working.state());
        assertEquals(State.FAILED,change(b,working,Action.FAIL).state());
        var rejected=change(b,submit(create()),Action.REJECT);
        assertThrows(ResponseStatusException.class,()->change(a,rejected,Action.PROPOSE));
    }
}
