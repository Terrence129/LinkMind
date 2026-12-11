ALTER TABLE wechat_inbox ADD COLUMN owner_turn boolean NOT NULL DEFAULT false;

CREATE TABLE wechat_work_notice (
    id uuid PRIMARY KEY REFERENCES delegated_work_message(id),
    owner_id text NOT NULL,
    thread_id text NOT NULL,
    grant_version bigint NOT NULL,
    source_turn_id uuid NOT NULL REFERENCES conversation_turn(id),
    state text NOT NULL DEFAULT 'QUEUED',
    send_id text,
    server_id text,
    checked_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT now(),
    FOREIGN KEY (owner_id, thread_id) REFERENCES wechat_thread(owner_id, thread_id)
);

CREATE INDEX wechat_work_notice_pending ON wechat_work_notice(owner_id, created_at, id)
    WHERE state IN ('QUEUED', 'DISPATCHED', 'UNKNOWN');
