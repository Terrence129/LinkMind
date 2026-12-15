-- Coverage is a receipt, never authority to read a different source.
ALTER TABLE memory_job ADD COLUMN covered_by uuid, ADD COLUMN reviewed_version text;

-- A speaker exists independently of a free-text identity. Only an explicit identification joins them.
CREATE OR REPLACE VIEW memory_profile_speaker AS
SELECT t.owner_id,t.item_id,t.revision,s.actor_id,s.source_name,
       t.speaker_entity_id AS subject
FROM memory_topic_member t JOIN memory_revision b USING(item_id,revision)
JOIN memory_social_context s ON s.source_id=b.basis_source_id AND s.owner_id=t.owner_id
JOIN memory_social_event e ON e.id=s.source_id
WHERE t.speaker_entity_id IS NOT NULL AND NOT s.owner_speaker AND NOT s.assistant_speaker AND s.origin_id IS NULL
  AND e.channel_input->>'observation' IS NULL
  AND EXISTS (
    SELECT FROM memory_evidence p WHERE p.item_id=t.item_id AND p.revision=t.revision
      AND NOT p.confirmation AND p.source_id=s.source_id AND p.source_version=s.source_version
      AND memory_origin_passage_visible(t.owner_id,p.source_id,p.source_version,p.quote)
  );

-- Recompute roles from live, cited passages. A typed @ without channel metadata cannot link an account.
CREATE VIEW memory_profile_mention AS
WITH cited AS (
    SELECT item_id,revision,source_id,source_version,quote FROM memory_evidence WHERE NOT confirmation
    UNION ALL
    SELECT item_id,revision,source_id,source_version,quote FROM memory_context_passage WHERE cited
), mentions AS (
    SELECT c.item_id,c.revision,s.owner_id,s.source_id,m.value AS source_name,a.id AS actor_id,
           a.account_key,a.speaker_key,a.application,
           count(*) OVER (PARTITION BY c.item_id,c.revision,c.source_id,c.quote,m.value) AS matches
    FROM cited c JOIN memory_social_event e ON e.id=c.source_id AND e.channel_input->'mentions' IS NOT NULL
    JOIN memory_social_context s ON s.source_id=e.id AND s.source_version=c.source_version
    JOIN memory_social_feed f ON f.id=e.feed_id
    JOIN memory_item i ON i.id=c.item_id AND i.owner_id=s.owner_id
    CROSS JOIN LATERAL jsonb_each_text(nullif(e.channel_input->'mentions','null'::jsonb)) m
    JOIN memory_social_actor a ON a.owner_id=s.owner_id AND a.application=s.application
        AND a.account_key=f.account_key AND a.speaker_key=m.key
    WHERE m.value<>'' AND strpos(c.quote,'@'||m.value)>0
      AND memory_origin_passage_visible(s.owner_id,c.source_id,c.source_version,c.quote)
)
SELECT DISTINCT m.owner_id,m.item_id,m.revision,m.actor_id,m.source_name,
       EXISTS (SELECT FROM channel_owner_link l JOIN channel_route r ON r.id=l.connection_id
               WHERE l.owner_id=m.owner_id AND r.owner_id=m.owner_id AND r.application=m.application
                 AND r.account_id=m.account_key AND l.subject_id=m.speaker_key) AS is_owner,
       m.speaker_key=m.account_key AS is_assistant,'提及'::text AS role
FROM mentions m WHERE matches=1
UNION
SELECT s.owner_id,c.item_id,c.revision,s.actor_id,s.source_name,s.owner_speaker,s.assistant_speaker,'引文来源'
FROM memory_context_passage c JOIN memory_social_context s USING(source_id,source_version)
JOIN memory_item i ON i.id=c.item_id AND i.owner_id=s.owner_id
JOIN memory_revision b USING(item_id,revision)
WHERE c.cited AND b.basis_source_id IS DISTINCT FROM c.source_id
  AND memory_origin_passage_visible(s.owner_id,c.source_id,c.source_version,c.quote);

-- Check the evidence for each selected reference, never every unrelated revision.
CREATE OR REPLACE FUNCTION memory_entity_members(principal text, items uuid[] DEFAULT NULL, target uuid DEFAULT NULL)
RETURNS TABLE(item_id uuid,revision integer,entity_id uuid,label text,kind text,role text,basis text,
              episode_id uuid,actor uuid,application text,account text,kinds text[])
