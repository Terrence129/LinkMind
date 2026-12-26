package com.linkmind.conversation.notice;

import com.linkmind.channel.ChannelText;
import com.linkmind.channel.DeliveryReceipt;
import org.apache.ibatis.annotations.*;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Mapper
public interface NoticeMapper {
    record Notice(UUID id, UUID mainId, UUID sourceTurn, UUID workId, UUID target, String title,
                  String threadId, String mode, String material, String state, long version, UUID targetTurn,
                  String output, String sendId, String serverId, String kind, String application, String label,
                  String composition,String failureReason,OffsetDateTime createdAt,UUID sourceMessage) {
        public boolean forDispatch() {
            return "SEND".equals(mode) || "EXACT".equals(mode);
        }

        public String text(ChannelText format) {
            return "SEND".equals(mode) ? format.render(material,2000) : material;
        }
    }

    // An immutable proposal pin survives a revoked selection. Never copy its payload into
    // external model history or subsequent prompts.
    String PINNED = """
            EXISTS (SELECT FROM conversation_result_command pin
                    WHERE pin.owner_id=n.owner_id AND pin.command_id=n.id AND pin.turn_id=n.source_turn)
            """;

    String ROW = """
            SELECT n.id,n.main_id,n.source_turn,n.work_id,n.target,n.title,h.thread_id,
                   n.mode,n.material,n.state,n.version,n.target_turn,
                   CASE WHEN n.mode IN ('DRAFT','ASSESS') AND NOT EXISTS
                          (SELECT FROM channel_active_turn a WHERE a.id=n.source_turn AND a.owner_id=n.owner_id) THEN NULL
                        WHEN n.composition->>'kind'='TEXT' THEN coalesce(n.dispatch_payload->>'text',n.output)
                        ELSE n.output END AS output,n.send_id,n.server_id,h.kind,c.application,c.label,
                   CASE WHEN EXISTS(SELECT FROM channel_stale_read x WHERE x.turn_id=n.source_turn)
                     THEN (n.composition-'preview'-'sources')::text ELSE n.composition::text END,n.failure_reason,n.created_at,
                   (SELECT m.id FROM conversation_message m JOIN conversation_web_input web ON web.message_id=m.id
                     JOIN conversation_available a ON a.id=m.conversation_id AND a.owner_id=web.owner_id
                     WHERE web.owner_id=n.owner_id AND a.id=n.main_id AND m.id=coalesce(
                       (SELECT w.origin_message_id FROM delegated_work w WHERE w.id=n.work_id),n.source_message)) AS source_message
            FROM conversation_notice n JOIN channel_thread h ON h.connection_id=n.connection_id AND h.conversation_id=n.target AND h.owner_id=n.owner_id
            JOIN channel_route c ON c.id=n.connection_id
            """;

    @Select(ROW + " WHERE n.owner_id=#{owner} AND n.state IN ('REVIEW','QUESTION','RUNNING','READY') ORDER BY n.created_at")
    List<Notice> active(String owner);

    // Lifecycle transitions invalidate pending actions atomically. In-flight receipts still settle.
    @Update("""
            WITH events AS (
                UPDATE channel_event SET decision=coalesce(decision,'IGNORE'),send_state='CANCELLED',
                    recent_messages=NULL,quoted_text=NULL
                WHERE owner_id=#{owner} AND (send_state='QUEUED'
                    OR (send_state IS NULL AND (decision IS NULL OR decision IN ('ASK','PRIVATE','OWNER'))))
            ), audio AS (
                UPDATE channel_audio a SET state='CANCELLED'
                FROM channel_connection c WHERE c.owner_id=#{owner} AND c.id=a.connection_id AND a.state='WAITING'
            ), work AS (
                UPDATE channel_work_notice SET state='CANCELLED' WHERE owner_id=#{owner} AND state='QUEUED'
            )
            UPDATE conversation_notice SET state='CANCELLED',version=version+1
            WHERE owner_id=#{owner} AND state IN ('REVIEW','RUNNING','QUESTION','READY')
            """)
    void cancelPending(String owner);

    @Select("""
            SELECT NOT EXISTS(SELECT FROM assistant_preferences p WHERE p.owner_id=#{owner}
                AND (p.paused OR p.deleted OR (p.generation_started_at IS NOT NULL
                    AND coalesce(CAST(#{sent} AS timestamptz),'-infinity')<p.generation_started_at)))
            """)
    boolean admit(String owner, OffsetDateTime sent);

    @Select("""
            SELECT EXISTS(SELECT FROM channel_event e JOIN channel_active_turn a ON a.id=e.turn_id AND a.owner_id=e.owner_id
                WHERE e.id=#{event} AND e.owner_id=#{owner})
            """)
    boolean currentSpeech(String owner, UUID event);

