-- Registration is a delegation, not a completed worker run. Turn IDs only refer to real executions.
ALTER TABLE delegated_work ALTER COLUMN last_turn_id DROP NOT NULL;
UPDATE delegated_work w SET last_turn_id=NULL FROM conversation_turn t
    WHERE w.last_turn_id=t.id AND t.conversation_id=w.worker_id AND t.reason='WORK_SCHEDULED';

-- The work's existing message, operation and grant version remain the only authority.
-- These are restrictions on that grant, never credentials or independent permissions.
CREATE TABLE work_trigger_policy (
    work_id uuid PRIMARY KEY REFERENCES delegated_work(id) ON DELETE CASCADE,
    web boolean NOT NULL,
    follow_up boolean NOT NULL,
    changes_only boolean NOT NULL,
    quiet_start text,
    quiet_end text,
    CHECK ((quiet_start IS NULL)=(quiet_end IS NULL)),
    expires_at timestamptz
);
CREATE INDEX work_trigger_expiry ON work_trigger_policy(expires_at, work_id) WHERE expires_at IS NOT NULL;
-- The current goal is authoritative on delegated_work. A superseded goal retains its owner proof.
CREATE TABLE work_goal_revision (
    work_id uuid NOT NULL REFERENCES delegated_work(id) ON DELETE CASCADE,
    revision bigint NOT NULL,
    operation_id uuid UNIQUE NOT NULL REFERENCES conversation_tool_call(operation_id),
    message_id uuid NOT NULL REFERENCES conversation_message(id),
    message_revision text NOT NULL,
    prior_goal text NOT NULL,
    prior_fixed text,
    PRIMARY KEY(work_id,revision)
);
CREATE TABLE work_read_grant (
    work_id uuid NOT NULL REFERENCES work_trigger_policy(work_id) ON DELETE CASCADE,
    connection_id uuid NOT NULL REFERENCES app_connection(id),
    revision bigint NOT NULL,
    app_scope text NOT NULL,
    tool_id text NOT NULL,
    tool_name text NOT NULL,
    arguments jsonb NOT NULL CHECK (jsonb_typeof(arguments)='object'),
    position smallint NOT NULL,
    PRIMARY KEY (work_id, position)
);
ALTER TABLE channel_subscription ADD COLUMN bound_version bigint;
ALTER TABLE channel_event ADD COLUMN sender_verified boolean NOT NULL DEFAULT false;
ALTER TABLE delegated_work_input ADD COLUMN trigger_revision bigint;
-- Legacy scheduled events lack a provable plan revision. Retain their receipts but never count
-- them as current confirmations. Ordinary unscheduled work keeps its original delivery contract.
UPDATE delegated_work_input i SET trigger_revision=r.revision FROM work_schedule_run r
    WHERE i.source='schedule' AND r.work_id=i.work_id AND r.id::text=i.source_id;
UPDATE delegated_work_input i SET trigger_revision=0 FROM work_schedule s
    WHERE s.work_id=i.work_id AND i.source='channel';
CREATE FUNCTION stamp_work_event_revision() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.trigger_revision := (SELECT revision FROM work_schedule WHERE work_id=NEW.work_id);
    RETURN NEW;
END $$;
CREATE TRIGGER work_event_revision BEFORE INSERT ON delegated_work_input
    FOR EACH ROW WHEN (NEW.source NOT IN ('human','observation','reading')) EXECUTE FUNCTION stamp_work_event_revision();
CREATE INDEX work_channel_input ON delegated_work_input(message_id) WHERE source='channel';

-- Never let a paused or withdrawn subscription consume an ordinary incoming message.
CREATE VIEW work_active_subscription AS
SELECT s.* FROM channel_subscription s JOIN delegated_work w ON w.id=s.work_id
LEFT JOIN assistant_preferences account ON account.owner_id=w.owner_id
JOIN channel_thread h ON h.owner_id=w.owner_id AND h.conversation_id=s.conversation_id
JOIN channel_route c ON c.id=h.connection_id AND c.account_id=s.account_id
LEFT JOIN work_trigger_policy p ON p.work_id=w.id
WHERE w.state IN ('ACTIVE','WAITING') AND h.available AND c.enabled
  AND NOT coalesce(account.paused OR account.deleted,false) AND w.assistant_generation=coalesce(account.generation,1)
  AND (s.bound_version IS NULL OR c.version=s.bound_version)
  AND (p.expires_at IS NULL OR p.expires_at>now())
  AND NOT EXISTS (SELECT FROM channel_owner_link o WHERE o.connection_id=h.connection_id AND o.thread_id=h.thread_id)
  AND EXISTS (SELECT FROM conversation src JOIN conversation main ON main.id=w.main_id
      WHERE src.id=w.origin_conversation_id AND src.fixture_tools_allowed AND src.deleted_at IS NULL
        AND main.fixture_tools_allowed AND main.deleted_at IS NULL AND main.fixture_tools_version=w.grant_version
        AND src.fixture_tools_version=w.origin_grant_version);

