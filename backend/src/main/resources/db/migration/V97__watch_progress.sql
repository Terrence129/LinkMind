-- Existing approvals continue to cover exactly the arguments originally accepted.
ALTER TABLE connector_operation
    ADD COLUMN follow_pages boolean NOT NULL DEFAULT false,
    ADD COLUMN checked_at timestamptz,
    ADD COLUMN last_gap tstzrange;

UPDATE connector_operation SET checked_at=changed_at
WHERE kind='WATCH' AND state='ACTIVE' AND last_hash IS NOT NULL;
