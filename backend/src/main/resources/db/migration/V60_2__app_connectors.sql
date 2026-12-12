-- Capability snapshots are immutable within a connection version.
CREATE TABLE app_connection (
    id uuid PRIMARY KEY,
    owner_id text NOT NULL,
    name text NOT NULL,
    account text NOT NULL,
    endpoint text NOT NULL,
    auth text NOT NULL CHECK (auth IN ('OAUTH','TOKEN','NONE')),
    secret text,
    spec text,
    status text NOT NULL CHECK (status IN ('DRAFT','REVIEW','READY','INVALID','PAUSED','DISCONNECTED')),
    version bigint NOT NULL DEFAULT 1,
    tools text NOT NULL DEFAULT '[]',
    allowed text NOT NULL DEFAULT '[]',
    automatic text NOT NULL DEFAULT '[]',
    error text,
    UNIQUE(owner_id,id)
);
CREATE INDEX app_connection_active ON app_connection(owner_id,status);

-- One immutable proposal per model operation. Replayed decisions never dispatch it twice.
CREATE TABLE connector_operation (
    id uuid PRIMARY KEY REFERENCES conversation_tool_call(operation_id),
    owner_id text NOT NULL,
    conversation_id uuid NOT NULL REFERENCES conversation(id),
    source_turn uuid NOT NULL REFERENCES conversation_turn(id),
    cutoff bigint NOT NULL,
    connection_id uuid,
    revision bigint,
    kind text NOT NULL CHECK(kind IN ('CONNECT','CALL','WATCH')),
    payload text NOT NULL,
    state text NOT NULL DEFAULT 'PENDING',
    detail text NOT NULL DEFAULT '',
    result text,
    resume boolean NOT NULL DEFAULT false,
    created_at timestamptz NOT NULL DEFAULT now(),
    changed_at timestamptz NOT NULL DEFAULT now(),
    receipt_turn uuid REFERENCES conversation_turn(id),
    due_at timestamptz,
    last_hash text,
    tick bigint NOT NULL DEFAULT 0,
    FOREIGN KEY(owner_id,connection_id) REFERENCES app_connection(owner_id,id)
);
CREATE INDEX connector_log ON connector_operation(owner_id,created_at DESC);
CREATE INDEX connector_active ON connector_operation(owner_id,state,due_at) WHERE state IN ('PENDING','AUTOMATIC','DISPATCHED','ACTIVE','RETRYING');
CREATE INDEX connector_resume ON connector_operation(owner_id) WHERE resume;
CREATE INDEX connector_bound ON connector_operation(connection_id,revision);

-- A later receipt read carries exactly the same connection grant as the underlying operation.
CREATE TABLE connector_read (
    operation_id uuid PRIMARY KEY REFERENCES conversation_tool_call(operation_id),
    connection_id uuid NOT NULL REFERENCES app_connection(id),
    revision bigint NOT NULL
);
CREATE VIEW connector_stale_read AS
    SELECT r.operation_id FROM connector_read r JOIN app_connection c ON c.id=r.connection_id
    WHERE c.status <> 'READY' OR r.revision <> c.version;


-- Approvals, badge counts and dispatch all use the same snapshot. Only a receipt turn
-- created by ConnectorInbox itself can be ignored when detecting a newer instruction.
CREATE VIEW connector_current_operation AS
SELECT o.* FROM connector_operation o
JOIN conversation_turn t ON t.id=o.source_turn AND t.conversation_id=o.conversation_id
JOIN conversation_available c ON c.id=t.conversation_id AND c.owner_id=o.owner_id
JOIN conversation_tool_call tc ON tc.operation_id=o.id AND tc.turn_id=t.id
LEFT JOIN delegated_work w ON w.worker_id=c.id
LEFT JOIN conversation main ON main.id=w.main_id
WHERE t.state IN ('COMPLETED','RUNNING') AND tc.access_version=c.fixture_tools_version
  AND o.created_at>now()-interval '1 day'
  AND (w.id IS NULL OR (w.state IN ('ACTIVE','WAITING') AND main.owner_id=o.owner_id
       AND w.grant_version=main.fixture_tools_version))
  AND NOT EXISTS (SELECT FROM conversation_message m WHERE m.conversation_id=c.id
      AND m.role='user' AND m.sequence>o.cutoff AND NOT EXISTS (
          SELECT FROM connector_operation receipt WHERE receipt.id=m.client_message_id
          AND receipt.receipt_turn=m.turn_id AND receipt.conversation_id=c.id))
  AND NOT EXISTS (SELECT FROM conversation_tool_call used JOIN connector_stale_read r USING (operation_id)
      WHERE used.turn_id=t.id)
  AND NOT EXISTS (
      SELECT FROM conversation_model_call proposal
      JOIN conversation_message input ON input.conversation_id=c.id
          AND (proposal.message_ids ? input.id::text OR proposal.source_message_ids ? input.id::text)
      JOIN conversation_model_call previous ON previous.assistant_message_id=input.id
      JOIN LATERAL jsonb_array_elements_text(previous.tool_result_ids) AS used(id) ON true
      JOIN connector_stale_read stale ON stale.operation_id=used.id::uuid
      WHERE proposal.turn_id=t.id AND proposal.sequence=tc.step)
  AND channel_reply_memory_current(t.id);
