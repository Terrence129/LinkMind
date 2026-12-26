-- A reply capability rotates on pause/close. Historical access survives that rotation,
-- but never removal/re-subscription, source edits or a different connection generation.
ALTER TABLE channel_subscription ADD COLUMN history_id uuid NOT NULL DEFAULT gen_random_uuid();
ALTER TABLE channel_delivery ADD COLUMN history_id uuid;
UPDATE channel_delivery d SET history_id=s.history_id FROM channel_subscription s
WHERE s.id=d.subscription_id AND s.work_id=d.work_id;

CREATE FUNCTION channel_event_readable(event uuid) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
BEGIN
    RETURN EXISTS (
        SELECT FROM channel_event e
        JOIN channel_resource h USING (owner_id,connection_id,thread_id)
        JOIN channel_route c ON c.id=e.connection_id AND c.owner_id=e.owner_id
        WHERE e.id=event AND h.available AND c.enabled AND c.version=e.grant_version
          AND (e.trigger_kind IS DISTINCT FROM 'OBSERVE' OR h.observe_all)
          AND NOT EXISTS (SELECT FROM channel_source_change x WHERE x.connection_id=e.connection_id
              AND x.thread_id=e.thread_id AND x.message_id=e.message_id));
END $$;

CREATE FUNCTION work_event_readable(job uuid,event uuid) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
BEGIN
    RETURN channel_event_readable(event) AND EXISTS (
        SELECT FROM channel_delivery d JOIN channel_event e ON e.id=d.event_id
        JOIN delegated_work w ON w.id=d.work_id AND w.owner_id=e.owner_id
        JOIN channel_subscription s ON s.work_id=d.work_id AND s.history_id=d.history_id
        JOIN channel_resource h ON h.conversation_id=s.conversation_id AND h.connection_id=e.connection_id
            AND h.thread_id=e.thread_id AND h.owner_id=e.owner_id
        JOIN channel_route c ON c.id=e.connection_id AND c.account_id=s.account_id
        WHERE d.work_id=job AND d.event_id=event AND (s.bound_version IS NULL OR s.bound_version=e.grant_version)
          AND NOT EXISTS (SELECT FROM channel_owner_link o WHERE o.connection_id=h.connection_id AND o.thread_id=h.thread_id));
END $$;

-- No missing-reply finding is allowed until the member-grant migration supplies
-- its authorization check. Unlike a positive receipt it need not cite a message.
CREATE FUNCTION work_confirmation_sources_current(job uuid) RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT false
$$;
CREATE INDEX work_checks_with_material ON work_check_note(work_id)
    WHERE basis<>'[]'::jsonb OR condition='MISSING';

-- Follow recorded material only. A changed date cancels pending actions but is not a
-- withdrawal of the owner's already published history. A failed/partial check can also
-- supply context to a later call. Do not assume events are always the current input.
CREATE FUNCTION work_restricted_turns(job uuid) RETURNS SETOF uuid LANGUAGE plpgsql STABLE ROWS 4 AS $$
DECLARE
    worker uuid;
    blocked uuid[];
BEGIN
    SELECT worker_id INTO worker FROM delegated_work WHERE id=job;
    SELECT array_agg(DISTINCT denied.id) INTO blocked FROM (
        SELECT i.turn_id AS id FROM delegated_work_input i
        WHERE i.work_id=job AND i.turn_id IS NOT NULL AND i.source='channel'
          AND NOT work_event_readable(job,CASE WHEN i.source='channel' THEN i.source_id::uuid END)
        UNION ALL
        SELECT n.turn_id FROM work_check_note n
        WHERE n.work_id=job AND (n.basis<>'[]'::jsonb OR n.condition='MISSING')
          AND (n.condition='MISSING' AND NOT work_confirmation_sources_current(job)
              OR EXISTS (SELECT FROM jsonb_array_elements(n.basis) b
                        WHERE NOT work_event_readable(job,(b->>'eventId')::uuid)))
        UNION ALL
        SELECT t.id FROM conversation_turn t JOIN channel_stale_read r ON r.turn_id=t.id
        WHERE t.conversation_id=worker
        UNION ALL
        SELECT t.id FROM conversation_turn t JOIN conversation_tool_call op ON op.turn_id=t.id
        JOIN connector_stale_read r USING(operation_id) WHERE t.conversation_id=worker
    ) denied;
    IF blocked IS NULL THEN RETURN; END IF;
    RETURN QUERY
        WITH RECURSIVE sources AS MATERIALIZED (
            SELECT DISTINCT mc.turn_id, m.turn_id AS dependency
            FROM conversation_turn t JOIN conversation_model_call mc ON mc.turn_id=t.id
            CROSS JOIN LATERAL jsonb_array_elements_text(mc.message_ids || mc.source_message_ids) u(id)
            JOIN conversation_message m ON m.id=u.id::uuid
            WHERE t.conversation_id=worker AND m.conversation_id=worker AND m.turn_id<>mc.turn_id
        ), hidden(id) AS (
            SELECT unnest(blocked)
            UNION SELECT s.turn_id FROM hidden h JOIN sources s ON s.dependency=h.id
        ) SELECT id FROM hidden;
