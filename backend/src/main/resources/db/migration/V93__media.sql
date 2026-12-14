-- One immutable upload, bound once to a message. Forks get independent handles.
CREATE TABLE message_media (
    id uuid PRIMARY KEY,
    conversation_id uuid NOT NULL REFERENCES conversation ON DELETE CASCADE,
    message_id uuid REFERENCES conversation_message ON DELETE CASCADE,
    position integer,
    name text NOT NULL, kind text NOT NULL, payload bytea NOT NULL, preview text,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (message_id,position)
);
CREATE INDEX message_media_session ON message_media(conversation_id,created_at);
CREATE INDEX message_media_pending ON message_media(created_at) WHERE message_id IS NULL;
