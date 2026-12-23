package com.linkmind.conversation.assistant;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import java.util.Optional;
import java.util.UUID;

@Mapper
public interface OriginMapper {
    @Select("SELECT coalesce((SELECT generation FROM assistant_preferences WHERE owner_id=#{owner}),1)")
    long generation(String owner);

    @Select("SELECT NOT EXISTS(SELECT FROM assistant_preferences WHERE owner_id=#{owner} AND (paused OR deleted))")
    boolean enabled(String owner);

    // Derive identity and target from the persisted tool operation. A turn's other inputs, including
    // quoted messages, inherited history and hand-backs, cannot supply missing authority.
    @Select("""
        SELECT c.owner_id, c.id, t.id, m.id, web.revision, op.operation_id, c.fixture_tools_version,
               a.id, a.fixture_tools_version, web.assistant_generation, 'OWNER_WEB'
          FROM conversation_tool_call op
          JOIN conversation_model_call step ON step.turn_id=op.turn_id AND step.sequence=op.step
          JOIN conversation_turn t ON t.id=op.turn_id
          JOIN conversation_available c ON c.id=t.conversation_id
          LEFT JOIN assistant_preferences p ON p.owner_id=c.owner_id
          LEFT JOIN conversation_available a ON a.owner_id=c.owner_id AND a.entry='MAIN'
              AND a.fixture_tools_allowed AND NOT coalesce(p.paused OR p.deleted,false)
          JOIN LATERAL (
              SELECT msg.* FROM conversation_message msg WHERE msg.turn_id=t.id AND msg.role='user'
                AND msg.conversation_id=c.id AND msg.sequence<=step.input_cutoff
                AND jsonb_exists(step.message_ids,msg.id::text)
              ORDER BY msg.sequence DESC LIMIT 1
          ) m ON true
          JOIN conversation_web_input web ON web.message_id=m.id AND web.owner_id=c.owner_id
              AND web.revision=encode(sha256(convert_to(m.text,'UTF8')),'hex')
              AND web.assistant_generation=coalesce(p.generation,1)
         WHERE c.owner_id=#{owner} AND c.id=#{conversationId} AND t.id=#{turnId}
           AND c.entry IN ('MAIN','CHAT') AND c.fixture_tools_allowed AND op.access_version=c.fixture_tools_version
           AND (c.entry='CHAT' OR a.id=c.id) AND op.operation_id=#{operationId}
           AND t.reason IS DISTINCT FROM 'QUEUE_WITHDRAWN'
           AND NOT EXISTS(SELECT FROM channel_thread WHERE owner_conversation_id=c.id)
           AND NOT EXISTS(SELECT FROM channel_owner_entry WHERE turn_id=t.id)
        """)
    Optional<Origin> web(String owner, UUID conversationId, UUID turnId, UUID operationId);
}
