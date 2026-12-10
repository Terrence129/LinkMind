-- Memory owns these logical references. Every mutation serializes on its owner's row.
CREATE TABLE memory_owner (
    owner_id text PRIMARY KEY,
    version bigint NOT NULL DEFAULT 0 CHECK (version >= 0)
);
CREATE TABLE memory_item (
    id uuid PRIMARY KEY,
    owner_id text NOT NULL,
    current_revision integer NOT NULL DEFAULT 0,
    forgotten boolean NOT NULL DEFAULT false,
    UNIQUE (owner_id, id)
);
CREATE TABLE memory_revision (
    item_id uuid NOT NULL,
    revision integer NOT NULL CHECK (revision > 0),
    base_revision integer NOT NULL,
    state text NOT NULL CHECK (state IN ('PUBLISHED','PENDING','SUPERSEDED')),
    statement text NOT NULL,
    fields jsonb NOT NULL DEFAULT '{}',
    valid_from timestamptz NOT NULL,
    valid_until timestamptz,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (item_id, revision),
    CHECK (valid_until IS NULL OR valid_from < valid_until)
);
CREATE TABLE memory_applicability (
    item_id uuid NOT NULL,
    revision integer NOT NULL,
    starts timestamptz NOT NULL,
    ends timestamptz,
    PRIMARY KEY (item_id, starts),
    CHECK (ends IS NULL OR starts < ends)
);
CREATE TABLE memory_evidence (
    item_id uuid NOT NULL,
    revision integer NOT NULL,
    source_id uuid NOT NULL,
    source_version text NOT NULL,
    quote text NOT NULL,
    PRIMARY KEY (item_id, revision, source_id, source_version, quote_hash),
    quote_hash text GENERATED ALWAYS AS (md5(quote)) STORED
);
CREATE INDEX memory_evidence_source ON memory_evidence(source_id);
CREATE TABLE memory_forget_scope (
    owner_id text NOT NULL,
    source_id uuid NOT NULL,
    source_version text NOT NULL,
    quote text NOT NULL,
    quote_hash text GENERATED ALWAYS AS (md5(quote)) STORED,
    PRIMARY KEY (owner_id, source_id, source_version, quote_hash)
);
CREATE TABLE memory_grant (
    id uuid PRIMARY KEY,
    owner_id text NOT NULL,
    item_id uuid NOT NULL,
    audience_id uuid NOT NULL,
    field_name text NOT NULL,
    revision integer NOT NULL,
    continuous boolean NOT NULL,
    source_id uuid NOT NULL,
    source_version text NOT NULL,
    revoked boolean NOT NULL DEFAULT false
);
CREATE INDEX memory_grant_lookup ON memory_grant(owner_id,audience_id,item_id) WHERE NOT revoked;
CREATE TABLE memory_receipt (
    owner_id text NOT NULL,
    operation_id uuid NOT NULL,
    fingerprint text NOT NULL,
    result jsonb NOT NULL,
    PRIMARY KEY (owner_id, operation_id)
);

-- Only firsthand private inputs are evidence. Resolve the authoritative conversation at every read.
CREATE VIEW memory_user_source AS
SELECT c.owner_id, m.id AS source_id, m.turn_id, m.conversation_id, t.created_at AS occurred_at,
       m.text AS original, md5(m.text) AS source_version
FROM conversation_message m
JOIN conversation_turn t ON t.id=m.turn_id
JOIN conversation_available c ON c.id=m.conversation_id
WHERE c.entry IN ('CHAT','MAIN') AND m.role='user' AND btrim(m.text)<>''
  AND m.model_step IS NOT NULL AND t.reason IS DISTINCT FROM 'FORK_SEED'
  AND m.required_tool_result IS NULL
  AND NOT EXISTS (SELECT FROM conversation_quote q WHERE q.message_id=m.id)
  AND NOT EXISTS (SELECT FROM delegated_work_message w WHERE w.id=m.client_message_id)
  AND NOT EXISTS (SELECT FROM delegated_work_input w WHERE w.message_id=m.id);

-- Punctuation and paragraph boundaries give passages stable locators without interpreting intent.
CREATE VIEW memory_fragment AS
SELECT s.owner_id,s.source_id,s.turn_id,s.source_version,s.occurred_at,f.ordinal,btrim(f.passage) AS quote
FROM memory_user_source s
CROSS JOIN LATERAL regexp_split_to_table(s.original, E'(?<=[。！？；.!?;])|[\r\n]+') WITH ORDINALITY AS f(passage,ordinal)
WHERE btrim(f.passage)<>''
  AND NOT EXISTS (SELECT FROM memory_forget_scope h WHERE h.owner_id=s.owner_id AND h.source_id=s.source_id
                  AND (h.source_version<>s.source_version OR strpos(f.passage,h.quote)>0 OR strpos(h.quote,f.passage)>0));

CREATE VIEW memory_supported_revision AS
SELECT r.*, i.owner_id, i.current_revision FROM memory_item i JOIN memory_revision r ON i.id=r.item_id
WHERE NOT i.forgotten AND EXISTS (
    SELECT FROM memory_evidence e JOIN memory_fragment f ON f.source_id=e.source_id AND f.source_version=e.source_version
    WHERE e.item_id=r.item_id AND e.revision=r.revision AND f.owner_id=i.owner_id AND strpos(f.quote,e.quote)>0
);

-- The Runtime can discard material after its source conversation becomes unavailable.
CREATE FUNCTION memory_invalidate_owner() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO memory_owner(owner_id,version) VALUES (NEW.owner_id,1)
      ON CONFLICT (owner_id) DO UPDATE SET version=memory_owner.version+1;
    RETURN NULL;
END $$;
CREATE TRIGGER memory_conversation_visibility AFTER UPDATE OF deleted_at,fixture_tools_version ON conversation
FOR EACH ROW WHEN (OLD.deleted_at IS DISTINCT FROM NEW.deleted_at OR OLD.fixture_tools_version<>NEW.fixture_tools_version)
EXECUTE FUNCTION memory_invalidate_owner();
