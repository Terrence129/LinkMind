-- Check memory inventory receipts with the same evidence and applicability rules as other reads.
CREATE OR REPLACE FUNCTION conversation_memory_operation_current(operation uuid) RETURNS boolean
LANGUAGE plpgsql STABLE AS $$
DECLARE
    op record;
    part jsonb;
    first_date timestamptz;
    last_date timestamptz;
BEGIN
    SELECT t.tool,t.receipt,t.state,t.turn_id,t.memory_version,t.memory_target_period,
           c.owner_id,c.entry,c.id AS conversation_id,o.version AS current_version
      INTO op
      FROM conversation_tool_call t JOIN conversation_turn ct ON ct.id=t.turn_id
      JOIN conversation c ON c.id=ct.conversation_id
      LEFT JOIN memory_owner o ON o.owner_id=c.owner_id
      WHERE t.operation_id=operation;
    IF NOT FOUND THEN RETURN false; END IF;
    IF op.tool IN ('memory_import_status','memory_import_stop')
       AND op.memory_version IS DISTINCT FROM coalesce(op.current_version,0) THEN RETURN false; END IF;
    IF op.state='FAILED' AND left(op.tool,7)='memory_' AND op.receipt->>'status'='INVALID'
       AND (op.receipt-'status'-'instruction')='{}'::jsonb THEN RETURN true; END IF;
    IF EXISTS (SELECT FROM jsonb_array_elements(
        jsonb_build_array(op.receipt) || coalesce(op.receipt->'revisions','[]') || coalesce(op.receipt->'grants','[]')
    ) entry WHERE (entry->>'expiresAt')::timestamptz<=now()) THEN RETURN false; END IF;
    IF op.entry='WORKER' AND op.tool IN ('memory_get','memory_search') AND EXISTS (
        SELECT FROM jsonb_array_elements(op.receipt->'revisions') shared WHERE NOT EXISTS (
            SELECT FROM delegated_work w JOIN memory_grant g ON g.audience_id=w.id
            JOIN memory_revision r ON r.item_id=g.item_id AND r.revision=(shared->>'revision')::integer
            WHERE w.worker_id=op.conversation_id AND g.owner_id=op.owner_id AND g.purpose='work'
              AND NOT g.revoked AND (g.expires_at IS NULL OR g.expires_at>now())
              AND g.item_id=(shared->>'itemId')::uuid AND r.fields->>g.field_name=shared->>'statement'
              AND (g.revision=r.revision OR g.continuous AND g.revision<=r.revision)
              AND EXISTS (SELECT FROM memory_fragment f WHERE f.owner_id=g.owner_id AND f.source_id=g.source_id AND f.source_version=g.source_version)
              AND NOT EXISTS (SELECT FROM memory_source_exclusion h WHERE h.scope='PASSAGE' AND h.owner_id=g.owner_id AND h.source_id=g.source_id)
        )) THEN RETURN false; END IF;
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
    IF op.tool IN ('memory_save','memory_revise','memory_confirm') AND op.receipt ? 'itemId' THEN
        RETURN EXISTS (SELECT FROM memory_supported_revision r WHERE r.owner_id=op.owner_id
            AND r.item_id=(op.receipt->>'itemId')::uuid AND r.revision=(op.receipt->>'revision')::integer
            AND ((r.state='PENDING' AND r.base_revision=r.current_revision)
                 OR (r.state='PUBLISHED' AND r.current_revision=r.revision)));
    END IF;
    IF op.tool NOT IN ('memory_search','memory_get','memory_list') THEN
        RETURN op.memory_version IS NULL OR op.memory_version=coalesce(op.current_version,0);
    END IF;
    IF op.receipt ? 'dateChoices' AND op.memory_version IS DISTINCT FROM op.current_version THEN RETURN false; END IF;
    first_date := coalesce((op.memory_target_period->>'from')::timestamptz,now());
    last_date := coalesce((op.memory_target_period->>'until')::timestamptz,first_date+interval '1 second');
    IF op.memory_version IS NOT NULL THEN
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
                            AND NOT EXISTS (SELECT FROM memory_source_exclusion f WHERE f.scope='PASSAGE' AND f.owner_id=op.owner_id AND f.source_id=g.source_id))))
            THEN RETURN false; END IF;
        END LOOP;
    END IF;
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
              AND a.starts<last_date AND (a.ends IS NULL OR a.ends>first_date)
              AND e.source_id=(p->>'sourceId')::uuid AND e.quote=p->>'quote'
              AND memory_origin_passage_visible(op.owner_id,e.source_id,e.source_version,e.quote)
        ));
END $$;
