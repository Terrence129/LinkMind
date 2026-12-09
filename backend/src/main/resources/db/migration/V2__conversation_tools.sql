ALTER TABLE conversation
    ADD COLUMN fixture_tools_allowed boolean NOT NULL DEFAULT true,
    ADD COLUMN fixture_tools_version bigint NOT NULL DEFAULT 1 CHECK (fixture_tools_version > 0);

ALTER TABLE conversation_model_call
    ADD COLUMN tool_definitions jsonb NOT NULL DEFAULT '[]',
    ADD COLUMN tool_result_ids jsonb NOT NULL DEFAULT '[]',
    DROP CONSTRAINT conversation_model_call_purpose_check,
    ADD CHECK (purpose IN ('INITIAL', 'FOLLOW_UP', 'TOOL_CONTINUATION'));

CREATE TABLE conversation_tool_call (
    turn_id uuid NOT NULL,
    step integer NOT NULL,
    batch_index integer NOT NULL CHECK (batch_index >= 0),
    call_id text NOT NULL,
    tool text NOT NULL,
    definition_version integer,
    access_version bigint NOT NULL,
    argument_hash text NOT NULL,
    operation_id uuid NOT NULL UNIQUE,
    state text NOT NULL CHECK (state IN ('PROPOSED', 'DISPATCHED', 'SUCCEEDED', 'SKIPPED', 'FAILED', 'UNKNOWN')),
    reason text,
    receipt jsonb,
    proposed_at timestamptz NOT NULL DEFAULT now(),
    dispatched_at timestamptz,
    settled_at timestamptz,
    PRIMARY KEY (turn_id, call_id),
    UNIQUE (turn_id, step, batch_index),
    FOREIGN KEY (turn_id, step) REFERENCES conversation_model_call (turn_id, sequence)
);
