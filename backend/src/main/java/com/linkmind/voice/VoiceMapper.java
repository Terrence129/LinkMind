package com.linkmind.voice;

import org.apache.ibatis.annotations.*;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Mapper
interface VoiceMapper {
    record Profile(UUID id, String name, String workspace, String remoteId, String status) {}
    record Option(String scope,String label,String parent) {}
    record Audio(UUID id,byte[] audio) {}

    @Select("SELECT id,name,workspace,remote_id,status FROM voice_profile WHERE owner_id=#{owner} ORDER BY created_at")
    List<Profile> profiles(String owner);

    @Insert("INSERT INTO voice_profile(id,owner_id,name,workspace,status) VALUES(#{id},#{owner},#{name},#{workspace},'CREATING')")
    void start(UUID id,String owner,String name,String workspace);

    @Update("""
        UPDATE voice_profile SET remote_id=#{remote},status=#{status}
        WHERE owner_id=#{owner} AND id=#{id} AND status=#{previous}
        """)
    int update(String owner,UUID id,String remote,String previous,String status);

    @Delete("DELETE FROM voice_profile WHERE owner_id=#{owner} AND id=#{id} AND status='CREATING' AND remote_id IS NULL")
    void rejected(String owner,UUID id);

    @Delete("DELETE FROM voice_profile WHERE owner_id=#{owner} AND id=#{id} AND status='DELETING'")
    void deleted(String owner,UUID id);

    @Select("""
        SELECT 'global' AS scope,'全部入口' AS label,NULL::text AS parent
        UNION ALL SELECT 'web','Web','global'
        UNION ALL SELECT id::text,label,'global' FROM channel_route WHERE owner_id=#{owner}
        UNION ALL SELECT conversation_id::text,title,connection_id::text FROM channel_thread
          WHERE owner_id=#{owner} AND available
        """)
    List<Option> scopes(String owner);

    @Select("SELECT scope,voice,mode,enabled FROM voice_preference WHERE owner_id=#{owner}")
    List<VoiceService.Preference> settings(String owner);

    @Insert("""
        INSERT INTO voice_preference(owner_id,scope,voice,mode,enabled)
        VALUES(#{owner},#{p.scope},#{p.voice},#{p.mode},#{p.enabled})
        ON CONFLICT(owner_id,scope) DO UPDATE SET voice=excluded.voice,mode=excluded.mode,enabled=excluded.enabled
        """)
    void save(String owner,VoiceService.Preference p);

    @Insert("""
        INSERT INTO voice_clip(id,owner_id,conversation_id,message_id,transcript,audio,voice)
        VALUES(#{id},#{owner},#{conversation},#{message},#{text},#{audio},#{voice}) ON CONFLICT(message_id) DO NOTHING
        """)
    void store(UUID id,String owner,UUID conversation,UUID message,String text,byte[] audio,String voice);

    @Update("""
        UPDATE voice_clip SET message_id=#{message} WHERE owner_id=#{owner} AND conversation_id=#{conversation}
          AND id=#{clip} AND transcript=#{text} AND message_id IS NULL AND created_at>now()-interval '1 hour'
        """)
    int attach(UUID clip,String owner,UUID conversation,UUID message,String text);

    @Delete("DELETE FROM voice_clip WHERE message_id IS NULL AND created_at<now()-interval '1 hour'")
    void expire();

    record Reply(String body,boolean spoken,boolean web,UUID turn) {}

    record Route(String scope,String application,String parent) {}

    @Select("""
        SELECT h.conversation_id::text AS scope,c.application,h.connection_id::text AS parent
        FROM channel_event e JOIN channel_route c ON c.id=e.connection_id AND c.owner_id=e.owner_id AND c.enabled
        JOIN channel_thread h ON h.connection_id=e.connection_id
          AND h.thread_id=CASE WHEN e.turn_id=#{turn} THEN e.thread_id ELSE coalesce(e.private_thread_id,e.thread_id) END
        WHERE h.owner_id=#{owner} AND h.available AND (e.turn_id=#{turn} OR e.private_turn_id=#{turn}
          OR e.id=(SELECT event_id FROM channel_owner_origin WHERE turn_id=#{turn}))
        LIMIT 1
        """)
    Optional<Route> replyScope(String owner,UUID turn);

    @Select("""
        SELECT receipt::jsonb->>'mode' AS mode,(receipt::jsonb->>'personal')::boolean AS personal,
               (receipt::jsonb->>'split')::boolean AS split,
               coalesce(receipt::jsonb->>'dialect','') AS dialect,coalesce(receipt::jsonb->>'tone','') AS tone
        FROM conversation_tool_call WHERE turn_id=#{turn} AND tool='reply_format' AND state='SUCCEEDED'
        ORDER BY step DESC,batch_index DESC LIMIT 1
        """)
    Optional<VoiceService.Format> format(UUID turn);


    @Select("""
        SELECT m.text,
            EXISTS(SELECT FROM voice_clip v JOIN conversation_message u ON u.id=v.message_id
                   WHERE u.turn_id=t.id AND u.role='user' AND u.text=v.transcript),
            NOT EXISTS(SELECT FROM channel_event e WHERE e.turn_id=t.id OR e.private_turn_id=t.id)
                AND NOT EXISTS(SELECT FROM channel_owner_origin o WHERE o.turn_id=t.id),t.id
        FROM conversation_message m JOIN conversation_turn t ON m.turn_id=t.id
        WHERE m.id=#{message} AND m.conversation_id=#{conversation} AND m.role='assistant' AND t.state='COMPLETED'
        """)
    Optional<Reply> reply(UUID conversation,UUID message);

    String CURRENT = """
        FROM voice_clip v JOIN conversation_message m ON v.message_id=m.id AND v.conversation_id=m.conversation_id
        JOIN conversation_turn t ON t.id=m.turn_id
        WHERE t.reason IS DISTINCT FROM 'QUEUE_WITHDRAWN' AND v.owner_id=#{owner} AND v.conversation_id=#{conversation} AND v.transcript=m.text
        """;
    @Select("SELECT v.message_id "+CURRENT)
    List<UUID> messages(String owner,UUID conversation);

    @Select("SELECT v.id,v.audio "+CURRENT+" AND v.message_id=#{message}")
    Optional<Audio> audio(String owner,UUID conversation,UUID message);
}
