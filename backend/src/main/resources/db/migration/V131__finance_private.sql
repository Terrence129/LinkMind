-- Only confirmed imports with explicit retention and a current local-use grant have data rows.
-- One immutable revision per import. Replacing a source creates a new UUID.
CREATE TABLE finance_private_input (
    owner_id text NOT NULL,
    id uuid NOT NULL,
    revision integer NOT NULL CHECK (revision=1),
    conversation_id uuid NOT NULL,
    FOREIGN KEY(owner_id,conversation_id) REFERENCES conversation(owner_id,id),
    grant_version bigint NOT NULL CHECK (grant_version>0),
    kind text NOT NULL CHECK (kind IN ('portfolio','quote','fx','action','filing')),
    import_id uuid NOT NULL,
    confirm_id uuid NOT NULL,
    fingerprint text,
    rights_ref uuid NOT NULL,
    rights_version bigint NOT NULL CHECK (rights_version>0),
    privacy_epoch bigint NOT NULL DEFAULT 1 CHECK (privacy_epoch>0),
    allow_export boolean NOT NULL,
    as_of timestamptz,
    base_currency text,
    received_at timestamptz NOT NULL,
    confirmed_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL,
    revoked_at timestamptz,
    PRIMARY KEY(owner_id,id,revision),
    FOREIGN KEY(owner_id,rights_ref,rights_version) REFERENCES finance_rights(owner_id,id,rights_version),
    UNIQUE(owner_id,conversation_id,import_id),
    UNIQUE(owner_id,conversation_id,confirm_id),
    CHECK (import_id<>confirm_id AND received_at<=confirmed_at AND confirmed_at<expires_at),
    CHECK ((revoked_at IS NULL)=(fingerprint IS NOT NULL)),
    CHECK ((kind='filing')=(as_of IS NULL) AND as_of<=received_at),
    CHECK ((kind='portfolio')=(base_currency IS NOT NULL) AND base_currency ~ '^[A-Z]{3}$')
);
CREATE INDEX finance_private_expiry ON finance_private_input(expires_at) WHERE revoked_at IS NULL;
CREATE INDEX finance_private_rights ON finance_private_input(owner_id,rights_ref,rights_version);

-- Custody lots are stored in base units, never rounded. A security can have a signed quantity.
CREATE TABLE finance_portfolio_position (
    owner_id text NOT NULL,
    portfolio_version uuid NOT NULL,
    revision integer NOT NULL,
    ordinal integer NOT NULL CHECK (ordinal>0),
    position_id uuid NOT NULL,
    kind text NOT NULL CHECK (kind IN ('security','cash','liability')),
    instrument uuid,
    market text,
    quantity numeric,
    cash numeric,
    currency text NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    corporate_action_basis timestamptz,
    cost numeric CHECK (cost>=0),
    PRIMARY KEY(owner_id,portfolio_version,revision,position_id),
    UNIQUE(owner_id,portfolio_version,revision,ordinal),
    FOREIGN KEY(owner_id,portfolio_version,revision) REFERENCES finance_private_input(owner_id,id,revision),
    CHECK (CASE WHEN kind='security' THEN
        instrument IS NOT NULL AND market IS NOT NULL AND market ~ '^[A-Z0-9]{4}$'
        AND quantity IS NOT NULL AND quantity<>0 AND cash IS NULL AND corporate_action_basis IS NOT NULL
        ELSE instrument IS NULL AND market IS NULL AND quantity IS NULL AND cash IS NOT NULL AND cash>=0
        AND corporate_action_basis IS NULL AND cost IS NULL END)
);

-- Optional, versioned ledger and fund composition are read only alongside the approved custody snapshot.
CREATE TABLE finance_portfolio_supplement (
    owner_id text NOT NULL,
    portfolio_version uuid NOT NULL,
    revision integer NOT NULL,
    ledger jsonb NOT NULL CHECK (jsonb_typeof(ledger)='array'),
    funds jsonb NOT NULL CHECK (jsonb_typeof(funds)='array'),
    PRIMARY KEY(owner_id,portfolio_version,revision),
    FOREIGN KEY(owner_id,portfolio_version,revision) REFERENCES finance_private_input(owner_id,id,revision)
);

