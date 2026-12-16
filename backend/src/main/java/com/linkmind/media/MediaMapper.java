package com.linkmind.media;

import org.apache.ibatis.annotations.*;
import java.util.*;

@Mapper
public interface MediaMapper {
    record Artifact(String name,String kind,byte[] payload) {}

    @Select("SELECT EXISTS(SELECT FROM message_media a JOIN conversation_message m ON m.id=a.message_id WHERE m.turn_id=#{turn} AND m.role='assistant')")
    boolean produced(UUID turn);

    // A reply can only carry the artifact of its own successful generation, never a supplied file ID.
    @Select("""
        SELECT a.name,a.kind,a.payload FROM channel_event e
        LEFT JOIN channel_owner_origin o ON o.event_id=e.id AND o.initial
        JOIN conversation_tool_call t ON t.turn_id=coalesce(e.private_turn_id,o.turn_id,e.turn_id)
        JOIN conversation_message m ON m.turn_id=t.turn_id AND m.role='assistant'
        JOIN message_media a ON a.message_id=m.id AND a.id::text=t.receipt->>'id'
        WHERE e.id=#{event} AND e.decision IN ('REPLY','OWNER','PRIVATE')
          AND t.state='SUCCEEDED' AND t.tool IN ('create_image','create_document')
          AND t.receipt->>'delivery'='ORIGIN_REPLY'
        """)
    Optional<Artifact> reply(UUID event);

    record Info(UUID id, UUID messageId, UUID turnId, String name, String kind, int size, boolean generated) {}
    record File(String kind, byte[] payload) {}

    @Insert("INSERT INTO message_media(id,conversation_id,name,kind,payload,preview) VALUES(#{id},#{session},#{name},#{kind},#{bytes},#{preview})")
    void save(UUID id,UUID session,String name,String kind,byte[] bytes,String preview);

    @Delete("DELETE FROM message_media WHERE message_id IS NULL AND created_at < now()-interval '1 day'")
    void expire();

    @Update("""
        UPDATE message_media SET message_id=#{message},position=#{position}
        WHERE id=#{id} AND conversation_id=#{session} AND message_id IS NULL AND created_at>now()-interval '1 day'
        """)
    int bind(UUID id,UUID session,UUID message,int position);

    @Insert("""
        INSERT INTO message_media(id,conversation_id,message_id,position,name,kind,payload,preview)
        SELECT gen_random_uuid(),#{session},#{message},position,name,kind,payload,preview FROM message_media WHERE message_id=#{source}
        """)
    void copy(UUID source,UUID session,UUID message);

    @Select("""
        SELECT a.id,a.message_id,m.turn_id,a.name,a.kind,octet_length(a.payload) AS size, m.role='assistant' AS generated FROM message_media a
        JOIN conversation_message m ON m.id=a.message_id AND m.conversation_id=a.conversation_id
        WHERE a.conversation_id=#{session} ORDER BY m.sequence,a.position
        """)
    List<Info> list(UUID session);

    @Select("SELECT kind,payload FROM message_media WHERE id=#{id} AND conversation_id=#{session} AND message_id IS NOT NULL")
    Optional<File> file(UUID session,UUID id);

    record Preview(UUID id, String preview) {}

    @MapKey("id")
    @Select("""
        SELECT a.id, a.preview FROM message_media a JOIN conversation_message m ON m.id=a.message_id
        WHERE a.conversation_id=#{session} AND m.conversation_id=#{session} AND m.turn_id=#{turn}
          AND m.role='user' AND a.preview IS NOT NULL
        """)
    Map<UUID, Preview> previews(UUID session, UUID turn);

    @Select("SELECT preview FROM message_media WHERE id=#{id} AND conversation_id=#{session} AND message_id IS NOT NULL")
    Optional<String> preview(UUID session,UUID id);

    @Select("SELECT EXISTS(SELECT FROM message_media WHERE conversation_id=#{session} AND message_id IS NOT NULL)")
    boolean attached(UUID session);
}