CREATE FUNCTION work_sources_current(job uuid) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
BEGIN
    RETURN NOT EXISTS (SELECT FROM work_trigger_policy p WHERE p.work_id=job AND p.expires_at<=now())
      AND NOT EXISTS (
        SELECT FROM (SELECT * FROM work_goal_revision WHERE work_id=job ORDER BY revision DESC LIMIT 1) latest
        WHERE NOT EXISTS (
           SELECT FROM conversation_tool_call op JOIN conversation_message m ON m.turn_id=op.turn_id
           JOIN conversation_turn t ON t.id=m.turn_id
           WHERE op.operation_id=latest.operation_id AND m.id=latest.message_id
             AND t.reason IS DISTINCT FROM 'QUEUE_WITHDRAWN'
             AND latest.message_revision=encode(sha256(convert_to(m.text,'UTF8')),'hex')))
      AND NOT EXISTS (
        SELECT FROM work_read_grant g JOIN delegated_work w ON w.id=g.work_id
        WHERE g.work_id=job AND NOT EXISTS (
             SELECT FROM app_connection a LEFT JOIN connector_approval pref ON pref.owner_id=a.owner_id
             WHERE a.id=g.connection_id AND a.owner_id=w.owner_id
                 AND a.status='READY' AND a.version=g.revision
                 AND a.allowed::jsonb ? g.tool_name AND a.automatic::jsonb ? g.tool_name
                 -- Match Connections.reviewMode. A stricter owner preference is immediately effective.
                 AND coalesce(pref.modes->>('account/'||coalesce(a.credential_id,a.id)::text),
                              pref.modes->>g.app_scope,pref.modes->>'default','LOW') IN ('LOW','READ')))
      AND NOT EXISTS (
        SELECT FROM channel_subscription s JOIN delegated_work w ON w.id=s.work_id
        WHERE s.work_id=job AND s.bound_version IS NOT NULL AND NOT EXISTS (
            SELECT FROM channel_thread h JOIN channel_route c ON c.id=h.connection_id
            WHERE h.owner_id=w.owner_id AND h.conversation_id=s.conversation_id AND h.available
              AND c.enabled AND c.account_id=s.account_id AND c.version=s.bound_version
              AND (h.observe_all OR c.receive_replies)
              AND NOT EXISTS(SELECT FROM channel_owner_link o WHERE o.connection_id=h.connection_id AND o.thread_id=h.thread_id)));
END $$;

CREATE FUNCTION work_waits_for_events(job uuid) RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT EXISTS (SELECT FROM channel_subscription WHERE work_id=job)
        OR EXISTS (SELECT FROM delegated_work w JOIN connector_operation o ON o.conversation_id=w.worker_id
            WHERE w.id=job AND o.kind='WATCH' AND o.state IN ('ACTIVE','RETRYING','PENDING'))
$$;

-- Apply the very same event identity check to pending, queued, historical and dispatched inputs.
CREATE VIEW work_stale_channel_input AS
SELECT i.work_id, i.source_id, i.message_id, i.turn_id
FROM delegated_work_input i
WHERE i.source='channel' AND NOT EXISTS (
    SELECT FROM channel_delivery d JOIN channel_event e ON e.id=d.event_id
    JOIN channel_subscription s ON s.id=d.subscription_id AND s.work_id=d.work_id
    JOIN channel_thread h ON h.conversation_id=s.conversation_id AND h.connection_id=e.connection_id
        AND h.thread_id=e.thread_id AND h.owner_id=e.owner_id
    JOIN channel_route c ON c.id=e.connection_id AND c.account_id=s.account_id AND c.version=e.grant_version
    WHERE d.work_id=i.work_id AND d.event_id=CASE WHEN i.source='channel' THEN i.source_id::uuid END
       AND h.available AND c.enabled AND (s.bound_version IS NULL OR s.bound_version=c.version)
       AND NOT EXISTS (SELECT FROM channel_owner_link o WHERE o.connection_id=h.connection_id AND o.thread_id=h.thread_id)
       AND (i.trigger_revision IS NULL OR EXISTS(SELECT FROM work_schedule p WHERE p.work_id=i.work_id
                AND p.revision=i.trigger_revision))
       AND (e.trigger_kind IS DISTINCT FROM 'OBSERVE' OR h.observe_all)
       AND NOT EXISTS (SELECT FROM channel_source_change x WHERE x.connection_id=e.connection_id
            AND x.thread_id=e.thread_id AND x.message_id=e.message_id));

CREATE FUNCTION work_inputs_current(run uuid) RETURNS boolean LANGUAGE plpgsql STABLE
    -- Follow the indexed path from this turn to its evidence, even with nested route views.
    SET join_collapse_limit = 1 SET from_collapse_limit = 1 AS $$
