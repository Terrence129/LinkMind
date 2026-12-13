-- Acknowledgement clears a reminder, never the delivery outcome.
ALTER TABLE conversation_notice ADD COLUMN acknowledged_state text;
UPDATE conversation_notice SET acknowledged_state=state WHERE state IN ('FAILED','UNKNOWN');
