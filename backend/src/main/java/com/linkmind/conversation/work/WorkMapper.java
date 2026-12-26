package com.linkmind.conversation.work;

import com.linkmind.connector.ConnectorMapper;
import com.linkmind.conversation.assistant.Origin;
import com.linkmind.conversation.session.Session;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Mapper
interface WorkMapper extends WorkAccess {
    String HEAD = "SELECT w.id, w.main_id, w.worker_id, ";
    String COLUMNS = """
            (w.accepted_operation,w.title) AS title, w.goal, w.grant_version, w.version, w.state,
                   w.question, w.event_key, w.last_turn_id, w.paused_from,
                   coalesce(t.provider,origin.provider,'local') AS provider,coalesce(t.model,origin.model,'observation') AS model,
                   coalesce(live.state, t.state) AS turn_state,
                   CASE WHEN live.id IS NULL THEN t.reason ELSE live.reason END AS reason,
                   CASE WHEN live.state = 'RUNNING' THEN live.id END AS active_turn_id, w.reasoning_effort,
                   (SELECT min(a.due_at) FROM work_alarm a WHERE a.work_id=w.id AND NOT a.consumed) AS wake_at,
                   s.revision AS schedule_revision,s.day_mask,s.local_time,s.zone,s.next_at,
                   w.origin_conversation_id,w.origin_grant_version,w.origin_revision,w.assistant_generation,
                   w.destination_kind,w.scope_grant_id,w.scope_grant_rev,w.origin_message_id,
                   EXISTS(SELECT FROM finance_followup f WHERE f.owner_id=w.owner_id AND f.work_id=w.id) AS observation,
                   s.calendar::text AS calendar,coalesce(s.paused,false) AS trigger_paused
            FROM delegated_work w LEFT JOIN conversation_turn t ON t.id=w.last_turn_id AND t.conversation_id=w.worker_id
            LEFT JOIN conversation_message request ON t.id IS NULL AND request.id=w.origin_message_id
            LEFT JOIN conversation_turn origin ON origin.id=request.turn_id AND origin.conversation_id=w.origin_conversation_id
            LEFT JOIN work_schedule s ON s.work_id=w.id
            LEFT JOIN LATERAL (
                SELECT id, state, reason FROM conversation_turn
                WHERE conversation_id = w.worker_id AND state IN ('RUNNING','QUEUED') AND w.state = 'ACTIVE'
                ORDER BY (state = 'RUNNING') DESC, coalesce(queue_position, first_sequence)
                LIMIT 1
            ) live ON true
            """;

    String WORK = HEAD + "work_safe_title" + COLUMNS;
    String DISCOVERY = HEAD + "work_summary_title" + COLUMNS;

    @Options(timeout=5)
    @Select("SELECT EXISTS(SELECT FROM connector_operation o WHERE conversation_id=#{worker} AND " + ConnectorMapper.PENDING + ")")
    boolean awaitingReview(UUID worker);

    @Options(timeout=5)
    @Select("""
            SELECT value::uuid FROM jsonb_array_elements_text(CAST(#{workers} AS jsonb)) requested
            WHERE EXISTS(SELECT FROM connector_operation o WHERE o.conversation_id=requested.value::uuid
            """ + " AND " + ConnectorMapper.PENDING + ")")
    Set<UUID> pendingReviews(String workers);

    @Select("SELECT entry FROM conversation WHERE id = #{id}")
    String entry(UUID id);

    @Select("SELECT EXISTS(SELECT FROM work_authorized w WHERE w.id=#{id} AND w.version=#{version})")
    boolean authorized(UUID id, long version);

    String CLOCK_INPUT = """
                FROM delegated_work_input i
                LEFT JOIN work_schedule_run r ON r.work_id=i.work_id AND r.id=CASE WHEN i.source='schedule' THEN i.source_id::uuid END
                LEFT JOIN work_alarm a ON a.work_id=i.work_id AND a.id=CASE WHEN i.source='alarm' THEN i.source_id::uuid END
                LEFT JOIN work_schedule s ON s.work_id=i.work_id
                WHERE i.turn_id=t.id AND i.work_id=w.id AND i.source IN ('schedule','alarm')
            """;
    String PRIVATE_RECHECK = """
                    w.destination_kind='OWNER_WEB' AND s.fixed_text IS NULL
                      AND NOT EXISTS(SELECT FROM channel_subscription c WHERE c.work_id=w.id AND c.reply_scope IS NOT NULL)
                      AND EXISTS(SELECT FROM work_trigger_policy p WHERE p.work_id=w.id
                         AND (p.changes_only OR p.web OR p.follow_up OR p.quiet_start IS NOT NULL
                              OR EXISTS(SELECT FROM work_read_grant g WHERE g.work_id=w.id)
                              OR EXISTS(SELECT FROM channel_subscription c WHERE c.work_id=w.id)))
            """;

    @Select("""
            SELECT EXISTS(SELECT FROM delegated_work w JOIN work_schedule s ON s.work_id=w.id
                WHERE w.id=#{work} AND work_sources_current(w.id) AND
            """ + PRIVATE_RECHECK + ")")
    boolean canRecheck(UUID work);

    String MISSED = """
                    CASE WHEN coalesce(r.outcome,a.outcome)='RECHECK' THEN i.created_at
                         ELSE coalesce(r.scheduled_for,a.due_at) END<=clock_timestamp()-interval '2 minutes'
                      AND NOT EXISTS(SELECT FROM conversation_model_call mc WHERE mc.turn_id=t.id AND mc.accepted_at IS NOT NULL)
            """;

    @Select("""
            SELECT EXISTS(SELECT FROM conversation_turn t JOIN delegated_work w ON w.worker_id=t.conversation_id
                WHERE t.id=#{turn} AND EXISTS(SELECT
            """ + CLOCK_INPUT + " AND " + MISSED + "))")
    boolean missedTrigger(UUID turn);

