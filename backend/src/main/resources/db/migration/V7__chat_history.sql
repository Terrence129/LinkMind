ALTER TABLE conversation
    ADD COLUMN archived boolean NOT NULL DEFAULT false,
    ADD COLUMN deleted_at timestamptz;

CREATE TABLE conversation_fork (
    child_id uuid PRIMARY KEY REFERENCES conversation(id),
    parent_id uuid NOT NULL REFERENCES conversation(id),
    source_message_id uuid NOT NULL REFERENCES conversation_message(id),
    cut_sequence bigint NOT NULL,
    operation_id uuid NOT NULL,
    fingerprint text NOT NULL,
    UNIQUE(parent_id, operation_id)
);

CREATE TABLE conversation_fork_guard (
    child_id uuid NOT NULL REFERENCES conversation(id),
    source_id uuid NOT NULL REFERENCES conversation(id),
    access_version bigint NOT NULL,
    PRIMARY KEY(child_id, source_id)
);

CREATE TABLE conversation_fork_fact (
    child_id uuid NOT NULL REFERENCES conversation(id),
    operation_id uuid NOT NULL REFERENCES conversation_tool_call(operation_id),
    PRIMARY KEY(child_id, operation_id)
);

CREATE TABLE conversation_quote (
    message_id uuid PRIMARY KEY REFERENCES conversation_message(id),
    source_id uuid NOT NULL REFERENCES conversation_message(id),
    revision text NOT NULL,
    selection_start integer NOT NULL,
    selection_end integer NOT NULL,
    text text NOT NULL
);

CREATE VIEW conversation_available AS
    SELECT c.* FROM conversation c
    WHERE c.deleted_at IS NULL AND NOT EXISTS (
        SELECT 1 FROM conversation_fork_guard g JOIN conversation source ON source.id = g.source_id
        WHERE g.child_id = c.id AND source.fixture_tools_version <> g.access_version
    );
