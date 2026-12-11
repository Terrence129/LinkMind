ALTER TABLE conversation DROP CONSTRAINT conversation_entry_check,
    ADD CHECK (entry IN ('CHAT', 'MAIN', 'WORKER', 'WECHAT'));
ALTER TABLE conversation_turn DROP CONSTRAINT conversation_turn_entry_check,
    ADD CHECK (entry IN ('CHAT', 'MAIN', 'WORKER', 'WECHAT'));

CREATE TABLE wechat_connection (
    owner_id text PRIMARY KEY,
    account_id text NOT NULL UNIQUE,
    own_username text NOT NULL,
    enabled boolean NOT NULL,
    version bigint NOT NULL,
    cursor bigint NOT NULL,
    provider text NOT NULL,
    model text NOT NULL
);

CREATE TABLE wechat_thread (
    owner_id text NOT NULL REFERENCES wechat_connection(owner_id),
    thread_id text NOT NULL,
    conversation_id uuid NOT NULL UNIQUE REFERENCES conversation(id),
    title text NOT NULL,
    kind text NOT NULL CHECK (kind IN ('direct', 'group')),
    guidance text NOT NULL DEFAULT '',
    PRIMARY KEY (owner_id, thread_id)
);

CREATE TABLE wechat_inbox (
    id uuid PRIMARY KEY,
    owner_id text NOT NULL,
    thread_id text NOT NULL,
    message_id text NOT NULL,
    sender_id text NOT NULL,
    turn_id uuid NOT NULL UNIQUE REFERENCES conversation_turn(id),
    grant_version bigint NOT NULL,
    text text NOT NULL,
    decision text,
    decision_text text,
    decision_at timestamptz,
    send_state text,
    send_id text,
    server_id text,
    reviewed boolean NOT NULL DEFAULT false,
    FOREIGN KEY (owner_id, thread_id) REFERENCES wechat_thread(owner_id, thread_id),
    UNIQUE (owner_id, message_id)
);
CREATE INDEX wechat_inbox_activity ON wechat_inbox (owner_id, thread_id, decision_at DESC);
CREATE INDEX wechat_inbox_send ON wechat_inbox (decision_at) WHERE send_state IN ('QUEUED', 'DISPATCHED', 'UNKNOWN');