    // A queued automatic check may survive a restart. Before the first accepted model call its
    // time window must still be live. Once admitted, normal turn and authorization limits apply.
    @Select("""
            SELECT EXISTS(
              SELECT FROM conversation_turn t JOIN delegated_work w ON w.worker_id=t.conversation_id
              WHERE t.id=#{turn} AND work_sources_current(w.id) AND work_inputs_current(t.id)
              AND (w.destination_kind='OWNER_WEB' OR work_channel_current(w.id))
              AND NOT EXISTS(
                SELECT
            """ + CLOCK_INPUT + """
                  AND ((i.source='schedule' AND (r.id IS NULL OR r.revision IS DISTINCT FROM s.revision))
                    OR (i.source='alarm' AND (a.id IS NULL OR
                        (a.recheck_revision IS NOT NULL AND a.recheck_revision IS DISTINCT FROM s.revision)))
                    OR (coalesce(r.outcome,a.outcome)='RECHECK' AND NOT (
            """ + PRIVATE_RECHECK + """
                      ))
                    OR (
            """ + MISSED + "))))")
    boolean currentTrigger(UUID turn);

    @Select("""
            SELECT EXISTS(SELECT FROM assistant_preferences
                WHERE owner_id=#{owner} AND generation_started_at>=#{slot})
            """)
    boolean missedWhilePaused(String owner, OffsetDateTime slot);

    @Select("""
            SELECT EXISTS(
                SELECT FROM conversation_turn t JOIN conversation_message m ON m.turn_id=t.id
                JOIN conversation_web_input web ON web.message_id=m.id
                WHERE t.conversation_id=#{origin} AND t.state IN ('RUNNING','QUEUED')
                  AND m.model_step IS NULL AND m.role='user')
            """)
    boolean pendingOrigin(UUID origin);

    @Select("SELECT EXISTS(SELECT FROM work_visible WHERE id=#{id} AND owner_id=#{owner})")
    boolean visible(String owner, UUID id);

    @Select("""
            SELECT EXISTS(SELECT FROM channel_active_turn a JOIN conversation c ON c.id=a.conversation_id
                WHERE a.owner_id=#{owner} AND a.id=#{turn} AND c.fixture_tools_allowed
                  AND NOT EXISTS(SELECT FROM conversation m WHERE m.owner_id=c.owner_id AND m.entry='MAIN'
                      AND m.deleted_at IS NULL AND NOT m.fixture_tools_allowed))
            """)
    boolean accepts(String owner,UUID turn);

    @Update("""
            WITH affected AS (
                UPDATE delegated_work w SET version=w.version+1,
                    paused_from=CASE WHEN w.state='ACTIVE' AND s.work_id IS NULL THEN 'ACTIVE' ELSE w.paused_from END,
                    state=CASE WHEN w.state<>'ACTIVE' THEN w.state WHEN s.work_id IS NULL THEN 'PAUSED' ELSE 'WAITING' END
                FROM delegated_work a LEFT JOIN work_schedule s ON s.work_id=a.id
                WHERE w.id=a.id AND w.owner_id=#{owner} AND w.state IN ('ACTIVE','WAITING','PAUSED') RETURNING w.id
            )
            UPDATE delegated_work_input SET discarded_at=now()
            WHERE work_id IN (SELECT id FROM affected) AND turn_id IS NULL AND discarded_at IS NULL AND source<>'observation'
            """)
    void suspend(String owner);

    @Update("""
            WITH renewed AS (
                UPDATE delegated_work w SET assistant_generation=#{generation},version=w.version+1
                FROM work_visible v WHERE v.id=w.id AND v.owner_id=#{owner}
                  AND w.assistant_generation=#{generation}-2 AND w.state IN ('PAUSED','WAITING')
                RETURNING w.id
            ), stale AS (
                UPDATE work_alarm SET consumed=true,outcome='MISSED' WHERE work_id IN (SELECT id FROM renewed)
                  AND NOT consumed AND due_at<=clock_timestamp()
            )
            UPDATE delegated_work_input SET discarded_at=now()
            WHERE work_id IN (SELECT id FROM renewed) AND turn_id IS NULL AND discarded_at IS NULL AND source<>'observation'
            """)
    void renew(String owner,long generation);

    @Select("""
            SELECT c.id FROM conversation c JOIN delegated_work w ON c.id=w.worker_id
            WHERE w.owner_id=#{owner} AND w.origin_conversation_id=#{conversation}
                AND w.state NOT IN ('WITHDRAWN','COMPLETED')
            ORDER BY c.id FOR UPDATE OF c
            """)
    List<UUID> lockWorkers(String owner,UUID conversation);

    @Update("""
            WITH stopped AS (
                UPDATE delegated_work SET state='WITHDRAWN',question=NULL,event_key=NULL,version=version+1,
                    paused_from=NULL,updated_at=now()
                WHERE owner_id=#{owner} AND (main_id=#{conversation} OR origin_conversation_id=#{conversation})
                  AND state NOT IN ('WITHDRAWN','COMPLETED') RETURNING id,scope_grant_id,scope_grant_rev
            ), cancelled AS (
                UPDATE conversation_notice SET state='CANCELLED',version=version+1
                WHERE owner_id=#{owner} AND (main_id=#{conversation} OR work_id IN (SELECT id FROM stopped))
                    AND state IN ('REVIEW','RUNNING','QUESTION','READY')
            ), revoked AS (
                UPDATE work_scope_grant g SET revoked_at=now() FROM stopped w
                WHERE g.owner_id=#{owner} AND g.id=w.scope_grant_id AND g.rev=w.scope_grant_rev AND g.revoked_at IS NULL
            ), ended AS (
                UPDATE finance_followup SET ended_at=now() WHERE work_id IN (SELECT id FROM stopped) AND ended_at IS NULL
            ), clocks AS (
                UPDATE work_schedule SET next_at=NULL WHERE work_id IN (SELECT id FROM stopped)
            )
            UPDATE work_alarm SET consumed=true,outcome='CANCELLED' WHERE work_id IN (SELECT id FROM stopped) AND NOT consumed
            """)
    void retire(String owner,UUID conversation);

