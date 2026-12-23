-- A Web scope confirmation is an actual action, independent of tool calls and user messages.
CREATE TABLE work_scope_grant (
    owner_id text NOT NULL,
    id uuid NOT NULL,
    rev bigint NOT NULL CHECK (rev>0),
    conversation_id uuid NOT NULL,
    FOREIGN KEY(owner_id,conversation_id) REFERENCES conversation(owner_id,id),
    origin_action uuid NOT NULL,
    fingerprint text NOT NULL,
    scope jsonb NOT NULL CHECK (jsonb_typeof(scope)='object'),
    created_at timestamptz NOT NULL DEFAULT now(),
    expires_at timestamptz NOT NULL CHECK (expires_at>created_at),
    revoked_at timestamptz,
    PRIMARY KEY(owner_id,id,rev),
    UNIQUE(owner_id,origin_action)
);
CREATE UNIQUE INDEX work_scope_current ON work_scope_grant(owner_id,id) WHERE revoked_at IS NULL;

ALTER TABLE delegated_work
    ADD COLUMN owner_id text,
    ADD COLUMN origin_conversation_id uuid,
    ADD COLUMN origin_grant_version bigint,
    ADD COLUMN origin_revision text,
    ADD COLUMN assistant_generation bigint NOT NULL DEFAULT 1,
    ADD COLUMN destination_kind text,
    ADD COLUMN scope_grant_id uuid,
    ADD COLUMN scope_grant_rev bigint,
    ALTER COLUMN accepted_operation DROP NOT NULL,
    ALTER COLUMN origin_message_id DROP NOT NULL;

-- Existing delegations originated in MAIN. Keep the historical grant, never upgrade it.
UPDATE delegated_work w SET owner_id=c.owner_id,origin_conversation_id=w.main_id,
    origin_grant_version=w.grant_version,origin_revision=encode(sha256(convert_to(m.text,'UTF8')),'hex'),
    destination_kind=CASE WHEN EXISTS(SELECT FROM channel_owner_entry e WHERE e.turn_id=m.turn_id)
        THEN 'CHANNEL' ELSE 'OWNER_WEB' END
FROM conversation c, conversation_message m WHERE w.main_id=c.id AND m.id=w.origin_message_id;

ALTER TABLE delegated_work
    ALTER COLUMN owner_id SET NOT NULL,
    ALTER COLUMN origin_conversation_id SET NOT NULL,
    ALTER COLUMN origin_grant_version SET NOT NULL,
    ALTER COLUMN destination_kind SET NOT NULL,
    ADD UNIQUE(owner_id,id),
    ADD UNIQUE(owner_id,scope_grant_id,scope_grant_rev),
    ADD FOREIGN KEY(owner_id,main_id) REFERENCES conversation(owner_id,id),
    ADD FOREIGN KEY(owner_id,worker_id) REFERENCES conversation(owner_id,id),
    ADD FOREIGN KEY(owner_id,origin_conversation_id) REFERENCES conversation(owner_id,id),
    ADD FOREIGN KEY(owner_id,scope_grant_id,scope_grant_rev) REFERENCES work_scope_grant(owner_id,id,rev),
    ADD CHECK (destination_kind IN ('OWNER_WEB','CHANNEL') AND assistant_generation>0 AND origin_grant_version>0),
    ADD CHECK ((accepted_operation IS NOT NULL AND origin_message_id IS NOT NULL
            AND origin_revision IS NOT NULL AND length(origin_revision)=64
            AND scope_grant_id IS NULL AND scope_grant_rev IS NULL)
        OR (accepted_operation IS NULL AND origin_message_id IS NULL AND origin_revision IS NULL
            AND scope_grant_id IS NOT NULL AND scope_grant_rev IS NOT NULL AND destination_kind='OWNER_WEB'));

ALTER TABLE delegated_work_input ADD COLUMN discarded_at timestamptz;

CREATE INDEX work_origin ON delegated_work(origin_conversation_id,updated_at DESC,id);

-- Readable history remains available while paused. Authorizing execution additionally
-- requires the current assistant generation, valid source, and unexpired scope.
CREATE VIEW work_visible AS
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
        AND (w.destination_kind='CHANNEL')=EXISTS(SELECT FROM channel_owner_entry e WHERE e.turn_id=t.id)
        AND NOT EXISTS(SELECT FROM channel_owner_entry e WHERE e.turn_id=t.id AND NOT e.allowed)));

CREATE VIEW work_authorized AS
SELECT w.* FROM work_visible w LEFT JOIN assistant_preferences p ON p.owner_id=w.owner_id
WHERE NOT coalesce(p.paused OR p.deleted,false) AND w.assistant_generation=coalesce(p.generation,1)
  AND (w.scope_grant_id IS NULL OR EXISTS(
      SELECT FROM work_scope_grant g WHERE g.owner_id=w.owner_id AND g.id=w.scope_grant_id
        AND g.rev=w.scope_grant_rev AND g.conversation_id=w.origin_conversation_id
        AND g.revoked_at IS NULL AND g.expires_at>now()));
