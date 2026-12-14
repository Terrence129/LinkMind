-- An existing archive or private message grant never authorizes profile visits.
ALTER TABLE channel_resource ADD COLUMN explore boolean NOT NULL DEFAULT false CHECK (NOT explore OR kind='direct');
CREATE OR REPLACE VIEW channel_thread AS
    SELECT h.* FROM channel_resource h JOIN channel_route c ON c.id=h.connection_id;

CREATE TABLE social_exploration (
    owner_id text PRIMARY KEY,
    revision bigint NOT NULL DEFAULT 1,
    mode text NOT NULL CHECK (mode IN ('ASK','INTERACTION','IDLE')),
    independent boolean,
    daily_limit integer NOT NULL CHECK (daily_limit BETWEEN 0 AND 24),
    daily_usd numeric NOT NULL CHECK (daily_usd BETWEEN 0 AND 10),
    next_at timestamptz NOT NULL DEFAULT now(),
    last_status text
);
-- Reserve before any billable request. A lost receipt keeps the reservation for that UTC day.
CREATE TABLE social_visit (
    id uuid PRIMARY KEY,
    owner_id text NOT NULL,
    resource uuid NOT NULL,
    started_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    revision bigint NOT NULL,
    version bigint NOT NULL,
    cost numeric NOT NULL CHECK (cost>=0),
    state text NOT NULL,
    source_count integer NOT NULL DEFAULT 0
);
CREATE INDEX social_visit_owner ON social_visit(owner_id,started_at);
CREATE INDEX social_visit_resource ON social_visit(resource,started_at DESC);
ALTER TABLE social_exploration ADD COLUMN changed_at timestamptz NOT NULL DEFAULT now();