    @Select("""
            <script>
            SELECT w.id FROM delegated_work w WHERE w.id IN
                <foreach collection="list" item="item" open="(" separator="," close=")">#{item.id}</foreach>
                AND NOT work_instruction_current(w.id)
            </script>
            """)
    Set<UUID> revokedInstructions(List<Item> items);

    @Select("""
            <script>
            SELECT DISTINCT blocked FROM (VALUES
                <foreach collection="list" item="item" separator=",">(#{item.id})</foreach>
            ) w(id) CROSS JOIN LATERAL work_restricted_turns(w.id) blocked
            </script>
            """)
    Set<UUID> restrictedTurns(List<Item> items);

    @Select(WORK + " WHERE w.id = #{id}")
    Optional<Item> find(UUID id);

    @Select(WORK + " WHERE w.worker_id = #{id}")
    Optional<Item> worker(UUID id);

    @Select(WORK + """
             JOIN work_visible v ON v.id=w.id
             WHERE v.owner_id=#{owner} AND (CAST(#{id} AS uuid) IS NULL OR v.origin_conversation_id=#{id}) AND (NOT #{openOnly} OR w.state NOT IN ('COMPLETED','WITHDRAWN'))
               AND (NOT #{pendingOnly} OR (w.state='WAITING' AND w.question IS NOT NULL))
             ORDER BY w.updated_at DESC, w.id LIMIT CASE WHEN #{openOnly} THEN NULL ELSE 100 END
            """)
    List<Item> list(String owner,UUID id, boolean openOnly, boolean pendingOnly);

    @Select(DISCOVERY + """
             JOIN work_authorized v ON v.id=w.id
             WHERE v.origin_conversation_id=#{main} AND v.origin_grant_version=#{grant} AND w.destination_kind='OWNER_WEB'
               AND NOT EXISTS(SELECT FROM channel_history_invalid s WHERE s.worker_id=w.worker_id)
               AND (NOT #{openOnly} OR w.state IN ('ACTIVE','WAITING','PAUSED'))
               AND work_instruction_current(w.id)
               AND (strpos(lower(work_safe_title(w.accepted_operation,w.title)),lower(#{query}))>0
                    OR strpos(lower(w.goal),lower(#{query}))>0)
             ORDER BY (w.question IS NOT NULL) DESC,w.updated_at DESC,w.id LIMIT #{limit} OFFSET #{offset}
            """)
    List<Item> discover(UUID main, long grant, boolean openOnly, String query, int limit, int offset);

    @Select("""
            SELECT count(*) FROM work_authorized w
            WHERE w.owner_id=#{owner}
              AND w.state='WAITING' AND w.question IS NOT NULL
            """)
    long actionableQuestions(String owner);

    @Select(value = """
            INSERT INTO conversation (id, owner_id, entry, title, fixture_tools_allowed, fixture_tools_version)
            SELECT #{id}, owner_id, 'WORKER', #{title}, fixture_tools_allowed, fixture_tools_version
            FROM conversation WHERE id = #{main} AND entry='MAIN' AND deleted_at IS NULL AND fixture_tools_allowed
            RETURNING id, entry, title, updated_at
            """, affectData = true)
    Session createWorker(UUID id, UUID main, String title);

    @Insert("""
            INSERT INTO delegated_work(id, main_id, worker_id, accepted_operation, origin_message_id,
                title, goal, grant_version, state, last_turn_id, reasoning_effort,owner_id,origin_conversation_id,
                origin_grant_version,origin_revision,assistant_generation,destination_kind)
            VALUES(#{id},#{origin.mainId},#{worker},#{origin.operationId},#{origin.messageId},#{title},#{goal},
                #{origin.mainGrantVersion},#{state},#{turn},#{effort},#{origin.owner},#{origin.conversationId},
                #{origin.originGrantVersion},#{origin.messageRevision},#{origin.assistantGeneration},#{origin.destinationKind})
            """)
    void create(UUID id, UUID worker, Origin origin, String title, String goal, UUID turn, String state, String effort);

    @Select("""
            SELECT c.owner_id,c.id,t.id AS turn_id,m.id AS message_id,encode(sha256(convert_to(m.text,'UTF8')),'hex'),op.operation_id,
                   c.fixture_tools_version,c.id AS main_id,c.fixture_tools_version AS main_grant_version,t.assistant_generation,'CHANNEL'
            FROM conversation_tool_call op JOIN conversation_turn t ON t.id=op.turn_id
            JOIN channel_active_turn live ON live.id=t.id
            JOIN conversation_available c ON c.id=t.conversation_id
            JOIN conversation_message m ON m.turn_id=t.id AND m.id=#{message} AND m.role='user'
            WHERE op.operation_id=#{operation} AND op.access_version=c.fixture_tools_version
              AND c.entry='MAIN' AND c.fixture_tools_allowed AND c.owner_id=#{owner}
              AND EXISTS(SELECT FROM channel_owner_entry e WHERE e.turn_id=t.id AND e.allowed)
            """)
    Optional<Origin> channelOrigin(String owner,UUID operation,UUID message);

