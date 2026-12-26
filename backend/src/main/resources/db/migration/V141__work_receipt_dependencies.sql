-- A durable publication has different rights from a request to reuse it. Keep the
-- identities that were read, not copies of member names, message bodies or credentials.
-- Subscription id rotates when a reply capability is suspended. history_id survives
-- that rotation but not removal. A reconnect must not reinstate either copy.
CREATE TABLE work_receipt_dependency (
    operation_id uuid PRIMARY KEY REFERENCES conversation_tool_call(operation_id) ON DELETE CASCADE,
    work_id uuid NOT NULL REFERENCES delegated_work(id) ON DELETE CASCADE,
    channels jsonb NOT NULL,
    applications jsonb NOT NULL,
    instructions uuid[] NOT NULL,
    turns uuid[] NOT NULL,
    batches uuid[] NOT NULL,
    resolved boolean NOT NULL
);
CREATE INDEX work_receipt_by_job ON work_receipt_dependency(work_id);

-- A grant for a member exists independently of whether that person ever sends an
-- event. The original source identity and coverage must still be readable.
CREATE FUNCTION work_channels_readable(job uuid, grants jsonb) RETURNS boolean LANGUAGE plpgsql STABLE
    SET join_collapse_limit=1 SET from_collapse_limit=1 AS $$
BEGIN
    IF grants='[]'::jsonb THEN RETURN true; END IF;
    RETURN NOT EXISTS (
        SELECT FROM jsonb_to_recordset(grants) g(history uuid,thread uuid,connection uuid,version bigint,observe boolean)
        WHERE NOT EXISTS (
            SELECT FROM channel_subscription s JOIN delegated_work w ON w.id=s.work_id
            JOIN channel_thread h ON h.conversation_id=s.conversation_id AND h.owner_id=w.owner_id
            JOIN channel_route c ON c.id=h.connection_id AND c.account_id=s.account_id AND c.owner_id=h.owner_id
            WHERE s.work_id=job AND s.history_id=g.history AND s.conversation_id=g.thread
              AND c.id=g.connection AND c.version=g.version AND c.enabled AND h.available
              AND (s.bound_version IS NULL OR s.bound_version=c.version)
              AND (NOT g.observe OR h.observe_all)
              AND NOT EXISTS(SELECT FROM channel_owner_link o WHERE o.connection_id=c.id AND o.thread_id=h.thread_id)));
END $$;

CREATE FUNCTION work_applications_readable(job uuid, grants jsonb) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
BEGIN
    IF grants='[]'::jsonb THEN RETURN true; END IF;
    RETURN NOT EXISTS (
        SELECT FROM jsonb_to_recordset(grants) g(connection uuid,revision bigint,position smallint)
        WHERE NOT EXISTS (
            SELECT FROM work_read_grant r JOIN delegated_work w ON w.id=r.work_id
            JOIN app_connection a ON a.owner_id=w.owner_id AND a.id=r.connection_id
            LEFT JOIN connector_approval pref ON pref.owner_id=a.owner_id
            WHERE r.work_id=job AND r.position=g.position AND r.connection_id=g.connection
              AND r.revision=g.revision AND a.status='READY' AND a.version=r.revision
              AND a.allowed::jsonb ? r.tool_name AND a.automatic::jsonb ? r.tool_name
              AND coalesce(pref.modes->>('account/'||coalesce(a.credential_id,a.id)::text),
                           pref.modes->>r.app_scope,pref.modes->>'default','LOW') IN ('LOW','READ')));
END $$;

-- Called once when the tool settles, under the same owner and conversation locks
-- that produced the receipt. Backfill only provable references. A missing link
-- invalidates this indivisible snapshot, never the work or another receipt.
CREATE FUNCTION work_record_receipt(op uuid,snapshot jsonb,legacy boolean) RETURNS void LANGUAGE plpgsql AS $$
DECLARE
    job delegated_work;
    sources jsonb := coalesce(snapshot->'sources','[]');
    channels jsonb;
    apps jsonb;
    steps uuid[];
    instructions uuid[];
    batches uuid[] := '{}';
    certain boolean;
