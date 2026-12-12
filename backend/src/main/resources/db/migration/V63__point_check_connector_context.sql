-- Preserve the evidence predicates from V21. Resolve only the source/version of
-- each candidate, so a nested receipt check never expands every owner's text.
CREATE FUNCTION memory_has_fragment(principal text, src uuid, ver text, passage text)
RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT EXISTS (
        SELECT FROM memory_fragment f WHERE f.owner_id=principal AND f.source_id=src
          AND f.source_version=ver AND strpos(f.quote,passage)>0
    )
$$;

CREATE OR REPLACE VIEW memory_supported_revision AS
SELECT r.item_id,r.revision,r.base_revision,r.state,r.statement,r.fields,r.valid_from,r.valid_until,
       r.created_at,i.owner_id,i.current_revision FROM memory_item i JOIN memory_revision r ON i.id=r.item_id
WHERE NOT i.forgotten AND memory_social_identity_current(r.item_id,r.revision)
AND EXISTS (
    SELECT FROM memory_evidence e WHERE e.item_id=r.item_id AND e.revision=r.revision
        AND NOT e.confirmation AND memory_has_fragment(i.owner_id,e.source_id,e.source_version,e.quote)
) AND NOT EXISTS (
    SELECT FROM memory_evidence e WHERE e.item_id=r.item_id AND e.revision=r.revision
        AND e.confirmation AND NOT memory_has_fragment(i.owner_id,e.source_id,e.source_version,e.quote)
);

