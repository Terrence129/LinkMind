-- One durable review per completed source turn. The original text stays with its owner.
CREATE TABLE memory_dream_job (
    turn_id uuid PRIMARY KEY,
    owner_id text NOT NULL,
    queued_at timestamptz NOT NULL DEFAULT now(),
    available_at timestamptz NOT NULL DEFAULT now(),
    attempt integer NOT NULL DEFAULT 0,
    claim_id uuid,
    last_failure text,
    completed_at timestamptz,
    source_count integer,
    proposal_count integer,
    usage jsonb
);
CREATE INDEX memory_dream_ready ON memory_dream_job(owner_id, available_at, turn_id)
    WHERE completed_at IS NULL;
