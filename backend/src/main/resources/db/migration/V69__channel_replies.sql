-- Reply preferences do not change the account binding, cursor or history grants.
ALTER TABLE channel_connection
    ADD COLUMN reply_revision bigint NOT NULL DEFAULT 1,
    ADD COLUMN reply_effort text,
    ADD COLUMN reply_search boolean NOT NULL DEFAULT true,
    ADD COLUMN participant_search boolean NOT NULL DEFAULT false;
CREATE OR REPLACE VIEW channel_route AS SELECT * FROM channel_connection WHERE selected;

ALTER TABLE channel_event ADD COLUMN quoted_text text, ADD COLUMN recent_messages jsonb;
