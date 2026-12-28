-- One outstanding QR per owner. The phone confirms an iLink identity, not access to MAIN.
CREATE TABLE clawbot_login (
    owner_id text PRIMARY KEY,
    attempt uuid NOT NULL,
    qr_cipher text NOT NULL,
    origin text NOT NULL,
    expires_at timestamptz NOT NULL
);

-- The opaque iLink batch cursor has no ordering relation to channel_connection.cursor.
CREATE TABLE clawbot_account (
    connection_id uuid PRIMARY KEY REFERENCES channel_connection(id) ON DELETE CASCADE,
    peer text NOT NULL,
    origin text NOT NULL,
    bot_cipher text NOT NULL,
    cursor_cipher text,
    grants_from timestamptz NOT NULL DEFAULT clock_timestamp(),
    lease uuid,
    lease_until timestamptz,
    status text NOT NULL DEFAULT 'CONNECTING'
);

CREATE FUNCTION clawbot_grant_boundary() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE clawbot_account SET grants_from=clock_timestamp(),status='CONNECTING',
        lease=NULL,lease_until=NULL WHERE connection_id=NEW.id;
    RETURN NEW;
END $$;

CREATE TRIGGER clawbot_grants AFTER UPDATE ON channel_connection FOR EACH ROW
WHEN (NEW.application='clawbot' AND NEW.version<>OLD.version)
EXECUTE FUNCTION clawbot_grant_boundary();

-- A connection has exactly one peer. Keep the local conversation separate from MAIN.
CREATE TABLE clawbot_message (
    connection_id uuid NOT NULL REFERENCES channel_connection(id) ON DELETE CASCADE,
    seq bigint GENERATED ALWAYS AS IDENTITY,
    message_id text NOT NULL,
    sent_at timestamptz NOT NULL,
    body text NOT NULL,
    outgoing boolean NOT NULL,
    client_id text,
    context_cipher text,
    image_cipher text,
    PRIMARY KEY (connection_id,message_id),
    UNIQUE (connection_id,client_id),
    UNIQUE (connection_id,seq)
);
