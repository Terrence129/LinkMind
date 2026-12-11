package com.linkmind.memory.draft;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Mapper
public interface AudienceDirectory {
    record Audience(UUID id, String label) {}

    @Select("""
            SELECT id,label FROM (
                SELECT id,label FROM memory_audience WHERE owner_id=#{owner} AND active
                UNION ALL SELECT id,CASE WHEN application='agent-wechat' THEN '微信群 '||matter_label||' ('||channel_key||')'
                     ELSE channel_key||' ('||application||'/'||account_key||')' END AS label
                FROM memory_social_feed WHERE owner_id=#{owner} AND active
            ) a WHERE position(lower(#{query}) in lower(label)) > 0 ORDER BY label,id LIMIT 20
            """)
    List<Audience> find(@Param("owner") String owner, @Param("query") String query);

    @Select("""
            SELECT id, label FROM memory_audience WHERE owner_id=#{owner} AND active AND id=#{id}
            UNION ALL SELECT id,CASE WHEN application='agent-wechat' THEN '微信群 '||matter_label||' ('||channel_key||')'
                     ELSE channel_key||' ('||application||'/'||account_key||')' END AS label
            FROM memory_social_feed WHERE owner_id=#{owner} AND id=#{id} AND active
            """)
    Optional<Audience> get(@Param("owner") String owner, @Param("id") UUID id);

    @Insert("""
            INSERT INTO memory_draft_selection (message_id,audience_id,source_hash,passage)
            VALUES (#{message},#{audience},md5(#{source}),#{passage})
            """)
    void selectPassage(UUID message, UUID audience, String source, String passage);

    record Selected(UUID id, String label, String passage, UUID messageId) {}

    @Select("""
            SELECT a.id,a.label,s.passage,m.id AS message_id FROM memory_draft_selection s
            JOIN memory_audience a ON a.id=s.audience_id AND a.active
            JOIN conversation_message m ON m.id=s.message_id AND md5(m.text)=s.source_hash
            JOIN conversation_available c ON c.id=m.conversation_id AND c.owner_id=a.owner_id
            WHERE m.turn_id=#{turn} AND m.sequence<=#{cutoff} AND a.owner_id=#{owner}
              AND m.role='user' AND c.entry IN ('MAIN','CHAT')
              AND NOT EXISTS (SELECT FROM conversation_message newer WHERE newer.turn_id=m.turn_id
                   AND newer.role='user' AND newer.sequence>m.sequence)
              AND NOT EXISTS (SELECT FROM memory_source_exclusion r WHERE r.scope='SOURCE' AND r.owner_id=c.owner_id AND r.source_id=m.id)
              AND NOT EXISTS (SELECT FROM memory_source_exclusion f WHERE f.scope='PASSAGE' AND f.owner_id=c.owner_id AND f.source_id=m.id)
            """)
    Optional<Selected> selected(String owner, UUID turn, long cutoff);

    @Select(value = """
            INSERT INTO memory_audience (id, owner_id, label) VALUES (#{id}, #{owner}, #{label})
            ON CONFLICT (owner_id, label) DO UPDATE SET label=excluded.label WHERE memory_audience.active
            RETURNING id, label
            """, affectData = true)
    Optional<Audience> register(@Param("owner") String owner, @Param("id") UUID id, @Param("label") String label);
}
