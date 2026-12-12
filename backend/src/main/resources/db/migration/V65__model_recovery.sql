-- One row per actual request, sharing a decision across transport retries.
ALTER TABLE conversation_model_call
    ADD COLUMN decision_number integer,
    ADD COLUMN retry_of integer CHECK (retry_of > 0 AND retry_of < sequence),
    ADD COLUMN retry_delay_ms integer CHECK (retry_delay_ms BETWEEN 1 AND 15000),
    ADD COLUMN failure_detail jsonb;
