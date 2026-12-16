-- A confirmed directory contact has an identity even before a first message.
-- Only the owner's private reads use this projection. It is never a grant.
CREATE FUNCTION memory_linked_profiles(principal text)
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
               || jsonb_build_object('idType','UID','publicHandle',null)
               ORDER BY application,id) AS accounts
    FROM linked GROUP BY person
)
SELECT person,jsonb_build_object('id',person,'name',name,'kind','person','accounts',accounts,'basis',basis)
FROM grouped
$$;

-- Verify the actual accounts returned, including profiles with zero passages.
-- A different person's link must not invalidate unrelated reads.
CREATE FUNCTION memory_identity_receipt_current(principal text, receipt jsonb)
RETURNS boolean LANGUAGE plpgsql STABLE AS $$
BEGIN
    IF jsonb_path_exists(receipt,'$.profiles[*].basis') AND EXISTS (
        SELECT FROM jsonb_array_elements(receipt->'profiles') p
        LEFT JOIN memory_linked_profiles(principal) l ON l.entity_id=(p->>'id')::uuid
        WHERE p ? 'basis' AND (l.entity_id IS NULL OR NOT (p @> l.profile)
            OR p->'accounts' IS DISTINCT FROM l.profile->'accounts')
    ) THEN RETURN false; END IF;
    RETURN NOT EXISTS (
        SELECT FROM jsonb_array_elements(receipt->'history') h
        CROSS JOIN LATERAL (SELECT h->'collaboration' AS c) facts
        WHERE (c ? 'personId' AND NOT EXISTS (
            SELECT FROM memory_social_actor a WHERE a.owner_id=principal AND a.id=(c->>'actorId')::uuid
                AND a.person_id=(c->>'personId')::uuid AND a.person_name=c->>'confirmedName'
                AND coalesce(to_jsonb(memory_actor_aliases(principal,a.person_id)),'[]')=coalesce(c->'aliases','[]')))
           OR (c ? 'linkBasis' AND NOT EXISTS (
            SELECT FROM memory_private_links(principal) l WHERE l.actor=(c->>'actorId')::uuid
                AND l.basis=c->>'linkBasis' AND l.source_id=(c->>'linkSource')::uuid
                AND l.corroboration IS NOT DISTINCT FROM (c->>'corroboration')::uuid))
    );
END
$$;

CREATE FUNCTION memory_stale_identities(ids uuid[]) RETURNS TABLE(id uuid)
LANGUAGE sql STABLE AS $$
    SELECT t.operation_id FROM conversation_tool_call t
    JOIN conversation_turn ct ON ct.id=t.turn_id JOIN conversation c ON c.id=ct.conversation_id
    WHERE t.operation_id=ANY(ids) AND c.entry IN ('MAIN','CHAT')
      AND t.tool IN ('memory_search','memory_get','memory_list') AND t.state='SUCCEEDED'
      AND (t.receipt ? 'profiles' OR jsonb_path_exists(t.receipt,'$.history[*].collaboration'))
      AND NOT memory_identity_receipt_current(c.owner_id,t.receipt)
$$;

ALTER FUNCTION conversation_memory_operation_current(uuid) RENAME TO memory_operation_evidence_current;
CREATE FUNCTION conversation_memory_operation_current(operation uuid) RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT memory_operation_evidence_current(operation) AND NOT EXISTS (SELECT FROM memory_stale_identities(ARRAY[operation]))
$$;

ALTER FUNCTION memory_stale_operations(uuid[]) RENAME TO memory_stale_evidence;
CREATE FUNCTION memory_stale_operations(ids uuid[]) RETURNS TABLE(id uuid) LANGUAGE sql STABLE AS $$
    SELECT id FROM memory_stale_evidence(ids) UNION SELECT id FROM memory_stale_identities(ids)
$$;

-- Ranking and evidence now share a single ordered query.
DROP FUNCTION memory_nearest(text,public.vector,timestamptz,timestamptz);
