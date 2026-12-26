package com.linkmind.channel.im.agents;

import org.apache.ibatis.annotations.*;

import java.time.Instant;
import java.util.*;

@Mapper
interface AgentMapper {
    enum Mode { REQUESTED, ACTIVE, OFF }
    record Grant(UUID owner,Mode mode,boolean media,long fromSeq,long version) {}
    record Room(UUID id,String title,String peer,long epoch,Mode mode,long version) {}
    record Draft(UUID id,String text,UUID attachmentId,Instant expiresAt) {}
    record Pending(UUID id,long epoch,long version,String text,UUID attachmentId,String command,UUID turn,UUID session) {}

    @Select("""
        SELECT r.id,r.title,p.username,r.membership_epoch,coalesce(g.mode,'OFF') AS mode,coalesce(g.version,0) AS version
        FROM im_member m JOIN im_room r ON r.id=m.room_id
        LEFT JOIN im_agent_grant g USING(room_id,owner)
        LEFT JOIN im_member other ON r.kind='DIRECT' AND other.room_id=r.id AND other.owner<>m.owner
        LEFT JOIN user_account p ON p.id=other.owner
        WHERE m.owner=#{owner} AND (r.kind='GROUP' OR EXISTS (
            SELECT FROM im_contact c WHERE c.owner=m.owner AND c.peer=other.owner AND c.status='FRIEND'))
        ORDER BY r.updated_at DESC,r.id LIMIT 50 OFFSET #{offset}
        """)
    List<Room> directory(UUID owner,int offset);

    @Select("""
        SELECT g.owner,g.mode,g.media,g.from_seq,g.version FROM im_agent_grant g JOIN im_member USING(room_id,owner)
        JOIN user_account a ON a.id=g.owner AND a.enabled
        WHERE g.room_id=#{room} AND (g.owner=#{owner} OR g.mode='ACTIVE') ORDER BY g.owner
        """)
    List<Grant> grants(UUID owner,UUID room);

    @Select("""
        SELECT g.owner,g.mode,g.media,g.from_seq,g.version FROM im_agent_grant g
        JOIN im_member USING(room_id,owner) JOIN user_account a ON a.id=g.owner AND a.enabled
        WHERE g.owner=#{owner} AND g.room_id=#{room} FOR UPDATE OF g
        """)
    Grant grant(UUID owner,UUID room);

    @Insert("""
        INSERT INTO im_agent_grant(room_id,owner,mode,media,from_seq,version)
        VALUES(#{room},#{owner},#{mode},#{media},#{first},1)
        ON CONFLICT(room_id,owner) DO UPDATE SET mode=excluded.mode,media=excluded.media,
            from_seq=excluded.from_seq,version=im_agent_grant.version+1,granted_at=clock_timestamp()
        WHERE im_agent_grant.version=#{version}
        """)
    int changeGrant(UUID owner,UUID room,Mode mode,boolean media,long first,long version);

    // Match the contact transaction's pair key. Never wait behind a block which may hold the direct room lock.
    @Select("""
        SELECT pg_try_advisory_xact_lock(hashtextextended(
            least(#{owner}::text,#{peer}::text)||':'||greatest(#{owner}::text,#{peer}::text),170))
        """)
    boolean reservePair(UUID owner,UUID peer);

    @Select("""
        SELECT EXISTS(SELECT FROM im_contact WHERE blocked AND
            ((owner=#{owner} AND peer=#{peer}) OR (owner=#{peer} AND peer=#{owner})))
        """)
    boolean blocked(UUID owner,UUID peer);

    @Select("SELECT count(pg_notify('linkmind_im',owner::text)) FROM im_member WHERE room_id=#{room}")
    int notifyRoom(UUID room);

    @Select("SELECT count(pg_notify('linkmind_im',#{owner}::text))")
    int notifyOwner(UUID owner);

    @Insert("""
        INSERT INTO im_agent_draft(id,room_id,owner,grant_version,epoch,turn_id,text,attachment_id,command)
        VALUES(#{id},#{room},#{owner},#{version},#{epoch},#{turn},#{text},#{attachment},#{command}::jsonb)
        """)
    void draft(UUID id,UUID room,UUID owner,long version,long epoch,UUID turn,String text,UUID attachment,String command);

    String PENDING="""
        FROM im_agent_draft d JOIN im_room r ON r.id=d.room_id AND r.membership_epoch=d.epoch
        JOIN im_agent_grant g ON g.room_id=d.room_id AND g.owner=d.owner AND g.mode='ACTIVE' AND g.version=d.grant_version
        WHERE d.owner=#{owner} AND d.expires_at>statement_timestamp()
        AND NOT EXISTS (SELECT FROM conversation_tool_call c JOIN im_agent_stale_read s USING(operation_id)
                        WHERE c.turn_id=d.turn_id)
        """;

    @Select("SELECT d.id,d.text,d.attachment_id,d.expires_at " + PENDING
            + " AND d.room_id=#{room} ORDER BY d.expires_at LIMIT 30")
    List<Draft> drafts(UUID owner,UUID room);

