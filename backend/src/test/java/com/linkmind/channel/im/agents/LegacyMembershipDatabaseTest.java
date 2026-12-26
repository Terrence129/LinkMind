package com.linkmind.channel.im.agents;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

@EnabledIfEnvironmentVariable(named="LINKMIND_IM_AGENT_TEST",matches="1")
class LegacyMembershipDatabaseTest {
    private final String schema="im_upgrade_"+UUID.randomUUID().toString().replace("-","");
    private DriverManagerDataSource data;
    private JdbcTemplate db;

    @BeforeEach void beforeUpgrade() {
        var env=System.getenv();
        data=new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:"+env.getOrDefault("LINKMIND_DB_PORT","15763")
                +"/linkmind_im_agents?currentSchema="+schema,env.getOrDefault("LINKMIND_DB_USER",System.getProperty("user.name")),
                env.getOrDefault("LINKMIND_DB_PASSWORD",""));
        db=new JdbcTemplate(data);
        db.execute("CREATE SCHEMA "+schema);
        migrate("176");
    }

    @AfterEach void cleanup() {
        db.execute("DROP SCHEMA "+schema+" CASCADE");
    }

    private void migrate(String version) {
        Flyway.configure().dataSource(data).schemas(schema).target(version).load().migrate();
    }

    @Test void oldReopenedTaskDoesNotEstablishNewMembershipOrLoseOldEvidence() {
        var a=UUID.randomUUID();
        var b=UUID.randomUUID();
        var room=UUID.randomUUID();
        var old=UUID.randomUUID();
        var fresh=UUID.randomUUID();
        db.update("INSERT INTO im_room(id,kind,title,latest_seq) VALUES(?,'GROUP','合成升级',6)",room);
        for (var owner:List.of(a,b)) {
            db.update("INSERT INTO user_account(id,username,password_hash) VALUES(?,?,?)",
                    owner,"s"+owner.toString().substring(0,8),"synthetic");
            db.update("INSERT INTO im_member(room_id,owner,role,first_seq,read_seq) VALUES(?,?,'MEMBER',1,0)",room,owner);
            db.update("INSERT INTO im_agent_grant(room_id,owner,mode,media,from_seq,version) VALUES(?,?,'ACTIVE',false,1,1)",room,owner);
        }
        String insert="""
            INSERT INTO im_delegation(id,room_id,initiator,peer,request_hash,goal,scope,version,state,expires_at,actor,action)
            VALUES(?,?,?,?,'fixture','协调时间','只分享交集',1,'SUBMITTED',now()+interval '1 day',?,'SUBMIT')
            """;
        db.update(insert,old,room,a,b,a);
        db.update("""
                UPDATE im_delegation SET version=2,state='COMPLETED',action='CONFIRM',
                    initiator_confirmed=true,peer_confirmed=true WHERE id=?
                """,old);
        db.update("DELETE FROM im_member WHERE room_id=? AND owner=?",room,b);
        db.update("UPDATE im_room SET membership_epoch=3 WHERE id=?",room);
        db.update("INSERT INTO im_member(room_id,owner,role,first_seq,read_seq) VALUES(?,?,'MEMBER',6,5)",room,b);
        joinEvent(room,a,6);
        db.update("UPDATE im_agent_grant SET mode='ACTIVE',version=version+1,from_seq=7,granted_at=clock_timestamp() WHERE room_id=?",room);
        // The old implementation wrongly reopened this completed task on a delayed proposal.
        db.update("""
                UPDATE im_delegation SET version=3,state='INPUT_REQUIRED',action='PROPOSE',
                    initiator_confirmed=false,peer_confirmed=false,episode=gen_random_uuid() WHERE id=?
                """,old);
        var afterRejoin=UUID.randomUUID();
        db.update(insert,afterRejoin,room,a,b,a);
        migrate("178");
        db.update(insert,fresh,room,a,b,a);
        Flyway.configure().dataSource(data).schemas(schema).load().migrate();
        check(old,"ISOLATED","CANCELED",4,1);
        check(afterRejoin,"REVIEW_INVITATION","SUBMITTED",3,2);
        assertEquals("LATER_MEMBERSHIP",db.queryForObject("SELECT peer_proof FROM im_legacy_review WHERE task_id=?",String.class,old));
        assertEquals(List.of(a),db.queryForList("SELECT owner FROM im_task_access WHERE task_id=?",UUID.class,old));
        assertEquals("CANCELED",db.queryForObject("SELECT state FROM im_delegation WHERE id=?",String.class,old));
        assertEquals(List.of("SUBMIT","CONFIRM","PROPOSE","REVOKED"),db.queryForList(
                "SELECT action FROM im_delegation_event WHERE task_id=? ORDER BY version",String.class,old));
        assertEquals(2,db.queryForObject("SELECT count(*) FROM im_task_access WHERE task_id=?",Integer.class,fresh));
        assertEquals("SUBMITTED",db.queryForObject("SELECT state FROM im_delegation WHERE id=?",String.class,fresh));
    }

    @ParameterizedTest
    @ValueSource(booleans={false,true})
    void repairBothDirectUpgradeAndAlreadyAppliedV179(boolean stoppedAt179) {
        var owner=account();
        var initiator=account();
        var peer=account();
        // Neither participant was in the room when it was created.
        var room=group(owner,initiator,peer);
        db.update("INSERT INTO im_contact(owner,peer,status) VALUES(?,?,'FRIEND')",initiator,peer);
        var invitation=submit(room,initiator,peer);
        var window=submit(room,initiator,peer);
        var proposal=submit(room,initiator,peer);
        var done=submit(room,initiator,peer);
        for (var id:List.of(window,proposal,done)) {
            db.update("UPDATE im_delegation SET version=2,action='ACCEPT',state='WORKING',actor=peer WHERE id=?",id);
        }
        db.update("INSERT INTO im_free_window VALUES(?,?,30,'[]')",window,peer);
        db.update("UPDATE im_delegation SET version=3,action='AVAILABILITY',actor=peer WHERE id=?",window);
        for (var id:List.of(proposal,done)) {
            db.update("""
                    UPDATE im_delegation SET version=3,action='PROPOSE',state='INPUT_REQUIRED',actor=initiator,
                        start_at=now()+interval '1 hour',end_at=now()+interval '2 hours',result='合成方案' WHERE id=?
                    """,id);
            db.update("UPDATE im_delegation SET version=4,action='CONFIRM',initiator_confirmed=true WHERE id=?",id);
        }
        db.update("""
                UPDATE im_delegation SET version=5,action='CONFIRM',state='COMPLETED',
                    actor=peer,peer_confirmed=true WHERE id=?
                """,done);
        // A contact note does not change authority.
        db.update("UPDATE im_contact SET note='新备注' WHERE owner=?",initiator);
        db.execute("CREATE TABLE old_events AS SELECT * FROM im_delegation_event");
        assertEquals(1,db.queryForObject("SELECT count(*) FROM im_free_window",Integer.class));
        if (stoppedAt179) {
            migrate("178");
            migrate("179");
            assertEquals(0,db.queryForObject("SELECT count(*) FROM im_task_access",Integer.class));
            assertEquals(3,db.queryForObject("SELECT count(*) FROM im_delegation WHERE action='REVOKED'",Integer.class));
            assertEquals(0,db.queryForObject("SELECT count(*) FROM im_free_window",Integer.class));
        }
        Flyway.configure().dataSource(data).schemas(schema).load().migrate();
        check(invitation,"REVIEW_INVITATION","SUBMITTED",3,2);
        check(window,"RESUBMIT","WORKING",5,2);
        check(proposal,"RESUBMIT","WORKING",6,2);
        check(done,"HISTORY","COMPLETED",5,2);
        assertEquals(0,db.queryForObject("SELECT count(*) FROM im_task_access WHERE owner=?",Integer.class,owner));
        assertEquals(0,db.queryForObject("SELECT count(*) FROM im_free_window",Integer.class));
        assertEquals(0,db.queryForObject("""
                SELECT count(*) FROM old_events e LEFT JOIN im_delegation_event n ON n.id=e.id
                WHERE n.id IS NULL OR NOT to_jsonb(n) @> to_jsonb(e)
                """,Integer.class));
        assertEquals(3,db.queryForObject("""
                SELECT count(*) FROM im_delegation d
                JOIN im_delegation_event n ON n.task_id=d.id AND n.version=d.version
                JOIN im_delegation_event p ON p.task_id=d.id AND p.version=d.version-1
                WHERE p.action='REVOKED' AND n.action='RECOVERED' AND n.actor IS NULL AND p.episode<>n.episode
                  AND n.membership_epoch=3 AND n.artifact_digest IS NOT NULL AND cardinality(n.confirmed_by)=0
                  AND n.start_at IS NULL AND n.end_at IS NULL AND d.result IS NULL
                """,Integer.class));
    }

    @Test void neverTurnRevokedExpiredOrUnprovenTasksIntoNewAuthority() {
        var owner=account();
        var a=account();
        var b=account();
        var ordinaryRoom=group(owner,a,b);
        var ordinary=submit(ordinaryRoom,a,b);
        revokeAndGrant(ordinaryRoom,a);
        var expiredRoom=group(owner,a,b);
        var expired=submit(expiredRoom,a,b,true);
        var missingRoom=group(owner,a,b);
        var missing=submit(missingRoom,a,b);
        db.update("DELETE FROM im_message WHERE room_id=? AND seq=3",missingRoom);
        var broken=submit(group(owner,a,b),a,b);
        // A partial backup is missing its intermediate event. An authentic join alone is insufficient.
        db.update("UPDATE im_delegation SET version=3,state='WORKING',action='PROGRESS',actor=peer WHERE id=?",broken);
        var changedRoom=group(owner,a,b);
        var changed=submit(changedRoom,a,b);
        var c=account();
        var contactRoom=group(owner,a,c);
        var blocked=submit(contactRoom,a,c);
        migrate("179");
        revokeAndGrant(changedRoom,b);
        db.update("INSERT INTO im_contact(owner,peer,status,blocked) VALUES(?,?,'NONE',true)",c,a);
        db.update("UPDATE im_contact SET blocked=false,updated_at=clock_timestamp() WHERE owner=?",c);
        migrate("180");
        check(ordinary,"HISTORY","CANCELED",2,2);
        check(expired,"EXPIRED","CANCELED",2,2);
        check(missing,"ISOLATED","CANCELED",2,1);
        check(broken,"ISOLATED","CANCELED",4,0);
        assertEquals("INCOMPLETE_LOG",db.queryForObject(
                "SELECT peer_proof FROM im_legacy_review WHERE task_id=?",String.class,broken));
        check(changed,"AUTH_CHANGED","CANCELED",2,2);
        check(blocked,"AUTH_CHANGED","CANCELED",2,2);
        assertEquals(0,db.queryForObject("SELECT count(*) FROM im_delegation_event WHERE action='RECOVERED'",Integer.class));
    }

    private void revokeAndGrant(UUID room, UUID owner) {
        for (var mode:List.of("OFF","ACTIVE")) db.update("""
                UPDATE im_agent_grant SET mode=?,version=version+1,granted_at=clock_timestamp()
                WHERE room_id=? AND owner=?
                """,mode,room,owner);
    }

    private UUID account() {
        var id=UUID.randomUUID();
        db.update("INSERT INTO user_account(id,username,password_hash) VALUES(?,?,?)",
                id,"s"+id.toString().substring(0,8),"synthetic");
        return id;
    }

    private UUID group(UUID owner,UUID a,UUID b) {
        var id=UUID.randomUUID();
        db.update("INSERT INTO im_room(id,kind,latest_seq,membership_epoch) VALUES(?,'GROUP',3,3)",id);
        db.update("INSERT INTO im_member(room_id,owner,role,first_seq,read_seq) VALUES(?,?,'OWNER',1,0)",id,owner);
        long seq=1;
        for (var member:List.of(a,b)) {
            db.update("INSERT INTO im_member(room_id,owner,role,first_seq,read_seq) VALUES(?,?,'MEMBER',?,?)",id,member,seq+1,seq);
            joinEvent(id,owner,++seq);
        }
        for (var member:List.of(a,b)) db.update("""
                INSERT INTO im_agent_grant(room_id,owner,mode,media,from_seq,version) VALUES(?,?,'ACTIVE',false,4,1)
                """,id,member);
        return id;
    }

    private void joinEvent(UUID room, UUID owner, long seq) {
        db.update("""
                INSERT INTO im_message(room_id,seq,owner,sender_kind,client_id,request_hash,kind,body,search_text)
                VALUES(?,?,?,'HUMAN',gen_random_uuid()::text,'','SYSTEM','{}','')
                """,room,seq,owner);
    }

    private UUID submit(UUID room,UUID a,UUID b) {
        return submit(room,a,b,false);
    }

    private UUID submit(UUID room,UUID a,UUID b,boolean expired) {
        var id=UUID.randomUUID();
        db.update("""
                INSERT INTO im_delegation(id,room_id,initiator,peer,request_hash,goal,scope,version,state,expires_at,actor,action)
                VALUES(?,?,?,?,'fixture','协调时间','只分享交集',1,'SUBMITTED',now()+(? * interval '1 day'),?,'SUBMIT')
                """,id,room,a,b,expired ? -1 : 1,a);
        return id;
    }

    private void check(UUID task,String decision,String state,int version,int owners) {
        assertEquals(decision,db.queryForObject("SELECT decision FROM im_legacy_review WHERE task_id=?",String.class,task));
        assertEquals(state,db.queryForObject("SELECT state FROM im_delegation WHERE id=?",String.class,task));
        assertEquals(version,db.queryForObject("SELECT version FROM im_delegation WHERE id=?",Integer.class,task));
        assertEquals(owners,db.queryForObject("SELECT count(*) FROM im_task_access WHERE task_id=?",Integer.class,task));
    }
}