    // An incoming DM can reach only this exact current DM route. Group continuations likewise stay
    // in the authorized group. Neither route can name or enumerate an OWNER_WEB assignment.
    String CHANNEL_WORK = """
            SELECT d.work_id FROM channel_owner_entry a
            LEFT JOIN channel_owner_origin o ON o.turn_id=a.turn_id
            JOIN channel_event e ON (o.initial AND e.id=o.event_id)
                 OR (o.turn_id IS NULL AND e.turn_id=a.turn_id AND e.owner_turn)
            JOIN channel_current_work_destination d ON d.connection_id=e.connection_id
                AND d.thread_id=e.thread_id AND d.grant_version=e.grant_version AND d.owner_id=e.owner_id
            WHERE a.turn_id=#{turn} AND a.allowed
            """;

    @Select("SELECT EXISTS(" + CHANNEL_WORK + " AND d.work_id=#{id})")
    boolean sameDestination(UUID id, UUID turn);

    @Select(DISCOVERY + """
             JOIN work_authorized v ON v.id=w.id
             WHERE v.origin_conversation_id=#{main} AND v.origin_grant_version=#{grant} AND w.destination_kind='CHANNEL'
               AND NOT EXISTS(SELECT FROM channel_history_invalid s WHERE s.worker_id=w.worker_id)
               AND work_instruction_current(w.id)
               AND (strpos(lower(work_safe_title(w.accepted_operation,w.title)),lower(#{query}))>0
                    OR strpos(lower(w.goal),lower(#{query}))>0)
               AND w.id IN (
            """ + CHANNEL_WORK + ") ORDER BY (w.question IS NOT NULL) DESC,w.updated_at DESC,w.id LIMIT #{limit} OFFSET #{offset}")
    List<Item> discoverChannel(UUID main, long grant, UUID turn, String query, int limit, int offset);

    @Update("""
            WITH clocks AS (
                UPDATE work_schedule SET next_at=NULL WHERE work_id=#{id} AND #{state} IN ('COMPLETED','WITHDRAWN')
            )
            UPDATE delegated_work SET version = version + 1, state = #{state}, question = #{question},
                event_key = #{eventKey}, last_turn_id = #{turn}, paused_from = NULL, updated_at = now()
            WHERE id = #{id}
            """)
    void transition(UUID id, String state, String question, String eventKey, UUID turn);

    @Update("""
            UPDATE delegated_work SET state = 'PAUSED', paused_from = state, last_turn_id = #{turn},
                version = version + 1, updated_at = now() WHERE id = #{id}
            """)
    void pause(UUID id, UUID turn);

    @Update("UPDATE delegated_work SET version = version + 1, updated_at = now() WHERE id = #{id}")
    void touch(UUID id);

    @Update("""
            WITH changed AS (
                UPDATE work_schedule SET replaced_clock=true WHERE work_id=#{work} AND #{replace}
            ), reset AS (
                DELETE FROM work_clock_instruction WHERE work_id=#{work} AND #{replace}
            )
            INSERT INTO work_clock_instruction(work_id,operation_id)
            SELECT #{work},op.operation_id FROM conversation_tool_call op
            WHERE op.operation_id=#{operation} AND op.tool='manage_schedule'
            """)
    void markClock(UUID work, UUID operation, boolean replace);

    @Select("SELECT fingerprint FROM delegated_work_command WHERE work_id = #{id} AND operation_id = #{operation}")
    Optional<String> command(UUID id, UUID operation);

    @Insert("INSERT INTO delegated_work_command(work_id, operation_id, fingerprint) VALUES(#{id}, #{operation}, #{fingerprint})")
    void record(UUID id, UUID operation, String fingerprint);

    @Insert("""
            INSERT INTO delegated_work_input(work_id, source, source_id, text, accepted_version)
            VALUES(#{id}, #{source}, #{sourceId}, #{text}, #{version}) ON CONFLICT DO NOTHING
            """)
    int register(UUID id, String source, String sourceId, String text, long version);

    @Select("""
            SELECT source, source_id, text, turn_id FROM delegated_work_input
            WHERE work_id = #{id} AND source = #{source} AND source_id = #{sourceId}
            """)
    Optional<Inbox> input(UUID id, String source, String sourceId);

    @Select("""
            SELECT input.source, input.source_id, input.text, input.turn_id FROM delegated_work_input input
            WHERE input.work_id = #{id} AND input.turn_id IS NULL AND input.discarded_at IS NULL AND input.source<>'observation'
              AND (input.trigger_revision IS NULL OR input.trigger_revision=(SELECT s.revision FROM work_schedule s WHERE s.work_id=input.work_id))
              AND (input.source <> 'channel' OR NOT EXISTS (
                  SELECT FROM work_stale_channel_input bad
                  WHERE bad.work_id=input.work_id AND bad.source_id=input.source_id
              ))
            ORDER BY input.created_at, input.source_id
            """)
    List<Inbox> pending(UUID id);

    @Update("""
            UPDATE delegated_work_input SET turn_id = #{turn}, message_id = #{message} WHERE work_id = #{id} AND source = #{source}
                AND source_id = #{sourceId}
            """)
    void delivered(UUID id, String source, String sourceId, UUID turn, UUID message);

    @Update("UPDATE delegated_work SET reasoning_effort = #{effort}, version = version + 1 WHERE id = #{id}")
    void setReasoningEffort(UUID id, String effort);

    @Update("UPDATE delegated_work_input SET turn_id = #{turn}, text = #{text} WHERE work_id = #{id} AND message_id = #{message}")
    void retargetInput(UUID id, UUID message, UUID turn, String text);

    @Insert("INSERT INTO delegated_work_message(id, work_id, version, kind, text) VALUES(#{id}, #{work}, #{version}, #{kind}, #{text})")
    void publish(UUID id, UUID work, long version, String kind, String text);

