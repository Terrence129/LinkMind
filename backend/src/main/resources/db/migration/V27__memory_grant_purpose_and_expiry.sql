-- Existing grants keep only the purpose of their registered resource.
CREATE FUNCTION memory_resource_purpose(who text, resource uuid) RETURNS text LANGUAGE sql STABLE AS $$
  SELECT CASE WHEN count(*)=1 THEN min(purpose) END FROM (
    SELECT 'draft' AS purpose FROM memory_audience WHERE owner_id=who AND id=resource
    UNION ALL SELECT 'group_reply' FROM memory_social_feed WHERE owner_id=who AND id=resource
    UNION ALL SELECT 'work' FROM delegated_work w JOIN conversation c ON c.id=w.main_id
      WHERE c.owner_id=who AND w.id=resource
  ) resolved
$$;
ALTER TABLE memory_grant ADD COLUMN purpose text, ADD COLUMN expires_at timestamptz;
UPDATE memory_grant SET purpose=coalesce(memory_resource_purpose(owner_id,audience_id),'inactive');
ALTER TABLE memory_grant ALTER COLUMN purpose SET NOT NULL;
ALTER TABLE memory_grant ADD CHECK (purpose IN ('draft','group_reply','work','inactive'));

ALTER FUNCTION conversation_memory_operation_current(uuid) RENAME TO conversation_memory_before_expiry;
CREATE FUNCTION conversation_memory_operation_current(operation uuid) RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT conversation_memory_before_expiry(operation) AND NOT EXISTS (
        SELECT FROM jsonb_array_elements(
            jsonb_build_array(tc.receipt) || coalesce(tc.receipt->'revisions','[]') || coalesce(tc.receipt->'grants','[]')
        ) part WHERE (part->>'expiresAt')::timestamptz <= now()
    ) FROM conversation_tool_call tc WHERE tc.operation_id=operation
$$;