    // Stop the whole outbound family for this input. Wording, review mode and another
    // destination cannot change a local disclosure decision. A new instruction can.
    @Select("""
            SELECT EXISTS(SELECT FROM conversation_tool_call op
                JOIN conversation_model_call mc ON mc.turn_id=op.turn_id AND mc.sequence=op.step
                WHERE op.turn_id=#{turn} AND op.state='SKIPPED' AND op.reason='SHARE_NOT_AUTHORIZED'
                  AND NOT EXISTS(SELECT FROM conversation_message later WHERE later.turn_id=op.turn_id
                      AND later.role='user' AND later.sequence>mc.input_cutoff))
            """)
    boolean sharingDenied(UUID turn);

    // Restrict the tool schema before the model call. ResultSharing rechecks the exact origin,
    // revision, directory and provider permission inside the proposal transaction.
    @Select("""
            SELECT m.id FROM conversation_message m
                JOIN channel_active_turn live ON live.id=m.turn_id AND live.owner_id=#{owner}
                JOIN conversation_web_input w ON w.message_id=m.id AND w.conversation_id=m.conversation_id
                    AND w.assistant_generation=live.assistant_generation
                JOIN conversation_result_selection s ON s.message_id=m.id AND s.owner_id=w.owner_id
                JOIN conversation_result r ON r.owner_id=s.owner_id AND r.result_id=s.result_id
                    AND r.conversation_id=w.conversation_id AND r.head_rev=s.rev
                WHERE w.owner_id=#{owner} AND m.turn_id=#{turn} AND m.role='user' AND s.dataset IS NULL
                  AND w.revision=encode(sha256(convert_to(m.text,'UTF8')),'hex')
                  AND NOT EXISTS(SELECT FROM conversation_message later WHERE later.turn_id=m.turn_id
                      AND later.role='user' AND later.sequence>m.sequence)
                  AND NOT EXISTS(SELECT FROM conversation_message input
                    JOIN finance_private_binding p ON p.message_id=input.id WHERE input.turn_id=m.turn_id)
            """)
    Optional<UUID> wholeResult(String owner, UUID turn);

    // A correction or a fork earns no new audience. Keep following the recorded sources
    // even when the old body is no longer readable. UNION visits each message only once.
    String USES_RESULT = """
            WITH RECURSIVE assignment AS (
                SELECT w.origin_message_id,w.accepted_operation FROM delegated_work w
                JOIN conversation_turn t ON t.conversation_id=w.worker_id AND t.id=n.source_turn
                WHERE w.owner_id=n.owner_id
            ), inputs AS (
                SELECT m.id FROM conversation_message m WHERE m.turn_id=n.source_turn
                UNION SELECT origin_message_id FROM assignment
                UNION
                SELECT src.id::uuid FROM conversation_tool_call op
                JOIN conversation_model_call step ON step.turn_id=op.turn_id AND step.sequence=op.step
                CROSS JOIN LATERAL jsonb_array_elements_text(step.message_ids || step.source_message_ids) src(id)
                WHERE (op.turn_id=n.source_turn AND op.operation_id=n.id)
                    OR op.operation_id IN (SELECT accepted_operation FROM assignment)
            ), sources(id) AS (
                SELECT id FROM inputs WHERE id IS NOT NULL
                UNION
                SELECT src.id FROM sources s JOIN conversation_message m ON m.id=s.id
                JOIN conversation_turn t ON t.id=m.turn_id
                CROSS JOIN LATERAL (
                    SELECT m.fork_source_id AS id
                    UNION ALL SELECT q.source_id FROM conversation_quote q WHERE q.message_id=m.id
                    UNION ALL SELECT f.source_id FROM conversation_feedback f WHERE f.message_id=m.id
                    UNION ALL SELECT f.source_message_id FROM conversation_fork f
                        WHERE f.child_id=m.conversation_id AND (f.operation_id=m.client_message_id
                            OR (m.role='assistant' AND t.id=(SELECT child.id FROM conversation_turn child
                                WHERE child.conversation_id=f.child_id AND child.reason IS DISTINCT FROM 'FORK_SEED'
                                ORDER BY child.first_sequence LIMIT 1)))
                    UNION ALL SELECT input.id::uuid FROM conversation_model_call mc
                        CROSS JOIN LATERAL jsonb_array_elements_text(mc.message_ids || mc.source_message_ids) input(id)
                        WHERE mc.turn_id=t.id AND mc.assistant_message_id=m.id
                    UNION ALL SELECT previous.id FROM conversation_message previous
                        WHERE previous.turn_id=t.resumed_from
                    UNION ALL SELECT previous.id FROM conversation_recovery_request r
                        JOIN conversation_message previous ON previous.turn_id=r.interrupted_turn_id
                        WHERE r.conversation_id=t.conversation_id AND r.successor_turn_id=t.id
                    UNION ALL SELECT used.id FROM conversation_tool_call op
                        JOIN conversation_message used ON used.turn_id=op.turn_id
                        WHERE op.operation_id=m.required_tool_result
                ) src WHERE src.id IS NOT NULL
            )
            SELECT
            """ + PINNED + """
                OR EXISTS(SELECT FROM sources s JOIN finance_private_binding p ON p.message_id=s.id WHERE p.owner_id=n.owner_id)
                OR EXISTS(SELECT FROM sources s JOIN conversation_result_selection r ON r.message_id=s.id WHERE r.owner_id=n.owner_id)
                OR EXISTS(SELECT FROM sources s JOIN conversation_result_binding b ON b.message_id=s.id WHERE b.owner_id=n.owner_id)
                OR EXISTS(SELECT FROM sources s JOIN conversation_message m ON m.id=s.id
                    JOIN conversation_model_call mc ON mc.turn_id=m.turn_id AND mc.assistant_message_id=m.id
                    JOIN finance_model_dispatch d ON d.owner_id=n.owner_id AND d.turn_id=mc.turn_id AND d.step=mc.sequence
                    WHERE mc.accepted_at IS NOT NULL AND jsonb_array_length(d.fields)>0)
            """;

