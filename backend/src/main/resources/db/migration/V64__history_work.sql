-- A user-selected destination is a preference, never proof of account control or a send grant.
CREATE TABLE delivery_preference (
    owner_id text PRIMARY KEY,
    email text NOT NULL CHECK (length(email)<=254),
    revision uuid NOT NULL DEFAULT gen_random_uuid()
);
CREATE VIEW stale_delivery_preference AS
SELECT tc.operation_id,tc.turn_id FROM conversation_tool_call tc
JOIN conversation_turn t ON t.id=tc.turn_id JOIN conversation c ON c.id=t.conversation_id
LEFT JOIN delivery_preference p ON p.owner_id=c.owner_id
WHERE tc.tool='get_delivery_preference' AND tc.state='SUCCEEDED'
      AND (p.revision IS NULL OR p.revision::text IS DISTINCT FROM tc.receipt->>'revision');
CREATE INDEX delivery_preference_read ON conversation_tool_call(turn_id) WHERE tool='get_delivery_preference';

-- One bounded read for an existing delegated work item. No channel subscription.
CREATE TABLE channel_history_work (
    work_id uuid PRIMARY KEY REFERENCES delegated_work(id),
    connection_id uuid NOT NULL REFERENCES channel_connection(id),
    version bigint NOT NULL,
    resource_id uuid NOT NULL REFERENCES channel_resource(conversation_id),
    from_time timestamptz NOT NULL,
    until_time timestamptz NOT NULL CHECK (until_time > from_time)
);
CREATE TABLE channel_history_batch (
    work_id uuid NOT NULL REFERENCES channel_history_work(work_id),
    sequence integer NOT NULL CHECK (sequence > 0),
    operation_id uuid UNIQUE NOT NULL REFERENCES channel_read(operation_id),
    next_cursor text,
    partial boolean NOT NULL,
    reviewed integer NOT NULL,
    note text,
    PRIMARY KEY(work_id,sequence)
);
CREATE UNIQUE INDEX history_single_open ON channel_history_batch(work_id) WHERE note IS NULL;

-- A worker may outlive its initiating private turn. Its approval and reply still
-- depend on the original owner entry and every batch, including previous turns.
CREATE VIEW channel_history_invalid AS
SELECT w.worker_id FROM channel_history_work h
JOIN delegated_work w ON w.id=h.work_id
JOIN conversation_tool_call a ON a.operation_id=w.accepted_operation
JOIN channel_connection c ON c.id=h.connection_id
JOIN channel_resource r ON r.conversation_id=h.resource_id
WHERE NOT c.selected OR NOT c.enabled OR c.version<>h.version OR c.id<>r.connection_id
   OR NOT (c.archive_read OR r.history_allowed)
   OR EXISTS (SELECT FROM stale_delivery_preference p WHERE p.turn_id=a.turn_id)
   OR EXISTS (SELECT FROM channel_owner_entry e WHERE e.turn_id=a.turn_id AND NOT e.allowed)
   OR EXISTS (SELECT FROM channel_stale_read s JOIN conversation_turn t ON t.id=s.turn_id
              WHERE t.conversation_id=w.worker_id OR t.id=a.turn_id);

CREATE OR REPLACE FUNCTION channel_reply_memory_current(turn uuid) RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT channel_reply_operations_current(turn)
      AND NOT EXISTS (SELECT FROM channel_owner_entry u WHERE u.turn_id=turn AND NOT u.allowed)
      AND NOT EXISTS (SELECT FROM stale_delivery_preference p WHERE p.turn_id=turn)
      AND NOT EXISTS (SELECT FROM channel_stale_read r WHERE r.turn_id=turn)
      AND NOT EXISTS (SELECT FROM conversation_turn t JOIN channel_history_invalid h ON h.worker_id=t.conversation_id
                      WHERE t.id=turn)
      AND NOT EXISTS (SELECT FROM conversation_message m WHERE m.turn_id=turn AND m.role='assistant'
                       AND NOT memory_background_current(m.id))
$$;
