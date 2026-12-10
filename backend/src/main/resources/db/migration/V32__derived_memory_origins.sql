-- A foreground model can restate retrieved history under a different item.
-- Track the actual passage separately from positive evidence for the new item.
CREATE TABLE memory_context_passage (
    item_id uuid NOT NULL, revision integer NOT NULL,
    source_id uuid NOT NULL, source_version text NOT NULL, quote text NOT NULL, quote_hash bytea NOT NULL,
    PRIMARY KEY(item_id,revision,source_id,source_version,quote_hash)
);

CREATE OR REPLACE FUNCTION memory_social_identity_current(item uuid,rev integer) RETURNS boolean
LANGUAGE sql STABLE AS $$
    WITH RECURSIVE required(item_id,revision) AS (
        SELECT item,rev
        UNION
        SELECT d.context_item,d.context_revision FROM required p JOIN memory_social_context_dependency d
            ON d.item_id=p.item_id AND d.revision=p.revision
    )
    SELECT NOT EXISTS (
        SELECT FROM required q JOIN memory_context_passage p USING (item_id,revision)
        JOIN memory_item i ON i.id=q.item_id
        WHERE NOT EXISTS (SELECT FROM memory_fragment f
            WHERE f.owner_id=i.owner_id AND f.source_id=p.source_id AND f.source_version=p.source_version
              AND strpos(f.quote,p.quote)>0)
    ) AND NOT EXISTS (
        SELECT FROM required q JOIN memory_social_participant p USING(item_id,revision)
        LEFT JOIN memory_social_actor a ON a.id=p.actor_id
        WHERE p.actor_id IS NOT NULL AND p.mapping_version IS DISTINCT FROM a.mapping_version
    ) AND NOT EXISTS (
        SELECT FROM required q
        WHERE (q.item_id,q.revision)<>(item,rev) AND NOT EXISTS (
            SELECT FROM memory_item i JOIN memory_evidence e ON e.item_id=i.id
            JOIN memory_fragment f ON f.owner_id=i.owner_id AND f.source_id=e.source_id AND f.source_version=e.source_version
                AND strpos(f.quote,e.quote)>0
            WHERE i.id=q.item_id AND NOT i.forgotten AND e.revision=q.revision AND NOT e.confirmation
              AND NOT EXISTS (SELECT FROM memory_evidence c WHERE c.item_id=e.item_id AND c.revision=e.revision AND c.confirmation
                  AND NOT EXISTS (SELECT FROM memory_fragment cf WHERE cf.owner_id=i.owner_id AND cf.source_id=c.source_id
                      AND cf.source_version=c.source_version AND strpos(cf.quote,c.quote)>0))
        )
    )
$$;

CREATE FUNCTION memory_record_conversation_origins(principal text,item uuid,rev integer,messages jsonb,operations jsonb)
RETURNS void LANGUAGE sql AS $$
    WITH actual_operations AS MATERIALIZED (
        SELECT d.operation_id FROM conversation_memory_material d
        WHERE d.message_id IN (SELECT value::uuid FROM jsonb_array_elements_text(messages))
        UNION SELECT value::uuid FROM jsonb_array_elements_text(operations)
    ), supplied AS MATERIALIZED (
        SELECT op.receipt FROM actual_operations a JOIN conversation_tool_call op USING(operation_id)
        JOIN conversation_turn t ON t.id=op.turn_id JOIN conversation c ON c.id=t.conversation_id
        WHERE c.owner_id=principal AND op.state='SUCCEEDED' AND op.memory_version IS NOT NULL
    ), passages AS MATERIALIZED (
        SELECT h.* FROM supplied, LATERAL jsonb_array_elements(receipt->'history') h
    ), revisions AS (
        SELECT r.value FROM supplied, LATERAL jsonb_array_elements(receipt->'revisions') r
        UNION ALL SELECT r.value FROM supplied, LATERAL jsonb_array_elements(receipt->'pendingReview') r
        UNION ALL SELECT r.value FROM passages, LATERAL jsonb_array_elements(value->'laterApplicableRevisions') r
        UNION ALL SELECT receipt FROM supplied WHERE receipt ? 'itemId' AND receipt ? 'revision'
    ), revision_origins AS (
        INSERT INTO memory_social_context_dependency(item_id,revision,context_item,context_revision)
        SELECT item,rev,i.id,r.revision FROM revisions x
        JOIN memory_item i ON i.id=(x.value->>'itemId')::uuid AND i.owner_id=principal
        JOIN memory_revision r ON r.item_id=i.id AND r.revision=(x.value->>'revision')::integer
        WHERE (item,rev)<>(i.id,r.revision) ON CONFLICT DO NOTHING
    )
    INSERT INTO memory_context_passage(item_id,revision,source_id,source_version,quote,quote_hash)
    SELECT item,rev,(value->>'sourceId')::uuid,value->>'sourceVersion',value->>'quote',
           sha256(convert_to(value->>'quote','UTF8')) FROM passages
    WHERE value ?& ARRAY['sourceId','sourceVersion','quote'] ON CONFLICT DO NOTHING
$$;
