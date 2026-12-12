-- Preserve the old shared choice for existing connections, then manage the audiences independently.
ALTER TABLE channel_connection ADD COLUMN direct_search boolean NOT NULL DEFAULT false;
UPDATE channel_connection SET direct_search=true WHERE participant_search AND reply_search;
CREATE OR REPLACE VIEW channel_route AS SELECT * FROM channel_connection WHERE selected;
