-- Append-only handoffs. The connection row serialises changes with all dispatch claims.
CREATE TABLE channel_control (
    resource uuid NOT NULL REFERENCES channel_resource(conversation_id),
    revision bigint NOT NULL,
    actor text NOT NULL,
    action text NOT NULL CHECK (action IN ('TAKE','EXTEND','RETURN','EXPIRE')),
    effective_at timestamptz NOT NULL,
    expires_at timestamptz,
    PRIMARY KEY(resource,revision)
);
CREATE INDEX channel_control_due ON channel_control(expires_at) WHERE expires_at IS NOT NULL;
ALTER TABLE channel_audio ADD COLUMN recorded_at timestamptz;
ALTER TABLE channel_manual_action ADD COLUMN payload_hash text;
CREATE INDEX channel_manual_target ON channel_manual_action(target,state);

-- A delayed completion is only as recent as the input that authorised it.
CREATE VIEW channel_dispatch_origin AS
 SELECT connection_id,coalesce(private_thread_id,thread_id) AS thread_id,id,received_at AS started,
        send_state AS state FROM channel_event
 UNION ALL
 SELECT n.connection_id,n.thread_id,n.id,least(t.created_at,n.created_at),n.state
 FROM channel_work_notice n LEFT JOIN conversation_turn t ON t.id=n.source_turn_id
 UNION ALL
 SELECT n.connection_id,h.thread_id,n.id,least(t.created_at,n.created_at),n.state
 FROM conversation_notice n JOIN channel_resource h ON h.connection_id=n.connection_id AND h.conversation_id=n.target
 LEFT JOIN conversation_turn t ON t.id=n.source_turn;

-- A local installation owns one native data directory at a time. Removal retains the archived connection.
CREATE TABLE wechat_installation (
    singleton boolean PRIMARY KEY DEFAULT true CHECK(singleton),
    owner_id text NOT NULL,
    directory uuid NOT NULL,
    account text NOT NULL,
    server_id text,
    state text NOT NULL,
    operation text,
    revision uuid NOT NULL
);
