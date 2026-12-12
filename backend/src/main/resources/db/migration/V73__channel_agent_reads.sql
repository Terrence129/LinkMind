-- The discussion text is cleared on completion. Keep only the identifiers of
-- the selected lines, scoped by the event's connection and thread.
ALTER TABLE channel_event ADD COLUMN recent_message_ids text[];

UPDATE channel_event e SET recent_message_ids = ARRAY(
    SELECT line->>'id' FROM jsonb_array_elements(e.recent_messages) line
    WHERE line->>'threadId' = e.thread_id AND line->>'id' IS NOT NULL
) WHERE recent_messages IS NOT NULL;