END $$;

-- Keep the original instruction check independent of the read graph below.
ALTER FUNCTION work_instruction_current(uuid) RENAME TO work_instruction_material_current;

-- V138 still enforces purpose-specific memory access, including the owner's independent
-- published field grant. A worker's result may additionally depend on a channel/connector.
ALTER FUNCTION work_report_current(uuid,boolean) RENAME TO work_report_material_current;
CREATE FUNCTION work_report_current(report uuid,for_model boolean) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
DECLARE
    job uuid;
    source_turn uuid;
BEGIN
    SELECT d.work_id,op.turn_id INTO job,source_turn FROM delegated_work_message d
    LEFT JOIN conversation_tool_call op ON op.operation_id=d.id WHERE d.id=report;
    IF NOT FOUND THEN RETURN false; END IF;
    RETURN work_instruction_current(job) AND work_report_material_current(report,for_model)
        AND (source_turn IS NULL OR NOT EXISTS (
        SELECT FROM work_restricted_turns(job) blocked WHERE blocked=source_turn));
END $$;

-- A cached read is indivisible. Check the actual reports referenced in the snapshot.
-- A version bump alone invalidates *use* of a receipt, not independent historical text.
CREATE FUNCTION work_receipt_readable(operation uuid) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
DECLARE
    job uuid;
    snapshot jsonb;
BEGIN
    SELECT w.id,op.receipt INTO job,snapshot FROM conversation_tool_call op
    JOIN conversation_turn t ON t.id=op.turn_id
    JOIN work_visible w ON w.id=(op.receipt->>'id')::uuid AND w.origin_conversation_id=t.conversation_id
    WHERE op.operation_id=operation AND op.tool='read_work' AND op.state='SUCCEEDED';
    IF NOT FOUND OR NOT work_instruction_material_current(job) THEN RETURN false; END IF;
    RETURN NOT EXISTS (SELECT FROM work_restricted_turns(job))
       AND NOT EXISTS (SELECT FROM jsonb_array_elements(snapshot->'deliveries') d
                       WHERE NOT work_report_material_current((d->>'id')::uuid,false))
       AND NOT EXISTS (SELECT FROM channel_history_invalid i JOIN delegated_work w ON w.worker_id=i.worker_id WHERE w.id=job);
END $$;

ALTER FUNCTION work_read_current(uuid) RENAME TO work_read_version_current;
CREATE FUNCTION work_read_current(operation uuid) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
BEGIN
    RETURN work_read_version_current(operation) AND work_receipt_readable(operation);
END $$;

-- Trace a stale read through accepted answers, summaries, quotes and fork seeds. The
-- user's text remains their own. Callers suppress only copied or generated material.
CREATE INDEX work_reads_by_turn ON conversation_tool_call(turn_id,operation_id)
    WHERE tool='read_work' AND state='SUCCEEDED';

CREATE FUNCTION work_restricted_messages(chat uuid) RETURNS SETOF uuid LANGUAGE plpgsql STABLE ROWS 4 AS $$
DECLARE
    lineage uuid[];
    denied uuid[];
BEGIN
    lineage := ARRAY[chat] || ARRAY(SELECT source_id FROM conversation_fork_guard WHERE child_id=chat);
    SELECT array_agg(op.operation_id) INTO denied FROM conversation_turn t
    JOIN conversation_tool_call op ON op.turn_id=t.id
    WHERE t.conversation_id=ANY(lineage) AND op.tool='read_work' AND op.state='SUCCEEDED'
      AND NOT work_receipt_readable(op.operation_id);
    IF denied IS NULL THEN RETURN; END IF;

    RETURN QUERY
        WITH RECURSIVE calls AS MATERIALIZED (
            SELECT mc.turn_id,mc.sequence,mc.assistant_message_id,mc.message_ids,mc.source_message_ids,mc.tool_result_ids
            FROM conversation_turn t JOIN conversation_model_call mc ON mc.turn_id=t.id
            WHERE t.conversation_id=ANY(lineage)
        ), derived AS MATERIALIZED (
            SELECT issued.assistant_message_id AS source,subsequent.operation_id
            FROM calls issued JOIN conversation_tool_call action ON action.turn_id=issued.turn_id AND action.step=issued.sequence
            JOIN delegated_work w ON w.accepted_operation=action.operation_id
            JOIN conversation_turn t ON t.conversation_id=w.origin_conversation_id
            JOIN conversation_tool_call subsequent ON subsequent.turn_id=t.id AND subsequent.tool='read_work'
                AND subsequent.state='SUCCEEDED' AND subsequent.receipt->>'id'=w.id::text
        ), hidden(id) AS (
            SELECT mc.assistant_message_id FROM calls mc
            WHERE EXISTS(SELECT FROM jsonb_array_elements_text(mc.tool_result_ids) op WHERE op::uuid=ANY(denied))
            UNION SELECT next.id FROM hidden h CROSS JOIN LATERAL (
                SELECT mc.assistant_message_id AS id FROM calls mc
                WHERE jsonb_exists(mc.message_ids,h.id::text) OR jsonb_exists(mc.source_message_ids,h.id::text)
                UNION ALL SELECT mc.assistant_message_id FROM calls mc JOIN derived d
                    ON d.source=h.id AND jsonb_exists(mc.tool_result_ids,d.operation_id::text)
                UNION ALL SELECT m.id FROM conversation_message m
                    WHERE m.fork_source_id=h.id AND m.conversation_id=ANY(lineage)
                UNION ALL SELECT message_id FROM conversation_quote WHERE source_id=h.id
                UNION ALL SELECT message_id FROM conversation_feedback WHERE source_id=h.id
            ) next
        ) SELECT id FROM hidden;
