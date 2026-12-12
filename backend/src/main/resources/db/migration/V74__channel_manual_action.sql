-- A browser retry must never submit another copy. The source references and
-- transport receipt are sufficient for reconciliation, without storing the draft.
CREATE TABLE channel_manual_action (
    id uuid PRIMARY KEY,
    connection_id uuid NOT NULL REFERENCES channel_connection(id),
    source uuid NOT NULL,
    target uuid NOT NULL,
    composition jsonb NOT NULL,
    state text NOT NULL CHECK (state IN ('DISPATCHED','ACCEPTED','FAILED','UNKNOWN','CANCELLED')),
    send_id text,
    server_id text,
    evidence jsonb,
    created_at timestamptz NOT NULL DEFAULT now(),
    FOREIGN KEY(connection_id, source) REFERENCES channel_resource(connection_id, conversation_id),
    FOREIGN KEY(connection_id, target) REFERENCES channel_resource(connection_id, conversation_id)
);
