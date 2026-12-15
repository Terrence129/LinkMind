-- A delivery report can outlive the quoted text cleared at dispatch.
ALTER TABLE channel_event ADD COLUMN quote_digest text;
