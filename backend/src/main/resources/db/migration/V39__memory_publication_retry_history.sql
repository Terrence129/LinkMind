ALTER TABLE memory_dream_job
    ADD COLUMN retry_count integer NOT NULL DEFAULT 0,
    ADD COLUMN last_retry_reason text;