-- Set equivalent of V50 for ordinary owner reads only. Keep grants, deadlines,
-- non-reads and missing operations on the canonical evaluator.
-- No validity decision outlives this statement's MVCC snapshot.
CREATE FUNCTION memory_stale_operations(ids uuid[]) RETURNS TABLE(id uuid)
LANGUAGE sql STABLE AS $$
WITH requested AS MATERIALIZED (SELECT DISTINCT unnest(ids) AS id),
reads AS MATERIALIZED (
    SELECT q.id,c.owner_id,t.receipt,
           coalesce((t.memory_target_period->>'from')::timestamptz,now()) AS lo,
           (t.memory_target_period->>'until')::timestamptz AS hi
    FROM requested q JOIN conversation_tool_call t ON t.operation_id=q.id
    JOIN conversation_turn ct ON ct.id=t.turn_id JOIN conversation c ON c.id=ct.conversation_id
    WHERE c.entry IN ('MAIN','CHAT') AND t.tool IN ('memory_search','memory_get','memory_list')
      AND t.state='SUCCEEDED' AND t.memory_version IS NOT NULL AND jsonb_typeof(t.receipt)='object'
      AND NOT (t.receipt ?| ARRAY['grants','dateChoices','eligiblePassages','expiresAt'])
      AND NOT jsonb_path_exists(t.receipt,'$.revisions[*].expiresAt')
), later AS MATERIALIZED (
    SELECT r.id,r.owner_id,r.lo,coalesce(r.hi,r.lo+interval '1 second') AS hi,
           (p->>'itemId')::uuid AS item_id,(p->>'revision')::integer AS revision,h,p
    FROM reads r CROSS JOIN LATERAL jsonb_array_elements(r.receipt->'history') h
    CROSS JOIN LATERAL jsonb_array_elements(h->'laterApplicableRevisions') p
), parts AS MATERIALIZED (
    SELECT r.id,r.owner_id,r.lo,coalesce(r.hi,r.lo+interval '1 second') AS hi,
           (p->>'itemId')::uuid AS item_id,(p->>'revision')::integer AS revision,p
    FROM reads r CROSS JOIN LATERAL jsonb_array_elements(
        coalesce(r.receipt->'revisions','[]') || coalesce(r.receipt->'pendingReview','[]')) p
), supported AS MATERIALIZED (
    SELECT s.owner_id,s.item_id,s.revision,s.current_revision,s.state,s.base_revision,s.valid_from,s.valid_until,s.statement
    FROM (SELECT owner_id,item_id,revision FROM parts UNION SELECT owner_id,item_id,revision FROM later) d
    JOIN memory_supported_revision s USING(owner_id,item_id,revision)
), passages AS MATERIALIZED (
    SELECT r.id,r.owner_id,(h->>'sourceId')::uuid AS src,h->>'sourceVersion' AS ver,h->>'quote' AS quote
    FROM reads r CROSS JOIN LATERAL jsonb_array_elements(r.receipt->'history') h
), origins AS MATERIALIZED (
    SELECT DISTINCT d.owner_id,d.item_id,d.revision,e.source_id AS src,e.source_version AS ver,p->>'quote' AS quote
    FROM parts d JOIN memory_evidence e USING(item_id,revision)
    WHERE p ? 'sourceId' AND e.source_id=(p->>'sourceId')::uuid
), visible AS MATERIALIZED (
    SELECT owner_id,src,ver,quote FROM (
        SELECT owner_id,src,ver,quote FROM passages UNION SELECT owner_id,src,ver,quote FROM origins
    ) p WHERE EXISTS (
        SELECT FROM memory_resolve_reference(p.owner_id,p.src,p.quote) x WHERE x.source_version=p.ver
    )
)
SELECT q.id FROM (SELECT id FROM requested EXCEPT SELECT id FROM reads) q
WHERE NOT conversation_memory_operation_current(q.id)
UNION
SELECT h.id FROM passages h WHERE NOT EXISTS (
    SELECT FROM visible i WHERE i.owner_id=h.owner_id AND i.src=h.src AND i.ver=h.ver AND i.quote=h.quote
)
UNION
SELECT d.id FROM later d WHERE NOT EXISTS (
    SELECT FROM supported r
    JOIN memory_applicability a ON a.item_id=r.item_id AND a.revision=r.revision
    JOIN memory_evidence e ON e.item_id=r.item_id AND e.revision=r.revision
    JOIN memory_evidence original ON original.item_id=r.item_id AND original.revision=(p->>'historicalRevision')::integer
        AND original.source_id=(h->>'sourceId')::uuid AND original.source_version=h->>'sourceVersion'
        AND NOT original.confirmation AND strpos(h->>'quote',original.quote)>0
    WHERE r.owner_id=d.owner_id AND r.item_id=d.item_id AND r.revision=d.revision
      AND r.state='PUBLISHED' AND r.statement=p->>'statement' AND a.starts=(p->>'validFrom')::timestamptz
      AND a.ends IS NOT DISTINCT FROM (p->>'validUntil')::timestamptz
      AND a.starts<hi AND (a.ends IS NULL OR a.ends>lo)
      AND e.source_id=(p->>'sourceId')::uuid AND e.quote=p->>'quote'
      AND memory_origin_passage_visible(d.owner_id,e.source_id,e.source_version,e.quote)
)
UNION
SELECT d.id FROM parts d WHERE NOT EXISTS (
    SELECT FROM supported r WHERE r.item_id=d.item_id AND r.revision=d.revision AND r.owner_id=d.owner_id
      AND (NOT (p ? 'expectedRevision') OR r.current_revision=(p->>'expectedRevision')::integer)
      AND ((p->>'state'='PENDING' AND r.state='PENDING' AND r.base_revision=r.current_revision
            AND r.valid_from<hi AND (r.valid_until IS NULL OR r.valid_until>lo))
        OR (coalesce(p->>'state','PUBLISHED')='PUBLISHED' AND r.state='PUBLISHED'
            AND EXISTS (SELECT FROM memory_applicability a WHERE a.item_id=r.item_id AND a.revision=r.revision
                AND a.starts<hi AND (a.ends IS NULL OR a.ends>lo)
                AND a.starts=(p->>'validFrom')::timestamptz
                AND a.ends IS NOT DISTINCT FROM (p->>'validUntil')::timestamptz)))
      AND (NOT (p ? 'sourceId') OR EXISTS (
          SELECT FROM origins e JOIN visible v USING(owner_id,src,ver,quote)
          WHERE e.owner_id=d.owner_id AND e.item_id=r.item_id AND e.revision=r.revision
            AND e.src=(p->>'sourceId')::uuid AND e.quote=p->>'quote'))
)
$$;
