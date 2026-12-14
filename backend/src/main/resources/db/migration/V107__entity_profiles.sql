-- Derived references live on the revision that supports them. No separate copy of a dossier.
ALTER TABLE memory_topic_member ADD COLUMN entities jsonb CHECK (jsonb_typeof(entities)='array'),
    ADD COLUMN episode_id uuid;

CREATE FUNCTION memory_entity_members(principal text, items uuid[] DEFAULT NULL)
RETURNS TABLE(item_id uuid,revision integer,entity_id uuid,label text,kind text,role text,basis text,
              episode_id uuid,actor uuid,application text,account text)
LANGUAGE sql STABLE AS $$
WITH live AS MATERIALIZED (
    SELECT r.item_id,r.revision,t.entities,coalesce(t.episode_id,b.basis_source_id) AS episode_id,
           b.basis_source_id AS source_id,b.collaboration_basis AS basis
    FROM memory_supported_revision r
    JOIN memory_applicability a USING(item_id,revision)
    LEFT JOIN memory_topic_member t USING(owner_id,item_id,revision)
    JOIN memory_revision b USING(item_id,revision)
    WHERE r.owner_id=principal AND (items IS NULL OR r.item_id=ANY(items)) AND r.state='PUBLISHED' AND a.starts<=now() AND (a.ends IS NULL OR a.ends>now())
), people AS (
    SELECT l.*,s.actor_id,s.owner_speaker,s.assistant_speaker,'发言人' AS role
    FROM live l JOIN memory_social_context s ON s.source_id=l.source_id AND s.owner_id=principal
    UNION ALL
    SELECT l.*,p.actor_id,false,false,p.role FROM live l JOIN memory_social_participant p USING(item_id,revision)
    WHERE p.actor_id IS NOT NULL
), links AS MATERIALIZED (
    SELECT actor,peer FROM memory_private_links(principal) WHERE EXISTS (SELECT FROM people)
), accounts AS (
    SELECT p.item_id,p.revision,
      CASE WHEN p.owner_speaker THEN md5(principal||'/owner')::uuid
           WHEN p.assistant_speaker THEN md5(principal||'/assistant')::uuid
           ELSE coalesce(a.person_id,least(a.id,k.peer)) END AS entity_id,
      CASE WHEN p.owner_speaker THEN '本人' WHEN p.assistant_speaker THEN '助手'
           ELSE coalesce(a.person_name,a.source_name) END AS label,
      CASE WHEN p.owner_speaker THEN 'owner' WHEN p.assistant_speaker THEN 'assistant' ELSE 'person' END AS kind,
      p.role,p.basis,p.episode_id,a.id AS actor,a.application,a.speaker_key AS account
    FROM people p JOIN memory_social_actor a ON a.id=p.actor_id AND a.owner_id=principal
    LEFT JOIN links k ON k.actor=a.id
)
SELECT * FROM accounts
UNION ALL
SELECT l.item_id,l.revision,
       CASE WHEN x.kind IN ('owner','assistant') THEN md5(principal||'/'||x.kind)::uuid ELSE x.id END,
       x.label,x.kind,x.role,coalesce(l.basis,x.basis),l.episode_id,NULL::uuid,NULL::text,NULL::text
FROM live l CROSS JOIN LATERAL jsonb_to_recordset(l.entities) x(id uuid,label text,kind text,role text,basis text)
WHERE NOT EXISTS (SELECT FROM accounts a WHERE a.item_id=l.item_id AND a.revision=l.revision
    AND a.kind=x.kind AND a.label=x.label)
$$;

-- Use the existing opt-in plan for pre-profile revisions before ordinary refreshes.
CREATE OR REPLACE FUNCTION memory_schedule_reviews(owners text[]) RETURNS integer LANGUAGE plpgsql AS $$
DECLARE plan memory_topic_review; queued integer;
BEGIN
    SELECT p.* INTO plan FROM memory_topic_review p
    JOIN conversation_turn t ON t.id=p.turn_id AND t.entry='CHAT' AND t.state='COMPLETED'
        AND t.provider=p.provider AND t.model=p.model
    JOIN conversation_available c ON c.id=t.conversation_id AND c.owner_id=p.owner_id
    WHERE p.owner_id=ANY(owners) AND p.remaining>0 AND p.next_batch<=now()
    ORDER BY p.next_batch,p.owner_id LIMIT 1 FOR UPDATE OF p SKIP LOCKED;
    IF NOT FOUND THEN RETURN 0; END IF;

    INSERT INTO memory_job(kind,owner_id,turn_id,item_id,item_revision,topic_only)
    SELECT 'ORGANIZE',plan.owner_id,plan.turn_id,r.item_id,r.revision,true
    FROM memory_supported_revision r JOIN memory_applicability a USING(item_id,revision)
    LEFT JOIN memory_topic_member m USING(owner_id,item_id,revision)
    LEFT JOIN memory_job j ON j.kind='ORGANIZE' AND j.item_id=r.item_id AND j.item_revision=r.revision
    WHERE r.owner_id=plan.owner_id AND r.state='PUBLISHED' AND a.starts<=now() AND (a.ends IS NULL OR a.ends>now())
      AND (m.entities IS NULL OR m.organized_at<now()-interval '30 days')
      AND (j.id IS NULL OR j.completed_at IS NOT NULL AND
          (NOT j.topic_only OR j.completed_at<now()-interval '30 days'))
    ORDER BY (m.entities IS NOT NULL),coalesce(m.organized_at,r.created_at),r.item_id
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
