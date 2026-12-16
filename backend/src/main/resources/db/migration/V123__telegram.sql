-- Telegram update IDs can restart at a random value. The Channel cursor remains monotonic.
CREATE TABLE telegram_bot (
    connection_id uuid PRIMARY KEY REFERENCES channel_connection(id) ON DELETE CASCADE,
    ciphertext text NOT NULL,
    next_update bigint NOT NULL DEFAULT 0,
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    grants_from timestamptz NOT NULL DEFAULT clock_timestamp(),
    lease uuid,
    lease_until timestamptz,
    status text NOT NULL DEFAULT 'CONNECTING'
);

CREATE FUNCTION telegram_grant_boundary() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE telegram_bot SET grants_from=clock_timestamp() WHERE connection_id=NEW.id;
    RETURN NEW;
END $$;

CREATE TRIGGER telegram_grants AFTER UPDATE ON channel_connection FOR EACH ROW
WHEN (NEW.application='telegram' AND NEW.version<>OLD.version)
EXECUTE FUNCTION telegram_grant_boundary();

CREATE TABLE telegram_message (
    connection_id uuid NOT NULL REFERENCES telegram_bot(connection_id) ON DELETE CASCADE,
    thread_id text NOT NULL,
    message_id bigint NOT NULL,
    sender text NOT NULL,
    display_name text NOT NULL,
    body text NOT NULL,
    sent_at timestamptz NOT NULL,
    outgoing boolean NOT NULL,
    media_kind text,
    file_id text,
    reply_context text,
    PRIMARY KEY (connection_id,thread_id,message_id)
);
