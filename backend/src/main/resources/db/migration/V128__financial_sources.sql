-- One grant is an immutable intersection of reviewed provider terms and the owner's authorization.
-- A replacement has a new reference, never a reactivation of an old grant.
CREATE TABLE finance_rights (
    owner_id text NOT NULL,
    id uuid NOT NULL,
    rights_version bigint NOT NULL CHECK (rights_version > 0),
    source_family text NOT NULL,
    protocol text NOT NULL CHECK (protocol IN ('LOCAL','REST','MCP')),
    market text NOT NULL,
    dataset text NOT NULL,
    region text NOT NULL,
    policy_version text NOT NULL,
    connection_id uuid,
    connection_version bigint,
    valid_from timestamptz NOT NULL,
    expires_at timestamptz NOT NULL,
    revoked_at timestamptz,
    policy jsonb NOT NULL CHECK (jsonb_typeof(policy) = 'object'),
    PRIMARY KEY(owner_id,id),
    UNIQUE(owner_id,id,rights_version),
    FOREIGN KEY(owner_id,connection_id) REFERENCES app_connection(owner_id,id),
    CHECK((connection_id IS NULL) = (connection_version IS NULL)),
    CHECK(valid_from < expires_at)
);
CREATE INDEX finance_rights_lookup ON finance_rights(owner_id,market,dataset,expires_at) WHERE revoked_at IS NULL;
CREATE INDEX finance_rights_connection ON finance_rights(owner_id,connection_id) WHERE revoked_at IS NULL;

CREATE VIEW finance_current_rights AS
SELECT r.* FROM finance_rights r
LEFT JOIN app_connection a ON (a.owner_id,a.id) = (r.owner_id,r.connection_id)
WHERE r.revoked_at IS NULL AND r.valid_from <= statement_timestamp() AND r.expires_at > statement_timestamp()
    AND (r.connection_id IS NULL OR (a.status = 'READY' AND a.version = r.connection_version));

-- Only the dedicated reader can handle restricted material. Never replay pre-policy connector bodies.
CREATE FUNCTION finance_restricted_endpoint(endpoint text) RETURNS boolean LANGUAGE sql IMMUTABLE STRICT AS $$
    SELECT lower(endpoint) ~ '^https://([a-z0-9-]+[.])*(fuyao[.]aicubes[.]cn|longbridge[.](com|cn)|longportapp[.]com|sec[.]gov|hkma[.]gov[.]hk|hkexnews[.]hk|hkex[.]com[.]hk|tushare[.]pro|futunn[.]com)[.]?(:[0-9]+)?(/|$)'
$$;
CREATE OR REPLACE VIEW connector_stale_read AS
SELECT r.operation_id FROM connector_read r JOIN app_connection c ON c.id=r.connection_id
WHERE c.status <> 'READY' OR r.revision <> c.version OR finance_restricted_endpoint(c.endpoint);

-- Quota reservations survive restarts. No identifiers sent to the provider are stored here.
CREATE TABLE finance_source_dispatch (
    owner_id text NOT NULL,
    operation_id uuid NOT NULL,
    request_no integer NOT NULL CHECK (request_no > 0),
    rights_ref uuid NOT NULL,
    quota_domain text NOT NULL,
    dispatched_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    finished_at timestamptz,
    retry_at timestamptz,
    cost_micros bigint NOT NULL CHECK (cost_micros >= 0),
    status text NOT NULL,
    PRIMARY KEY(owner_id,operation_id,request_no),
    FOREIGN KEY(owner_id,rights_ref) REFERENCES finance_rights(owner_id,id)
);
CREATE INDEX finance_source_rate ON finance_source_dispatch(quota_domain,dispatched_at DESC);
CREATE INDEX finance_source_retry ON finance_source_dispatch(quota_domain,retry_at) WHERE retry_at IS NOT NULL;

CREATE TABLE finance_instrument (
    owner_id text NOT NULL,
    id uuid NOT NULL,
    kind text NOT NULL CHECK (kind IN ('ISSUER','SECURITY','LISTING')),
    PRIMARY KEY(owner_id,id)
);
CREATE TABLE finance_instrument_version (
    owner_id text NOT NULL,
    instrument_id uuid NOT NULL,
    namespace text NOT NULL,
    external_id text NOT NULL,
    label text NOT NULL,
    asset_type text NOT NULL,
    market text NOT NULL,
    venue text NOT NULL,
    counter text,
    currency text NOT NULL,
    valid_from date NOT NULL,
    valid_to date,
    information_time jsonb NOT NULL,
    source_version text NOT NULL,
    locator text NOT NULL,
    rights_ref uuid NOT NULL,
    PRIMARY KEY(owner_id,instrument_id,namespace,valid_from,source_version,rights_ref),
    FOREIGN KEY(owner_id,instrument_id) REFERENCES finance_instrument(owner_id,id),
    FOREIGN KEY(owner_id,rights_ref) REFERENCES finance_rights(owner_id,id),
    CHECK(valid_to IS NULL OR valid_to > valid_from)
);
CREATE INDEX finance_symbol ON finance_instrument_version(owner_id,upper(external_id),market,valid_from);
CREATE INDEX finance_name ON finance_instrument_version(owner_id,upper(label),valid_from);
CREATE INDEX finance_identity_rights ON finance_instrument_version(owner_id,rights_ref);

CREATE TABLE finance_relation (
    owner_id text NOT NULL,
    from_id uuid NOT NULL,
    to_id uuid NOT NULL,
    kind text NOT NULL CHECK (kind IN ('CLASS_OF','LISTS','REPRESENTS')),
    ratio numeric,
    valid_from date NOT NULL,
    valid_to date,
    information_time jsonb NOT NULL,
    source_version text NOT NULL,
    locator text NOT NULL,
    rights_ref uuid NOT NULL,
    PRIMARY KEY(owner_id,from_id,to_id,kind,valid_from,source_version,rights_ref),
    FOREIGN KEY(owner_id,from_id) REFERENCES finance_instrument(owner_id,id),
    FOREIGN KEY(owner_id,to_id) REFERENCES finance_instrument(owner_id,id),
    FOREIGN KEY(owner_id,rights_ref) REFERENCES finance_rights(owner_id,id),
    CHECK(from_id <> to_id AND (valid_to IS NULL OR valid_to > valid_from)),
    CHECK(CASE WHEN kind='REPRESENTS' THEN ratio IS NOT NULL AND ratio > 0 AND ratio < 'Infinity'::numeric ELSE ratio IS NULL END)
);
CREATE INDEX finance_hierarchy ON finance_relation(owner_id,to_id,valid_from);
CREATE INDEX finance_relation_rights ON finance_relation(owner_id,rights_ref);
