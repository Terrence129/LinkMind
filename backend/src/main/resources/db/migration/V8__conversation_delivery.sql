ALTER TABLE conversation_turn
    ADD COLUMN deferred boolean NOT NULL DEFAULT false,
    ADD COLUMN queue_position bigint,
    ADD COLUMN queue_version bigint NOT NULL DEFAULT 0,
    ADD COLUMN execution_sequence bigint,
    ADD COLUMN steer_through bigint NOT NULL DEFAULT 0;

ALTER TABLE conversation_message ADD COLUMN delivery_fingerprint text;
