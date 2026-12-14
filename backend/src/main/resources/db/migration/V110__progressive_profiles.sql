-- One revocable reference, never a change to a channel account or a grant.
ALTER TABLE memory_topic_member ADD COLUMN speaker_entity_id uuid;

-- Use a separate candidate key so an expired attribution cannot resolve to a live account by ID.
CREATE VIEW memory_profile_speaker AS
SELECT t.owner_id,t.item_id,t.revision,s.actor_id,s.source_name,
       coalesce(t.speaker_entity_id,md5('speaker/'||s.actor_id)::uuid) AS subject
FROM memory_topic_member t JOIN memory_revision b USING(item_id,revision)
JOIN memory_social_context s ON s.source_id=b.basis_source_id AND s.owner_id=t.owner_id
WHERE b.collaboration_basis='direct' AND NOT s.owner_speaker AND NOT s.assistant_speaker;

CREATE OR REPLACE FUNCTION memory_entity_members(principal text, items uuid[] DEFAULT NULL, target uuid DEFAULT NULL)
RETURNS TABLE(item_id uuid,revision integer,entity_id uuid,label text,kind text,role text,basis text,
              episode_id uuid,actor uuid,application text,account text,kinds text[])
LANGUAGE sql STABLE AS $$
WITH people AS (
    SELECT b.item_id,b.revision,s.actor_id,s.owner_speaker,s.assistant_speaker,'发言人' AS role
    FROM memory_social_context s JOIN memory_revision b ON b.basis_source_id=s.source_id
    WHERE s.owner_id=principal AND (items IS NULL OR b.item_id=ANY(items))
    UNION ALL
    SELECT p.item_id,p.revision,p.actor_id,false,false,p.role
    FROM memory_social_participant p JOIN memory_item i ON i.id=p.item_id
    WHERE i.owner_id=principal AND p.actor_id IS NOT NULL AND (items IS NULL OR p.item_id=ANY(items))
), links AS MATERIALIZED (
    SELECT actor,peer FROM memory_private_links(principal)
), identifications AS (
    -- An introduction connects a previously described subject to the speaker of THIS revision.
    -- Conflicting accounts never gain an identity link through a text reference.
    SELECT s.subject,coalesce(a.person_id,least(a.id,k.peer)) AS person
    FROM memory_profile_speaker s JOIN memory_supported_revision r USING(owner_id,item_id,revision)
    JOIN memory_applicability v USING(item_id,revision)
    JOIN memory_social_actor a ON a.id=s.actor_id AND a.owner_id=s.owner_id
    LEFT JOIN links k ON k.actor=a.id
    WHERE s.owner_id=principal AND r.state='PUBLISHED' AND v.starts<=now() AND (v.ends IS NULL OR v.ends>now())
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
           ELSE coalesce(a.person_name,a.source_name) END AS label,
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
JOIN memory_supported_revision r USING(item_id,revision)
JOIN memory_applicability a USING(item_id,revision)
JOIN memory_revision b USING(item_id,revision)
LEFT JOIN memory_topic_member t ON t.owner_id=principal AND t.item_id=c.item_id AND t.revision=c.revision
WHERE r.owner_id=principal AND r.state='PUBLISHED' AND a.starts<=now() AND (a.ends IS NULL OR a.ends>now())
$$;
