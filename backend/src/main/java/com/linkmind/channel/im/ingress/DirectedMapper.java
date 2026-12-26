package com.linkmind.channel.im.ingress;

import org.apache.ibatis.annotations.*;
import java.util.List;
import java.util.UUID;

@Mapper
interface DirectedMapper {
    record Request(UUID messageId, String owner, String room, long epoch) {}
    record Content(String kind, String body, boolean media, String quote, UUID message) {}
    record Status(UUID messageId, UUID agentOwner, String state) {}

    @Select("""
        SELECT a.message_id, a.agent_owner, a.state FROM im_address a
        JOIN im_message m ON m.id=a.message_id
        JOIN im_member p ON p.room_id=m.room_id AND p.owner=#{owner} AND p.first_seq<=m.seq
        WHERE p.room_id=#{room} AND (a.agent_owner=p.owner OR m.owner=p.owner)
        AND m.recalled_at IS NULL ORDER BY m.seq DESC LIMIT 100
        """)
    List<Status> statuses(UUID owner, UUID room);

    @Select("""
        SELECT a.message_id,a.agent_owner::text,m.room_id::text,a.membership_epoch
        FROM im_address a JOIN im_message m ON m.id=a.message_id WHERE a.state='QUEUED'
        ORDER BY a.created_at LIMIT 1 FOR UPDATE OF a SKIP LOCKED
        """)
    Request take();

    @Select("SELECT EXISTS(SELECT FROM im_current_address WHERE message_id=#{id})")
    boolean active(UUID id);

    @Select("""
        SELECT EXISTS(SELECT FROM im_current_address WHERE turn_id=#{turn} AND agent_owner::text=#{owner})
        FROM im_address WHERE turn_id=#{turn}
        """)
    Boolean current(UUID turn, String owner);

    @Select("""
        SELECT a.kind,a.body::text,a.media,q.body->>'text',a.message_id
        FROM im_current_address a LEFT JOIN im_message q ON q.id=a.reply_id AND q.room_id=a.room_id
          AND q.seq>=a.from_seq AND q.recalled_at IS NULL
        WHERE a.turn_id=#{turn} AND a.agent_owner::text=#{owner}
        """)
    Content content(UUID turn, String owner);

    @Select("""
        SELECT message_id,agent_owner::text,room_id::text,membership_epoch
        FROM im_current_address WHERE turn_id=#{turn} AND agent_owner::text=#{owner}
        """)
    Request target(UUID turn, String owner);

    @Select("""
        SELECT version FROM im_agent_grant WHERE owner=#{owner}::uuid AND room_id=#{room}::uuid FOR UPDATE
        """)
    Long lockGrant(Request request);

    @Insert("""
        INSERT INTO conversation(id,owner_id,entry,title,fixture_tools_allowed)
        VALUES (#{id},#{owner},'EXTERNAL','LinkMind 群体可见回复',false)
        """)
    void create(UUID id, String owner);

    @Update("UPDATE im_address SET state=#{state},turn_id=#{turn} WHERE message_id=#{id} AND state='QUEUED'")
    int admit(UUID id, String state, UUID turn);

    @Update("UPDATE im_address SET state='SENT',response_id=#{response} WHERE message_id=#{id} AND state='RUNNING'")
    int sent(UUID id, UUID response);

    @Update("""
        UPDATE im_address a SET state=CASE WHEN t.state='CANCELLED' OR NOT EXISTS
           (SELECT FROM im_current_address c WHERE c.message_id=a.message_id) THEN 'CANCELED' ELSE 'FAILED' END
        FROM conversation_turn t WHERE a.turn_id=t.id AND a.state='RUNNING'
           AND (t.state NOT IN ('RUNNING','QUEUED') OR a.created_at<now()-interval '10 minutes')
        """)
    int settle();
}