    // Keep per-work limits even when the caller lists many assignments.
    String DETAILS = """
            <script>
            SELECT w.id AS work_id, detail.* FROM (VALUES
                <foreach item="w" collection="list" separator=",">(#{w.id},#{w.workerId})</foreach>
            ) w(id, worker) CROSS JOIN LATERAL (
            """;

    @Select(DETAILS + """
            WITH visibility AS MATERIALIZED (
                SELECT work_instruction_current(w.id) AS allowed,
                       ARRAY(SELECT work_restricted_turns(w.id)) AS denied
            )
            SELECT d.id,d.version,d.kind,d.text,d.created_at
            FROM visibility v CROSS JOIN delegated_work_message d
            LEFT JOIN conversation_tool_call op ON op.operation_id=d.id
            WHERE d.work_id=w.id AND v.allowed AND (op.turn_id IS NULL OR op.turn_id != ALL(v.denied))
              AND work_report_material_current(d.id,#{forModel})
              AND (op.turn_id IS NOT NULL OR work_fixed_delivery_visible(d.id))
            ORDER BY d.version DESC LIMIT 30
            ) detail ORDER BY w.id, detail.version
            </script>
            """)
    List<WorkView.Delivery> deliveries(@Param("list") List<Item> items, @Param("forModel") boolean forModel);

    @Select("""
            <script>
            SELECT detail.conversation_id,detail.operation_id,detail.turn_id,detail.step,detail.batch_index,detail.call_id,
                   detail.tool,detail.definition_version,detail.access_version,detail.argument_hash,detail.state,detail.reason,
                   detail.receipt FROM (VALUES
              <foreach item="w" collection="list" separator=",">(#{w.workerId})</foreach>
            ) w(worker) CROSS JOIN LATERAL (
            SELECT t.conversation_id, tc.operation_id, tc.turn_id, tc.step, tc.batch_index, tc.call_id, tc.tool,
                tc.definition_version, tc.access_version, tc.argument_hash, tc.state, tc.reason, tc.receipt,
                t.first_sequence
            FROM (SELECT id,conversation_id,first_sequence FROM conversation_turn
                  WHERE conversation_id=w.worker ORDER BY first_sequence DESC LIMIT 12) t
            JOIN conversation_tool_call tc ON tc.turn_id=t.id
            ORDER BY t.first_sequence DESC,tc.step DESC,tc.batch_index DESC LIMIT 48
            ) detail ORDER BY w.worker, detail.first_sequence, detail.step, detail.batch_index
            </script>
            """)
    List<com.linkmind.conversation.ConversationMapper.ToolRow> recentTools(List<Item> items);

    @Select("""
            SELECT m.id FROM conversation_message m JOIN conversation_turn t ON t.id = m.turn_id
            JOIN conversation_model_call c ON c.turn_id = t.id AND c.sequence = #{step}
            WHERE t.id = #{turn} AND m.role = 'user' AND jsonb_exists(c.message_ids, m.id::text)
            ORDER BY m.sequence DESC LIMIT 1
            """)
    Optional<UUID> origin(UUID turn, int step);

    @Select("""
            SELECT EXISTS (
                SELECT 1 FROM conversation_message m JOIN delegated_work_message d ON d.id = m.client_message_id
                WHERE m.id = #{origin} AND d.work_id = #{work} AND d.kind = 'HAND_BACK'
            )
            """)
    boolean returnedBy(UUID origin, UUID work);

    @Select("""
            SELECT i.source, i.source_id, i.text, i.turn_id FROM delegated_work_input i
            WHERE i.work_id = #{id} AND i.source = 'human' AND i.turn_id = #{turn}
            ORDER BY i.created_at DESC LIMIT 1
            """)
    Optional<Inbox> latestHuman(UUID id, UUID turn);

    @Select("""
            SELECT id FROM conversation_turn WHERE conversation_id = #{id} AND state IN ('QUEUED','RUNNING')
            ORDER BY first_sequence
            """)
    List<UUID> liveTurns(UUID id);

    @Select(DETAILS + """
            SELECT id, turn_id, left(text, 4000) AS text, sequence FROM conversation_message
            WHERE conversation_id=w.worker AND role='assistant' AND text != ''
            ORDER BY sequence DESC LIMIT 4
            ) detail ORDER BY w.id, detail.sequence DESC
            </script>
            """)
    List<WorkView.Activity> activity(List<Item> items);

    @Select(DETAILS + """
            SELECT i.source_id, coalesce(m.text, i.text) AS text, i.turn_id,
                   CASE WHEN m.model_step IS NOT NULL THEN 'APPLIED'
                        WHEN t.state = 'QUEUED' THEN 'QUEUED'
                        WHEN t.state IN ('CANCELLED','FAILED','INTERRUPTED','COMPLETED') THEN 'NOT_APPLIED'
                        ELSE 'RECEIVED' END AS status, i.created_at
            FROM delegated_work_input i
            LEFT JOIN conversation_turn t ON t.id = i.turn_id
            LEFT JOIN conversation_message m ON m.id = i.message_id
            WHERE i.work_id=w.id AND i.source='human'
              AND EXISTS (SELECT 1 FROM delegated_work_command command
                          WHERE command.work_id = i.work_id AND command.operation_id::text = i.source_id)
              AND t.reason IS DISTINCT FROM 'QUEUE_WITHDRAWN'
            ORDER BY i.created_at DESC, i.source_id LIMIT 12
            ) detail ORDER BY w.id, detail.created_at DESC, detail.source_id
            </script>
            """)
    List<WorkView.InputStatus> inputStatuses(List<Item> items);

    @Insert("""
            INSERT INTO work_alarm(id,work_id,due_at,reason)
            SELECT #{id},#{work},#{due},#{reason} WHERE #{due}>now()
            ON CONFLICT DO NOTHING
            """)
    int schedule(UUID id, UUID work, OffsetDateTime due, String reason);