BEGIN
    SELECT * INTO job FROM delegated_work WHERE id=coalesce(snapshot->>'id',snapshot->>'workId')::uuid;
    IF NOT FOUND THEN RETURN; END IF;

    SELECT coalesce(jsonb_agg(jsonb_build_object('history',s.history_id,'thread',s.conversation_id,
               'connection',c.id,'version',c.version,'observe',coalesce((v->>'observeAll')::boolean,false))),'[]')
    INTO channels
    FROM jsonb_array_elements(sources) v
    JOIN channel_subscription s ON s.work_id=job.id AND s.id=(v->>'id')::uuid
        AND s.conversation_id=(v->>'threadId')::uuid
    JOIN channel_thread h ON h.conversation_id=s.conversation_id AND h.owner_id=job.owner_id
    JOIN channel_route c ON c.id=h.connection_id AND c.account_id=s.account_id AND c.owner_id=h.owner_id
    WHERE (s.bound_version=c.version OR (NOT legacy AND s.bound_version IS NULL))
      AND c.enabled AND h.available AND (v->>'available')::boolean;
    certain := jsonb_array_length(channels)=jsonb_array_length(sources);

    SELECT coalesce(jsonb_agg(jsonb_build_object('connection',g.connection_id,
            'revision',g.revision,'position',g.position)),'[]') INTO apps
    FROM work_read_grant g JOIN app_connection a ON a.id=g.connection_id AND a.owner_id=job.owner_id
    WHERE g.work_id=job.id AND a.version=g.revision AND (snapshot#>'{scope,reads}') ? (a.name || ' · ' || g.tool_name);
    certain := certain AND jsonb_array_length(apps)=coalesce(jsonb_array_length(snapshot#>'{scope,reads}'),0);

    -- A delivery contains an operation id. Resolve it to its worker turn once.
    -- A fixed reminder has no model turn. Queue entries and quoted questions can
    -- expose input even before the worker publishes any report.
    steps := ARRAY(
        SELECT t.turn_id FROM jsonb_array_elements(snapshot->'deliveries') d
          JOIN delegated_work_message m ON m.id=(d->>'id')::uuid AND m.work_id=job.id
          JOIN conversation_tool_call t ON t.operation_id=m.id
        UNION SELECT (a->>'turnId')::uuid FROM jsonb_array_elements(snapshot->'activity') a
        UNION SELECT (a->>'turnId')::uuid FROM jsonb_array_elements(snapshot->'queue') a
        UNION SELECT (a->>'turnId')::uuid FROM jsonb_array_elements(snapshot->'receipts') a
            WHERE a->>'receipt' IS NOT NULL
        UNION SELECT job.last_turn_id WHERE snapshot->>'question' IS NOT NULL
    );
    IF legacy AND snapshot->>'question' IS NOT NULL AND snapshot->>'version'<>job.version::text
        THEN certain := false; END IF;
    IF snapshot->>'reading' IS NOT NULL THEN
        batches := ARRAY(SELECT operation_id FROM channel_history_batch
                         WHERE work_id=job.id AND sequence<=(snapshot#>>'{reading,batches}')::integer);
        certain := certain AND cardinality(batches)=(snapshot#>>'{reading,batches}')::integer;
    END IF;

    -- Remember the producing operations, even when a later edit replaces the
    -- clock or goal. A fresh private replacement already omits a revoked title.
    instructions := ARRAY(
        SELECT job.accepted_operation WHERE job.accepted_operation IS NOT NULL
            AND (legacy OR work_material_current(job.accepted_operation))
        UNION SELECT operation_id FROM work_clock_instruction WHERE work_id=job.id
        UNION (SELECT operation_id FROM work_goal_revision WHERE work_id=job.id ORDER BY revision DESC LIMIT 1)
    );
    INSERT INTO work_receipt_dependency VALUES
        (op,job.id,channels,apps,instructions,steps,batches,certain);
END $$;

-- Clock-only acknowledgements carry no source directory. Keep them off the
-- dependency graph and use one predicate for every projection and live guard.
CREATE FUNCTION work_tracked_receipt(tool text, snapshot jsonb) RETURNS boolean LANGUAGE sql IMMUTABLE AS $$
    SELECT tool='read_work' OR (tool IN ('accept_recurring_work','manage_work','manage_schedule') AND
        (snapshot ? 'sources' OR coalesce(snapshot#>'{scope,confirmations}','[]')<>'[]'
            OR coalesce(snapshot#>'{scope,reads}','[]')<>'[]'))
$$;

CREATE FUNCTION work_capture_receipt() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM work_record_receipt(NEW.operation_id,NEW.receipt,false);
    RETURN NULL;
END $$;
CREATE TRIGGER work_capture_receipt AFTER INSERT OR UPDATE OF state ON conversation_tool_call
    FOR EACH ROW WHEN (NEW.state='SUCCEEDED' AND NEW.receipt IS NOT NULL AND
        work_tracked_receipt(NEW.tool,NEW.receipt))
    EXECUTE FUNCTION work_capture_receipt();

DO $$
DECLARE
    op record;
BEGIN
    FOR op IN SELECT operation_id,receipt FROM conversation_tool_call WHERE state='SUCCEEDED' AND receipt IS NOT NULL
        AND work_tracked_receipt(tool,receipt)
    LOOP
        PERFORM work_record_receipt(op.operation_id,op.receipt,true);
    END LOOP;
END $$;


-- Check only the original facts. This predicate seeds the dependency graph and
-- must never call work_instruction_current, which itself consults that graph.
CREATE FUNCTION work_receipt_facts_current(operation uuid) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
DECLARE
    dep work_receipt_dependency;
    snapshot jsonb;
BEGIN
    SELECT * INTO dep FROM work_receipt_dependency WHERE operation_id=operation AND resolved;
    IF NOT FOUND THEN RETURN false; END IF;
    SELECT op.receipt INTO snapshot FROM conversation_tool_call op JOIN conversation_turn t ON t.id=op.turn_id
        JOIN work_visible w ON w.id=dep.work_id AND w.origin_conversation_id=t.conversation_id
        WHERE op.operation_id=operation AND op.state='SUCCEEDED';
    IF NOT FOUND OR snapshot IS NULL THEN RETURN false; END IF;

    IF NOT work_channels_readable(dep.work_id,dep.channels)
        OR NOT work_applications_readable(dep.work_id,dep.applications)
        OR NOT work_material_current(operation)
        OR EXISTS(SELECT FROM unnest(dep.instructions) i WHERE NOT work_material_current(i))
    THEN RETURN false; END IF;

    -- Check the membership that was returned, not the entire current directory.
    IF EXISTS (
        SELECT FROM jsonb_array_elements(snapshot#>'{scope,confirmations}') member
        WHERE NOT EXISTS (
            SELECT FROM work_confirmation_member m
            JOIN jsonb_to_recordset(dep.channels) c(thread uuid,history uuid) ON c.thread=m.conversation_id AND c.history=m.history_id
            WHERE m.work_id=dep.work_id AND m.conversation_id=(member->>'thread')::uuid
                AND m.sender_id=member->>'senderId'))
    THEN RETURN false; END IF;

    IF EXISTS (SELECT FROM jsonb_array_elements(snapshot->'deliveries') d WHERE NOT EXISTS (
            SELECT FROM delegated_work_message m WHERE m.id=(d->>'id')::uuid AND m.work_id=dep.work_id
              AND work_report_material_current(m.id,false)))
       OR EXISTS (SELECT FROM jsonb_array_elements(snapshot->'questionSources') q
                  WHERE NOT work_event_readable(dep.work_id,(q->>'id')::uuid))
    THEN RETURN false; END IF;
    IF cardinality(dep.turns)>0 AND (
         EXISTS (SELECT FROM unnest(dep.turns) run WHERE NOT EXISTS (
                   SELECT FROM conversation_turn t JOIN delegated_work w ON w.worker_id=t.conversation_id
                   WHERE t.id=run AND w.id=dep.work_id))
         OR EXISTS (SELECT FROM work_restricted_turns(dep.work_id) hidden WHERE hidden=ANY(dep.turns)))
    THEN RETURN false; END IF;

    IF snapshot->>'reading' IS NOT NULL AND NOT EXISTS (
        SELECT FROM channel_history_work h JOIN channel_route c ON c.id=h.connection_id
        JOIN channel_resource r ON r.connection_id=c.id AND r.conversation_id=h.resource_id
        JOIN delegated_work w ON w.id=h.work_id JOIN conversation_tool_call a ON a.operation_id=w.accepted_operation
        WHERE h.work_id=dep.work_id AND c.enabled AND c.version=h.version AND (c.archive_read OR r.history_allowed)
          AND NOT EXISTS (SELECT FROM stale_delivery_preference p WHERE p.turn_id=a.turn_id)
          AND NOT EXISTS (SELECT FROM channel_owner_entry e WHERE e.turn_id=a.turn_id AND NOT e.allowed)
          AND NOT EXISTS (SELECT FROM channel_stale_read s WHERE s.turn_id=a.turn_id OR s.operation_id=ANY(dep.batches)))
    THEN RETURN false; END IF;
    RETURN true;
END $$;

-- Sources can be exposed by the registration or edit receipt itself. Include
-- those calls, and follow only the instruction ids that a read actually used.
-- Summary calls have no assistant message. Never emit a null id to NOT IN.
CREATE FUNCTION work_dependent_messages(chat uuid,restricted_only boolean) RETURNS SETOF uuid LANGUAGE plpgsql STABLE ROWS 4 AS $$
DECLARE
    lineage uuid[];
    denied uuid[];
BEGIN
    lineage := ARRAY[chat] || ARRAY(SELECT source_id FROM conversation_fork_guard WHERE child_id=chat);
    SELECT array_agg(op.operation_id) INTO denied FROM conversation_turn t
    JOIN conversation_tool_call op ON op.turn_id=t.id
    WHERE t.conversation_id=ANY(lineage) AND op.state='SUCCEEDED'
      AND work_tracked_receipt(op.tool,op.receipt)
      AND (NOT restricted_only OR NOT work_receipt_facts_current(op.operation_id));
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

CREATE OR REPLACE FUNCTION work_restricted_messages(chat uuid) RETURNS SETOF uuid LANGUAGE sql STABLE ROWS 4 AS $$
    SELECT work_dependent_messages(chat,true)
$$;

CREATE OR REPLACE FUNCTION work_receipt_readable(operation uuid) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
BEGIN
    IF NOT work_receipt_facts_current(operation) THEN RETURN false; END IF;
    RETURN NOT EXISTS (
        SELECT FROM work_receipt_dependency dep JOIN conversation_tool_call op ON op.operation_id=ANY(dep.instructions)
        JOIN conversation_turn t ON t.id=op.turn_id
        JOIN conversation_model_call c ON c.turn_id=op.turn_id AND c.sequence=op.step
        WHERE dep.operation_id=operation AND c.assistant_message_id IN (SELECT work_restricted_messages(t.conversation_id)));
END $$;

-- Preserve the stricter live-action check including version, authority and
-- mutable reply capability. Historical visibility alone never authorizes reuse.
ALTER FUNCTION work_scope_receipt_current(uuid) RENAME TO work_scope_version_current;
CREATE FUNCTION work_scope_receipt_current(operation uuid) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
BEGIN
    RETURN work_scope_version_current(operation) AND work_receipt_readable(operation);
END $$;


-- Worker instructions can disclose a previous check, the member directory and
-- allowed reads before any model tool call. Record only what was in that prompt.
-- Repeated steps with identical inputs share one entry. A subsequent correction
-- cannot change an existing edge to point at the new "latest" check.
CREATE TABLE work_prompt_dependency (
    work_id uuid NOT NULL REFERENCES delegated_work(id) ON DELETE CASCADE,
    turn_id uuid NOT NULL REFERENCES conversation_turn(id) ON DELETE CASCADE,
    previous_turn uuid REFERENCES conversation_turn(id),
    channels jsonb NOT NULL,
    applications jsonb NOT NULL,
    resolved boolean NOT NULL DEFAULT true
);
CREATE INDEX work_prompts_by_turn ON work_prompt_dependency(turn_id);
CREATE INDEX work_prompts_by_job ON work_prompt_dependency(work_id);

-- V140 already recorded the member subscriptions for the lifetime of the
-- assignment. Every scheduled worker prompt included this directory, even with
-- no inbound event. Never infer missing historical versions from a new session.
INSERT INTO work_prompt_dependency(work_id,turn_id,channels,applications,resolved)
SELECT w.id,t.id,coalesce(d.channels,'[]'),coalesce(d.applications,'[]'),
       coalesce(d.resolved AND d.channels<>'[]',false)
FROM delegated_work w JOIN conversation_turn t ON t.conversation_id=w.worker_id
LEFT JOIN work_receipt_dependency d ON d.operation_id=w.accepted_operation
WHERE EXISTS(SELECT FROM work_confirmation_member m WHERE m.work_id=w.id)
    AND EXISTS(SELECT FROM conversation_model_call mc WHERE mc.turn_id=t.id AND mc.assistant_message_id IS NOT NULL);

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

ALTER FUNCTION work_inputs_current(uuid) RENAME TO work_explicit_inputs_current;
CREATE FUNCTION work_inputs_current(run uuid) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
DECLARE
    job uuid;
BEGIN
    IF NOT work_explicit_inputs_current(run) THEN RETURN false; END IF;
    SELECT work_id INTO job FROM work_prompt_dependency WHERE turn_id=run LIMIT 1;
    RETURN job IS NULL OR NOT EXISTS (SELECT FROM work_restricted_turns(job) denied WHERE denied=run);
END $$;

-- Both the model's comparison note and the transition detector consume this view.
-- Keep the original plan/instance checks, and exclude derived notes from withdrawn sources.
CREATE OR REPLACE VIEW work_valid_check AS
SELECT n.* FROM work_check_note n JOIN work_schedule s ON s.work_id=n.work_id AND s.revision=n.revision
JOIN work_trigger_policy p ON p.work_id=n.work_id AND p.confirmation_instance IS NOT DISTINCT FROM n.confirmation_instance
WHERE work_explicit_inputs_current(n.turn_id) AND channel_reply_memory_current(n.turn_id)
  AND (n.condition<>'MISSING' OR work_confirmation_sources_current(n.work_id))
  AND NOT EXISTS (SELECT FROM work_restricted_turns(n.work_id) denied WHERE denied=n.turn_id)
  AND NOT EXISTS (SELECT FROM jsonb_array_elements(n.basis) b JOIN work_stale_channel_input stale
       ON stale.work_id=n.work_id AND stale.source_id=b->>'eventId');

-- Titles embedded without their own use record (recent list, selected references)
-- cannot carry a previously read private value into a new, untracked prompt.
ALTER FUNCTION work_summary_title(uuid,text) RENAME TO work_summary_material_title;
CREATE FUNCTION work_summary_title(operation uuid,title text) RETURNS text LANGUAGE plpgsql STABLE AS $$
BEGIN
    IF EXISTS (SELECT FROM conversation_tool_call op JOIN conversation_model_call mc
               ON mc.turn_id=op.turn_id AND mc.sequence=op.step
               JOIN conversation_turn t ON t.id=op.turn_id
               WHERE op.operation_id=operation AND mc.assistant_message_id IN (
                    SELECT work_dependent_messages(t.conversation_id,false)))
    THEN RETURN '需读取后确认的事项'; END IF;
    RETURN work_summary_material_title(operation,title);
END $$;
