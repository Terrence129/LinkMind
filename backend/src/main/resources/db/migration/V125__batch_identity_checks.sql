-- Check aliases once per owner/person and statement, even when many historical
-- receipts cite the same actor. Never reuse this result across dispatch checks.
CREATE OR REPLACE FUNCTION memory_stale_identities(ids uuid[]) RETURNS TABLE(id uuid)
LANGUAGE sql STABLE AS $$
WITH reads AS MATERIALIZED (
    SELECT t.operation_id AS id,c.owner_id,t.receipt
    FROM conversation_tool_call t JOIN conversation_turn ct ON ct.id=t.turn_id
    JOIN conversation c ON c.id=ct.conversation_id
    WHERE t.operation_id=ANY(ids) AND c.entry IN ('MAIN','CHAT')
      AND t.tool IN ('memory_search','memory_get','memory_list') AND t.state='SUCCEEDED'
      AND (t.receipt ? 'profiles' OR jsonb_path_exists(t.receipt,'$.history[*].collaboration'))
), mentions AS MATERIALIZED (
    SELECT r.id,r.owner_id,h->'collaboration' AS fact
    FROM reads r CROSS JOIN LATERAL jsonb_array_elements(r.receipt->'history') h
    WHERE h->'collaboration' ? 'personId'
), names AS MATERIALIZED (
    SELECT p.owner_id,p.person,coalesce(to_jsonb(memory_actor_aliases(p.owner_id,p.person)),'[]') AS aliases
    FROM (SELECT DISTINCT owner_id,(fact->>'personId')::uuid AS person FROM mentions) p
)
-- Full profiles and inferred links also require their account and source proofs.
SELECT id FROM reads
WHERE (jsonb_path_exists(receipt,'$.profiles[*].basis') OR jsonb_path_exists(receipt,'$.history[*].collaboration.linkBasis'))
  AND NOT memory_identity_receipt_current(owner_id,receipt)
UNION
SELECT m.id FROM mentions m WHERE NOT EXISTS (
    SELECT FROM memory_social_actor a JOIN names n ON n.owner_id=a.owner_id AND n.person=a.person_id
    WHERE a.owner_id=m.owner_id AND a.id=(fact->>'actorId')::uuid AND a.person_id=(fact->>'personId')::uuid
      AND a.person_name=fact->>'confirmedName' AND n.aliases=coalesce(fact->'aliases','[]')
)
$$;
