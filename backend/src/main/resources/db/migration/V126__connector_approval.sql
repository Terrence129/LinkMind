-- Preferences can require extra review. They never grant provider or tool access.
CREATE TABLE connector_approval (
    owner_id text PRIMARY KEY,
    revision uuid NOT NULL DEFAULT gen_random_uuid(),
    modes jsonb NOT NULL DEFAULT '{}'
);
