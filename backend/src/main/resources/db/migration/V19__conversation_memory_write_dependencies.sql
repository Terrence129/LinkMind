-- A completed write depends on the revision it produced. An unrelated change
-- for the same owner should not remove a still-current confirmation from chat history.
ALTER FUNCTION conversation_memory_operation_current(uuid) RENAME TO conversation_memory_read_current;
CREATE FUNCTION conversation_memory_operation_current(operation uuid) RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT CASE WHEN op.tool IN ('memory_save','memory_revise','memory_confirm') AND op.receipt ? 'itemId'
        THEN EXISTS (SELECT FROM memory_supported_revision r WHERE r.owner_id=c.owner_id
            AND r.item_id=(op.receipt->>'itemId')::uuid AND r.revision=(op.receipt->>'revision')::integer
            AND ((r.state='PENDING' AND r.base_revision=r.current_revision) OR (r.state='PUBLISHED' AND r.current_revision=r.revision)))
        ELSE conversation_memory_read_current(op.operation_id) END
    FROM conversation_tool_call op JOIN conversation_turn t ON t.id=op.turn_id JOIN conversation c ON c.id=t.conversation_id
    WHERE op.operation_id=operation
$$;