END $$;

-- The notice recipient's grant cannot reinstate a withdrawn source.
CREATE FUNCTION work_turn_restricted(run uuid) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
DECLARE
    chat uuid;
    job uuid;
BEGIN
    SELECT t.conversation_id,w.id INTO chat,job FROM conversation_turn t
    LEFT JOIN delegated_work w ON w.worker_id=t.conversation_id WHERE t.id=run;
    IF job IS NOT NULL THEN
        RETURN EXISTS(SELECT FROM work_restricted_turns(job) blocked WHERE blocked=run);
    END IF;
    RETURN EXISTS(SELECT FROM conversation_message m WHERE m.turn_id=run
        AND m.id IN (SELECT work_restricted_messages(chat)));
END $$;

-- A report used to create another instruction is not an independent owner grant.
-- Keep authority checks outside the graph's seed predicates to avoid recursive reads.
CREATE FUNCTION work_instruction_current(job uuid) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
DECLARE
    origin uuid;
BEGIN
    IF NOT work_instruction_material_current(job) THEN RETURN false; END IF;
    SELECT origin_conversation_id INTO origin FROM delegated_work WHERE id=job;
    RETURN NOT EXISTS (
        SELECT FROM work_restricted_messages(origin) hidden
        JOIN conversation_model_call mc ON mc.assistant_message_id=hidden
        JOIN conversation_tool_call op ON op.turn_id=mc.turn_id AND op.step=mc.sequence
        WHERE op.operation_id IN (
            SELECT accepted_operation FROM delegated_work WHERE id=job
            UNION ALL SELECT operation_id FROM work_clock_instruction WHERE work_id=job
            UNION ALL (SELECT operation_id FROM work_goal_revision WHERE work_id=job ORDER BY revision DESC LIMIT 1)));
END $$;

CREATE OR REPLACE FUNCTION work_safe_title(operation uuid,title text) RETURNS text LANGUAGE plpgsql STABLE AS $$
BEGIN
    IF NOT work_material_current(operation) OR EXISTS (
        SELECT FROM conversation_tool_call op JOIN conversation_turn t ON t.id=op.turn_id
        JOIN conversation_model_call mc ON mc.turn_id=t.id AND mc.sequence=op.step
        WHERE op.operation_id=operation AND mc.assistant_message_id IN (SELECT work_restricted_messages(t.conversation_id)))
    THEN RETURN '原来源已撤回'; END IF;
    RETURN title;
END $$;

-- Registration and edit receipts may contain the source directory and member IDs.
-- Keep the operation/status, but never treat a saved scope as a new read grant.
CREATE FUNCTION work_scope_receipt_current(operation uuid) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
BEGIN
    RETURN EXISTS (
        SELECT FROM conversation_tool_call op JOIN delegated_work w ON w.id=(op.receipt->>'workId')::uuid
        JOIN conversation_turn t ON t.id=op.turn_id AND t.conversation_id=w.origin_conversation_id
        WHERE op.operation_id=operation AND work_sources_current(w.id)
          AND NOT EXISTS (SELECT FROM jsonb_array_elements(op.receipt->'sources') source
                          WHERE NOT EXISTS (SELECT FROM channel_subscription s JOIN channel_route c ON c.account_id=s.account_id
                              JOIN channel_thread h ON h.connection_id=c.id AND h.conversation_id=s.conversation_id
                              WHERE s.work_id=w.id AND s.id::text=source->>'id' AND c.enabled AND h.available)));
END $$;
