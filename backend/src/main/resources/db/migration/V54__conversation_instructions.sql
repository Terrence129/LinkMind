-- A proposal has no authority until the owner binds the audience and the permitted payload.
CREATE TABLE conversation_notice (
    id uuid PRIMARY KEY,
    owner_id text NOT NULL REFERENCES wechat_connection(owner_id),
    main_id uuid NOT NULL REFERENCES conversation(id),
    source_turn uuid NOT NULL REFERENCES conversation_turn(id),
    source_message uuid NOT NULL REFERENCES conversation_message(id),
    work_id uuid REFERENCES delegated_work(id),
    watch_id uuid,
    target uuid NOT NULL REFERENCES wechat_thread(conversation_id),
    title text NOT NULL,
    account_id text NOT NULL,
    grant_version bigint NOT NULL,
    main_version bigint NOT NULL,
    mode text NOT NULL CHECK (mode IN ('SEND','EXACT','DRAFT','ASSESS')),
    material text NOT NULL,
    state text NOT NULL CHECK (state IN ('REVIEW','RUNNING','QUESTION','READY','DISPATCHED','UNKNOWN','ACCEPTED','FAILED','CANCELLED','DRAFT','ASSESS','SKIPPED')),
    version bigint NOT NULL DEFAULT 1,
    target_turn uuid UNIQUE REFERENCES conversation_turn(id),
    reply_id uuid REFERENCES conversation_message(id),
    output text,
    send_id text, server_id text,
    checked_at timestamptz,
    returned_state text,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (source_message, target)
);
CREATE INDEX notice_main ON conversation_notice(main_id, created_at DESC);
CREATE INDEX notice_pending ON conversation_notice(state, checked_at);
CREATE TABLE notice_attempt (
    turn_id uuid PRIMARY KEY REFERENCES conversation_turn(id),
    notice_id uuid NOT NULL REFERENCES conversation_notice(id),
    version bigint NOT NULL,
    UNIQUE(notice_id,version)
);

CREATE TABLE work_alarm (
    id uuid PRIMARY KEY,
    work_id uuid NOT NULL REFERENCES delegated_work(id),
    due_at timestamptz NOT NULL,
    reason text NOT NULL,
    consumed boolean NOT NULL DEFAULT false
);
CREATE UNIQUE INDEX work_alarm_active ON work_alarm(work_id) WHERE NOT consumed;
CREATE INDEX work_alarm_due ON work_alarm(due_at) WHERE NOT consumed;
