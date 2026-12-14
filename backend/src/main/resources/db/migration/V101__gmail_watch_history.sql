ALTER TABLE connector_operation
    ADD COLUMN gmail_history boolean NOT NULL DEFAULT false,
    ADD COLUMN gmail_history_id text,
    ADD CONSTRAINT gmail_history_scope CHECK (
        (NOT gmail_history AND gmail_history_id IS NULL) OR (gmail_history AND kind='WATCH' AND follow_pages));