    @Select("""
        SELECT DISTINCT r.room_id FROM im_agent_draft d JOIN conversation_tool_call t ON t.turn_id=d.turn_id
        JOIN im_agent_read r USING(operation_id) WHERE d.id=#{id} AND d.owner=#{owner} AND d.room_id=#{room}
        """)
    List<UUID> sources(UUID owner,UUID room,UUID id);

    @Select(value="""
        DELETE FROM im_agent_draft d WHERE id=#{id} AND owner=#{owner} AND room_id=#{room}
          AND expires_at>clock_timestamp() AND (NOT #{approve} OR (EXISTS (
            SELECT FROM conversation_turn t JOIN conversation_tool_call op ON t.id=op.turn_id
            JOIN conversation_model_call mc ON mc.turn_id=t.id AND mc.sequence=op.step
            WHERE t.id=d.turn_id AND op.operation_id=d.id AND op.state='SUCCEEDED' AND t.state='COMPLETED'
            AND channel_reply_memory_current(t.id)
            AND NOT EXISTS(SELECT FROM conversation_message m JOIN conversation_web_input u ON u.message_id=m.id
                WHERE m.conversation_id=t.conversation_id AND m.sequence>mc.input_cutoff))
          AND NOT EXISTS (
            SELECT FROM conversation_tool_call c JOIN im_agent_stale_read s USING(operation_id)
            WHERE c.turn_id=d.turn_id)))
        RETURNING id,epoch,grant_version,text,attachment_id,command::text,turn_id,
            (SELECT conversation_id FROM conversation_turn WHERE id=d.turn_id)
        """, affectData=true)
    Pending take(UUID owner,UUID room,UUID id,boolean approve);

    @Delete("DELETE FROM im_agent_draft WHERE expires_at<statement_timestamp()")
    int cleanup();

    @Insert("""
        INSERT INTO im_agent_read(operation_id,room_id,owner,grant_version,messages,tasks,grants)
        VALUES(#{operation},#{room},#{owner},#{version},string_to_array(#{messages},',')::uuid[],#{tasks}::jsonb,#{grants}::jsonb)
        """)
    void source(UUID operation,UUID owner,UUID room,long version,String messages,String tasks,String grants);

    @Select("""
        SELECT operation_id FROM im_agent_stale_read WHERE operation_id=ANY(string_to_array(#{operations},',')::uuid[])
        """)
    Set<UUID> stale(String operations);

    @Select("""
        SELECT EXISTS (SELECT FROM im_message m JOIN im_message_media a ON a.message_id=m.id
            WHERE m.room_id=#{room} AND m.id=#{id} AND a.attachment_id=#{attachment} AND m.seq>=#{first}
              AND m.recalled_at IS NULL)
        """)
    boolean attachment(UUID room,long first,UUID id,UUID attachment);

    @Select("""
        SELECT room_id FROM im_agent_grant WHERE owner=#{owner} AND mode='REQUESTED'
        UNION SELECT d.room_id
        """ + PENDING + """
        UNION SELECT d.room_id FROM im_delegation d JOIN im_task_access m ON m.task_id=d.id AND m.owner=#{owner}
            WHERE #{owner} IN (d.initiator,d.peer) AND d.state IN ('SUBMITTED','WORKING','INPUT_REQUIRED')
                AND d.expires_at>statement_timestamp()
        """)
    List<UUID> attention(UUID owner);

    @Select("""
        SELECT jsonb_build_object('id',x.id,'seq',x.seq,'owner',x.owner,'identity',x.sender_kind,
            'name',p.card->lower(x.sender_kind)->>'name','kind',x.kind,'createdAt',x.created_at,
            'forwarded',x.body->'forwarded','text',left(x.body->>'text',2000),'truncated',length(x.body->>'text')>2000,
            'url',x.body->>'url','latitude',x.body->'latitude','longitude',x.body->'longitude',
            'attachment',CASE WHEN g.media THEN x.body->'attachment' END)::text
        FROM im_agent_grant g JOIN im_member m USING(room_id,owner) JOIN im_message x USING(room_id)
        JOIN im_person p ON p.owner=x.owner
        WHERE g.room_id=#{room} AND g.owner=#{owner} AND g.mode='ACTIVE' AND g.version=#{version}
          AND x.seq>=greatest(g.from_seq,m.first_seq) AND x.recalled_at IS NULL
          AND (#{before}::bigint IS NULL OR x.seq<#{before}) AND x.kind<>'SYSTEM'
        ORDER BY x.seq DESC LIMIT 16
        """)
    List<String> messages(UUID owner,UUID room,long version,Long before);

    @Select("""
        SELECT EXISTS(SELECT FROM conversation_tool_call op JOIN conversation_message m ON m.turn_id=op.turn_id
            JOIN message_media a ON a.message_id=m.id
            WHERE m.conversation_id=#{session} AND op.turn_id=#{turn} AND op.state='SUCCEEDED'
              AND op.tool IN ('create_document','create_image') AND m.role='assistant'
              AND op.receipt->>'delivery'='WEB_ONLY' AND op.receipt->>'id'=a.id::text AND a.id=#{file})
        """)
    boolean generated(UUID session,UUID turn,UUID file);

    @Select("""
        SELECT EXISTS (SELECT FROM im_member WHERE owner=#{owner})
        """)
    boolean hasRooms(UUID owner);
}
