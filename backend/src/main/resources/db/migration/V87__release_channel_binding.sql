-- Keep the original identity on historical receipts while allowing a fresh binding.
ALTER TABLE channel_connection ADD COLUMN unbound_at timestamptz,
    ADD CHECK (unbound_at IS NULL OR (NOT selected AND NOT enabled)),
    DROP CONSTRAINT channel_connection_application_account_id_key;
CREATE UNIQUE INDEX channel_bound_account ON channel_connection(application, account_id)
    WHERE unbound_at IS NULL;
