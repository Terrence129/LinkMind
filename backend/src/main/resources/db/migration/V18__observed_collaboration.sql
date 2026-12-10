-- A feed is one owner-authorized account and channel. The connector supplies the speaker,
-- external message key and occurrence time; none of these can be supplied by model tools.
CREATE TABLE memory_social_feed (
    id uuid PRIMARY KEY,
    owner_id text NOT NULL,
    application text NOT NULL,
    account_key text NOT NULL,
    channel_key text NOT NULL,
    matter_id uuid NOT NULL,
    matter_label text NOT NULL,
    model_turn uuid NOT NULL,
    active boolean NOT NULL DEFAULT true,
    UNIQUE(owner_id,application,account_key,channel_key)
);
CREATE TABLE memory_social_actor (
    id uuid PRIMARY KEY,
    owner_id text NOT NULL,
    application text NOT NULL,
    account_key text NOT NULL,
    speaker_key text NOT NULL,
    source_name text NOT NULL,
    person_id uuid,
    person_name text,
    mapping_version bigint NOT NULL DEFAULT 0,
    UNIQUE(owner_id,application,account_key,speaker_key)
);
CREATE TABLE memory_social_event (
    id uuid PRIMARY KEY,
    feed_id uuid NOT NULL,
    external_message text NOT NULL,
    actor_id uuid NOT NULL,
    occurred_at timestamptz NOT NULL,
    body text NOT NULL,
    origin_id uuid,
    UNIQUE(feed_id,external_message)
);
CREATE TABLE memory_social_item (
    item_id uuid PRIMARY KEY,
    owner_id text NOT NULL,
    matter_id uuid NOT NULL
);
CREATE VIEW memory_social_context AS
    SELECT f.owner_id,e.id AS source_id,e.id AS turn_id,e.occurred_at,e.body,
           md5(jsonb_build_array(e.body,a.mapping_version,e.origin_id)::text) AS source_version,
           f.matter_id,f.matter_label,f.application,a.id AS actor_id,a.source_name,
           a.person_id,a.person_name,e.origin_id,
           coalesce(e.origin_id,e.id) AS original_basis
    FROM memory_social_event e JOIN memory_social_feed f ON f.id=e.feed_id AND f.active
    JOIN memory_social_actor a ON a.id=e.actor_id AND a.owner_id=f.owner_id;

CREATE OR REPLACE VIEW memory_fragment AS
    SELECT f.* FROM memory_fragment_before_revocation f WHERE NOT EXISTS (
        SELECT FROM memory_revoked_source x WHERE x.owner_id=f.owner_id AND x.source_id=f.source_id)
    UNION ALL
    SELECT s.owner_id,s.source_id,s.turn_id,s.source_version,s.occurred_at,f.ordinal,btrim(f.passage) AS quote
    FROM memory_social_context s CROSS JOIN LATERAL
       regexp_split_to_table(s.body,E'(?<=[。！？；.!?;])|[\r\n]+') WITH ORDINALITY AS f(passage,ordinal)
    WHERE btrim(f.passage)<>'' AND NOT EXISTS (
        SELECT FROM memory_revoked_source r WHERE r.owner_id=s.owner_id AND r.source_id IN(s.source_id,s.original_basis))
      AND NOT EXISTS (SELECT FROM memory_forget_scope h WHERE h.owner_id=s.owner_id
            AND h.source_id IN(s.source_id,s.original_basis)
            AND (h.source_version<>s.source_version OR strpos(f.passage,h.quote)>0 OR strpos(h.quote,f.passage)>0))
      AND (s.origin_id IS NULL OR EXISTS (
          SELECT FROM memory_social_context origin WHERE origin.source_id=s.origin_id AND origin.owner_id=s.owner_id));