    @Select("SELECT (" + USES_RESULT + ") FROM (SELECT #{owner} AS owner_id, #{turn} AS source_turn, #{operation} AS id) n")
    boolean usesResult(String owner, UUID turn, UUID operation);

    @Select("SELECT work_turn_restricted(#{turn})")
    boolean restrictedSource(UUID turn);

    @Select("""
            SELECT EXISTS(SELECT FROM channel_work_notice n
                LEFT JOIN delegated_work_message d ON d.id=n.work_message_id
                LEFT JOIN work_authorized w ON w.id=d.work_id AND w.owner_id=n.owner_id
                LEFT JOIN assistant_preferences p ON p.owner_id=n.owner_id
                WHERE n.id=#{id} AND n.owner_id=#{owner}
                  AND (p.generation_started_at IS NULL OR n.created_at>=p.generation_started_at)
                  AND NOT coalesce(p.paused OR p.deleted,false)
                  AND (n.work_message_id IS NULL OR (w.destination_kind<>'OWNER_WEB'
                      AND work_sources_current(w.id) AND work_inputs_current(n.source_turn_id)))
                  AND (EXISTS(SELECT FROM channel_active_turn a WHERE a.owner_id=n.owner_id AND a.id=n.source_turn_id)
                    OR EXISTS(SELECT FROM work_schedule_run r WHERE r.id=d.id AND r.work_id=w.id
                        AND (p.generation_started_at IS NULL OR r.scheduled_for>=p.generation_started_at))))
            """)
    boolean currentWorkDelivery(String owner, UUID id);

    @Select("""
            SELECT EXISTS(SELECT FROM work_authorized w JOIN channel_subscription s ON s.work_id=w.id
                JOIN channel_thread h ON h.conversation_id=s.conversation_id AND h.owner_id=w.owner_id AND h.available
                JOIN channel_route r ON r.id=h.connection_id AND r.enabled AND r.account_id=s.account_id
                WHERE w.worker_id=#{worker} AND w.owner_id=#{owner} AND w.state='ACTIVE'
                  AND NOT EXISTS(SELECT FROM finance_followup f WHERE f.owner_id=w.owner_id AND f.work_id=w.id)
                  AND w.scope_grant_id IS NULL AND (NOT #{reply} OR s.reply_scope IS NOT NULL))
            """)
    boolean watched(String owner, UUID worker, boolean reply);

    @Select("""
            SELECT c.id FROM conversation_notice n LEFT JOIN delegated_work w ON w.id=n.work_id
            JOIN conversation c ON c.owner_id=n.owner_id AND c.id IN (w.main_id,n.main_id,w.worker_id,n.target)
            WHERE n.id=#{id}
            ORDER BY CASE c.entry WHEN 'MAIN' THEN 1 WHEN 'CHAT' THEN 2 WHEN 'WORKER' THEN 3 ELSE 4 END,c.id
            FOR UPDATE OF c
            """)
    List<UUID> lockDelivery(UUID id);

    @Update("UPDATE conversation_notice SET state='CANCELLED', version=version+1 WHERE work_id=#{work} AND state IN ('REVIEW','QUESTION','RUNNING','READY')")
    void stopWork(UUID work);

    String VISIBLE = ROW + """
            JOIN conversation_available a ON a.id=n.main_id AND a.owner_id=n.owner_id
            WHERE n.owner_id=#{owner} AND (n.work_id IS NULL OR EXISTS(
                SELECT FROM work_visible w WHERE w.id=n.work_id AND w.owner_id=n.owner_id AND w.origin_conversation_id=n.main_id))
            """;

    @Select(VISIBLE + " AND n.id=#{id}")
    Optional<Notice> find(String owner, UUID id);

