-- A provisional head is separate from the last edition explicitly saved by its owner.
CREATE TABLE finance_research (
    owner_id text NOT NULL,
    id uuid NOT NULL,
    conversation_id uuid NOT NULL,
    FOREIGN KEY(owner_id,conversation_id) REFERENCES conversation(owner_id,id),
    subject text NOT NULL CHECK (length(subject) BETWEEN 1 AND 160),
    head_rev integer NOT NULL CHECK (head_rev > 0),
    saved_rev integer CHECK (saved_rev BETWEEN 1 AND head_rev),
    assistant_generation bigint NOT NULL,
    origin_grant_version bigint NOT NULL CHECK(origin_grant_version>0),
    draft_until timestamptz,
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (owner_id,id),
    CHECK ((draft_until IS NULL) = (saved_rev IS NOT DISTINCT FROM head_rev))
);
CREATE INDEX finance_research_recent ON finance_research(owner_id,conversation_id,updated_at DESC,id);
CREATE INDEX finance_research_expiry ON finance_research(draft_until) WHERE draft_until IS NOT NULL;

CREATE TABLE finance_revision (
    owner_id text NOT NULL,
    research_id uuid NOT NULL,
    revision integer NOT NULL CHECK (revision > 0),
    parent integer,
    operation_id uuid NOT NULL,
    message_id uuid NOT NULL,
    message_revision text NOT NULL CHECK (message_revision ~ '^[a-f0-9]{64}$'),
    author text NOT NULL CHECK (author IN ('assistant','user','system')),
    as_of timestamptz NOT NULL,
    knowledge_view text NOT NULL CHECK (knowledge_view IN ('public','provider','system')),
    method text NOT NULL,
    method_version integer NOT NULL CHECK (method_version > 0),
    model_provider text NOT NULL,
    model_name text NOT NULL,
    change_note text NOT NULL CHECK (length(change_note) BETWEEN 1 AND 512),
    claims jsonb NOT NULL CHECK (jsonb_typeof(claims)='array' AND jsonb_array_length(claims) BETWEEN 1 AND 64),
    changed_claim_ids jsonb NOT NULL CHECK (jsonb_typeof(changed_claim_ids)='array'),
    captured_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (owner_id,research_id,revision),
    UNIQUE (owner_id,operation_id),
    FOREIGN KEY (owner_id,research_id) REFERENCES finance_research(owner_id,id) ON DELETE CASCADE,
    FOREIGN KEY (owner_id,research_id,parent) REFERENCES finance_revision(owner_id,research_id,revision),
    CHECK ((parent IS NULL) = (revision = 1) AND parent=revision-1),
    CHECK (as_of <= captured_at)
);
ALTER TABLE finance_research ADD FOREIGN KEY (owner_id,id,head_rev)
    REFERENCES finance_revision(owner_id,research_id,revision) DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE finance_research ADD FOREIGN KEY (owner_id,id,saved_rev)
    REFERENCES finance_revision(owner_id,research_id,revision) DEFERRABLE INITIALLY DEFERRED;
CREATE INDEX finance_revision_time ON finance_revision(owner_id,research_id,captured_at DESC);
CREATE INDEX finance_revision_origin ON finance_revision(owner_id,message_id);

-- One row for each leaf, including every input of an approved calculation. Never copy the raw value.
CREATE TABLE finance_evidence (
    owner_id text NOT NULL,
    research_id uuid NOT NULL,
    revision integer NOT NULL,
    claim_id uuid NOT NULL,
    evidence_id integer NOT NULL CHECK (evidence_id >= 0),
    role text NOT NULL CHECK (role IN ('support','challenge','gap','input')),
    document_id uuid,
    document_rev integer CHECK (document_rev > 0),
    fact_key text,
    mapping_version text,
    rights_ref uuid,
    rights_version bigint,
    input_claim uuid,
    node_id text,
    PRIMARY KEY(owner_id,research_id,revision,claim_id,evidence_id),
    FOREIGN KEY(owner_id,research_id,revision) REFERENCES finance_revision(owner_id,research_id,revision) ON DELETE CASCADE,
    FOREIGN KEY(owner_id,rights_ref,rights_version) REFERENCES finance_rights(owner_id,id,rights_version),
    CHECK (num_nonnulls(document_id,document_rev,fact_key,mapping_version,rights_ref,rights_version) IN (0,6)),
    CHECK (num_nonnulls(document_id,input_claim)=CASE WHEN role='gap' THEN 0 ELSE 1 END),
    CHECK (node_id IS NULL OR document_id IS NOT NULL)
);
CREATE INDEX finance_evidence_fact ON finance_evidence(owner_id,document_id,document_rev,fact_key,mapping_version)
    WHERE document_id IS NOT NULL;
CREATE INDEX finance_evidence_grant ON finance_evidence(owner_id,rights_ref,rights_version) WHERE rights_ref IS NOT NULL;
CREATE INDEX finance_evidence_claim ON finance_evidence(owner_id,research_id,revision,input_claim) WHERE input_claim IS NOT NULL;

-- A dispatch is an attempt. Only conversation_model_call.accepted_at proves acceptance.
-- No raw request, prompt, supplier key, value, attachment or hash of restricted data is retained.
CREATE TABLE finance_model_dispatch (
    owner_id text NOT NULL,
    turn_id uuid NOT NULL,
    step integer NOT NULL,
    protocol text NOT NULL,
    message_count integer NOT NULL,
    image_count integer NOT NULL CHECK (image_count=0),
    fields jsonb NOT NULL CHECK (jsonb_typeof(fields)='array'),
    dispatched_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY(owner_id,turn_id,step),
    FOREIGN KEY(turn_id,step) REFERENCES conversation_model_call(turn_id,sequence) ON DELETE CASCADE
);

-- Same exclusion is used by recovery, transcript inheritance and the memory analyzer.
CREATE VIEW finance_guarded_turn AS
    SELECT op.turn_id FROM conversation_tool_call op
    WHERE op.tool IN ('save_research','read_research','financial_data','read_financial_evidence','portfolio_scenario')
       OR (op.tool='financial_analysis' AND op.definition_version>=2)
    UNION ALL
    SELECT m.turn_id FROM finance_private_binding b JOIN conversation_message m
        ON m.conversation_id=b.conversation_id AND m.id=b.message_id
    UNION ALL
    SELECT m.turn_id FROM conversation_result_selection s JOIN conversation_message m ON m.id=s.message_id
    UNION ALL
    SELECT turn_id FROM finance_model_dispatch;
CREATE INDEX finance_model_dispatch_turn ON finance_model_dispatch(turn_id);
