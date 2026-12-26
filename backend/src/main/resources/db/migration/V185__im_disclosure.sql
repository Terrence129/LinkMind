-- Follow actual model input edges. A withdrawn IM read must also invalidate
-- later instructions and drafts, without suppressing unrelated turns.
CREATE OR REPLACE FUNCTION work_dependent_messages(chat uuid,restricted_only boolean) RETURNS SETOF uuid LANGUAGE plpgsql STABLE ROWS 4 AS $$
DECLARE
    lineage uuid[];
    denied uuid[];
BEGIN
    lineage := ARRAY[chat] || ARRAY(SELECT source_id FROM conversation_fork_guard WHERE child_id=chat);
    SELECT array_agg(op.operation_id) INTO denied FROM conversation_turn t
    JOIN conversation_tool_call op ON op.turn_id=t.id
    WHERE t.conversation_id=ANY(lineage) AND op.state='SUCCEEDED'
      AND ((work_tracked_receipt(op.tool,op.receipt)
            AND (NOT restricted_only OR NOT work_receipt_facts_current(op.operation_id)))
        OR EXISTS (SELECT FROM im_agent_read r WHERE r.operation_id=op.operation_id
            AND (NOT restricted_only OR EXISTS(SELECT FROM im_agent_stale_read x WHERE x.operation_id=r.operation_id))));
    IF denied IS NULL THEN RETURN; END IF;

    RETURN QUERY
        WITH RECURSIVE calls AS MATERIALIZED (
            SELECT mc.turn_id,mc.sequence,mc.assistant_message_id,mc.message_ids,mc.source_message_ids,mc.tool_result_ids
            FROM conversation_turn t JOIN conversation_model_call mc ON mc.turn_id=t.id
            WHERE t.conversation_id=ANY(lineage) AND mc.assistant_message_id IS NOT NULL
        ), derived AS MATERIALIZED (
            SELECT issued.assistant_message_id AS source,dep.operation_id
            FROM conversation_turn t JOIN conversation_tool_call op ON op.turn_id=t.id
            JOIN work_receipt_dependency dep ON dep.operation_id=op.operation_id
            CROSS JOIN LATERAL unnest(dep.instructions) instruction
            JOIN conversation_tool_call action ON action.operation_id=instruction
            JOIN calls issued ON action.turn_id=issued.turn_id AND action.step=issued.sequence
            WHERE t.conversation_id=ANY(lineage)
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
            ) next WHERE next.id IS NOT NULL
        ) SELECT id FROM hidden WHERE id IS NOT NULL;
END $$;


-- Check derived evidence at the same granularity as memory evidence, so a
-- separately replaced fixed goal AND clock need no longer trust the old step.
-- Do not call this from work_receipt_facts_current, which seeds the traversal.
CREATE FUNCTION work_independent_clock(job uuid) RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT EXISTS (
        SELECT FROM work_schedule s JOIN delegated_work w ON w.id=s.work_id
        LEFT JOIN work_trigger_policy p ON p.work_id=s.work_id
        WHERE s.work_id=job AND w.destination_kind='OWNER_WEB' AND w.scope_grant_id IS NULL
          AND s.fixed_text IS NOT NULL AND s.replaced_clock
          AND p.expires_at IS NULL AND p.quiet_start IS NULL AND NOT coalesce(p.web OR p.follow_up OR p.changes_only,false)
          AND NOT EXISTS(SELECT FROM work_read_grant WHERE work_id=job)
          AND NOT work_waits_for_events(job));
$$;

CREATE OR REPLACE FUNCTION work_instruction_material_current(job uuid) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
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
    RETURN latest IS NOT NULL AND work_independent_clock(job);
END $$;

CREATE OR REPLACE FUNCTION work_instruction_current(job uuid) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
DECLARE
    origin uuid;
    accepted uuid;
    latest uuid;
    hidden uuid[];
BEGIN
    IF NOT work_instruction_material_current(job) THEN RETURN false; END IF;
    SELECT origin_conversation_id,accepted_operation INTO origin,accepted FROM delegated_work WHERE id=job;
    SELECT array_agg(op.operation_id) INTO hidden
    FROM work_restricted_messages(origin) h
    JOIN conversation_model_call mc ON mc.assistant_message_id=h
    JOIN conversation_tool_call op ON op.turn_id=mc.turn_id AND op.step=mc.sequence;
    IF hidden IS NULL THEN RETURN true; END IF;
    SELECT operation_id INTO latest FROM work_goal_revision WHERE work_id=job ORDER BY revision DESC LIMIT 1;
    IF latest=ANY(hidden) OR EXISTS(SELECT FROM work_clock_instruction
                                  WHERE work_id=job AND operation_id=ANY(hidden)) THEN RETURN false; END IF;
    RETURN accepted IS NULL OR NOT accepted=ANY(hidden) OR (latest IS NOT NULL AND work_independent_clock(job));
END $$;
