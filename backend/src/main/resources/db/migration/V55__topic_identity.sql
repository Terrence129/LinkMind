-- A title is a local hint for a single revision, never an identity or evidence.
ALTER TABLE memory_topic_member ADD COLUMN topic_id uuid,
    ADD COLUMN e5_small_v1 real[] CHECK (array_length(e5_small_v1,1)=384);
WITH previous AS MATERIALIZED (SELECT owner_id,topic,gen_random_uuid() id
    FROM (SELECT DISTINCT owner_id,topic FROM memory_topic_member) labels)
UPDATE memory_topic_member t SET topic_id=p.id FROM previous p
WHERE t.owner_id=p.owner_id AND t.topic=p.topic;
ALTER TABLE memory_topic_member ALTER COLUMN topic_id SET NOT NULL,
    ALTER COLUMN topic_id SET DEFAULT gen_random_uuid();
CREATE INDEX memory_topic_membership ON memory_topic_member(owner_id,topic_id);
CREATE TABLE memory_topic_move (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    owner_id text NOT NULL, item_id uuid NOT NULL, revision integer NOT NULL,
    previous_topic uuid NOT NULL, next_topic uuid NOT NULL, moved_at timestamptz NOT NULL DEFAULT now()
);
CREATE FUNCTION memory_track_topic_move() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO memory_topic_move(owner_id,item_id,revision,previous_topic,next_topic)
    VALUES(NEW.owner_id,NEW.item_id,NEW.revision,OLD.topic_id,NEW.topic_id);
    RETURN NEW;
END $$;
CREATE TRIGGER topic_move AFTER UPDATE OF topic_id ON memory_topic_member
FOR EACH ROW WHEN (OLD.topic_id<>NEW.topic_id) EXECUTE FUNCTION memory_track_topic_move();

-- Normalized E5 vectors. Exact scan works on stock PostgreSQL, including older installations.
CREATE FUNCTION memory_similarity(a real[],b real[]) RETURNS double precision
LANGUAGE sql IMMUTABLE STRICT PARALLEL SAFE AS $$
    SELECT sum(x::double precision*y) FROM unnest(a,b) p(x,y)
$$;

-- Retain the exposure audit. Only independently reproducible replies can lose a dependency.
ALTER TABLE conversation_background ADD COLUMN independent boolean NOT NULL DEFAULT false;
CREATE OR REPLACE FUNCTION memory_background_current(message uuid) RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT NOT EXISTS (
        SELECT FROM conversation_background b
        JOIN conversation_message m ON m.id=b.message_id JOIN conversation c ON c.id=m.conversation_id
        WHERE b.message_id=message AND NOT b.independent AND NOT EXISTS (
            SELECT FROM memory_current_background v WHERE v.owner_id=c.owner_id
            AND v.item_id=b.item_id AND v.revision=b.revision
        )
    )
$$;
CREATE OR REPLACE FUNCTION memory_record_conversation_origins(principal text,item uuid,rev integer,messages jsonb,operations jsonb)
RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    PERFORM memory_record_operation_origins(principal,item,rev,messages,operations);
    INSERT INTO memory_social_context_dependency(item_id,revision,context_item,context_revision)
    SELECT item,rev,b.item_id,b.revision FROM conversation_background b
    JOIN memory_item i ON i.id=b.item_id AND i.owner_id=principal
    WHERE b.message_id IN (SELECT value::uuid FROM jsonb_array_elements_text(messages))
      AND NOT b.independent AND item<>b.item_id ON CONFLICT DO NOTHING;
END $$;
