-- A reference is an explicit selection from Activity, never a new grant.
CREATE TABLE work_reference (
    message_id uuid PRIMARY KEY REFERENCES conversation_web_input(message_id),
    work_id uuid NOT NULL REFERENCES delegated_work(id),
    version bigint NOT NULL CHECK (version > 0)
);

-- A muted report leaves no outgoing payload. An ordinary alarm can ask for a fresh check.
ALTER TABLE work_alarm ADD COLUMN recheck_revision bigint;
-- One autonomous follow-up and one quiet-window check can coexist without losing either deadline.
DROP INDEX work_alarm_active;
CREATE UNIQUE INDEX work_alarm_active ON work_alarm(work_id, (recheck_revision IS NOT NULL)) WHERE NOT consumed;

-- An event can fan out to several assignments. Index the shared cause, without copying payloads.
CREATE INDEX work_channel_cause ON delegated_work_input(source_id, turn_id) WHERE source='channel';

-- Check the actual model step responsible for each retained instruction. An unrelated
-- memory change does not revoke an assignment. Manual observations have no model step.
CREATE FUNCTION work_material_current(operation uuid) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
DECLARE
    response uuid;
BEGIN
    SELECT mc.assistant_message_id INTO response FROM conversation_tool_call op
    JOIN conversation_model_call mc ON mc.turn_id=op.turn_id AND mc.sequence=op.step
    WHERE op.operation_id=operation;
    IF response IS NULL THEN RETURN true; END IF;
    RETURN memory_background_current(response) AND NOT EXISTS (
        SELECT FROM conversation_memory_material d WHERE d.message_id=response
          AND (NOT conversation_memory_operation_current(d.operation_id)
            OR NOT channel_group_memory_current(d.operation_id)));
END $$;

-- Full EDIT replaces the clock. MOVE and SKIP retain the underlying rule and its evidence.
-- Web controls have an operation ID but no model read. No recipient, source or quiet policy
-- can be restored by merely replacing a goal, a date, or both.
ALTER TABLE work_schedule ADD COLUMN replaced_clock boolean NOT NULL DEFAULT false;
CREATE TABLE work_clock_instruction (
    work_id uuid NOT NULL REFERENCES work_schedule(work_id) ON DELETE CASCADE,
    operation_id uuid NOT NULL REFERENCES conversation_tool_call(operation_id),
    PRIMARY KEY(work_id,operation_id)
);

CREATE FUNCTION work_instruction_current(job uuid) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
DECLARE
    accepted uuid;
    latest uuid;
BEGIN
    SELECT w.accepted_operation, (SELECT g.operation_id FROM work_goal_revision g
        WHERE g.work_id=w.id ORDER BY g.revision DESC LIMIT 1)
    INTO accepted, latest FROM delegated_work w WHERE w.id=job;
    IF NOT FOUND THEN RETURN false; END IF;
    IF latest IS NOT NULL AND NOT work_material_current(latest) THEN RETURN false; END IF;
    IF EXISTS(SELECT FROM work_clock_instruction c WHERE c.work_id=job AND NOT work_material_current(c.operation_id))
        THEN RETURN false; END IF;
    IF work_material_current(accepted) THEN RETURN true; END IF;
    -- A fresh private reminder can reuse its identity only after BOTH independent replacements.
    -- The original title is still redacted. Dynamic, scoped and channel work needs a new grant.
    RETURN latest IS NOT NULL AND EXISTS (
        SELECT FROM work_schedule s JOIN delegated_work w ON w.id=s.work_id
        LEFT JOIN work_trigger_policy p ON p.work_id=s.work_id
        WHERE s.work_id=job AND w.destination_kind='OWNER_WEB' AND w.scope_grant_id IS NULL
          AND s.fixed_text IS NOT NULL AND s.replaced_clock
          AND p.expires_at IS NULL AND p.quiet_start IS NULL AND NOT coalesce(p.web OR p.follow_up OR p.changes_only,false)
          AND NOT EXISTS(SELECT FROM work_read_grant WHERE work_id=job)
          AND NOT work_waits_for_events(job));
