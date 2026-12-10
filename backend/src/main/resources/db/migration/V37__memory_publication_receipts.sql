ALTER TABLE memory_dream_job
    ADD COLUMN import_id uuid UNIQUE,
    ADD COLUMN import_source uuid,
    ADD COLUMN stopped_at timestamptz,
    ADD COLUMN failed_at timestamptz,
    ADD COLUMN page_failures integer NOT NULL DEFAULT 0;

CREATE TABLE memory_publication_result (
    turn_id uuid NOT NULL,
    operation_id uuid NOT NULL,
    source_id uuid,
    outcome text NOT NULL CHECK (outcome IN ('PUBLISHED','MERGED','PENDING','UNSAVED')),
    reason text,
    item_id uuid,
    revision integer,
    PRIMARY KEY (turn_id,operation_id)
);