    @Select(VISIBLE + """
            AND n.main_id=#{main}
            ORDER BY (n.state IN ('REVIEW','QUESTION','READY','RUNNING','UNKNOWN')) DESC,n.created_at DESC LIMIT 40
            """)
    List<Notice> list(String owner, UUID main);

    // A channel request has a distinct audience even when its verified speaker owns MAIN.
    @Select(ROW + """
            JOIN channel_active_turn live ON live.owner_id=n.owner_id AND live.id=#{turn}
            WHERE n.owner_id=#{owner} AND n.main_id=#{conversation}
                AND CASE WHEN CAST(#{work} AS uuid) IS NOT NULL THEN n.work_id=#{work}
                  WHEN EXISTS(SELECT FROM channel_owner_entry WHERE turn_id=#{turn}) THEN n.source_turn=#{turn}
                  ELSE n.work_id IS NULL AND NOT EXISTS(SELECT FROM channel_owner_entry WHERE turn_id=n.source_turn)
                END
            ORDER BY n.created_at DESC LIMIT 40
            """)
    List<Notice> recent(String owner, UUID conversation, UUID turn, UUID work);

    @Select(ROW + " WHERE n.target=#{target} AND n.state IN ('READY','RUNNING','QUESTION')")
    Optional<Notice> affected(UUID target);

    @Select("SELECT text FROM conversation_message WHERE turn_id=#{turn} AND role='user' ORDER BY sequence LIMIT 1")
    String payload(UUID turn);

    @Update("UPDATE conversation_notice SET state='CANCELLED',version=version+1 WHERE target=#{target} AND state IN ('REVIEW','QUESTION','RUNNING','READY')")
    void invalidate(UUID target);

    @Select(ROW + " WHERE n.target_turn=#{turn} AND n.state='RUNNING'")
    Optional<Notice> running(UUID turn);

    @Select("""
            SELECT msg::text FROM channel_read r
            JOIN channel_read_source s ON s.operation_id=r.operation_id
            JOIN conversation_tool_call t ON t.operation_id=r.operation_id AND t.state='SUCCEEDED'
            CROSS JOIN LATERAL jsonb_array_elements(coalesce(t.receipt->'items',jsonb_build_array(t.receipt))) msg
            WHERE r.turn_id=#{turn} AND r.connection_id=(SELECT connection_id FROM channel_thread WHERE conversation_id=#{target})
              AND s.thread_id=#{thread} AND s.message_id=#{message}
              AND msg->>'id'=s.message_id AND msg->>'threadId'=s.thread_id AND NOT jsonb_exists(msg,'unavailable')
              AND EXISTS(SELECT FROM conversation_model_call mc WHERE mc.turn_id=r.turn_id
                        AND mc.accepted_at IS NOT NULL AND jsonb_exists(mc.tool_result_ids,r.operation_id::text))
              AND NOT EXISTS(SELECT FROM channel_stale_read x WHERE x.operation_id=r.operation_id)
            LIMIT 1
            """)
    Optional<String> evidence(UUID turn,UUID target,String thread,String message);

    @Select("SELECT EXISTS(SELECT FROM notice_attempt WHERE turn_id=#{turn})")
    boolean internal(UUID turn);

    // The owner address comes from the same live group request, never from a display name.
    String OWNER_DM = """
            FROM channel_owner_origin o
            JOIN channel_owner_request r ON r.id=o.event_id
            JOIN channel_event e ON e.id=r.id
            JOIN channel_thread d ON d.connection_id=e.connection_id AND d.thread_id=r.destination
            JOIN channel_route route ON route.id=e.connection_id
            WHERE o.turn_id=
            """;

    String OWNER_TARGET = "SELECT d.conversation_id " + OWNER_DM;

    record OwnerDm(UUID target, String application, String label, boolean canInitiate, boolean directSend) {}

    @Select("SELECT d.conversation_id,route.application,route.label,route.can_initiate,route.direct_send "
            + OWNER_DM + "#{turn}")
    Optional<OwnerDm> ownerDm(UUID turn);

    // REVIEW is also the internal staging state until the originating turn commits.
    static String deliveryState(String state, boolean automatic) {
        return automatic && "REVIEW".equals(state) ? "PENDING_DELIVERY" : state;
    }

    record Delivery(UUID noticeId, String state, boolean requiresApproval, boolean matchingOutgoing, String failureReason) {
        public Delivery {
            state=deliveryState(state,!requiresApproval);
        }
    }

    String DELIVERY = """
            SELECT n.id,n.state,
              n.state='REVIEW' AND n.composition->>'auto' IS DISTINCT FROM 'true' AS requires_approval,
              n.state='UNKNOWN' AND n.composition @> '{"evidence":{"matchingOutgoing":true}}'::jsonb AS matching_outgoing,
              CASE WHEN n.state='FAILED' AND NOT (
                   """ + USES_RESULT + """
                   ) THEN coalesce(n.failure_reason,n.composition#>>'{evidence,detail}') END AS failure_reason
            FROM conversation_notice n
            """;