BEGIN
    -- Outbox claims may happen after the generating turn finished. A clock or goal edit
    -- invalidates that turn's pending actions even when its author remains authorized.
    IF EXISTS(SELECT FROM delegated_work_input i LEFT JOIN work_schedule s ON s.work_id=i.work_id
              WHERE i.turn_id=run AND i.trigger_revision IS NOT NULL AND s.revision IS DISTINCT FROM i.trigger_revision)
    THEN RETURN false; END IF;
    -- Look for inputs, not subscriptions. Revocation can remove a subscription while an
    -- accepted model step still depends on the corresponding historical message.
    IF EXISTS (SELECT FROM delegated_work_input i WHERE i.turn_id=run AND i.source='channel') THEN
        IF EXISTS (SELECT FROM work_stale_channel_input i WHERE i.turn_id=run) THEN
            RETURN false;
        END IF;
    END IF;
    IF EXISTS (SELECT FROM conversation_turn t JOIN delegated_work w ON w.worker_id=t.conversation_id
               JOIN delegated_work_input i ON i.work_id=w.id AND i.source='channel' WHERE t.id=run) THEN
        IF EXISTS (SELECT FROM conversation_turn t
            JOIN delegated_work w ON w.worker_id=t.conversation_id
            JOIN conversation_model_call mc ON mc.turn_id=t.id
            CROSS JOIN LATERAL jsonb_array_elements_text(mc.message_ids || mc.source_message_ids) used(id)
            JOIN work_stale_channel_input i ON i.work_id=w.id AND i.message_id=used.id::uuid
            WHERE t.id=run AND mc.accepted_at IS NOT NULL) THEN
            RETURN false;
        END IF;
    END IF;
    RETURN NOT EXISTS (SELECT FROM connector_stale_read r JOIN conversation_tool_call op USING(operation_id)
            WHERE op.turn_id=run);
END $$;

-- A quiet check can update a private comparison note. Its basis must remain current.
CREATE TABLE work_check_note (
    work_id uuid NOT NULL REFERENCES work_trigger_policy(work_id) ON DELETE CASCADE,
    turn_id uuid PRIMARY KEY REFERENCES conversation_turn(id),
    revision bigint NOT NULL,
    condition text NOT NULL CHECK (condition IN ('MATCH','CLEAR','UNKNOWN')),
    coverage text NOT NULL CHECK (coverage IN ('COMPLETE','PARTIAL','FAILED','NO_ACCESS')),
    note text NOT NULL CHECK (length(note) BETWEEN 1 AND 1500),
    basis jsonb NOT NULL CHECK (jsonb_typeof(basis)='array'),
    notified boolean NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX work_check_latest ON work_check_note(work_id,revision,recorded_at DESC);
CREATE VIEW work_valid_check AS
SELECT n.* FROM work_check_note n JOIN work_schedule s ON s.work_id=n.work_id AND s.revision=n.revision
WHERE work_inputs_current(n.turn_id) AND channel_reply_memory_current(n.turn_id)
  AND NOT EXISTS (SELECT FROM jsonb_array_elements(n.basis) b JOIN work_stale_channel_input stale
       ON stale.work_id=n.work_id AND stale.source_id=b->>'eventId');

-- Keep V58's reply rules, excluding ended and inactive subscriptions from ordinary reception.
CREATE OR REPLACE VIEW channel_activity AS
SELECT i.id, i.owner_id, h.conversation_id AS thread_id, h.title AS thread_title, h.kind AS thread_kind,
       i.turn_id AS turn, i.text, i.decision, i.decision_text, i.send_state, t.state AS turn_state, i.received_at,
       CASE WHEN main.owner_id=i.owner_id AND w.grant_version=main.fixture_tools_version THEN w.id END AS work_id,
       CASE WHEN main.owner_id=i.owner_id AND w.grant_version=main.fixture_tools_version THEN w.title END AS work_title,
       c.selected AND c.enabled AND c.version=i.grant_version AND h.available AND i.send_state IS DISTINCT FROM 'CANCELLED'
       AND CASE WHEN i.owner_turn THEN true
           WHEN i.reply_subscription_id IS NULL THEN c.receive_replies
              AND NOT EXISTS (SELECT FROM work_active_subscription sub WHERE sub.conversation_id=h.conversation_id)
           ELSE coalesce(s.id=i.reply_subscription_id AND s.account_id=c.account_id AND s.reply_scope IS NOT NULL
               AND w.state IN ('ACTIVE','WAITING') AND main.owner_id=i.owner_id
               AND w.grant_version=main.fixture_tools_version,false)
       END AS reply_allowed, c.application
FROM channel_event i JOIN channel_resource h USING (owner_id,connection_id,thread_id)
JOIN channel_connection c ON c.id=i.connection_id LEFT JOIN conversation_turn t ON t.id=i.turn_id
LEFT JOIN work_active_subscription s ON s.id=i.reply_subscription_id AND s.conversation_id=h.conversation_id
LEFT JOIN delegated_work w ON w.id=i.reply_work_id
LEFT JOIN conversation main ON main.id=w.main_id;
