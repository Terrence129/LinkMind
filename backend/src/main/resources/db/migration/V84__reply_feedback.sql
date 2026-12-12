-- Only the owner's new message is a memory source. Never fold the reply into that text.
CREATE TABLE conversation_feedback (
    message_id uuid PRIMARY KEY REFERENCES conversation_message(id),
    source_id uuid NOT NULL REFERENCES conversation_message(id),
    revision text NOT NULL
);
