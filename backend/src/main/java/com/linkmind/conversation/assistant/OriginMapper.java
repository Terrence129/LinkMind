package com.linkmind.conversation.assistant;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import java.util.Optional;
import java.util.UUID;

@Mapper
public interface OriginMapper {
    // Also serializes first use, before a preferences row or MAIN exists.
    @Select("SELECT true FROM pg_advisory_xact_lock(hashtextextended(#{owner},127))")
    boolean lock(String owner);

    @Select("SELECT id FROM conversation WHERE owner_id=#{owner} AND entry='MAIN' AND deleted_at IS NULL FOR UPDATE")
    Optional<UUID> lockMain(String owner);

    @org.apache.ibatis.annotations.Insert("""
        INSERT INTO conversation(id,owner_id,entry,title)
        SELECT #{id},#{owner},'MAIN','私人助手' WHERE NOT EXISTS(
            SELECT FROM assistant_preferences WHERE owner_id=#{owner} AND (paused OR deleted))
        ON CONFLICT(owner_id) WHERE entry='MAIN' AND deleted_at IS NULL DO NOTHING
        """)
    void createMain(String owner,UUID id);

    default UUID ensureMain(String owner) {
        lock(owner);
        if (!enabled(owner)) throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.CONFLICT,"助手已暂停或删除，请在设置中恢复，或新建对话");
        return lockMain(owner).orElseGet(() -> {
            createMain(owner,UUID.randomUUID());
            return lockMain(owner).orElseThrow(com.linkmind.conversation.turn.TurnJournal::notFound);
        });
    }

    @Select("SELECT EXISTS(SELECT FROM channel_active_turn WHERE id=#{turnId} AND owner_id=#{owner})")
    boolean current(String owner, UUID turnId);

    // An ordinary CHAT can continue while the assistant is off. Its inputs still belong to
    // the generation in which they were accepted. A Web action must not redirect a channel turn.
    @Select("""
        SELECT EXISTS(
            SELECT FROM conversation_turn t JOIN conversation_available c ON c.id=t.conversation_id
            LEFT JOIN assistant_preferences p ON p.owner_id=c.owner_id
            WHERE t.id=#{turnId} AND c.owner_id=#{owner} AND t.assistant_generation=coalesce(p.generation,1)
              AND (c.entry='CHAT' OR NOT coalesce(p.paused OR p.deleted,false))
              AND NOT EXISTS(SELECT FROM channel_owner_entry e WHERE e.turn_id=t.id)
              AND NOT EXISTS(SELECT FROM finance_guarded_turn g WHERE g.turn_id=t.id)
              AND NOT EXISTS(
                  SELECT FROM conversation_message m JOIN conversation_web_input w ON w.message_id=m.id
                  WHERE m.turn_id=t.id AND (w.assistant_generation<>t.assistant_generation
                    OR w.revision<>encode(sha256(convert_to(m.text,'UTF8')),'hex'))))
        """)
    boolean canContinue(String owner, UUID turnId);

    @Select("SELECT coalesce((SELECT generation FROM assistant_preferences WHERE owner_id=#{owner}),1)")
    long generation(String owner);

    @Select("SELECT NOT EXISTS(SELECT FROM assistant_preferences WHERE owner_id=#{owner} AND (paused OR deleted))")
    boolean enabled(String owner);

    @Select("""
        SELECT c.entry='CHAT' OR NOT coalesce(p.paused OR p.deleted,false) AS send, c.entry='CHAT' AS fork, true AS organize,
               c.fixture_tools_allowed AND NOT coalesce(p.paused OR p.deleted,false)
                   AND NOT EXISTS(SELECT FROM conversation a WHERE a.owner_id=c.owner_id AND a.entry='MAIN'
                       AND a.deleted_at IS NULL AND NOT a.fixture_tools_allowed) AS delegate,
               EXISTS(SELECT FROM work_visible w WHERE w.origin_conversation_id=c.id) AS work,
               EXISTS(SELECT FROM conversation_notice n WHERE n.owner_id=c.owner_id AND n.main_id=c.id) AS notices,
               EXISTS(SELECT FROM conversation_turn t WHERE t.conversation_id=c.id AND t.state IN ('RUNNING','QUEUED')) AS running,
               CASE WHEN c.entry='MAIN' AND (p.paused OR p.deleted) THEN '助手已暂停。可在设置中恢复，或新建对话。' END
          FROM conversation_available c LEFT JOIN assistant_preferences p ON p.owner_id=c.owner_id
         WHERE c.owner_id=#{owner} AND c.id=#{conversationId} AND c.entry IN ('MAIN','CHAT')
           AND NOT EXISTS(SELECT FROM channel_thread WHERE owner_conversation_id=c.id)
           AND (CAST(#{messageId} AS uuid) IS NULL OR EXISTS(
                SELECT FROM conversation_message m JOIN conversation_turn t ON t.id=m.turn_id
                 WHERE m.id=#{messageId} AND m.conversation_id=c.id AND t.state!='QUEUED'
                   AND t.reason IS DISTINCT FROM 'QUEUE_WITHDRAWN'))
        """)
    Optional<EntryCapabilities> capabilities(String owner,UUID conversationId,UUID messageId);

    // Derive identity and target from the persisted tool operation. A turn's other inputs, including
    // quoted messages, inherited history and hand-backs, cannot supply missing authority.
    @Select("""
        SELECT c.owner_id, c.id, t.id AS turn_id, m.id AS message_id, web.revision, op.operation_id, c.fixture_tools_version,
               a.id AS main_id, a.fixture_tools_version AS main_grant_version, web.assistant_generation, 'OWNER_WEB' AS destination_kind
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
              AND web.assistant_generation=coalesce(p.generation,1) AND t.assistant_generation=web.assistant_generation
         WHERE c.owner_id=#{owner} AND c.id=#{conversationId} AND t.id=#{turnId}
           AND c.entry IN ('MAIN','CHAT') AND c.fixture_tools_allowed AND op.access_version=c.fixture_tools_version
           AND (c.entry='CHAT' OR a.id=c.id) AND op.operation_id=#{operationId}
           AND step.accepted_at IS NOT NULL AND op.state IN ('PROPOSED','DISPATCHED','SUCCEEDED')
           AND t.reason IS DISTINCT FROM 'QUEUE_WITHDRAWN'
           AND NOT EXISTS(SELECT FROM channel_thread WHERE owner_conversation_id=c.id)
           AND NOT EXISTS(SELECT FROM channel_owner_entry WHERE turn_id=t.id)
        """)
    Optional<Origin> web(String owner, UUID conversationId, UUID turnId, UUID operationId);
}
