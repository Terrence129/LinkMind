-- Optional, owner-selected disclosure in a private message. Valid only for this turn and text version.
CREATE TABLE memory_draft_selection (
    message_id uuid PRIMARY KEY,
    audience_id uuid NOT NULL,
    source_hash text NOT NULL,
    passage text NOT NULL
);
