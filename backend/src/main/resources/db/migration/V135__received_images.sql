-- Only the adapter can attest an incoming image. Never infer one from a text placeholder.
ALTER TABLE channel_event ADD COLUMN image_cursor bigint;
CREATE INDEX channel_received_images ON channel_event(connection_id,thread_id,received_at DESC)
    WHERE image_cursor IS NOT NULL;
