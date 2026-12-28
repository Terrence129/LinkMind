-- Non-image attachments are scoped to their own admitted turn. Prior image grants stay image-only.
ALTER TABLE channel_event ADD COLUMN attachment_cursor bigint;
ALTER TABLE clawbot_message RENAME COLUMN image_cipher TO media_cipher;