    String ENDED_CHECK = """
            FROM delegated_work w JOIN work_schedule s ON s.work_id=w.id
            JOIN conversation_turn t ON t.id=w.last_turn_id
            WHERE w.state='ACTIVE' AND t.state IN ('FAILED','INTERRUPTED','CANCELLED')
              AND NOT EXISTS(SELECT FROM conversation_turn live WHERE live.conversation_id=w.worker_id
                  AND live.state IN ('RUNNING','QUEUED'))
            """;

    @Select("SELECT w.id " + ENDED_CHECK + " AND w.owner_id=#{owner} ORDER BY w.updated_at LIMIT 20")
    List<UUID> endedChecks(String owner);

    @Select("""
            SELECT EXISTS(SELECT FROM conversation_tool_call WHERE turn_id=#{turn} AND state IN ('DISPATCHED','UNKNOWN'))
                OR EXISTS(SELECT FROM conversation_notice WHERE source_turn=#{turn} AND state IN ('DISPATCHED','UNKNOWN'))
                OR EXISTS(SELECT FROM connector_operation WHERE source_turn=#{turn} AND state IN ('DISPATCHED','UNKNOWN'))
            """)
    boolean pendingEffect(UUID turn);

    // Each admission is serialized by the original conversations and worker. Compute limits from
    // actual slots, not wake-up times, so a slow timer does not suppress the next regular occurrence.
    @Select("""
            WITH recent AS (
                SELECT r.recorded_at,t.state,t.reason
                FROM work_schedule_run r JOIN delegated_work_input i
                  ON i.work_id=r.work_id AND i.source='schedule' AND i.source_id=r.id::text
                JOIN conversation_turn t ON t.id=i.turn_id
                WHERE r.work_id=#{work} AND r.revision=#{revision} AND r.outcome IN ('MANUAL','TRIGGERED','RECHECK')
                  AND r.recorded_at>now()-interval '1 hour' AND NOT #{fixed}
                ORDER BY r.recorded_at DESC LIMIT 4
            ), failures AS (
                SELECT recorded_at FROM recent r
                WHERE (r.state IN ('FAILED','INTERRUPTED') OR r.reason='WORK_CHECK_FAILED')
                  AND NOT EXISTS (SELECT FROM recent later WHERE later.recorded_at>r.recorded_at
                      AND coalesce(later.reason,later.state)<>coalesce(r.reason,r.state))
            )
            SELECT CASE
                WHEN EXISTS(SELECT FROM work_schedule_run WHERE work_id=#{work} AND outcome='TRIGGERED'
                     AND scheduled_for>#{slot}::timestamptz-CASE WHEN #{fixed} THEN interval '10 seconds' ELSE interval '1 minute' END)
                  THEN 'TOO_CLOSE'
                WHEN NOT #{fixed} AND (EXISTS(SELECT FROM work_schedule_run WHERE work_id=#{work} AND outcome='RECHECK'
                    AND recorded_at>#{slot}::timestamptz-interval '1 minute')
                    OR EXISTS(SELECT FROM delegated_work_input i JOIN work_alarm a ON i.source='alarm'
                    AND a.id=CASE WHEN i.source='alarm' THEN i.source_id::uuid END AND a.outcome='RECHECK'
                    WHERE i.work_id=#{work} AND i.created_at>#{slot}::timestamptz-interval '1 minute'))
                  THEN 'TOO_CLOSE'
                WHEN NOT #{fixed} AND EXISTS(SELECT FROM work_schedule_run WHERE work_id=#{work} AND outcome IN ('TRIGGERED','MANUAL','RECHECK')
                     AND recorded_at>clock_timestamp()-interval '24 hours' OFFSET 1439)
                  THEN 'BUDGET'
                WHEN (SELECT count(*)>=2
                        AND max(recorded_at)>now()-CASE count(*) WHEN 2 THEN interval '5 minutes'
                          WHEN 3 THEN interval '30 minutes' ELSE interval '1 hour' END FROM failures)
                  THEN 'BACKOFF' END
            """)
    Optional<String> slotLimit(UUID work,long revision,OffsetDateTime slot,boolean fixed);

    // Discover only lightweight work references. Grant and audience checks still run under the
    // original MAIN, origin, worker locks. A disabled owner still advances the paging cursor.
    @Select("""
            <script>
            SELECT q.id,q.work_id,CASE WHEN w.state IN ('WAITING','ACTIVE') THEN w.owner_id END AS owner,
                   q.due_at,q.revision,coalesce(#{cursor.cutoff}::timestamptz,now()) AS cutoff,q.kind
            FROM (
              (SELECT a.id,a.work_id,a.due_at,NULL::bigint AS revision,(a.recheck_revision IS NOT NULL)::int AS kind
               FROM work_alarm a
               WHERE NOT a.consumed AND coalesce(#{cursor.cutoff}::timestamptz,now())>=a.due_at
               <if test="cursor!=null">
                 AND (a.due_at,a.work_id,(a.recheck_revision IS NOT NULL)::int)>(#{cursor.dueAt},#{cursor.workId},#{cursor.kind})
               </if>
               ORDER BY a.due_at,a.work_id,kind LIMIT 48)
              UNION ALL
              (SELECT NULL,s.work_id,s.next_at,s.revision,2 FROM work_schedule s
               WHERE NOT s.paused AND coalesce(#{cursor.cutoff}::timestamptz,now())>=s.next_at
               <if test="cursor!=null">
                 AND (s.next_at,s.work_id,2)>(#{cursor.dueAt},#{cursor.workId},#{cursor.kind})
               </if>
               ORDER BY s.next_at,s.work_id LIMIT 48)
              ORDER BY due_at,work_id,kind LIMIT 48
            ) q JOIN delegated_work w ON w.id=q.work_id
            ORDER BY q.due_at,q.work_id,q.kind
            </script>
            """)
    List<Alarm> due(@Param("cursor") Alarm cursor);