    // Web receipts update in place. Only carry the current / immediately preceding turn's status.
    @Select(DELIVERY + """
            JOIN channel_route c ON c.id=n.connection_id AND c.owner_id=n.owner_id
            WHERE n.main_id=#{main} AND n.work_id IS NULL AND n.mode IN ('SEND','EXACT')
              AND n.source_turn IN (
                SELECT t.id FROM conversation_turn t JOIN conversation_turn now_turn ON now_turn.id=#{turn}
                WHERE t.conversation_id=#{main} AND now_turn.conversation_id=t.conversation_id
                  AND t.execution_sequence<=now_turn.execution_sequence
                ORDER BY t.execution_sequence DESC LIMIT 2)
              AND NOT EXISTS (SELECT FROM channel_owner_entry e WHERE e.turn_id=n.source_turn)
            ORDER BY n.created_at DESC LIMIT 3
            """)
    List<Delivery> webDeliveries(UUID main,UUID turn);

    // Follow-up status is scoped to the original channel audience. Never copy the payload.
    @Select(DELIVERY + """
            JOIN channel_delivery_origin d ON d.id=n.id
            JOIN channel_event e ON e.connection_id=d.connection_id AND e.thread_id=d.thread_id
                AND e.grant_version=d.grant_version
            LEFT JOIN channel_owner_origin o ON o.event_id=e.id AND o.turn_id=#{turn}
            WHERE n.main_id=#{main} AND (o.turn_id IS NOT NULL OR (e.owner_turn AND e.turn_id=#{turn}))
            ORDER BY n.created_at DESC LIMIT 3
            """)
    List<Delivery> deliveries(UUID main,UUID turn);

    // The owner request view checks pairing, group grants, natural follow-up and source validity.
    // Only the current owner's original words can authorize a send, never a confirmation or a resumed task.
    String DIRECT_INPUT = """
            AND m.role='user' AND EXISTS (
                SELECT FROM channel_active_turn live
                JOIN conversation_available a ON a.id=live.conversation_id
                WHERE live.id=m.turn_id AND a.id=m.conversation_id AND a.entry IN ('MAIN','CHAT')
                  AND a.fixture_tools_allowed AND (
                    (EXISTS(SELECT FROM conversation_web_input web WHERE web.message_id=m.id AND web.owner_id=a.owner_id
                        AND web.assistant_generation=live.assistant_generation
                        AND web.revision=encode(sha256(convert_to(m.text,'UTF8')),'hex'))
                        AND NOT EXISTS(SELECT FROM channel_owner_entry WHERE turn_id=m.turn_id))
                    OR (a.entry='MAIN' AND EXISTS(SELECT FROM channel_owner_entry auth
                        JOIN channel_event e ON e.owner_id=a.owner_id AND e.id=m.client_message_id
                        WHERE auth.turn_id=m.turn_id AND auth.allowed AND NOT e.review_only
                          AND ((e.owner_turn AND e.turn_id=m.turn_id)
                            OR (e.verified_owner AND e.trigger_kind IN ('MENTION','QUOTE','FOLLOW_UP')
                              AND EXISTS(SELECT FROM channel_owner_origin o JOIN channel_owner_request r ON r.id=o.event_id
                                WHERE o.turn_id=m.turn_id AND o.initial AND o.event_id=e.id)))))))
            """;

    String INPUT_QUERY = """
            SELECT EXISTS(SELECT FROM conversation_message m
              WHERE m.turn_id=#{turn} AND (CAST(#{origin} AS uuid) IS NULL OR m.id=#{origin})
            """ + DIRECT_INPUT;

    @Select(INPUT_QUERY + ")")
    boolean directTextInput(UUID turn, UUID origin);

    // Standing changes such as recurring work still require a mention in a group.
    @Select(INPUT_QUERY + """
              AND NOT EXISTS (SELECT FROM channel_owner_origin o JOIN channel_event e ON e.id=o.event_id
                  WHERE o.turn_id=m.turn_id AND e.trigger_kind<>'MENTION'))
            """)
    boolean directInput(UUID turn, UUID origin);

