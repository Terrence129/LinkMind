-- Receipts can contain effective corrections attached to an otherwise still-visible history passage.
ALTER FUNCTION conversation_memory_operation_current(uuid) RENAME TO conversation_memory_pre_temporal_current;
CREATE FUNCTION conversation_memory_operation_current(operation uuid) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
DECLARE
    op record;
    period_start timestamptz;
    period_end timestamptz;
BEGIN
    IF NOT conversation_memory_pre_temporal_current(operation) THEN RETURN false; END IF;
    SELECT t.receipt,t.memory_target_period,t.memory_version,c.owner_id INTO op
      FROM conversation_tool_call t JOIN conversation_turn ct ON ct.id=t.turn_id
      JOIN conversation c ON c.id=ct.conversation_id
      WHERE t.operation_id=operation AND t.tool IN ('memory_search','memory_get');
    IF NOT FOUND THEN RETURN true; END IF;
    IF op.receipt ? 'dateChoices' AND op.memory_version IS DISTINCT FROM
        (SELECT version FROM memory_owner WHERE owner_id=op.owner_id) THEN RETURN false; END IF;
    period_start := coalesce((op.memory_target_period->>'from')::timestamptz,now());
    period_end := coalesce((op.memory_target_period->>'until')::timestamptz,period_start+interval '1 second');
    RETURN NOT EXISTS (
        SELECT FROM jsonb_array_elements(op.receipt->'history') h
        CROSS JOIN LATERAL jsonb_array_elements(h->'laterApplicableRevisions') p
        WHERE NOT EXISTS (
            SELECT FROM memory_supported_revision r
            JOIN memory_applicability a ON a.item_id=r.item_id AND a.revision=r.revision
            JOIN memory_evidence e ON e.item_id=r.item_id AND e.revision=r.revision
            JOIN memory_fragment f ON f.owner_id=r.owner_id AND f.source_id=e.source_id AND f.source_version=e.source_version
            JOIN memory_evidence original ON original.item_id=r.item_id AND original.revision=(p->>'historicalRevision')::integer
                AND original.source_id=(h->>'sourceId')::uuid AND original.source_version=h->>'sourceVersion'
                AND NOT original.confirmation AND strpos(h->>'quote',original.quote)>0
            WHERE r.owner_id=op.owner_id AND r.item_id=(p->>'itemId')::uuid AND r.revision=(p->>'revision')::integer
              AND r.state='PUBLISHED' AND r.statement=p->>'statement' AND a.starts=(p->>'validFrom')::timestamptz
              AND a.ends IS NOT DISTINCT FROM (p->>'validUntil')::timestamptz
              AND a.starts<period_end AND (a.ends IS NULL OR a.ends>period_start)
              AND e.source_id=(p->>'sourceId')::uuid AND e.quote=p->>'quote' AND strpos(f.quote,e.quote)>0
        ));
END $$;
