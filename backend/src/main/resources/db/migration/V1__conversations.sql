CREATE TABLE conversation (
    id uuid PRIMARY KEY,
    owner_id text NOT NULL,
    entry text NOT NULL CHECK (entry IN ('CHAT', 'MAIN')),
    title text NOT NULL,
    last_sequence bigint NOT NULL DEFAULT 0,
    updated_at timestamptz NOT NULL DEFAULT now()
);

CREATE UNIQUE INDEX conversation_private_main ON conversation (owner_id) WHERE entry = 'MAIN';
CREATE INDEX conversation_owner_history ON conversation (owner_id, updated_at DESC, id);

CREATE TABLE conversation_turn (
    id uuid PRIMARY KEY,
    conversation_id uuid NOT NULL REFERENCES conversation (id),
    entry text NOT NULL CHECK (entry IN ('CHAT', 'MAIN')),
    first_sequence bigint NOT NULL,
    provider text NOT NULL,
    model text NOT NULL,
    configuration jsonb NOT NULL,
    state text NOT NULL CHECK (state IN ('QUEUED', 'RUNNING', 'COMPLETED', 'FAILED', 'CANCELLED')),
    reason text,
    event_sequence bigint NOT NULL DEFAULT 0,
    call_sequence integer NOT NULL DEFAULT 0,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (conversation_id, first_sequence),
    UNIQUE (conversation_id, id)
);

CREATE UNIQUE INDEX conversation_running_turn ON conversation_turn (conversation_id) WHERE state = 'RUNNING';
CREATE INDEX conversation_queued_turn ON conversation_turn (created_at, id) WHERE state = 'QUEUED';

CREATE TABLE conversation_message (
    id uuid PRIMARY KEY,
    conversation_id uuid NOT NULL,
    turn_id uuid NOT NULL,
    sequence bigint NOT NULL,
    role text NOT NULL CHECK (role IN ('user', 'assistant')),
    client_message_id uuid,
    text text NOT NULL,
    model_step integer,
    FOREIGN KEY (conversation_id, turn_id) REFERENCES conversation_turn (conversation_id, id),
    CHECK ((role = 'user') = (client_message_id IS NOT NULL)),
    UNIQUE (conversation_id, sequence),
    UNIQUE (conversation_id, client_message_id)
);

CREATE INDEX conversation_message_turn ON conversation_message (turn_id, sequence);

CREATE TABLE conversation_event (
    turn_id uuid NOT NULL REFERENCES conversation_turn (id),
    sequence bigint NOT NULL,
    kind text NOT NULL,
    payload jsonb NOT NULL,
    PRIMARY KEY (turn_id, sequence)
);

CREATE TABLE conversation_model_call (
    turn_id uuid NOT NULL REFERENCES conversation_turn (id),
    sequence integer NOT NULL,
    purpose text NOT NULL CHECK (purpose IN ('INITIAL', 'FOLLOW_UP')),
    input_cutoff bigint NOT NULL,
    message_ids jsonb NOT NULL,
    assistant_message_id uuid NOT NULL REFERENCES conversation_message (id),
    started_at timestamptz NOT NULL DEFAULT now(),
    accepted_at timestamptz,
    finished_at timestamptz,
    reason text,
    usage jsonb,
    PRIMARY KEY (turn_id, sequence)
);
