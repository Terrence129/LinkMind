CREATE TABLE memory_social_group_reply (
    source_id uuid PRIMARY KEY,
    feed_id uuid NOT NULL,
    answer text NOT NULL,
    dependencies jsonb NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX memory_group_thread ON memory_social_group_reply(feed_id,created_at DESC);