END $$;

CREATE FUNCTION work_safe_title(operation uuid, title text) RETURNS text LANGUAGE plpgsql STABLE AS $$
BEGIN
    RETURN CASE WHEN work_material_current(operation) THEN title ELSE '原来源已撤回' END;
END $$;

ALTER FUNCTION work_sources_current(uuid) RENAME TO work_scope_current;
CREATE FUNCTION work_sources_current(job uuid) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
BEGIN
    RETURN work_instruction_current(job) AND work_scope_current(job);
END $$;

-- Do not expand the channel grant graph in every visibleMessages and recovery plan.
-- These predicates are STABLE only within one statement, never cached across transactions.
CREATE FUNCTION work_stale_input(message uuid) RETURNS boolean LANGUAGE plpgsql STABLE
    SET join_collapse_limit=1 SET from_collapse_limit=1 AS $$
BEGIN
    IF NOT EXISTS(SELECT FROM delegated_work_input i WHERE i.message_id=message AND i.source='channel')
    THEN RETURN false; END IF;
    RETURN EXISTS(SELECT FROM work_stale_channel_input i WHERE i.message_id=message);
END $$;

-- V66 represents paired turns, private turns and continuations. Any matching row
-- still requires the full live view. An unauthorized channel entry is never a Web entry.
CREATE FUNCTION channel_owner_ingress(source_turn uuid) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
BEGIN
    IF NOT EXISTS(SELECT FROM channel_event WHERE turn_id=source_turn)
            AND NOT EXISTS(SELECT FROM channel_event WHERE private_turn_id=source_turn)
            AND NOT EXISTS(SELECT FROM channel_owner_origin WHERE turn_id=source_turn)
    THEN RETURN false; END IF;
    RETURN EXISTS(SELECT FROM channel_owner_entry e WHERE e.turn_id=source_turn);
END $$;

CREATE FUNCTION work_owner_entry_current(source_turn uuid, from_channel boolean)
RETURNS boolean LANGUAGE plpgsql STABLE AS $$
BEGIN
    IF NOT from_channel THEN RETURN NOT channel_owner_ingress(source_turn); END IF;
    RETURN (SELECT count(*)>0 AND count(*) FILTER (WHERE NOT e.allowed)=0
            FROM channel_owner_entry e WHERE e.turn_id=source_turn);
END $$;

CREATE FUNCTION channel_owner_denied(source_turn uuid) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
BEGIN
    IF NOT channel_owner_ingress(source_turn) THEN RETURN false; END IF;
    RETURN EXISTS(SELECT FROM channel_owner_entry e WHERE e.turn_id=source_turn AND NOT e.allowed);
END $$;

CREATE FUNCTION channel_owner_history(source_turn uuid) RETURNS SETOF uuid LANGUAGE plpgsql STABLE AS $$
BEGIN
    RETURN QUERY
            SELECT previous.turn_id FROM channel_event dest JOIN channel_event previous
                ON previous.connection_id=dest.connection_id AND previous.thread_id=dest.thread_id
                AND previous.sender_id=dest.sender_id AND previous.grant_version=dest.grant_version
            JOIN channel_owner_entry src ON src.turn_id=previous.turn_id AND src.allowed
            WHERE dest.turn_id=source_turn AND dest.owner_turn AND previous.owner_turn
            UNION ALL
            SELECT previous.turn_id FROM channel_owner_origin target JOIN channel_event dest ON dest.id=target.event_id
            JOIN channel_event src ON src.connection_id=dest.connection_id AND src.thread_id=dest.thread_id
                AND src.grant_version=dest.grant_version
            JOIN channel_owner_origin previous ON previous.event_id=src.id
            WHERE target.turn_id=source_turn AND EXISTS(SELECT FROM channel_owner_request r WHERE r.id=src.id);
END $$;

