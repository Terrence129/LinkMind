-- Only new connections opt in. Never widen an existing grant during recovery.
ALTER TABLE app_connection ADD COLUMN initial_discovery boolean NOT NULL DEFAULT false;
