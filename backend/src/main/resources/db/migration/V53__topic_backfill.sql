-- Explicit, bounded rebuild. Migrations never schedule cloud requests for historical data.
ALTER TABLE memory_job ADD COLUMN topic_only boolean NOT NULL DEFAULT false;

CREATE FUNCTION memory_queue_topics(principal text, model_turn uuid, expected_provider text,
                                    expected_model text, batch_size integer)
RETURNS integer LANGUAGE plpgsql AS $$
DECLARE queued integer;
BEGIN
    IF batch_size IS NULL OR batch_size NOT BETWEEN 1 AND 20 OR NOT EXISTS (
        SELECT FROM conversation_turn t JOIN conversation c ON c.id=t.conversation_id
        WHERE t.id=model_turn AND t.state='COMPLETED' AND t.entry='CHAT' AND c.owner_id=principal
          AND t.provider=expected_provider AND t.model=expected_model
    ) THEN RAISE EXCEPTION 'Invalid rebuild scope or model'; END IF;

    INSERT INTO memory_job(kind,owner_id,turn_id,item_id,item_revision,topic_only)
    SELECT 'ORGANIZE',principal,model_turn,r.item_id,r.revision,true
    FROM memory_supported_revision r JOIN memory_applicability a USING(item_id,revision)
    WHERE r.owner_id=principal AND r.state='PUBLISHED' AND a.starts<=now() AND (a.ends IS NULL OR a.ends>now())
      AND NOT EXISTS (SELECT FROM memory_topic_member m WHERE m.item_id=r.item_id AND m.revision=r.revision)
      AND NOT EXISTS (SELECT FROM memory_job j WHERE j.kind='ORGANIZE' AND j.item_id=r.item_id
                      AND j.item_revision=r.revision AND (j.completed_at IS NULL OR j.topic_only))
    ORDER BY r.created_at DESC,r.item_id LIMIT batch_size
    ON CONFLICT (item_id,item_revision) WHERE kind='ORGANIZE' DO UPDATE
    SET turn_id=excluded.turn_id,topic_only=true,completed_at=NULL,available_at=now(),
        claim_id=NULL,attempt=0,last_failure=NULL
    WHERE memory_job.completed_at IS NOT NULL AND NOT memory_job.topic_only
      AND memory_job.owner_id=excluded.owner_id;
    GET DIAGNOSTICS queued = ROW_COUNT;
    RETURN queued;
END $$;
