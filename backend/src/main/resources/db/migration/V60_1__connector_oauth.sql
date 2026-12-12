-- Every authentication attempt has its own reference. A new login never inherits a previous grant.
CREATE TABLE connector_oauth (
    owner_id text NOT NULL,
    reference text NOT NULL,
    state_hash text NOT NULL UNIQUE,
    status text NOT NULL CHECK (status IN ('PENDING', 'EXCHANGING', 'ACTIVE')),
    sealed text NOT NULL,
    version bigint NOT NULL DEFAULT 0,
    expires_at timestamptz NOT NULL,
    PRIMARY KEY (owner_id, reference)
);
CREATE INDEX connector_oauth_expiry ON connector_oauth(expires_at) WHERE status <> 'ACTIVE';
