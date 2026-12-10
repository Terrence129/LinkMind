-- A reply inherits exactly the operations used by the request that generated it.
-- This also preserves provenance across quotes, compaction and chat branches.
CREATE TABLE conversation_memory_material (
    message_id uuid NOT NULL,
    operation_id uuid NOT NULL,
    PRIMARY KEY(message_id, operation_id)
);
ALTER TABLE conversation_tool_call ADD COLUMN memory_target_period jsonb;

-- The query's original date range is retained. A query without an explicit
-- range must still hold today if its answer is reused on another day.
CREATE FUNCTION conversation_memory_operation_current(operation uuid) RETURNS boolean
LANGUAGE plpgsql STABLE AS $$
DECLARE
    op record;
    part jsonb;
    first_date timestamptz;
    last_date timestamptz;
BEGIN
    SELECT t.*, c.owner_id, c.entry, c.id AS conversation_id INTO op
      FROM conversation_tool_call t
      JOIN conversation_turn ct ON ct.id=t.turn_id
      JOIN conversation c ON c.id=ct.conversation_id
      WHERE t.operation_id=operation;
    IF NOT FOUND THEN RETURN false; END IF;
    IF op.memory_version IS NULL THEN RETURN true; END IF;
    IF op.tool NOT IN ('memory_search','memory_get') THEN
        -- Grants, pending writes and drafts require the original disclosure state.
        RETURN op.memory_version=coalesce((SELECT version FROM memory_owner WHERE owner_id=op.owner_id),0);
    END IF;
    first_date := coalesce((op.memory_target_period->>'from')::timestamptz, now());
    last_date := coalesce((op.memory_target_period->>'until')::timestamptz, first_date+interval '1 second');
    FOR part IN SELECT value FROM jsonb_array_elements(coalesce(op.receipt->'history','[]')) LOOP
        IF NOT EXISTS (SELECT FROM memory_fragment f WHERE f.owner_id=op.owner_id
            AND f.source_id=(part->>'sourceId')::uuid AND f.source_version=part->>'sourceVersion'
            AND strpos(f.quote,part->>'quote')>0) THEN RETURN false; END IF;
    END LOOP;
    FOR part IN SELECT value FROM jsonb_array_elements(
            coalesce(op.receipt->'revisions','[]') || coalesce(op.receipt->'pendingReview','[]')) LOOP
        IF NOT EXISTS (SELECT FROM memory_supported_revision r
            WHERE r.owner_id=op.owner_id AND r.item_id=(part->>'itemId')::uuid AND r.revision=(part->>'revision')::integer
              AND (NOT (part ? 'expectedRevision') OR r.current_revision=(part->>'expectedRevision')::integer)
              AND ((part->>'state'='PENDING' AND r.state='PENDING' AND r.base_revision=r.current_revision
                    AND r.valid_from<last_date AND (r.valid_until IS NULL OR r.valid_until>first_date))
                  OR (coalesce(part->>'state','PUBLISHED')='PUBLISHED' AND r.state='PUBLISHED'
                      AND EXISTS (SELECT FROM memory_applicability a WHERE a.item_id=r.item_id AND a.revision=r.revision
                          AND a.starts<last_date AND (a.ends IS NULL OR a.ends>first_date)
                          AND a.starts=(part->>'validFrom')::timestamptz
                          AND a.ends IS NOT DISTINCT FROM (part->>'validUntil')::timestamptz)))
              AND (NOT (part ? 'sourceId') OR EXISTS (SELECT FROM memory_fragment f
                      JOIN memory_evidence e ON f.source_id=e.source_id AND f.source_version=e.source_version
                      WHERE f.owner_id=op.owner_id AND e.item_id=r.item_id AND e.revision=r.revision
                        AND e.source_id=(part->>'sourceId')::uuid AND strpos(f.quote,part->>'quote')>0))
              AND (op.entry<>'WORKER' OR EXISTS (
                      SELECT FROM delegated_work w JOIN conversation_available main ON main.id=w.main_id
                      JOIN memory_grant g ON g.audience_id=w.id AND g.owner_id=op.owner_id
                      WHERE w.worker_id=op.conversation_id AND w.state='ACTIVE' AND w.grant_version=main.fixture_tools_version
                        AND NOT g.revoked AND g.item_id=r.item_id AND (g.revision=r.revision OR (g.continuous AND g.revision<=r.revision))
                        AND r.fields->>g.field_name=part->>'statement'
                        AND EXISTS (SELECT FROM memory_fragment f WHERE f.source_id=g.source_id AND f.source_version=g.source_version)
                        AND NOT EXISTS (SELECT FROM memory_forget_scope f WHERE f.owner_id=op.owner_id AND f.source_id=g.source_id))))
        THEN RETURN false; END IF;
    END LOOP;
    RETURN true;
END $$;
