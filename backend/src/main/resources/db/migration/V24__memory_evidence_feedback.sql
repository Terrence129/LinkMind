-- Returned passages can survive an unrelated write in the same model batch.
-- They expire when their source changes, is withdrawn or no longer contains every passage.
ALTER FUNCTION conversation_memory_operation_current(uuid) RENAME TO conversation_memory_write_current;
CREATE FUNCTION conversation_memory_operation_current(operation uuid) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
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
            ON e.item_id=r.item_id AND e.revision=r.revision JOIN memory_fragment f
            ON f.source_id=e.source_id AND f.source_version=e.source_version AND strpos(f.quote,e.quote)>0
            WHERE r.owner_id=op.owner_id AND f.owner_id=r.owner_id AND r.item_id=(op.receipt->>'itemId')::uuid
              AND r.revision=(op.receipt->>'revision')::integer AND r.current_revision=r.revision
              AND e.source_id=(op.receipt->>'sourceId')::uuid AND e.source_version=op.receipt->>'sourceVersion');
    END IF;
    RETURN conversation_memory_write_current(operation);
END $$;
