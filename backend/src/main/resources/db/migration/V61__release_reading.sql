CREATE TABLE release_reading (
    owner_id text NOT NULL,
    version text NOT NULL,
    read_at timestamptz,
    dismissed_at timestamptz,
    PRIMARY KEY (owner_id, version)
);

-- Old messages and passively observed group traffic never confer a grant.
ALTER TABLE channel_event ADD COLUMN addressed boolean NOT NULL DEFAULT false;
