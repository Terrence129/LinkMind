-- Explicit per-owner opt-in. No historical text is submitted by installing this schedule.
CREATE TABLE memory_topic_review (
    owner_id text PRIMARY KEY, turn_id uuid NOT NULL, provider text NOT NULL, model text NOT NULL,
    daily_limit integer NOT NULL CHECK (daily_limit BETWEEN 1 AND 20),
    remaining integer NOT NULL CHECK (remaining >= 0),
    next_batch timestamptz NOT NULL DEFAULT now()
);

CREATE FUNCTION memory_schedule_reviews(owners text[]) RETURNS integer LANGUAGE plpgsql AS $$
DECLARE plan memory_topic_review; queued integer;
BEGIN
    SELECT p.* INTO plan FROM memory_topic_review p
    JOIN conversation_turn t ON t.id=p.turn_id AND t.entry='CHAT' AND t.state='COMPLETED'
        AND t.provider=p.provider AND t.model=p.model
    JOIN conversation c ON c.id=t.conversation_id AND c.owner_id=p.owner_id
    WHERE p.owner_id=ANY(owners) AND p.remaining>0 AND p.next_batch<=now()
    ORDER BY p.next_batch,p.owner_id LIMIT 1 FOR UPDATE OF p SKIP LOCKED;
    IF NOT FOUND THEN RETURN 0; END IF;

    INSERT INTO memory_job(kind,owner_id,turn_id,item_id,item_revision,topic_only)
    SELECT 'ORGANIZE',plan.owner_id,plan.turn_id,r.item_id,r.revision,true
    FROM memory_supported_revision r JOIN memory_applicability a USING(item_id,revision)
    LEFT JOIN memory_topic_member m USING(owner_id,item_id,revision)
    LEFT JOIN memory_job j ON j.kind='ORGANIZE' AND j.item_id=r.item_id AND j.item_revision=r.revision
    WHERE r.owner_id=plan.owner_id AND r.state='PUBLISHED' AND a.starts<=now() AND (a.ends IS NULL OR a.ends>now())
      AND (m.organized_at IS NULL OR m.organized_at<now()-interval '30 days')
      AND (j.id IS NULL OR j.completed_at IS NOT NULL AND
          (NOT j.topic_only OR j.completed_at<now()-interval '30 days'))
    ORDER BY coalesce(m.organized_at,r.created_at),r.item_id
    LIMIT least(plan.daily_limit,plan.remaining)
    ON CONFLICT (item_id,item_revision) WHERE kind='ORGANIZE' DO UPDATE
    SET turn_id=excluded.turn_id,topic_only=true,completed_at=NULL,available_at=now(),
        claim_id=NULL,attempt=0,last_failure=NULL
    WHERE memory_job.completed_at IS NOT NULL AND memory_job.owner_id=excluded.owner_id
      AND (NOT memory_job.topic_only OR memory_job.completed_at<now()-interval '30 days');
    GET DIAGNOSTICS queued = ROW_COUNT;
    UPDATE memory_topic_review SET next_batch=now()+interval '24 hours',remaining=remaining-queued
    WHERE owner_id=plan.owner_id;
    RETURN queued;
END $$;