    // An unresolved receipt does not lock a different owner instruction.
    // Keep the guard for retries, delegated work and non-text actions.
    @Insert("""
            INSERT INTO conversation_notice(id,owner_id,main_id,source_turn,source_message,work_id,watch_id,
                target,title,account_id,grant_version,main_version,mode,material,state,connection_id,composition)
            SELECT #{id},c.owner_id,m.id,#{turn},#{origin},#{work},#{watch},h.conversation_id,h.title,
                c.account_id,c.version,m.fixture_tools_version,#{mode},#{material},'REVIEW',c.id,CAST(#{composition} AS jsonb)
            FROM channel_route c JOIN channel_thread h ON h.connection_id=c.id AND h.owner_id=c.owner_id
            JOIN conversation_available m ON m.owner_id=c.owner_id AND m.entry IN ('MAIN','CHAT') AND m.fixture_tools_allowed
            JOIN channel_active_turn t ON t.id=#{turn} AND t.owner_id=m.owner_id
            JOIN conversation_message src ON src.id=#{origin} AND src.turn_id=t.id AND src.role='user'
            JOIN conversation_tool_call op ON op.operation_id=#{id} AND op.turn_id=t.id AND op.state='PROPOSED'
            JOIN conversation_model_call step ON step.turn_id=t.id AND step.sequence=op.step
                AND src.sequence<=step.input_cutoff AND jsonb_exists(step.message_ids,src.id::text)
            WHERE c.owner_id=#{owner} AND c.enabled AND h.available AND c.can_initiate
              AND ((CAST(#{work} AS uuid) IS NULL AND t.conversation_id=m.id AND op.access_version=m.fixture_tools_version)
                OR EXISTS (SELECT FROM work_authorized w WHERE w.id=#{work} AND w.owner_id=m.owner_id
                    AND w.origin_conversation_id=m.id AND w.worker_id=t.conversation_id AND w.state='ACTIVE'))
              AND (NOT EXISTS (SELECT FROM channel_owner_link l WHERE l.connection_id=c.id AND l.thread_id=h.thread_id)
                OR (CAST(#{work} AS uuid) IS NULL AND CAST(#{composition} AS jsonb)->>'kind'='TEXT'
                    AND h.conversation_id IN (""" + OWNER_TARGET + """
                    #{turn})))
                AND m.id=#{main} AND h.conversation_id=#{target}
                AND NOT EXISTS (SELECT FROM conversation_notice old WHERE old.target=h.conversation_id
                    AND (old.state IN ('DISPATCHED','RUNNING','READY','QUESTION','REVIEW')
                      OR (old.state='UNKNOWN' AND (NOT #{independent} OR old.source_turn=#{turn}))))
            ON CONFLICT DO NOTHING
            """)
    int propose(UUID id, String owner, UUID main, UUID turn, UUID origin, UUID work, UUID watch,
                UUID target, String mode, String material, String composition, boolean independent);

    @Select("""
            SELECT EXISTS(SELECT FROM conversation_notice n
              JOIN conversation_available source ON source.id=n.main_id AND source.owner_id=n.owner_id
                AND source.fixture_tools_allowed AND source.fixture_tools_version=n.main_version
              JOIN channel_active_turn live ON live.id=n.source_turn AND live.owner_id=n.owner_id
              JOIN channel_route c ON c.id=n.connection_id AND c.can_initiate AND c.enabled AND c.version=n.grant_version AND c.account_id=n.account_id
              JOIN channel_thread h ON h.connection_id=n.connection_id AND h.conversation_id=n.target AND h.owner_id=c.owner_id AND h.available AND h.title=n.title
              JOIN conversation_message m ON m.id=n.source_message AND m.turn_id=n.source_turn AND m.role='user'
              JOIN conversation_turn t ON t.id=n.source_turn
              JOIN conversation_tool_call proposal ON proposal.operation_id=n.id AND proposal.turn_id=t.id
                AND proposal.state='SUCCEEDED' AND proposal.tool IN ('propose_message','propose_channel_action')
              LEFT JOIN work_authorized w ON w.id=n.work_id AND w.owner_id=n.owner_id
              LEFT JOIN channel_subscription s ON s.id=n.watch_id
              WHERE n.id=#{id} AND n.version=#{version}
                AND (t.state='COMPLETED' OR (t.state='RUNNING' AND n.state='REVIEW'))
                AND (n.mode NOT IN ('SEND','EXACT') OR n.target_turn IS NULL)
                -- Older SEND calls carried instructions, not a final message. Never dispatch them as text.
                AND (n.mode<>'SEND' OR (proposal.tool='propose_message' AND proposal.definition_version>=3))
                AND (n.composition->>'auto' IS DISTINCT FROM 'true' OR c.direct_send)
                AND (n.composition->>'ownerDm' IS DISTINCT FROM 'true'
                     OR n.target IN (""" + OWNER_TARGET + """
                     n.source_turn))
                AND channel_reply_memory_current(n.source_turn) AND (n.target_turn IS NULL OR channel_reply_memory_current(n.target_turn))
                AND ((n.work_id IS NULL AND t.conversation_id=source.id AND proposal.access_version=n.main_version
                   """ + DIRECT_INPUT + """
                   ) OR (w.origin_conversation_id=source.id AND w.worker_id=t.conversation_id
                    AND w.state IN ('ACTIVE','WAITING') AND work_sources_current(w.id) AND work_inputs_current(n.source_turn)
                    AND s.work_id=w.id AND s.conversation_id=n.target
                    AND s.account_id=n.account_id AND s.reply_scope IS NOT NULL))
                AND NOT EXISTS (SELECT FROM conversation_message newer WHERE newer.conversation_id=m.conversation_id
                    AND newer.role='user' AND newer.sequence>m.sequence)
                AND (NOT #{checkTarget} OR n.target_turn IS NULL OR NOT EXISTS (SELECT FROM conversation_message newer
                    JOIN conversation_turn active ON active.id=n.target_turn
                    WHERE newer.conversation_id=n.target AND newer.role='user' AND newer.sequence>active.first_sequence)))
            """)
    boolean authorized(UUID id, long version, boolean checkTarget);

