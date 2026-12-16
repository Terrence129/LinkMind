-- Persisted receipts must match the new account shape. V120 receipts with
-- assumed ID types become stale on the existing exact account comparison.
-- Account labels and identifier types come from the channel adapter.
CREATE OR REPLACE FUNCTION memory_linked_profiles(principal text)
RETURNS TABLE(entity_id uuid, profile jsonb)
LANGUAGE sql STABLE AS $$
WITH linked AS MATERIALIZED (
    SELECT a.id,a.person_id AS person,a.person_name AS label,a.application,a.speaker_key,
           a.source_name,'confirmed' AS basis
    FROM memory_social_actor a
    WHERE a.owner_id=principal AND a.person_id IS NOT NULL
      AND (EXISTS (SELECT FROM channel_route c WHERE c.owner_id=a.owner_id AND c.application=a.application
                      AND c.account_id=a.account_key AND c.enabled AND c.unbound_at IS NULL)
           OR EXISTS (SELECT FROM memory_social_presence p WHERE p.owner_id=principal AND p.actor_id=a.id
                      AND NOT p.owner_speaker AND NOT p.assistant_speaker))
    UNION ALL
    SELECT a.id,least(a.id,l.peer),NULL,a.application,a.speaker_key,a.source_name,l.basis
    FROM memory_private_links(principal) l JOIN memory_social_actor a ON a.owner_id=principal AND a.id=l.actor
), grouped AS (
    SELECT person,coalesce(max(label),min(nullif(source_name,speaker_key)),min(speaker_key)) AS name,
           min(basis) AS basis,jsonb_agg(jsonb_strip_nulls(jsonb_build_object(
               'actorId',id,'application',application,'id',speaker_key,'name',nullif(source_name,speaker_key)))
               ORDER BY application,id) AS accounts
    FROM linked GROUP BY person
)
SELECT person,jsonb_build_object('id',person,'name',name,'kind','person','accounts',accounts,'basis',basis)
FROM grouped
$$;
