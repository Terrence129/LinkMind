package com.linkmind.channel.im.agents;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

@EnabledIfEnvironmentVariable(named="LINKMIND_IM_AGENT_TEST",matches="1")
class LegacyMembershipDatabaseTest {
    @Test void oldReopenedTaskDoesNotEstablishNewMembershipOrLoseOldEvidence() {
        var schema="im_upgrade_"+UUID.randomUUID().toString().replace("-","");
        var env=System.getenv();
        var data=new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:"+env.getOrDefault("LINKMIND_DB_PORT","15763")
                +"/linkmind_im_agents?currentSchema="+schema,env.getOrDefault("LINKMIND_DB_USER",System.getProperty("user.name")),
                env.getOrDefault("LINKMIND_DB_PASSWORD",""));
        var db=new JdbcTemplate(data);
        db.execute("CREATE SCHEMA "+schema);
        try {
            Flyway.configure().dataSource(data).schemas(schema).target("176").load().migrate();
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
            db.update("UPDATE im_agent_grant SET mode='ACTIVE',version=version+1 WHERE room_id=?",room);
            // The old implementation wrongly reopened this completed task on a delayed proposal.
            db.update("""
                    UPDATE im_delegation SET version=3,state='INPUT_REQUIRED',action='PROPOSE',
                        initiator_confirmed=false,peer_confirmed=false,episode=gen_random_uuid() WHERE id=?
                    """,old);
            Flyway.configure().dataSource(data).schemas(schema).target("178").load().migrate();
            db.update(insert,fresh,room,a,b,a);
            Flyway.configure().dataSource(data).schemas(schema).load().migrate();
            assertEquals(List.of(a),db.queryForList("SELECT owner FROM im_task_access WHERE task_id=?",UUID.class,old));
            assertEquals("CANCELED",db.queryForObject("SELECT state FROM im_delegation WHERE id=?",String.class,old));
            assertEquals(List.of("SUBMIT","CONFIRM","PROPOSE","REVOKED"),db.queryForList(
                    "SELECT action FROM im_delegation_event WHERE task_id=? ORDER BY version",String.class,old));
            assertEquals(2,db.queryForObject("SELECT count(*) FROM im_task_access WHERE task_id=?",Integer.class,fresh));
            assertEquals("SUBMITTED",db.queryForObject("SELECT state FROM im_delegation WHERE id=?",String.class,fresh));
        } finally {
            db.execute("DROP SCHEMA "+schema+" CASCADE");
        }
    }
}
