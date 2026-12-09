ALTER TABLE conversation DROP CONSTRAINT conversation_entry_check,
    ADD CHECK (entry IN ('CHAT', 'MAIN', 'WORKER'));
ALTER TABLE conversation_turn DROP CONSTRAINT conversation_turn_entry_check,
    ADD CHECK (entry IN ('CHAT', 'MAIN', 'WORKER'));

CREATE TABLE delegated_work (
    id uuid PRIMARY KEY,
    main_id uuid NOT NULL REFERENCES conversation(id),
    worker_id uuid NOT NULL UNIQUE REFERENCES conversation(id),
    accepted_operation uuid NOT NULL UNIQUE REFERENCES conversation_tool_call(operation_id),
    origin_message_id uuid NOT NULL REFERENCES conversation_message(id),
    title text NOT NULL,
    goal text NOT NULL,
    grant_version bigint NOT NULL,
    version bigint NOT NULL DEFAULT 1,
    state text NOT NULL CHECK (state IN ('ACTIVE','WAITING','COMPLETED','WITHDRAWN')),
    question text,
    event_key text,
    last_turn_id uuid NOT NULL REFERENCES conversation_turn(id),
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX delegated_work_main ON delegated_work(main_id, updated_at DESC, id);

CREATE TABLE delegated_work_input (
    work_id uuid NOT NULL REFERENCES delegated_work(id),
    source text NOT NULL,
    source_id text NOT NULL,
    text text NOT NULL,
    accepted_version bigint NOT NULL,
    turn_id uuid REFERENCES conversation_turn(id),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (work_id, source, source_id)
);
CREATE INDEX delegated_work_pending ON delegated_work_input(work_id, created_at, source_id) WHERE turn_id IS NULL;

CREATE TABLE delegated_work_message (
    id uuid PRIMARY KEY,
    work_id uuid NOT NULL REFERENCES delegated_work(id),
    version bigint NOT NULL,
    kind text NOT NULL CHECK (kind IN ('QUESTION','RESULT','HAND_BACK','REPLY')),
    text text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (work_id, version)
);
