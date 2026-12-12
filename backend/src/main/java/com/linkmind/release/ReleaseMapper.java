package com.linkmind.release;

import org.apache.ibatis.annotations.*;
import java.util.List;
import java.util.UUID;

@Mapper
public interface ReleaseMapper {
    record Reading(String version, boolean viewed, boolean dismissed) {}

    @Select("""
            SELECT version, read_at IS NOT NULL AS viewed, dismissed_at IS NOT NULL AS dismissed
            FROM release_reading WHERE owner_id=#{owner}
            """)
    List<Reading> readings(String owner);

    @Insert("INSERT INTO release_reading(owner_id,version) VALUES(#{owner},#{version}) ON CONFLICT DO NOTHING")
    int claimIntroduction(String owner, String version);

    @Insert("""
            INSERT INTO release_reading(owner_id, version, read_at, dismissed_at)
            VALUES (#{owner}, #{version}, CASE WHEN #{viewed} THEN now() END,
                    CASE WHEN NOT #{viewed} THEN now() END)
            ON CONFLICT (owner_id, version) DO UPDATE SET
                read_at=coalesce(release_reading.read_at, excluded.read_at),
                dismissed_at=coalesce(release_reading.dismissed_at, excluded.dismissed_at)
            """)
    void mark(String owner, String version, boolean viewed);

    // MAIN and CHAT also receive deferred application receipts and worker hand-backs.
    // Neither is a fresh request to disclose engineering material.
    @Select("""
            SELECT EXISTS (
                SELECT FROM conversation_message m
                JOIN conversation c ON c.id=m.conversation_id
                WHERE c.owner_id=#{owner} AND m.turn_id=#{turn} AND m.role='user'
                    AND c.entry IN ('MAIN','CHAT')
                    AND NOT EXISTS (SELECT FROM conversation_tool_call t WHERE t.operation_id=m.client_message_id)
                    AND NOT EXISTS (SELECT FROM delegated_work_message w WHERE w.id=m.client_message_id)
                    AND NOT EXISTS (SELECT FROM channel_event e WHERE e.id=m.client_message_id)
            )
            """)
    boolean hasOwnerInput(String owner, UUID turn);

    // An external conversation belongs to the installation owner even for an unrelated sender.
    // Check the *current inbound event* against the paired peer on that exact connection.
    @Select("""
            SELECT EXISTS (
                SELECT 1 FROM channel_event e
                JOIN channel_owner_link l ON l.connection_id=e.connection_id AND l.owner_id=e.owner_id
                JOIN channel_activity a ON a.id=e.id
                WHERE e.owner_id=#{owner} AND e.turn_id=#{turn} AND e.sender_id=l.subject_id
                    AND e.owner_addressed AND NOT EXISTS (
                        SELECT FROM channel_source_change s WHERE s.connection_id=e.connection_id
                            AND s.thread_id=e.thread_id AND s.message_id=e.message_id)
                    AND NOT e.owner_turn AND a.thread_kind='group'
                    AND a.thread_id=#{conversation} AND a.reply_allowed AND e.decision IS NULL
            )
            """)
    boolean creatorMention(String owner, UUID turn, UUID conversation);
}
