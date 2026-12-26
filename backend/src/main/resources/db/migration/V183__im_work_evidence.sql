-- A completed assignment may retain its authorized history. An execution, on
-- the other hand, requires an active assignment and the exact current proposal.
-- Never call work_sources_current from the evidence graph: that would recurse.
CREATE VIEW im_work_scope AS
SELECT s.*, d.version AS task_version, d.room_id, d.state, d.action, d.episode
FROM im_work_subscription s
JOIN im_delegation d ON d.id=s.task_id AND s.owner IN (d.initiator,d.peer)
JOIN im_task_access a ON a.task_id=d.id AND a.owner=d.initiator
JOIN im_task_access b ON b.task_id=d.id AND b.owner=d.peer
JOIN im_agent_grant g ON g.owner=s.owner AND g.room_id=d.room_id
    AND g.mode='ACTIVE' AND g.version=s.grant_version
JOIN im_agent_grant p ON p.owner=CASE WHEN d.initiator=s.owner THEN d.peer ELSE d.initiator END
    AND p.room_id=d.room_id AND p.mode='ACTIVE'
    AND im_effective_grant(s.owner,p.owner,p.version)=s.peer_grant_version
JOIN delegated_work w ON w.id=s.work_id AND w.owner_id=s.owner::text
WHERE s.stopped_at IS NULL AND NOT im_pair_blocked(s.owner,p.owner)
  AND w.destination_kind='OWNER_WEB' AND w.scope_grant_id IS NULL
  AND d.action<>'REVOKED'
  AND (d.state NOT IN ('SUBMITTED','WORKING','INPUT_REQUIRED') OR least(d.expires_at,d.start_at)>clock_timestamp());

CREATE OR REPLACE VIEW im_work_current AS
SELECT s.* FROM im_work_scope s JOIN work_authorized w ON w.id=s.work_id
WHERE w.state IN ('WAITING','ACTIVE');

CREATE VIEW im_stale_work_input AS
SELECT i.* FROM delegated_work_input i WHERE i.source='a2a' AND NOT EXISTS (
    SELECT FROM im_work_scope s JOIN im_delegation_event e ON e.id=s.event_id AND e.task_id=s.task_id
    WHERE s.work_id=i.work_id AND e.id::text=i.source_id);

CREATE INDEX im_work_by_job ON im_work_subscription(work_id) WHERE stopped_at IS NULL;

ALTER FUNCTION work_stale_input(uuid) RENAME TO work_stale_channel_message;
CREATE FUNCTION work_stale_input(message uuid) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
BEGIN
    RETURN work_stale_channel_message(message)
        OR EXISTS(SELECT FROM im_stale_work_input WHERE message_id=message);
END $$;

-- Seed the existing traversal with withdrawn IM evidence too, including
-- previous-check dependencies that carried no message text.
CREATE OR REPLACE FUNCTION work_restricted_turns(job uuid) RETURNS SETOF uuid LANGUAGE plpgsql STABLE ROWS 4 AS $$
DECLARE
    worker uuid;
    blocked uuid[];
BEGIN
    SELECT worker_id INTO worker FROM delegated_work WHERE id=job;
    WITH grants AS MATERIALIZED (
        SELECT DISTINCT channels,applications FROM work_prompt_dependency WHERE work_id=job
    ), revoked AS MATERIALIZED (
        SELECT * FROM grants WHERE NOT work_channels_readable(job,channels) OR NOT work_applications_readable(job,applications)
    )
    SELECT array_agg(DISTINCT denied.id) INTO blocked FROM (
        SELECT i.turn_id AS id FROM im_stale_work_input i WHERE i.work_id=job AND i.turn_id IS NOT NULL
        UNION ALL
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
        UNION ALL
        SELECT p.turn_id FROM work_prompt_dependency p
        WHERE p.work_id=job AND (NOT p.resolved OR EXISTS (
            SELECT FROM revoked r WHERE r.channels=p.channels AND r.applications=p.applications))
    ) denied;
    IF blocked IS NULL THEN RETURN; END IF;
    RETURN QUERY
        WITH RECURSIVE sources AS MATERIALIZED (
            SELECT DISTINCT mc.turn_id, m.turn_id AS dependency
            FROM conversation_turn t JOIN conversation_model_call mc ON mc.turn_id=t.id
            CROSS JOIN LATERAL jsonb_array_elements_text(mc.message_ids || mc.source_message_ids) u(id)
            JOIN conversation_message m ON m.id=u.id::uuid
            WHERE t.conversation_id=worker AND m.conversation_id=worker AND m.turn_id<>mc.turn_id
            UNION ALL
            SELECT p.turn_id,p.previous_turn FROM work_prompt_dependency p
            WHERE p.work_id=job AND p.previous_turn IS NOT NULL
        ), hidden(id) AS (
            SELECT unnest(blocked)
            UNION SELECT s.turn_id FROM hidden h JOIN sources s ON s.dependency=h.id
        ) SELECT id FROM hidden;
END $$;

CREATE VIEW im_current_work_input AS
SELECT s.work_id,s.owner,e.id::text AS source_id
FROM im_work_current s JOIN im_delegation_event e ON e.id=s.event_id
    AND e.task_id=s.task_id AND e.version=s.task_version;

ALTER FUNCTION work_inputs_current(uuid) RENAME TO work_recorded_inputs_current;
CREATE FUNCTION work_inputs_current(run uuid) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
BEGIN
    IF EXISTS (SELECT FROM delegated_work_input i WHERE i.turn_id=run AND i.source='a2a'
               AND NOT EXISTS(SELECT FROM im_current_work_input s
                              WHERE s.work_id=i.work_id AND s.source_id=i.source_id))
    THEN RETURN false; END IF;
    RETURN work_recorded_inputs_current(run);
END $$;
