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
            from_seq=excluded.from_seq,version=im_agent_grant.version+1
        WHERE im_agent_grant.version=#{version}
        """)
    int changeGrant(UUID owner,UUID room,Mode mode,boolean media,long first,long version);

    @Select("SELECT count(pg_notify('linkmind_im',owner::text)) FROM im_member WHERE room_id=#{room}")
    int notifyRoom(UUID room);

    @Select("SELECT count(pg_notify('linkmind_im',#{owner}::text))")
    int notifyOwner(UUID owner);

    @Insert("""
        INSERT INTO im_agent_draft(id,room_id,owner,grant_version,epoch,turn_id,text,attachment_id,command)
        VALUES(#{id},#{room},#{owner},#{version},#{epoch},#{turn},#{text},#{attachment},#{command}::jsonb)
        """)
    void draft(UUID id,UUID room,UUID owner,long version,long epoch,UUID turn,String text,UUID attachment,String command);

    @Select("""
        SELECT id,text,attachment_id,expires_at FROM im_agent_draft WHERE owner=#{owner} AND room_id=#{room}
        AND expires_at>clock_timestamp() ORDER BY expires_at LIMIT 30
        """)
    List<Draft> drafts(UUID owner,UUID room);

    @Select(value="""
        DELETE FROM im_agent_draft d WHERE id=#{id} AND owner=#{owner} AND room_id=#{room}
          AND expires_at>clock_timestamp() AND (NOT #{approve} OR NOT EXISTS (
            SELECT FROM conversation_tool_call c JOIN im_agent_stale_read s USING(operation_id)
            WHERE c.turn_id=d.turn_id))
        RETURNING id,epoch,grant_version,text,attachment_id,command::text,turn_id,
            (SELECT conversation_id FROM conversation_turn WHERE id=d.turn_id)
        """, affectData=true)
    Pending take(UUID owner,UUID room,UUID id,boolean approve);

    @Delete("DELETE FROM im_agent_draft WHERE expires_at<statement_timestamp()")
    int cleanup();

    @Insert("""
        INSERT INTO im_agent_read(operation_id,room_id,owner,grant_version,messages,tasks)
        VALUES(#{operation},#{room},#{owner},#{version},string_to_array(#{messages},',')::uuid[],#{tasks}::jsonb)
        """)
    void source(UUID operation,UUID owner,UUID room,long version,String messages,String tasks);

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
        UNION SELECT room_id FROM im_agent_draft WHERE owner=#{owner} AND expires_at>statement_timestamp()
        UNION SELECT d.room_id FROM im_delegation d JOIN im_member m ON m.room_id=d.room_id AND m.owner=#{owner}
            WHERE #{owner} IN (d.initiator,d.peer) AND d.state IN ('SUBMITTED','WORKING','INPUT_REQUIRED')
                AND d.expires_at>statement_timestamp()
        """)
    List<UUID> attention(UUID owner);

    @Select("""
        SELECT jsonb_build_object('id',x.id,'seq',x.seq,'owner',x.owner,'identity',x.sender_kind,
            'name',p.card->lower(x.sender_kind)->>'name','kind',x.kind,'createdAt',x.created_at,
            'text',left(x.body->>'text',2000),'truncated',length(x.body->>'text')>2000,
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