CREATE TABLE finance_private_observation (
    owner_id text NOT NULL,
    input_id uuid NOT NULL,
    revision integer NOT NULL,
    ordinal integer NOT NULL CHECK (ordinal>0),
    kind text NOT NULL CHECK (kind IN ('quote','fx','action')),
    instrument uuid,
    currency text NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    quote_currency text CHECK (quote_currency ~ '^[A-Z]{3}$' AND quote_currency<>currency),
    price numeric CHECK (price>=0),
    multiplier numeric CHECK (multiplier>0),
    corporate_action_basis timestamptz,
    rate numeric CHECK (rate>0),
    effective_at timestamptz,
    split_ratio numeric CHECK (split_ratio>0),
    cash_per_share numeric CHECK (cash_per_share>=0),
    source text NOT NULL,
    observed_at timestamptz NOT NULL,
    received_at timestamptz NOT NULL CHECK (received_at>=observed_at),
    zone text NOT NULL,
    session text NOT NULL,
    delay_status text NOT NULL CHECK (delay_status IN ('snapshot','delayed','unknown','closed','stale','suspended')),
    PRIMARY KEY(owner_id,input_id,revision,ordinal),
    FOREIGN KEY(owner_id,input_id,revision) REFERENCES finance_private_input(owner_id,id,revision),
    CHECK ((kind='fx')=(instrument IS NULL) AND
           num_nonnulls(price,multiplier,corporate_action_basis)=CASE WHEN kind='quote' THEN 3 ELSE 0 END AND
           num_nonnulls(quote_currency,rate)=CASE WHEN kind='fx' THEN 2 ELSE 0 END AND
           num_nonnulls(effective_at,split_ratio,cash_per_share)=CASE WHEN kind='action' THEN 3 ELSE 0 END)
);

-- Temporary material leaves only a random binding slot. Neither a private input id nor session credentials
-- are recoverable from a temporary slot. The message revision prevents queued edits inheriting authorization.
CREATE TABLE finance_private_binding (
    owner_id text NOT NULL,
    conversation_id uuid NOT NULL,
    FOREIGN KEY(owner_id,conversation_id) REFERENCES conversation(owner_id,id),
    message_id uuid NOT NULL,
    FOREIGN KEY(conversation_id,message_id) REFERENCES conversation_message(conversation_id,id),
    message_revision text NOT NULL,
    ordinal integer NOT NULL CHECK (ordinal>=0),
    slot uuid NOT NULL,
    input_id uuid,
    revision integer,
    PRIMARY KEY(owner_id,message_id,ordinal),
    UNIQUE(owner_id,message_id,slot),
    CHECK ((input_id IS NULL)=(revision IS NULL)),
    FOREIGN KEY(owner_id,input_id,revision) REFERENCES finance_private_input(owner_id,id,revision)
);
CREATE INDEX finance_private_slot ON finance_private_binding(owner_id,conversation_id,slot);

-- Business versions only. V moves the visible head and binds the revision in the same transaction.
-- A revision may be prepared before its binding. Never store temporary input contents here.
CREATE TABLE finance_result (
    owner_id text NOT NULL,
    result_id uuid NOT NULL,
    revision integer NOT NULL CHECK (revision>0),
    provider text NOT NULL CHECK (provider<>''),
    snapshot_id uuid,
    calc_version text NOT NULL CHECK (calc_version<>''),
    schema_version integer NOT NULL DEFAULT 1 CHECK (schema_version>0),
    payload jsonb NOT NULL CHECK (jsonb_typeof(payload)='object'),
    expires_at timestamptz NOT NULL,
    PRIMARY KEY(owner_id,result_id,revision)
);
CREATE INDEX finance_result_snapshot ON finance_result(owner_id,snapshot_id) WHERE snapshot_id IS NOT NULL;
CREATE INDEX finance_result_expiry ON finance_result(expires_at);