CREATE TABLE finance_followup (
    owner_id text NOT NULL,
    work_id uuid NOT NULL,
    scope jsonb NOT NULL CHECK (jsonb_typeof(scope)='object'),
    research_id uuid,
    research_rev integer CHECK (research_rev>0),
    rights_ref uuid NOT NULL,
    rights_version bigint NOT NULL CHECK (rights_version>0),
    started_at timestamptz NOT NULL DEFAULT now(),
    expires_at timestamptz NOT NULL CHECK (expires_at>started_at),
    next_due timestamptz NOT NULL,
    watermark timestamptz,
    condition_state jsonb NOT NULL DEFAULT '{}'::jsonb,
    transition bigint NOT NULL DEFAULT 0 CHECK (transition>=0),
    gap boolean NOT NULL DEFAULT false,
    ended_at timestamptz,
    PRIMARY KEY(owner_id,work_id),
    FOREIGN KEY(owner_id,work_id) REFERENCES delegated_work(owner_id,id),
    CHECK ((research_id IS NULL)=(research_rev IS NULL))
);
CREATE INDEX finance_followup_due ON finance_followup(next_due,owner_id) WHERE ended_at IS NULL;
CREATE INDEX finance_followup_research ON finance_followup(owner_id,research_id,research_rev) WHERE ended_at IS NULL;

-- A private Web notification is the durable receipt. Work IDs belong to its members, never its dedup key.
CREATE TABLE finance_delivery (
    owner_id text NOT NULL,
    conversation_id uuid NOT NULL,
    FOREIGN KEY(owner_id,conversation_id) REFERENCES conversation(owner_id,id),
    delivery_key text NOT NULL,
    message_id uuid NOT NULL REFERENCES delegated_work_message(id) DEFERRABLE INITIALLY DEFERRED,
    PRIMARY KEY(owner_id,conversation_id,delivery_key),
    UNIQUE(owner_id,message_id)
);
CREATE TABLE finance_event (
    owner_id text NOT NULL,
    work_id uuid NOT NULL,
    logical_event text NOT NULL,
    event_revision text NOT NULL,
    transition bigint NOT NULL CHECK (transition>=0),
    evidence jsonb NOT NULL,
    delivery_id uuid,
    recorded_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY(owner_id,work_id,logical_event,event_revision),
    FOREIGN KEY(owner_id,work_id) REFERENCES finance_followup(owner_id,work_id),
    FOREIGN KEY(owner_id,delivery_id) REFERENCES finance_delivery(owner_id,message_id)
);
CREATE INDEX finance_event_delivery ON finance_event(owner_id,delivery_id) WHERE delivery_id IS NOT NULL;
-- A private Web delegation must never fall through to an available paired inbox.
CREATE OR REPLACE VIEW channel_private_question AS
SELECT e.owner_id,e.turn_id,e.id AS question_event,NULL::uuid AS work_message_id,e.connection_id AS origin,a.application AS source
FROM channel_event e JOIN channel_open_question a ON a.id=e.id
JOIN channel_active_turn live ON live.id=e.turn_id AND live.owner_id=e.owner_id
JOIN conversation_tool_call t ON t.turn_id=e.turn_id AND t.tool='ask_owner' AND t.state='SUCCEEDED'
UNION ALL
SELECT w.owner_id,w.last_turn_id,NULL,d.id,b.connection_id,NULL
FROM work_authorized w JOIN channel_active_turn live ON live.id=w.last_turn_id AND live.owner_id=w.owner_id
JOIN delegated_work_message d ON d.work_id=w.id AND d.version=w.version AND d.kind='QUESTION'
JOIN conversation_tool_call t ON t.operation_id=d.id AND t.state='SUCCEEDED'
    AND (t.tool='ask_owner' OR (t.tool='wait_for_work_input' AND t.definition_version>=2))
LEFT JOIN channel_work_destination b ON b.work_id=w.id
WHERE w.destination_kind<>'OWNER_WEB' AND w.state='WAITING' AND w.question IS NOT NULL
    AND channel_reply_memory_current(w.last_turn_id)
    AND (b.work_id IS NULL OR EXISTS (SELECT FROM channel_current_work_destination c WHERE c.work_id=w.id));

CREATE OR REPLACE VIEW channel_work_target AS
SELECT w.id AS work_id,c.id AS connection_id,coalesce(e.thread_id,l.thread_id) AS thread_id,
       l.subject_id,c.version AS grant_version,e.id AS origin_event,w.owner_id,t.turn_id
FROM work_authorized w JOIN conversation_tool_call t ON t.operation_id=w.accepted_operation
JOIN channel_route c ON c.owner_id=w.owner_id AND c.enabled
JOIN channel_owner_link l ON l.connection_id=c.id AND l.subject_id IS NOT NULL
JOIN channel_thread h ON h.connection_id=c.id AND h.thread_id=l.thread_id AND h.kind='direct' AND h.available
LEFT JOIN channel_work_origin origin ON origin.work_id=w.id
LEFT JOIN channel_event e ON e.id=origin.event_id
WHERE w.destination_kind<>'OWNER_WEB'
  AND NOT EXISTS (SELECT FROM channel_owner_entry u WHERE u.turn_id=t.turn_id AND NOT u.allowed)
  AND (origin.event_id IS NULL OR (e.connection_id=c.id AND e.grant_version=c.version
       AND EXISTS(SELECT FROM channel_owner_request r WHERE r.id=e.id)))
  AND NOT EXISTS (
      SELECT FROM channel_event src
      WHERE (src.turn_id=t.turn_id OR src.private_turn_id=t.turn_id)
        AND src.connection_id<>c.id
  );