    record Maintenance(String owner,boolean expire,boolean settle,boolean observe,boolean notice) {}

    // Only identify potentially active queues here. Their normal readers verify current scope.
    @Select("""
            SELECT owner_id,bool_or(queue=1) AS expire,bool_or(queue=2) AS settle,
                   bool_or(queue=3) AS observe,bool_or(queue=4) AS notice
            FROM (
              SELECT w.owner_id,1 AS queue FROM work_trigger_policy p JOIN delegated_work w ON w.id=p.work_id
                WHERE p.expires_at<=now() AND w.state IN ('WAITING','ACTIVE','PAUSED')
              UNION ALL SELECT w.owner_id,2
            """ + ENDED_CHECK + """
              UNION ALL SELECT f.owner_id,3 FROM finance_followup f
                WHERE f.ended_at IS NULL AND (f.expires_at<=now() OR f.next_due<=now())
              UNION ALL SELECT owner_id,4 FROM conversation_notice
                WHERE state IN ('REVIEW','QUESTION','RUNNING','READY')
                   OR (state IS DISTINCT FROM returned_state AND (
                          (work_id IS NOT NULL AND state IN ('ACCEPTED','FAILED','UNKNOWN','CANCELLED','DRAFT','ASSESS','SKIPPED'))
                       OR (work_id IS NULL AND composition->>'reportToOrigin'='true'
                           AND state IN ('ACCEPTED','FAILED','UNKNOWN','CANCELLED','SKIPPED'))))
            ) jobs GROUP BY owner_id
            """)
    List<Maintenance> maintenance();

    @Select("""
            SELECT coalesce(count(*)=max(required),false) FROM (
              SELECT CASE WHEN w.main_id=w.origin_conversation_id THEN 2 ELSE 3 END AS required
              FROM delegated_work w JOIN conversation c ON c.id IN (w.main_id,w.origin_conversation_id,w.worker_id)
              WHERE w.id=#{work} AND w.owner_id=#{owner} AND c.owner_id=w.owner_id
              ORDER BY CASE c.id WHEN w.main_id THEN 1 WHEN w.origin_conversation_id THEN 2 ELSE 3 END
              FOR UPDATE OF c SKIP LOCKED
            ) acquired
            """)
    boolean tryLock(String owner,UUID work);

    // Read after tryLock using a fresh statement snapshot. work_authorized includes both the
    // original conversation and worker grant checks, and excludes a channel-owned source.
    @Select(WORK + """
            JOIN work_authorized v ON v.id=w.id
            WHERE w.id=#{id} AND v.owner_id=#{owner}
                AND NOT EXISTS(SELECT FROM channel_thread h WHERE h.owner_conversation_id=w.main_id)
            """)
    Optional<Item> authorizedAfterLock(String owner,UUID id);

    // A normal follow-up at exactly the end of quiet time also performs that recheck.
    // A later commitment must survive. Handle a stale or reversed scan order under the same locks.
    @Select(value="""
            WITH taken AS (
                UPDATE work_alarm a SET consumed=true,outcome=#{outcome}
                WHERE a.id=#{alarm.id} AND a.work_id=#{alarm.workId} AND NOT a.consumed AND a.due_at=#{alarm.dueAt}
                    AND a.due_at<=now() AND (a.recheck_revision IS NULL OR NOT EXISTS (
                      SELECT FROM work_alarm other WHERE other.work_id=a.work_id AND other.due_at=a.due_at
                         AND NOT other.consumed AND other.recheck_revision IS NULL))
                RETURNING a.work_id,a.due_at,a.reason,a.recheck_revision
            ), combined AS (
                UPDATE work_alarm other SET consumed=true,outcome='CANCELLED' FROM taken t
                WHERE other.work_id=t.work_id AND other.due_at=t.due_at AND NOT other.consumed
                    AND t.recheck_revision IS NULL AND other.recheck_revision IS NOT NULL
            ) SELECT reason FROM taken
            """,affectData=true)
    Optional<String> consume(Alarm alarm,String outcome);

    @Update("UPDATE work_alarm SET consumed=true,outcome='CANCELLED' WHERE work_id=#{work} AND NOT consumed AND recheck_revision IS NOT NULL")
    void clearRecheck(UUID work);

    @Update("UPDATE work_alarm SET consumed=true,outcome='MISSED' WHERE work_id=#{work} AND NOT consumed AND due_at<=clock_timestamp()")
    int skipElapsedAlarm(UUID work);

    @Update("UPDATE work_alarm SET consumed=true,outcome='CANCELLED' WHERE work_id=#{work} AND NOT consumed")
    void clearAlarm(UUID work);

    @Insert("""
            INSERT INTO work_schedule(work_id,day_mask,local_time,zone,next_at,fixed_text,calendar)
            VALUES(#{work},#{rule.dayMask},#{rule.time},#{rule.zone},#{next},#{fixedText},#{rule.calendar}::jsonb)
            """)
    void addSchedule(UUID work, WorkSchedule rule, OffsetDateTime next, String fixedText);

    @Select("SELECT fixed_text FROM work_schedule WHERE work_id=#{work}")
    Optional<String> fixedText(UUID work);

