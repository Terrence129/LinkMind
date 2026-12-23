CREATE TABLE finance_document (
    owner_id text NOT NULL,
    id uuid NOT NULL,
    revision int NOT NULL CHECK(revision>0),
    source_family text NOT NULL,
    external_doc_id text NOT NULL,
    source_version text NOT NULL,
    issuer_id uuid NOT NULL,
    rights_ref uuid NOT NULL,
    rights_version bigint NOT NULL,
    policy_version text NOT NULL,
    mapping_version text NOT NULL,
    extractor_version text NOT NULL,
    fingerprint text,
    information_time jsonb NOT NULL,
    public_at timestamptz,
    provider_at timestamptz,
    system_at timestamptz,
    expires_at timestamptz NOT NULL,
    PRIMARY KEY(owner_id,id,revision),
    UNIQUE(owner_id,id,revision,mapping_version),
    UNIQUE(owner_id,source_family,external_doc_id,source_version,issuer_id,mapping_version,extractor_version,rights_ref),
    FOREIGN KEY(owner_id,rights_ref,rights_version) REFERENCES finance_rights(owner_id,id,rights_version)
);
CREATE INDEX finance_document_rights ON finance_document(owner_id,rights_ref,expires_at);
CREATE INDEX finance_document_digest ON finance_document(owner_id,fingerprint) WHERE fingerprint IS NOT NULL;

CREATE TABLE finance_fact (
    owner_id text NOT NULL,
    document_id uuid NOT NULL,
    revision int NOT NULL,
    fact_key text NOT NULL,
    mapping_version text NOT NULL,
    issuer_id uuid NOT NULL,
    security_id uuid,
    listing_id uuid,
    metric text NOT NULL,
    market text NOT NULL,
    period_end date NOT NULL,
    reporting_scope text NOT NULL,
    dimensions jsonb NOT NULL,
    locator text NOT NULL,
    raw_value text,
    value_numeric numeric,
    value_text text,
    unit text NOT NULL,
    currency text NOT NULL,
    scale numeric NOT NULL CHECK(scale>0 AND scale<'Infinity'::numeric),
    presence text NOT NULL CHECK(presence IN ('available','missing','unsupported','failed','denied','unknown')),
    qualifiers jsonb NOT NULL,
    PRIMARY KEY(owner_id,document_id,revision,fact_key),
    FOREIGN KEY(owner_id,document_id,revision,mapping_version)
        REFERENCES finance_document(owner_id,id,revision,mapping_version) ON DELETE CASCADE,
    CHECK((presence='available' AND num_nonnulls(value_numeric,value_text)=1)
        OR (presence<>'available' AND num_nonnulls(value_numeric,value_text)=0)),
    CHECK(value_numeric IS NULL OR abs(value_numeric)<'Infinity'::numeric)
);
CREATE INDEX finance_fact_lookup ON finance_fact(owner_id,issuer_id,metric,period_end DESC);
CREATE INDEX finance_fact_listing ON finance_fact(owner_id,listing_id,metric,period_end DESC) WHERE listing_id IS NOT NULL;

-- Events belong to a specific version. A correction affecting one column must not invalidate sibling columns.
CREATE TABLE finance_document_event (
    owner_id text NOT NULL,
    document_id uuid NOT NULL,
    revision int NOT NULL,
    event_id uuid NOT NULL,
    event_seq bigint GENERATED ALWAYS AS IDENTITY,
    event_kind text NOT NULL CHECK(event_kind IN ('SUPPLEMENT','SUPERSEDE','WITHDRAW')),
    fact_key text,
    replacement jsonb,
    information_time jsonb NOT NULL,
    public_at timestamptz,
    provider_at timestamptz,
    system_at timestamptz,
    PRIMARY KEY(owner_id,event_id),
    FOREIGN KEY(owner_id,document_id,revision) REFERENCES finance_document(owner_id,id,revision) ON DELETE CASCADE,
    FOREIGN KEY(owner_id,document_id,revision,fact_key)
        REFERENCES finance_fact(owner_id,document_id,revision,fact_key) ON DELETE CASCADE
);
CREATE INDEX finance_document_events ON finance_document_event(owner_id,document_id,revision,event_seq);
CREATE INDEX finance_event_cursor ON finance_document_event(owner_id,event_seq);

CREATE TABLE finance_snapshot (
    owner_id text NOT NULL,
    id uuid NOT NULL,
    portfolio_version uuid,
    knowledge_cutoff timestamptz NOT NULL,
    captured_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    knowledge_view text NOT NULL CHECK(knowledge_view IN ('public','provider','system')),
    expires_at timestamptz NOT NULL,
    PRIMARY KEY(owner_id,id)
);
CREATE TABLE finance_snapshot_member (
    owner_id text NOT NULL,
    snapshot_id uuid NOT NULL,
    ordinal integer NOT NULL,
    document_id uuid NOT NULL,
    revision integer NOT NULL,
    fact_key text NOT NULL,
    mapping_version text NOT NULL,
    PRIMARY KEY(owner_id,snapshot_id,ordinal),
    FOREIGN KEY(owner_id,snapshot_id) REFERENCES finance_snapshot(owner_id,id) ON DELETE CASCADE,
    FOREIGN KEY(owner_id,document_id,revision,fact_key) REFERENCES finance_fact(owner_id,document_id,revision,fact_key)
);
CREATE INDEX finance_snapshot_dependencies ON finance_snapshot_member(owner_id,document_id,revision,fact_key);
CREATE TABLE finance_snapshot_right (
    owner_id text NOT NULL,
    snapshot_id uuid NOT NULL,
    ordinal integer NOT NULL,
    rights_ref uuid NOT NULL,
    PRIMARY KEY(owner_id,snapshot_id,ordinal),
    FOREIGN KEY(owner_id,snapshot_id) REFERENCES finance_snapshot(owner_id,id) ON DELETE CASCADE,
    FOREIGN KEY(owner_id,rights_ref) REFERENCES finance_rights(owner_id,id)
);
CREATE INDEX finance_snapshot_licenses ON finance_snapshot_right(owner_id,rights_ref);

-- A permanent revocation invalidates the entire snapshot. Dropping only one member changes the baseline.
CREATE FUNCTION finance_forget_source() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    DELETE FROM finance_snapshot s USING finance_snapshot_right r
        WHERE (r.owner_id,r.rights_ref)=(NEW.owner_id,NEW.id) AND (s.owner_id,s.id)=(r.owner_id,r.snapshot_id);
    DELETE FROM finance_document WHERE owner_id=NEW.owner_id AND rights_ref=NEW.id;
    DELETE FROM finance_relation WHERE owner_id=NEW.owner_id AND rights_ref=NEW.id;
    DELETE FROM finance_instrument_version WHERE owner_id=NEW.owner_id AND rights_ref=NEW.id;
    RETURN NEW;
END $$;
CREATE TRIGGER finance_source_revoked AFTER UPDATE OF revoked_at ON finance_rights
    FOR EACH ROW WHEN (OLD.revoked_at IS NULL AND NEW.revoked_at IS NOT NULL) EXECUTE FUNCTION finance_forget_source();

CREATE FUNCTION finance_revoke_connection() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE finance_rights SET revoked_at=clock_timestamp()
        WHERE owner_id=NEW.owner_id AND connection_id=NEW.id AND revoked_at IS NULL
        AND (connection_version<>NEW.version OR NEW.status<>'READY');
    RETURN NEW;
END $$;
CREATE TRIGGER finance_connection_changed AFTER UPDATE OF status,version ON app_connection
    FOR EACH ROW EXECUTE FUNCTION finance_revoke_connection();
