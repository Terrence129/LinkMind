-- A reference is an explicit selection from Activity, never a new grant.
CREATE TABLE work_reference (
    message_id uuid PRIMARY KEY REFERENCES conversation_web_input(message_id),
    work_id uuid NOT NULL REFERENCES delegated_work(id),
    version bigint NOT NULL CHECK (version > 0)
);

-- A muted report leaves no outgoing payload. An ordinary alarm can ask for a fresh check.
ALTER TABLE work_alarm ADD COLUMN recheck_revision bigint;

-- An event can fan out to several assignments. Index the shared cause, without copying payloads.
CREATE INDEX work_channel_cause ON delegated_work_input(source_id, turn_id) WHERE source='channel';
