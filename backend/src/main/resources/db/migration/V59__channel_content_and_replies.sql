-- Every attachment is bound to its uploader's selected connection and immutable content.
ALTER TABLE channel_connection ADD COLUMN media_read boolean NOT NULL DEFAULT false;
CREATE OR REPLACE VIEW channel_route AS SELECT * FROM channel_connection WHERE selected;
CREATE TABLE channel_attachment (
    id uuid PRIMARY KEY,
    connection_id uuid NOT NULL REFERENCES channel_connection(id),
    source_id text NOT NULL,
    filename text NOT NULL,
    byte_length bigint NOT NULL CHECK (byte_length > 0),
    sha256 text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (connection_id, source_id)
);

-- Close the race between starting a remote read and persisting the returned source IDs.
CREATE TABLE channel_source_change (
    connection_id uuid NOT NULL REFERENCES channel_connection(id),
    thread_id text NOT NULL,
    message_id text NOT NULL,
    event_cursor bigint NOT NULL,
    PRIMARY KEY (connection_id, thread_id, message_id)
);
ALTER TABLE channel_event ADD COLUMN reply_style text NOT NULL DEFAULT 'PLAIN';
