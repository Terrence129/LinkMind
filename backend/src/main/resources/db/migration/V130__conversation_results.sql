-- The result head is movable. The original binding and the operation that earned it never move.
CREATE TABLE conversation_result (
    owner_id text NOT NULL,
    result_id uuid NOT NULL,
    conversation_id uuid NOT NULL,
    FOREIGN KEY(owner_id, conversation_id) REFERENCES conversation(owner_id, id),
    provider text NOT NULL,
    privacy_ref uuid,
    head_rev integer NOT NULL CHECK (head_rev > 0),
    ended_through integer NOT NULL DEFAULT 0,
    active_message uuid NOT NULL REFERENCES conversation_message(id),
    expires_at timestamptz NOT NULL,
    creation_operation uuid NOT NULL REFERENCES conversation_tool_call(operation_id),
    PRIMARY KEY(owner_id, result_id),
    UNIQUE(owner_id, creation_operation)
);
CREATE INDEX conversation_result_history ON conversation_result(owner_id, conversation_id);

CREATE TABLE conversation_result_binding (
    owner_id text NOT NULL,
    result_id uuid NOT NULL,
    turn_id uuid NOT NULL REFERENCES conversation_turn(id),
    message_id uuid NOT NULL REFERENCES conversation_message(id),
    message_revision text NOT NULL CHECK (message_revision ~ '^[a-f0-9]{64}$'),
    bound_rev integer NOT NULL CHECK (bound_rev > 0),
    rev integer NOT NULL CHECK (rev >= bound_rev),
    origin_message uuid NOT NULL REFERENCES conversation_web_input(message_id),
    origin_revision text NOT NULL,
    operation_id uuid NOT NULL REFERENCES conversation_tool_call(operation_id),
    PRIMARY KEY(owner_id, message_id, message_revision, result_id),
    UNIQUE(owner_id, turn_id, result_id),
    FOREIGN KEY(owner_id, result_id) REFERENCES conversation_result(owner_id, result_id)
);

-- No input values, credentials, private labels or projection bodies in the command journal.
CREATE TABLE conversation_result_command (
    owner_id text NOT NULL,
    result_id uuid NOT NULL,
    command_id uuid NOT NULL,
    turn_id uuid NOT NULL REFERENCES conversation_turn(id),
    fingerprint text NOT NULL,
    state text NOT NULL CHECK (state IN ('registered','running','succeeded','failed','superseded','unknown')),
    rev integer CHECK (rev > 0),
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY(owner_id, result_id, command_id),
    FOREIGN KEY(owner_id, result_id) REFERENCES conversation_result(owner_id, result_id),
    CHECK ((state='succeeded') = (rev IS NOT NULL))
);

CREATE TABLE conversation_result_selection (
    message_id uuid PRIMARY KEY REFERENCES conversation_message(id),
    owner_id text NOT NULL,
    result_id uuid NOT NULL,
    rev integer NOT NULL CHECK (rev > 0),
    dataset text, row_id text, column_id text,
    CHECK (num_nonnulls(dataset,row_id,column_id) IN (0,3)),
    FOREIGN KEY(owner_id, result_id) REFERENCES conversation_result(owner_id, result_id)
);