    @Select(DETAILS + """
            SELECT x.run_id,x.scheduled_for,x.recorded_at,
                CASE WHEN d.kind='QUESTION' THEN 'ASKED'
                     WHEN d.kind IS NOT NULL AND job.destination_kind='CHANNEL' THEN
                        CASE n.state WHEN 'QUEUED' THEN 'GENERATED' WHEN 'FAILED' THEN 'DELIVERY_FAILED'
                             ELSE coalesce(n.state,'NO_ACCESS') END
                     WHEN d.kind IS NOT NULL THEN d.kind
                     WHEN t.reason='WORK_TRIGGER_MISSED' THEN 'MISSED'
                     WHEN t.reason IN ('WORK_NO_ACCESS','WORK_ACCESS_CHANGED','ASSISTANT_ACCESS_CHANGED') THEN 'NO_ACCESS'
                     WHEN t.reason='WORK_PARTIAL' THEN 'PARTIAL'
                     WHEN t.reason='WORK_CHECK_FAILED' THEN 'FAILED'
                     WHEN t.reason='WORK_MUTED' THEN 'MUTED'
                     WHEN t.reason='WORK_QUIET' THEN 'QUIET'
                     WHEN t.reason='WORK_REPORTED' AND t.state='COMPLETED' THEN 'WAITING'
                     ELSE coalesce(t.state,x.outcome) END AS status,x.source
            FROM (
                (SELECT r.id::text AS run_id,r.scheduled_for,r.recorded_at,r.outcome,
                        CASE r.outcome WHEN 'MANUAL' THEN 'manual' WHEN 'RECHECK' THEN 'recheck' ELSE 'schedule' END AS source,
                        i.turn_id,r.id AS fixed_delivery
                 FROM work_schedule_run r
                 LEFT JOIN delegated_work_input i ON i.work_id=r.work_id AND i.source='schedule' AND i.source_id=r.id::text
                 WHERE r.work_id=w.id ORDER BY r.recorded_at DESC LIMIT 10)
                UNION ALL
                (SELECT i.source || '-' || coalesce(i.message_id::text,i.source_id),
                        coalesce(a.due_at,i.created_at),i.created_at,
                        CASE WHEN i.discarded_at IS NULL THEN 'QUEUED' ELSE 'CANCELLED' END,
                        CASE WHEN a.outcome='RECHECK' THEN 'recheck' ELSE i.source END,i.turn_id,NULL::uuid
                 FROM delegated_work_input i LEFT JOIN work_alarm a ON i.source='alarm'
                    AND a.id=CASE WHEN i.source='alarm' THEN i.source_id::uuid END
                 WHERE i.work_id=w.id AND i.source NOT IN ('human','schedule','reading','observation')
                 ORDER BY i.created_at DESC LIMIT 10)
                UNION ALL
                (SELECT a.id::text,a.due_at,a.due_at,a.outcome,'alarm',NULL::uuid,NULL::uuid
                 FROM work_alarm a WHERE a.work_id=w.id AND a.outcome IN ('MISSED','NO_ACCESS')
                 ORDER BY a.due_at DESC LIMIT 10)
                ORDER BY recorded_at DESC LIMIT 10
            ) x
            JOIN delegated_work job ON job.id=w.id
            LEFT JOIN conversation_turn t ON t.id=x.turn_id
            LEFT JOIN LATERAL (
                SELECT msg.id,msg.kind FROM conversation_tool_call c
                JOIN delegated_work_message msg ON msg.id=c.operation_id AND msg.work_id=w.id
                WHERE c.turn_id=t.id ORDER BY msg.version DESC LIMIT 1
            ) report ON true
            LEFT JOIN delegated_work_message d ON d.id=coalesce(report.id,x.fixed_delivery) AND d.work_id=w.id
            LEFT JOIN channel_work_notice n ON n.id=d.id
            ) detail ORDER BY w.id,detail.recorded_at DESC
            </script>
            """)
    List<WorkView.Run> runs(List<Item> items);

    @Select("SELECT to_regclass('flyway_schema_history') IS NOT NULL AND to_regclass('conversation') IS NOT NULL")
    boolean workspaceInstalled();

    @Select("SELECT EXISTS(SELECT FROM conversation WHERE owner_id=#{owner})")
    boolean hasWorkspace(String owner);

    @Update("""
            UPDATE work_schedule SET day_mask=#{rule.dayMask},local_time=#{rule.time},zone=#{rule.zone},
                calendar=#{rule.calendar}::jsonb,next_at=#{next},revision=revision+1 WHERE work_id=#{work}
            """)
    void changeSchedule(UUID work, WorkSchedule rule, OffsetDateTime next);

    @Update("UPDATE work_schedule SET next_at=#{next} WHERE work_id=#{work}")
    void advanceSchedule(UUID work, OffsetDateTime next);

    @Update("UPDATE work_schedule SET paused=#{paused} WHERE work_id=#{work}")
    void pauseSchedule(UUID work,boolean paused);

    @Insert("""
            INSERT INTO work_schedule_run(id,work_id,revision,scheduled_for,outcome)
            VALUES(#{id},#{work},#{revision},#{slot},#{outcome})
            ON CONFLICT DO NOTHING
            """)
    int recordRun(UUID id, UUID work, long revision, OffsetDateTime slot, String outcome);

    @Select("""
            SELECT DISTINCT t.id FROM delegated_work_input i JOIN conversation_turn t ON t.id=i.turn_id
            WHERE i.work_id=#{work} AND i.source IN ('schedule','alarm','channel') AND (t.id=#{turn} OR t.state='QUEUED')
              AND NOT EXISTS (SELECT FROM delegated_work_input h WHERE h.turn_id=t.id AND h.source='human')
            """)
    List<UUID> scheduleTurns(UUID work, UUID turn);

    record Alarm(UUID id, UUID workId, String owner, OffsetDateTime dueAt, Long revision,OffsetDateTime cutoff,int kind) {}

    record Inbox(String source, String sourceId, String text, UUID turnId) {}
}
