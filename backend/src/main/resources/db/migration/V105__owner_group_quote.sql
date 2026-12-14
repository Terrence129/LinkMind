-- A verified reply to our own group message can address the owner assistant
-- without being a response to a pending operation. Preserve the native trigger.
DO $$
DECLARE old_check text;
BEGIN
    SELECT conname INTO STRICT old_check FROM pg_constraint
    WHERE conrelid='channel_event'::regclass AND contype='c'
      AND pg_get_constraintdef(oid) LIKE '%owner_addressed%trigger_kind%MENTION%review_only%';
    EXECUTE format('ALTER TABLE channel_event DROP CONSTRAINT %I',old_check);
END $$;
ALTER TABLE channel_event ADD CONSTRAINT channel_owner_address
    CHECK (NOT owner_addressed OR trigger_kind IS NULL OR trigger_kind='MENTION' OR review_only
        OR (trigger_kind='QUOTE' AND verified_owner AND reference_server_id IS NOT NULL));