LANGUAGE sql STABLE AS $$
WITH people AS (
    SELECT b.item_id,b.revision,s.actor_id,s.owner_speaker,s.assistant_speaker,s.source_name,'发言人' AS role
    FROM memory_social_context s JOIN memory_revision b ON b.basis_source_id=s.source_id
    WHERE s.owner_id=principal AND (items IS NULL OR b.item_id=ANY(items))
    UNION ALL
    SELECT p.item_id,p.revision,p.actor_id,false,false,NULL,p.role
    FROM memory_social_participant p JOIN memory_item i ON i.id=p.item_id
    WHERE i.owner_id=principal AND p.actor_id IS NOT NULL AND (items IS NULL OR p.item_id=ANY(items))
    UNION ALL
    SELECT m.item_id,m.revision,m.actor_id,m.is_owner,m.is_assistant,m.source_name,m.role
    FROM memory_profile_mention m
    WHERE m.owner_id=principal AND (items IS NULL OR m.item_id=ANY(items))
      AND NOT EXISTS (SELECT FROM memory_social_participant p WHERE p.item_id=m.item_id
          AND p.revision=m.revision AND p.actor_id=m.actor_id)
), links AS MATERIALIZED (
    SELECT actor,peer FROM memory_private_links(principal)
), identifications AS (
    -- An introduction connects a previously described subject to the speaker of THIS revision.
    -- Conflicting accounts never gain an identity link through a text reference.
    SELECT s.subject,coalesce(a.person_id,least(a.id,k.peer)) AS person
    FROM memory_profile_speaker s
    JOIN LATERAL (
        SELECT 1 FROM memory_supported_revision r
        WHERE r.owner_id=s.owner_id AND r.item_id=s.item_id AND r.revision=s.revision AND r.state='PUBLISHED'
        LIMIT 1
    ) supported ON true
    JOIN memory_applicability v USING(item_id,revision)
    JOIN memory_social_actor a ON a.id=s.actor_id AND a.owner_id=s.owner_id
    LEFT JOIN links k ON k.actor=a.id
    WHERE s.owner_id=principal AND v.starts<=now() AND (v.ends IS NULL OR v.ends>now())
      AND EXISTS (SELECT FROM memory_entity_ref x WHERE x.owner_id=principal AND x.entity_id=s.subject)
), resolved AS MATERIALIZED (
    SELECT subject,(array_agg(person))[1] AS person FROM identifications
    GROUP BY subject HAVING count(DISTINCT person)=1
), accounts AS MATERIALIZED (
    SELECT p.item_id,p.revision,
      CASE WHEN p.owner_speaker THEN md5(principal||'/owner')::uuid
           WHEN p.assistant_speaker THEN md5(principal||'/assistant')::uuid
           ELSE coalesce(a.person_id,least(a.id,k.peer)) END AS entity_id,
      CASE WHEN p.owner_speaker THEN '本人' WHEN p.assistant_speaker THEN '助手'
           ELSE coalesce(a.person_name,nullif(p.source_name,a.speaker_key),a.source_name) END AS label,
      CASE WHEN p.owner_speaker THEN 'owner' WHEN p.assistant_speaker THEN 'assistant' ELSE 'person' END AS kind,
      p.role,a.id AS actor,a.application,a.speaker_key AS account
    FROM people p JOIN memory_social_actor a ON a.id=p.actor_id AND a.owner_id=principal
    LEFT JOIN links k ON k.actor=a.id
), candidates AS MATERIALIZED (
    SELECT a.*,ARRAY[a.kind] AS kinds,NULL::text AS basis FROM accounts a
    WHERE target IS NULL OR a.entity_id=target
    UNION ALL
    SELECT x.item_id,x.revision,coalesce(d.person,x.entity_id),x.label,x.kinds[1],x.role,NULL::uuid,NULL,NULL,x.kinds,x.basis
    FROM memory_entity_ref x LEFT JOIN resolved d ON d.subject=x.entity_id
    WHERE x.owner_id=principal AND (items IS NULL OR x.item_id=ANY(items))
      AND (target IS NULL OR x.entity_id=target OR x.entity_id IN (SELECT subject FROM resolved WHERE person=target))
      AND (target IS NULL OR coalesce(d.person,x.entity_id)=target)
      AND NOT EXISTS (SELECT FROM accounts a WHERE a.item_id=x.item_id AND a.revision=x.revision
                      AND a.entity_id=coalesce(d.person,x.entity_id) AND a.role=x.role)
)
SELECT c.item_id,c.revision,c.entity_id,c.label,c.kind,c.role,coalesce(b.collaboration_basis,c.basis),
       coalesce(t.episode_id,b.basis_source_id),c.actor,c.application,c.account,c.kinds
FROM candidates c
JOIN LATERAL (
    SELECT 1 FROM memory_supported_revision r
    WHERE r.owner_id=principal AND r.item_id=c.item_id AND r.revision=c.revision AND r.state='PUBLISHED'
    LIMIT 1
) supported ON true
JOIN memory_applicability a USING(item_id,revision)
JOIN memory_revision b USING(item_id,revision)
LEFT JOIN memory_topic_member t ON t.owner_id=principal AND t.item_id=c.item_id AND t.revision=c.revision
WHERE a.starts<=now() AND (a.ends IS NULL OR a.ends>now())
$$;
