-- Derived navigation, never evidence or a grant. A subject can span many independently
-- revocable revisions. The owner is checked on every join, including historical rebuilds.
CREATE TABLE memory_topic_member (
    owner_id text NOT NULL, item_id uuid NOT NULL, revision integer NOT NULL,
    topic text NOT NULL CHECK (length(topic) BETWEEN 1 AND 96),
    cues text NOT NULL CHECK (length(cues)<=240),
    prominence smallint NOT NULL CHECK (prominence BETWEEN 0 AND 2),
    organized_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY(item_id,revision)
);
CREATE INDEX memory_topic_owner ON memory_topic_member(owner_id,topic);
CREATE INDEX memory_topic_background ON memory_topic_member(owner_id,prominence DESC,organized_at DESC)
    WHERE prominence>0;

-- Base context is supplied without a tool call. Track the exact revisions (never the
-- entire owner's version), independently of whether the assistant mentioned them.
CREATE TABLE conversation_background (
    message_id uuid NOT NULL, item_id uuid NOT NULL, revision integer NOT NULL,
    PRIMARY KEY(message_id,item_id,revision)
);

CREATE VIEW memory_current_background AS
SELECT t.owner_id,t.item_id,t.revision,r.statement,r.created_at,t.prominence
FROM memory_topic_member t JOIN memory_supported_revision r USING(owner_id,item_id,revision)
JOIN memory_applicability a USING(item_id,revision)
WHERE t.prominence>0 AND r.state='PUBLISHED' AND a.starts<=now() AND (a.ends IS NULL OR a.ends>now())
  AND (t.prominence=2 OR r.created_at>now()-interval '30 days')
  AND NOT EXISTS (SELECT FROM memory_evidence e WHERE e.item_id=t.item_id AND e.revision=t.revision
                   AND e.subject_scope='other' AND NOT e.confirmation);

CREATE FUNCTION memory_background_current(message uuid) RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT NOT EXISTS (
        SELECT FROM conversation_background b
        JOIN conversation_message m ON m.id=b.message_id JOIN conversation c ON c.id=m.conversation_id
        WHERE b.message_id=message AND NOT EXISTS (
            SELECT FROM memory_current_background v WHERE v.owner_id=c.owner_id
            AND v.item_id=b.item_id AND v.revision=b.revision
        )
    )
$$;

ALTER FUNCTION wechat_reply_memory_current(uuid) RENAME TO wechat_reply_operations_current;
CREATE FUNCTION wechat_reply_memory_current(turn uuid) RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT wechat_reply_operations_current(turn) AND NOT EXISTS (
        SELECT FROM conversation_message m WHERE m.turn_id=turn AND m.role='assistant'
        AND NOT memory_background_current(m.id))
$$;

-- Propagate context into later paraphrased writes from previous replies (including
-- forks and quotations). Positive evidence remains separate.
ALTER FUNCTION memory_record_conversation_origins(text,uuid,integer,jsonb,jsonb)
    RENAME TO memory_record_operation_origins;
CREATE FUNCTION memory_record_conversation_origins(principal text,item uuid,rev integer,messages jsonb,operations jsonb)
RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    PERFORM memory_record_operation_origins(principal,item,rev,messages,operations);
    INSERT INTO memory_social_context_dependency(item_id,revision,context_item,context_revision)
    SELECT item,rev,b.item_id,b.revision FROM conversation_background b
    JOIN memory_item i ON i.id=b.item_id AND i.owner_id=principal
    WHERE b.message_id IN (SELECT value::uuid FROM jsonb_array_elements_text(messages))
      AND item<>b.item_id ON CONFLICT DO NOTHING;
END $$;
