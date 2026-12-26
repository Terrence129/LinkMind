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

-- Revalidate only the materials of the model step that supplied the effective instruction.
-- A later time edit is not permission to reuse the old content. An explicit replacement goal
-- gets its own evidence. Do not invalidate every assignment on a global memory version bump.
ALTER FUNCTION work_sources_current(uuid) RENAME TO work_scope_current;
CREATE FUNCTION work_sources_current(job uuid) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
DECLARE
    response uuid;
BEGIN
    IF NOT work_scope_current(job) THEN RETURN false; END IF;
    SELECT mc.assistant_message_id INTO response
    FROM delegated_work w
    JOIN conversation_tool_call op ON op.operation_id=coalesce(
        (SELECT g.operation_id FROM work_goal_revision g WHERE g.work_id=w.id ORDER BY g.revision DESC LIMIT 1),
        w.accepted_operation)
    JOIN conversation_model_call mc ON mc.turn_id=op.turn_id AND mc.sequence=op.step
    WHERE w.id=job;
    -- Manually configured observations have no generating model step.
    IF response IS NULL THEN RETURN true; END IF;
    RETURN memory_background_current(response) AND NOT EXISTS (
        SELECT FROM conversation_memory_material d WHERE d.message_id=response
          AND (NOT conversation_memory_operation_current(d.operation_id)
            OR NOT channel_group_memory_current(d.operation_id)));
END $$;

-- Keep the channel authorization plan out of the hot private-Web grant query. V66 represents
-- paired turns, private turns and continuations. Any matching row still requires the full live view.
CREATE FUNCTION work_owner_entry_current(source_turn uuid, from_channel boolean)
RETURNS boolean LANGUAGE plpgsql STABLE AS $$
BEGIN
    IF NOT from_channel AND NOT EXISTS(SELECT FROM channel_event WHERE turn_id=source_turn)
            AND NOT EXISTS(SELECT FROM channel_event WHERE private_turn_id=source_turn)
            AND NOT EXISTS(SELECT FROM channel_owner_origin WHERE turn_id=source_turn)
    THEN RETURN true; END IF;
    RETURN (SELECT (count(*)>0)=from_channel AND count(*) FILTER (WHERE NOT e.allowed)=0
            FROM channel_owner_entry e WHERE e.turn_id=source_turn);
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
