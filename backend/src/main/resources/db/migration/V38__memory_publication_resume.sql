ALTER TABLE memory_dream_job
    ADD COLUMN prepared_page uuid,
    ADD COLUMN prepared_version bigint,
    ADD COLUMN prepared_review jsonb;

-- Import status responses can expose saved statements. A change in the owner's
-- visible memory invalidates any previous status response carried into a new call.
ALTER FUNCTION conversation_memory_operation_current(uuid) RENAME TO conversation_memory_before_import_current;
CREATE FUNCTION conversation_memory_operation_current(operation uuid) RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT conversation_memory_before_import_current(operation)
        AND NOT EXISTS (
          SELECT FROM conversation_tool_call op JOIN conversation_turn t ON t.id=op.turn_id
          JOIN conversation c ON c.id=t.conversation_id
          LEFT JOIN memory_owner owner ON owner.owner_id=c.owner_id
          WHERE op.operation_id=operation AND op.tool IN ('memory_import_status','memory_import_stop')
            AND op.memory_version IS DISTINCT FROM coalesce(owner.version,0)
        )
$$;
