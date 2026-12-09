ALTER TABLE conversation_turn
    DROP CONSTRAINT conversation_turn_state_check,
    ADD CHECK (state IN ('QUEUED', 'RUNNING', 'COMPLETED', 'FAILED', 'CANCELLED', 'INTERRUPTED')),
    ADD COLUMN worker_id uuid,
    ADD COLUMN worker_until timestamptz,
    ADD COLUMN resumed_from uuid REFERENCES conversation_turn (id),
    ADD COLUMN recovery_operation uuid,
    ADD COLUMN events_pruned_through bigint NOT NULL DEFAULT 0,
    ADD COLUMN events_replay_until timestamptz;

CREATE UNIQUE INDEX conversation_resume_once ON conversation_turn (resumed_from) WHERE resumed_from IS NOT NULL;
CREATE UNIQUE INDEX conversation_recovery_operation ON conversation_turn (conversation_id, recovery_operation)
    WHERE recovery_operation IS NOT NULL;
CREATE INDEX conversation_worker_expiry ON conversation_turn (worker_until, id)
    WHERE worker_id IS NOT NULL OR state = 'RUNNING';
CREATE INDEX conversation_event_expiry ON conversation_turn (events_replay_until, id)
    WHERE events_pruned_through < event_sequence;

ALTER TABLE conversation_model_call
    ALTER COLUMN assistant_message_id DROP NOT NULL,
    DROP CONSTRAINT conversation_model_call_purpose_check,
    ADD CHECK (purpose IN ('INITIAL', 'FOLLOW_UP', 'TOOL_CONTINUATION', 'SUMMARY', 'RETRY')),
    ADD COLUMN estimated_cost numeric,
    ADD COLUMN estimated_input_tokens integer,
    ADD COLUMN context_summary_id uuid,
    ADD COLUMN source_message_ids jsonb NOT NULL DEFAULT '[]';

CREATE TABLE conversation_runtime_settings (
    owner_id text NOT NULL,
    provider text NOT NULL,
    model text NOT NULL,
    settings jsonb NOT NULL,
    PRIMARY KEY (owner_id, provider, model)
);

CREATE TABLE conversation_context_summary (
    id uuid PRIMARY KEY,
    conversation_id uuid NOT NULL REFERENCES conversation (id),
    turn_id uuid NOT NULL,
    call_sequence integer NOT NULL,
    source_message_ids jsonb NOT NULL,
    source_fingerprint text NOT NULL,
    first_sequence bigint NOT NULL,
    last_sequence bigint NOT NULL,
    access_version bigint NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    text text NOT NULL,
    FOREIGN KEY (turn_id, call_sequence) REFERENCES conversation_model_call (turn_id, sequence)
);
CREATE INDEX conversation_summary_history ON conversation_context_summary (conversation_id, last_sequence DESC, created_at DESC);