-- The plan is reusable, the answer is evaluated against this statement's snapshot on every call.
CREATE FUNCTION work_channel_current(job uuid) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
BEGIN
    RETURN EXISTS(SELECT FROM channel_current_work_destination WHERE work_id=job);
END $$;

CREATE OR REPLACE VIEW work_visible AS
SELECT w.* FROM delegated_work w
JOIN conversation_available a ON a.id=w.main_id AND a.entry='MAIN' AND a.owner_id=w.owner_id
    AND a.fixture_tools_allowed AND a.fixture_tools_version=w.grant_version
JOIN conversation_available src ON src.id=w.origin_conversation_id AND src.entry IN ('MAIN','CHAT')
    AND src.owner_id=w.owner_id AND src.fixture_tools_allowed AND src.fixture_tools_version=w.origin_grant_version
JOIN conversation worker ON worker.id=w.worker_id AND worker.owner_id=w.owner_id AND worker.entry='WORKER'
    AND worker.deleted_at IS NULL AND worker.fixture_tools_allowed AND worker.fixture_tools_version=w.grant_version
WHERE NOT EXISTS(SELECT FROM channel_thread h WHERE h.owner_conversation_id=src.id)
  AND (w.scope_grant_id IS NOT NULL OR EXISTS(
      SELECT FROM conversation_message m JOIN conversation_turn t ON t.id=m.turn_id
      JOIN conversation_tool_call op ON op.turn_id=t.id AND op.operation_id=w.accepted_operation
      WHERE m.id=w.origin_message_id AND m.conversation_id=src.id AND m.role='user'
        AND t.reason IS DISTINCT FROM 'QUEUE_WITHDRAWN' AND op.access_version=w.origin_grant_version
        AND w.origin_revision=encode(sha256(convert_to(m.text,'UTF8')),'hex')
        AND work_owner_entry_current(t.id,w.destination_kind='CHANNEL')));

-- A read receipt is a snapshot, not a fresh grant. Full replacement of a withdrawn
-- reminder may authorize a new read, but never the old title or report. Follow only
-- the issuing operations' material, not the model history that consumed this receipt.
CREATE FUNCTION work_read_current(operation uuid) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
DECLARE
    job uuid;
    seen_version text;
    origin uuid;
BEGIN
    SELECT (op.receipt->>'id')::uuid,op.receipt->>'version',t.conversation_id INTO job,seen_version,origin
    FROM conversation_tool_call op JOIN conversation_turn t ON t.id=op.turn_id
    WHERE op.operation_id=operation AND op.tool='read_work' AND op.state='SUCCEEDED';
    IF job IS NULL OR seen_version IS NULL THEN RETURN false; END IF;
    RETURN EXISTS(SELECT FROM work_authorized w WHERE w.id=job AND w.origin_conversation_id=origin
        AND w.version::text=seen_version AND work_instruction_current(w.id) AND work_material_current(operation));
END $$;

-- Untracked prompt summaries contain only a non-sensitive label. Use read_work for
-- questions and for any material derived from a memory read, under a revocable receipt.
CREATE FUNCTION work_summary_title(operation uuid, title text) RETURNS text LANGUAGE plpgsql STABLE AS $$
BEGIN
    IF EXISTS(SELECT FROM conversation_tool_call op JOIN conversation_model_call mc
            ON mc.turn_id=op.turn_id AND mc.sequence=op.step WHERE op.operation_id=operation AND (
                EXISTS(SELECT FROM conversation_memory_material d WHERE d.message_id=mc.assistant_message_id)
                OR EXISTS(SELECT FROM conversation_background b WHERE b.message_id=mc.assistant_message_id AND NOT b.independent)))
    THEN RETURN '需读取后确认的事项'; END IF;
    RETURN title;
END $$;

-- V50 requires an ACTIVE worker to use a memory operation as model input. Closing the
-- worker does not revoke a field already delivered to its owner. Limit this check to
-- the Web owner's historical report. Never use it for a new model call or a dispatch.
CREATE FUNCTION work_published_read(job uuid, operation uuid) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
DECLARE
    op record;
    part jsonb;