    default boolean current(UUID id, long version) { return authorized(id,version,true); }

    @Select("SELECT EXISTS(SELECT FROM conversation_turn WHERE id=#{turn} AND state='COMPLETED')")
    boolean committed(UUID turn);

    @Update("""
            UPDATE conversation_notice SET state='RUNNING',version=version+1,target_turn=#{turn},output=NULL,reply_id=NULL
            WHERE id=#{id} AND version=#{version} AND state IN ('REVIEW','QUESTION','READY','RUNNING')
            """)
    int start(UUID id, long version, UUID turn);

    @Insert("INSERT INTO notice_attempt VALUES(#{turn},#{id},#{version})")
    void attempted(UUID turn, UUID id, long version);

    @Update("""
            UPDATE conversation_notice SET state=#{state},output=#{output},reply_id=#{reply},version=version+1
            WHERE target_turn=#{turn} AND state='RUNNING'
            """)
    int finish(UUID turn, String state, String output, UUID reply);

    @Update("""
            UPDATE conversation_notice SET state='CANCELLED',version=version+1
            WHERE id=#{id} AND version=#{version} AND state IN ('REVIEW','QUESTION','READY','RUNNING')
            """)
    int cancel(UUID id, long version);

    @Select(ROW + """
             WHERE n.owner_id=#{owner} AND n.connection_id=#{connection} AND n.state IN ('READY','UNKNOWN','DISPATCHED')
               AND (n.state<>'READY' OR n.id IN (SELECT operation FROM channel_outbox_head WHERE connection_id=#{connection}))
               AND (n.state<>'UNKNOWN' OR n.composition->>'kind' IS DISTINCT FROM 'FAVORITE')
               AND (n.checked_at IS NULL OR n.checked_at<now()-interval '5 seconds')
               AND (n.state<>'UNKNOWN' OR n.composition->>'voiceCheckUntil' IS NULL
                    OR (n.composition->>'voiceCheckUntil')::timestamptz>now())
             ORDER BY n.checked_at NULLS FIRST,n.created_at LIMIT 12
            """)
    List<Notice> outbox(String owner, UUID connection);

    @Update("UPDATE conversation_notice SET checked_at=now() WHERE id=#{id} AND version=#{version}")
    int check(UUID id, long version);

    @Select("""
            SELECT EXISTS(SELECT FROM conversation_notice n JOIN channel_route c ON c.id=n.connection_id
              JOIN conversation_turn t ON t.id=n.source_turn AND t.conversation_id=n.main_id
                AND t.entry IN ('MAIN','CHAT') AND t.state='COMPLETED'
              JOIN conversation_message m ON m.id=n.source_message AND m.role='user' AND m.turn_id=t.id
              WHERE n.id=#{id} AND n.version=#{version} AND n.state='REVIEW' AND c.enabled AND c.direct_send
                AND n.grant_version=c.version AND n.work_id IS NULL AND n.composition->>'auto'='true'
                AND n.composition->>'kind' IN ('TEXT','FORWARD','COMBINE','FAVORITE') AND n.mode IN ('SEND','EXACT')
                AND (n.composition->>'kind'='TEXT' OR NOT EXISTS(
                    SELECT FROM channel_owner_origin o WHERE o.turn_id=n.source_turn))
            """ + DIRECT_INPUT + ")")
    boolean automatic(UUID id,long version);

    @Update("""
            UPDATE conversation_notice SET state='READY',version=version+1,output=material
            WHERE id=#{id} AND version=#{version} AND state='REVIEW' AND mode IN ('SEND','EXACT') AND target_turn IS NULL
            """)
    int approveDispatch(UUID id,long version);

    @Update("""
            UPDATE conversation_notice SET state='FAILED',failure_reason=#{reason},version=version+1
            WHERE id=#{id} AND version=#{version} AND state='READY'
            """)
    void invalid(UUID id,long version,String reason);

    @Update("""
            UPDATE conversation_notice SET state='DISPATCHED',dispatch_payload=CAST(#{payload} AS jsonb),version=version+1,checked_at=now(),
              output=CASE WHEN composition->>'kind'='TEXT' THEN CAST(#{payload} AS jsonb)->>'text' ELSE output END,
              composition=CASE WHEN composition->>'kind'='VOICE'
                  THEN composition || jsonb_build_object('voiceCheckUntil',now()+interval '2 minutes') ELSE composition END
            WHERE id=#{id} AND version=#{version} AND state='READY' AND material=output
              AND (composition->>'kind'<>'TEXT' OR (length(CAST(#{payload} AS jsonb)->>'text')>0
                   AND (mode='SEND' OR material=CAST(#{payload} AS jsonb)->>'text')))
            """)
    int claim(UUID id, long version,String payload);

