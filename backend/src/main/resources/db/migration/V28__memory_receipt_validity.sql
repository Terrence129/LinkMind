-- Static validation feedback contains no owner material. A later write in the same batch
-- must not invalidate the schema error and discard the lead-up to the successful operation.
ALTER FUNCTION conversation_memory_operation_current(uuid) RENAME TO conversation_memory_scoped_current;
CREATE FUNCTION conversation_memory_operation_current(operation uuid) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
DECLARE
    op record;
BEGIN
    SELECT t.tool,t.receipt,t.state,c.entry,c.id AS conversation,c.owner_id INTO op
      FROM conversation_tool_call t JOIN conversation_turn ct ON ct.id=t.turn_id
      JOIN conversation c ON c.id=ct.conversation_id WHERE t.operation_id=operation;
    IF NOT FOUND THEN RETURN false; END IF;
    IF op.state='FAILED' AND left(op.tool,7)='memory_' AND op.receipt->>'status'='INVALID'
        AND (op.receipt-'status'-'instruction')='{}'::jsonb THEN RETURN true; END IF;
    IF op.entry='WORKER' AND op.tool IN ('memory_get','memory_search') AND EXISTS (
        SELECT FROM jsonb_array_elements(op.receipt->'revisions') part WHERE NOT EXISTS (
            SELECT FROM delegated_work w JOIN memory_grant g ON g.audience_id=w.id
            JOIN memory_revision r ON r.item_id=g.item_id AND r.revision=(part->>'revision')::integer
            WHERE w.worker_id=op.conversation AND g.owner_id=op.owner_id AND g.purpose='work'
              AND NOT g.revoked AND (g.expires_at IS NULL OR g.expires_at>now())
              AND g.item_id=(part->>'itemId')::uuid AND r.fields->>g.field_name=part->>'statement'
              AND (g.revision=r.revision OR g.continuous AND g.revision<=r.revision)
              AND EXISTS (SELECT FROM memory_fragment f WHERE f.owner_id=g.owner_id AND f.source_id=g.source_id AND f.source_version=g.source_version)
              AND NOT EXISTS (SELECT FROM memory_forget_scope h WHERE h.owner_id=g.owner_id AND h.source_id=g.source_id)
        )) THEN RETURN false; END IF;
    RETURN conversation_memory_scoped_current(operation);
END $$;