BEGIN
    SELECT w.owner_id,t.receipt INTO op FROM delegated_work w
    JOIN conversation_turn run ON run.conversation_id=w.worker_id
    JOIN conversation_tool_call t ON t.turn_id=run.id
    WHERE w.id=job AND w.destination_kind='OWNER_WEB' AND w.state<>'ACTIVE'
      AND t.operation_id=operation AND t.tool IN ('memory_get','memory_search') AND t.state='SUCCEEDED';
    IF NOT FOUND OR NOT (op.receipt ? 'revisions') OR op.receipt ?| ARRAY['history','pendingReview','profiles','dateChoices']
        THEN RETURN false; END IF;
    FOR part IN SELECT value FROM jsonb_array_elements(op.receipt->'revisions') LOOP
        IF (part->>'expiresAt')::timestamptz<=now() OR NOT EXISTS (
            SELECT FROM memory_grant g JOIN memory_supported_revision r ON r.owner_id=g.owner_id AND r.item_id=g.item_id
            JOIN memory_applicability a ON a.item_id=r.item_id AND a.revision=r.revision
            WHERE g.owner_id=op.owner_id AND g.audience_id=job AND g.purpose='work' AND NOT g.revoked
              AND (g.expires_at IS NULL OR g.expires_at>now()) AND r.state='PUBLISHED'
              AND r.item_id=(part->>'itemId')::uuid AND r.revision=(part->>'revision')::integer
              AND (g.revision=r.revision OR g.continuous AND g.revision<=r.revision)
              AND r.fields->>g.field_name=part->>'statement'
              AND a.starts=(part->>'validFrom')::timestamptz
              AND a.ends IS NOT DISTINCT FROM (part->>'validUntil')::timestamptz
              AND a.starts<=now() AND (a.ends IS NULL OR now()<a.ends)
              AND EXISTS (SELECT FROM memory_fragment f WHERE f.owner_id=g.owner_id AND f.source_id=g.source_id
                           AND f.source_version=g.source_version)
              AND NOT EXISTS (SELECT FROM memory_source_exclusion h WHERE h.owner_id=g.owner_id
                              AND h.source_id=g.source_id AND h.scope='PASSAGE'))
        THEN RETURN false; END IF;
    END LOOP;
    RETURN true;
END $$;

-- A newly authorized replacement never revives earlier results. Keep the audit row,
-- and check the original operation of each fixed reminder or dynamic report separately.
CREATE FUNCTION work_report_current(report uuid, for_model boolean) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
DECLARE
    step_turn uuid;
    instruction uuid;
BEGIN
    SELECT turn_id INTO step_turn FROM conversation_tool_call WHERE operation_id=report;
    IF FOUND THEN
        IF for_model THEN
            RETURN work_material_current(report) AND work_inputs_current(step_turn) AND channel_reply_memory_current(step_turn);
        END IF;
        IF work_material_current(report) THEN RETURN true; END IF;
        RETURN EXISTS (
            SELECT FROM delegated_work_message m JOIN conversation_tool_call op ON op.operation_id=m.id
            JOIN conversation_model_call mc ON mc.turn_id=op.turn_id AND mc.sequence=op.step
            WHERE m.id=report AND memory_background_current(mc.assistant_message_id)
              AND NOT EXISTS(SELECT FROM conversation_memory_material d WHERE d.message_id=mc.assistant_message_id
                  AND (NOT channel_group_memory_current(d.operation_id)
                    OR NOT (conversation_memory_operation_current(d.operation_id) OR work_published_read(m.work_id,d.operation_id)))));
    END IF;
    SELECT coalesce((SELECT g.operation_id FROM work_goal_revision g
                         WHERE g.work_id=r.work_id AND g.revision<r.revision ORDER BY g.revision DESC LIMIT 1),
                    w.accepted_operation)
    INTO instruction FROM work_schedule_run r JOIN delegated_work w ON w.id=r.work_id WHERE r.id=report;
    RETURN instruction IS NULL OR work_material_current(instruction);
END $$;