    @Update("""
            UPDATE conversation_notice SET state=CASE WHEN #{result.state}='DISPATCHED'
              AND (composition->>'voiceCheckUntil')::timestamptz<=now() THEN 'UNKNOWN' ELSE #{result.state} END,
              checked_at=now(),send_id=coalesce(send_id,#{result.sendId}),
              server_id=coalesce(#{result.serverId},server_id),version=version+1,
              composition=CASE WHEN CAST(#{result.evidence} AS jsonb) IS NULL THEN composition
                 ELSE jsonb_set(composition,'{evidence}',CAST(#{result.evidence} AS jsonb)) END
            WHERE id=#{id} AND state IN ('DISPATCHED','UNKNOWN')
              AND (send_id IS NULL OR CAST(#{result.sendId} AS text) IS NULL OR send_id=#{result.sendId})
            """)
    int receipt(UUID id, DeliveryReceipt result);

    // Result shares leave only a status in model history. The named recipient has a separate grant.
    // The receipt transition and history append share a transaction, including late confirmations.
    @Update("""
            WITH position AS (
                UPDATE conversation c SET last_sequence=c.last_sequence+1,updated_at=now()
                FROM conversation_notice n
                WHERE n.id=#{id} AND n.state='ACCEPTED' AND n.composition->>'kind'='TEXT'
                  AND n.target_turn IS NULL AND n.reply_id IS NULL AND n.dispatch_payload->>'text' IS NOT NULL
                  AND c.id=n.target AND c.owner_id=n.owner_id AND c.entry='EXTERNAL'
                RETURNING c.id,c.last_sequence
            ), delivered AS (
                INSERT INTO conversation_turn(id,conversation_id,entry,first_sequence,provider,model,configuration,state,reason)
                SELECT gen_random_uuid(),id,'EXTERNAL',last_sequence,'channel','outbound','{}','COMPLETED','CHANNEL_SENT'
                FROM position RETURNING id,conversation_id,first_sequence
            ), speech AS (
                INSERT INTO conversation_message(id,conversation_id,turn_id,sequence,role,text)
                SELECT gen_random_uuid(),d.conversation_id,d.id,d.first_sequence,'assistant',
                    CASE WHEN (""" + PINNED + """
                         ) THEN '已发送经本人审核的结果。' ELSE n.dispatch_payload->>'text' END
                FROM delivered d JOIN conversation_notice n ON n.id=#{id}
                RETURNING id,turn_id
            )
            UPDATE conversation_notice SET target_turn=s.turn_id,reply_id=s.id FROM speech s
            WHERE conversation_notice.id=#{id}
            """)
    int recordOutbound(UUID id);

    @Update("""
            UPDATE conversation_notice n SET state='FAILED',version=version+1
              FROM conversation_turn t WHERE n.owner_id=#{owner} AND t.id=n.target_turn AND n.state='RUNNING'
              AND t.state IN ('FAILED','CANCELLED','INTERRUPTED')
            """)
    void recover(String owner);

    String RETURNABLE = """
            (EXISTS(SELECT FROM channel_active_turn live WHERE live.id=source_turn)
               AND state IS DISTINCT FROM returned_state AND (
                (work_id IS NOT NULL AND EXISTS(SELECT FROM work_visible w WHERE w.id=work_id)
                   AND state IN ('ACCEPTED','FAILED','UNKNOWN','CANCELLED','DRAFT','ASSESS','SKIPPED'))
                OR (work_id IS NULL AND composition->>'reportToOrigin'='true'
                    AND state IN ('ACCEPTED','FAILED','UNKNOWN','CANCELLED','SKIPPED'))))
            """;

    @Select("""
            SELECT id,owner_id,work_id,state,(SELECT label FROM channel_connection WHERE id=n.connection_id) AS label,
                coalesce(failure_reason,composition->'evidence'->>'detail') AS detail
            FROM conversation_notice n WHERE owner_id=#{owner} AND
            """ + RETURNABLE + " ORDER BY n.created_at LIMIT 12")
    List<Pending> pending(String owner);
    record Pending(UUID id, String ownerId, UUID workId, String state, String label, String detail) {}

    @Update("""
            UPDATE conversation_notice n SET returned_state=state WHERE id=#{id} AND state=#{state}
              AND returned_state IS DISTINCT FROM state
              AND EXISTS(SELECT FROM channel_active_turn a WHERE a.id=n.source_turn AND a.owner_id=n.owner_id)
            """)
    int returned(UUID id, String state);
}
