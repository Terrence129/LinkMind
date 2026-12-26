package com.linkmind.channel.im.evidence;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.UUID;

@Mapper
interface ImEvidenceMapper {
    @Select("""
        SELECT message_id FROM im_selected_message s
        WHERE s.owner_id=#{owner} AND s.matter_id=#{room}
          AND EXISTS (SELECT FROM memory_social_event e JOIN memory_search_fragment f ON f.source_id=e.id
                      WHERE e.feed_id=s.id AND f.owner_id=s.owner_id)
        """)
    List<UUID> selected(String owner, UUID room);

    @Select("""
        SELECT id FROM memory_social_feed WHERE owner_id=#{owner} AND application='native'
            AND account_key=#{owner} AND channel_key=#{message}::text AND active
        """)
    UUID feed(String owner, UUID message);

    @Select(value = """
        INSERT INTO memory_social_feed(id,owner_id,application,account_key,channel_key,matter_id,matter_label)
        SELECT gen_random_uuid(),#{owner},'native',#{owner},m.id::text,m.room_id,
            CASE WHEN r.kind='GROUP' THEN r.title ELSE 'LinkMind 私聊' END
        FROM im_message m JOIN im_room r ON r.id=m.room_id
        JOIN im_member p ON p.room_id=m.room_id AND p.owner=#{owner}::uuid AND p.first_seq<=m.seq
        WHERE m.id=#{message} AND m.recalled_at IS NULL AND m.sender_kind='HUMAN'
          AND m.kind='TEXT' AND m.body->>'forwarded'='false'
          AND NOT EXISTS(SELECT FROM memory_owner WHERE owner_id=#{owner} AND cleared_at>=m.created_at)
        ON CONFLICT(owner_id,application,account_key,channel_key) DO UPDATE SET active=true
        RETURNING id
        """, affectData=true)
    UUID enable(String owner, UUID message);

    @Select("SELECT EXISTS(SELECT FROM memory_search_fragment WHERE owner_id=#{owner} AND source_id=#{source})")
    boolean visible(String owner, UUID source);

    @Select("SELECT count(pg_notify('linkmind_im',#{owner}))")
    int changed(String owner);
}
