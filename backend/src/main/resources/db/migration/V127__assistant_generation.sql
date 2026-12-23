ALTER TABLE assistant_preferences
    ADD COLUMN paused boolean NOT NULL DEFAULT false,
    ADD COLUMN generation bigint NOT NULL DEFAULT 1 CHECK (generation>0),
    ADD COLUMN generation_started_at timestamptz,
    ADD CHECK (NOT (paused AND deleted));

-- Stamp the generation at admission, including turns created by older clients and recovery.
ALTER TABLE conversation_turn ADD COLUMN assistant_generation bigint NOT NULL DEFAULT 1;
CREATE FUNCTION assistant_stamp_turn() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.assistant_generation := coalesce((
        SELECT p.generation FROM conversation c JOIN assistant_preferences p ON p.owner_id=c.owner_id
        WHERE c.id=NEW.conversation_id),1);
    RETURN NEW;
END $$;
CREATE TRIGGER assistant_turn_admitted BEFORE INSERT ON conversation_turn
    FOR EACH ROW EXECUTE FUNCTION assistant_stamp_turn();

-- Only SessionService.submit and an explicit question edit record Web authorship.
-- Do not infer this grant from a legacy user role, a fork seed or a recovery edge.
ALTER TABLE conversation ADD UNIQUE (owner_id,id);
ALTER TABLE conversation_message ADD UNIQUE (conversation_id,id);
CREATE TABLE conversation_web_input (
    owner_id text NOT NULL,
    conversation_id uuid NOT NULL,
    message_id uuid PRIMARY KEY,
    revision text NOT NULL CHECK (length(revision)=64),
    assistant_generation bigint NOT NULL CHECK (assistant_generation>0),
    FOREIGN KEY(owner_id,conversation_id) REFERENCES conversation(owner_id,id),
    FOREIGN KEY(conversation_id,message_id) REFERENCES conversation_message(conversation_id,id)
);

-- A queued reply or delivery belongs to the generation that admitted its source turn.
CREATE VIEW channel_active_turn AS
SELECT t.id, t.conversation_id, c.owner_id, t.assistant_generation
FROM conversation_turn t JOIN conversation_available c ON c.id=t.conversation_id
LEFT JOIN assistant_preferences p ON p.owner_id=c.owner_id
WHERE NOT coalesce(p.paused OR p.deleted,false) AND t.assistant_generation=coalesce(p.generation,1);

