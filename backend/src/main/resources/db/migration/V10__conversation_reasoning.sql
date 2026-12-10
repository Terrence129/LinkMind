ALTER TABLE delegated_work ADD COLUMN reasoning_effort text;

CREATE TABLE conversation_reasoning (
    turn_id uuid NOT NULL,
    call_sequence integer NOT NULL,
    block text NOT NULL,
    text text NOT NULL,
    outcome text,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (turn_id, call_sequence, block),
    FOREIGN KEY (turn_id, call_sequence) REFERENCES conversation_model_call(turn_id, sequence)
);
