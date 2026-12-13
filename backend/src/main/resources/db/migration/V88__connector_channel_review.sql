-- A reply is bound to the last delivered prompt, including the particular service challenge.
ALTER TABLE connector_operation ADD COLUMN review_turn uuid REFERENCES conversation_turn(id),
    ADD COLUMN review_version timestamptz;
CREATE INDEX connector_reply ON connector_operation(review_turn) WHERE review_turn IS NOT NULL;
ALTER TABLE channel_owner_origin ADD COLUMN review_action text;

-- V71 used unnamed checks. Keep the original trigger (including OBSERVE for a bare reply).
ALTER TABLE channel_event ADD COLUMN review_only boolean NOT NULL DEFAULT false;
DO $$
DECLARE old_check text;
BEGIN
    SELECT conname INTO STRICT old_check FROM pg_constraint
    WHERE conrelid='channel_event'::regclass AND contype='c'
      AND pg_get_constraintdef(oid) LIKE '%owner_addressed%trigger_kind%';
    EXECUTE format('ALTER TABLE channel_event DROP CONSTRAINT %I',old_check);
END $$;
ALTER TABLE channel_event ADD CHECK (NOT owner_addressed OR trigger_kind IS NULL OR trigger_kind='MENTION' OR review_only),
    ADD CHECK (NOT review_only OR (owner_addressed AND trigger_kind IN ('OBSERVE','QUOTE','FOLLOW_UP')));

CREATE VIEW connector_channel_prompt AS
SELECT o.id, o.owner_id, o.changed_at, e.connection_id, e.thread_id, e.sender_id, e.server_id, e.checked_at
FROM connector_operation o
LEFT JOIN channel_owner_origin g ON g.turn_id=coalesce(o.review_turn,o.source_turn) AND g.initial
JOIN channel_event e ON e.id=g.event_id OR (e.owner_turn AND e.turn_id=coalesce(o.review_turn,o.source_turn))
JOIN channel_owner_entry a ON a.turn_id=coalesce(o.review_turn,o.source_turn) AND a.allowed
WHERE o.state='PENDING' AND o.kind='CALL' AND e.send_state='ACCEPTED'
  AND e.checked_at>=o.changed_at AND e.decision_at>=o.changed_at
  AND EXISTS (SELECT FROM connector_current_operation c WHERE c.id=o.id AND c.source_turn=o.source_turn)
  AND NOT EXISTS (SELECT FROM channel_source_change x WHERE x.connection_id=e.connection_id
      AND x.thread_id=e.thread_id AND x.message_id=e.server_id);
