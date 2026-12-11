-- Revalidate receipt quotes from the specific source and version. Avoid joining an
-- owner's expanded fragments to every old revision on every chat status poll.
CREATE OR REPLACE FUNCTION conversation_memory_read_current(operation uuid) RETURNS boolean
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
        IF NOT memory_origin_passage_visible(op.owner_id,(part->>'sourceId')::uuid,
            part->>'sourceVersion',part->>'quote') THEN RETURN false; END IF;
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
              AND (NOT (part ? 'sourceId') OR EXISTS (
                    SELECT FROM memory_evidence e WHERE e.item_id=r.item_id AND e.revision=r.revision
                      AND e.source_id=(part->>'sourceId')::uuid
                      AND memory_origin_passage_visible(op.owner_id,e.source_id,e.source_version,part->>'quote')))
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

CREATE OR REPLACE FUNCTION conversation_memory_before_expiry(operation uuid) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
DECLARE
    op record;
BEGIN
    SELECT tc.tool, tc.receipt, tc.turn_id, c.owner_id INTO op
    FROM conversation_tool_call tc JOIN conversation_turn t ON t.id=tc.turn_id
    JOIN conversation c ON c.id=t.conversation_id WHERE tc.operation_id=operation;
    IF NOT FOUND THEN RETURN false; END IF;
    IF op.receipt ? 'eligiblePassages' AND op.receipt ? 'sourceId' THEN
        RETURN NOT EXISTS (
            SELECT FROM jsonb_array_elements_text(op.receipt->'eligiblePassages') AS p(quote)
            WHERE NOT EXISTS (SELECT FROM memory_fragment f WHERE f.owner_id=op.owner_id
                AND f.turn_id=op.turn_id AND f.source_id=(op.receipt->>'sourceId')::uuid
                AND f.source_version=op.receipt->>'sourceVersion' AND f.quote=p.quote));
    END IF;
    IF op.tool='memory_support' AND op.receipt ? 'sourceVersion' THEN
        RETURN EXISTS (SELECT FROM memory_supported_revision r JOIN memory_evidence e
            ON e.item_id=r.item_id AND e.revision=r.revision
            WHERE r.owner_id=op.owner_id
              AND memory_origin_passage_visible(op.owner_id,e.source_id,e.source_version,e.quote) AND r.item_id=(op.receipt->>'itemId')::uuid
              AND r.revision=(op.receipt->>'revision')::integer AND r.current_revision=r.revision
              AND e.source_id=(op.receipt->>'sourceId')::uuid AND e.source_version=op.receipt->>'sourceVersion');
    END IF;
    RETURN conversation_memory_write_current(operation);
END $$;

CREATE OR REPLACE FUNCTION conversation_memory_before_import_current(operation uuid) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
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
    IF coalesce(jsonb_array_length(op.receipt->'history'),0)=0 THEN RETURN true; END IF;
    period_start := coalesce((op.memory_target_period->>'from')::timestamptz,now());
    period_end := coalesce((op.memory_target_period->>'until')::timestamptz,period_start+interval '1 second');
    RETURN NOT EXISTS (
        SELECT FROM jsonb_array_elements(op.receipt->'history') h
        CROSS JOIN LATERAL jsonb_array_elements(h->'laterApplicableRevisions') p
        WHERE NOT EXISTS (
            SELECT FROM memory_supported_revision r
            JOIN memory_applicability a ON a.item_id=r.item_id AND a.revision=r.revision
            JOIN memory_evidence e ON e.item_id=r.item_id AND e.revision=r.revision
            JOIN memory_evidence original ON original.item_id=r.item_id AND original.revision=(p->>'historicalRevision')::integer
                AND original.source_id=(h->>'sourceId')::uuid AND original.source_version=h->>'sourceVersion'
                AND NOT original.confirmation AND strpos(h->>'quote',original.quote)>0
            WHERE r.owner_id=op.owner_id AND r.item_id=(p->>'itemId')::uuid AND r.revision=(p->>'revision')::integer
              AND r.state='PUBLISHED' AND r.statement=p->>'statement' AND a.starts=(p->>'validFrom')::timestamptz
              AND a.ends IS NOT DISTINCT FROM (p->>'validUntil')::timestamptz
              AND a.starts<period_end AND (a.ends IS NULL OR a.ends>period_start)
              AND e.source_id=(p->>'sourceId')::uuid AND e.quote=p->>'quote'
              AND memory_origin_passage_visible(op.owner_id,e.source_id,e.source_version,e.quote)
        ));
END $$;
