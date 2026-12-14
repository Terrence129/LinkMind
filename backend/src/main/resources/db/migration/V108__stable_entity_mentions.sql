-- Identity is independent of labels, types and topics. Only a live revision can expose it.
CREATE TABLE memory_entity (
    owner_id text NOT NULL,
    entity_id uuid NOT NULL,
    PRIMARY KEY(owner_id,entity_id)
);

CREATE TABLE memory_entity_ref (
    owner_id text NOT NULL,
    item_id uuid NOT NULL,
    revision integer NOT NULL,
    mention integer NOT NULL, -- 1-based character position, negative for implicit or legacy mentions
    entity_id uuid NOT NULL,
    label text NOT NULL,
    kinds text[] NOT NULL,
    role text NOT NULL,
    basis text NOT NULL,
    PRIMARY KEY(item_id,revision,mention),
    FOREIGN KEY(owner_id,entity_id) REFERENCES memory_entity,
    FOREIGN KEY(owner_id,item_id) REFERENCES memory_item(owner_id,id) ON DELETE CASCADE,
    FOREIGN KEY(item_id,revision) REFERENCES memory_revision ON DELETE CASCADE
);
CREATE INDEX memory_entity_lookup ON memory_entity_ref(owner_id,entity_id,item_id,revision);

-- NULL and [] previously distinguished unprocessed and reviewed-with-no-mentions.
ALTER TABLE memory_topic_member ADD COLUMN entities_reviewed boolean NOT NULL DEFAULT false;
UPDATE memory_topic_member SET entities_reviewed=true WHERE entities IS NOT NULL;

CREATE TEMP TABLE old_mentions ON COMMIT DROP AS
SELECT t.owner_id,t.item_id,t.revision,
    CASE WHEN x.kind='owner' THEN -1 WHEN x.kind='assistant' THEN -2
         WHEN strpos(r.statement,x.label)>0 AND count(*) OVER
             (PARTITION BY t.item_id,t.revision,strpos(r.statement,x.label))=1
         THEN strpos(r.statement,x.label) ELSE -2-j.ord::integer END AS mention,
    CASE WHEN x.kind IN ('owner','assistant') THEN md5(t.owner_id||'/'||x.kind)::uuid ELSE x.id END AS entity_id,
    x.label,array_remove(ARRAY[x.kind],NULL) AS kinds,coalesce(x.role,'') AS role,coalesce(x.basis,'note') AS basis
FROM memory_topic_member t
JOIN memory_revision r USING(item_id,revision)
CROSS JOIN LATERAL jsonb_array_elements(t.entities) WITH ORDINALITY j(obj,ord)
CROSS JOIN LATERAL jsonb_to_record(j.obj) x(id uuid,label text,kind text,role text,basis text);

INSERT INTO memory_entity SELECT DISTINCT owner_id,entity_id FROM old_mentions;
INSERT INTO memory_entity_ref SELECT * FROM old_mentions;
DO $$
BEGIN
    IF (SELECT count(*) FROM memory_entity_ref) <> (SELECT coalesce(sum(jsonb_array_length(entities)),0) FROM memory_topic_member)
       OR EXISTS (TABLE old_mentions EXCEPT ALL TABLE memory_entity_ref)
       OR EXISTS (SELECT FROM memory_topic_member WHERE entities_reviewed <> (entities IS NOT NULL))
    THEN RAISE EXCEPTION 'Entity migration did not preserve mentions or coverage'; END IF;
END $$;

-- Keep account associations reversible. Only the reader resolves current account links.
DROP FUNCTION memory_entity_members(text,uuid[]);
CREATE FUNCTION memory_entity_members(principal text, items uuid[] DEFAULT NULL, target uuid DEFAULT NULL)
RETURNS TABLE(item_id uuid,revision integer,entity_id uuid,label text,kind text,role text,basis text,
              episode_id uuid,actor uuid,application text,account text,kinds text[])
LANGUAGE sql STABLE AS $$
WITH people AS (
    SELECT b.item_id,b.revision,s.actor_id,s.owner_speaker,s.assistant_speaker,'发言人' AS role
    FROM memory_social_context s JOIN memory_revision b ON b.basis_source_id=s.source_id
    WHERE s.owner_id=principal AND (items IS NULL OR b.item_id=ANY(items))
    UNION ALL
    SELECT p.item_id,p.revision,p.actor_id,false,false,p.role
    FROM memory_social_participant p JOIN memory_item i ON i.id=p.item_id
    WHERE i.owner_id=principal AND p.actor_id IS NOT NULL AND (items IS NULL OR p.item_id=ANY(items))
), links AS MATERIALIZED (
    SELECT actor,peer FROM memory_private_links(principal) WHERE EXISTS (SELECT FROM people)
), accounts AS MATERIALIZED (
    SELECT p.item_id,p.revision,
      CASE WHEN p.owner_speaker THEN md5(principal||'/owner')::uuid
           WHEN p.assistant_speaker THEN md5(principal||'/assistant')::uuid
           ELSE coalesce(a.person_id,least(a.id,k.peer)) END AS entity_id,
      CASE WHEN p.owner_speaker THEN '本人' WHEN p.assistant_speaker THEN '助手'
           ELSE coalesce(a.person_name,a.source_name) END AS label,
      CASE WHEN p.owner_speaker THEN 'owner' WHEN p.assistant_speaker THEN 'assistant' ELSE 'person' END AS kind,
      p.role,a.id AS actor,a.application,a.speaker_key AS account
    FROM people p JOIN memory_social_actor a ON a.id=p.actor_id AND a.owner_id=principal
    LEFT JOIN links k ON k.actor=a.id
), candidates AS MATERIALIZED (
    SELECT a.*,ARRAY[a.kind] AS kinds,NULL::text AS basis FROM accounts a
    WHERE target IS NULL OR a.entity_id=target
    UNION ALL
    SELECT x.item_id,x.revision,x.entity_id,x.label,x.kinds[1],x.role,NULL::uuid,NULL,NULL,x.kinds,x.basis
    FROM memory_entity_ref x
    WHERE x.owner_id=principal AND (items IS NULL OR x.item_id=ANY(items))
      AND (target IS NULL OR x.entity_id=target)
      AND NOT EXISTS (SELECT FROM accounts a WHERE a.item_id=x.item_id AND a.revision=x.revision
                      AND a.entity_id=x.entity_id AND a.role=x.role)
)
SELECT c.item_id,c.revision,c.entity_id,c.label,c.kind,c.role,coalesce(b.collaboration_basis,c.basis),
       coalesce(t.episode_id,b.basis_source_id),c.actor,c.application,c.account,c.kinds
FROM candidates c
JOIN memory_supported_revision r USING(item_id,revision)
JOIN memory_applicability a USING(item_id,revision)
JOIN memory_revision b USING(item_id,revision)
LEFT JOIN memory_topic_member t ON t.owner_id=principal AND t.item_id=c.item_id AND t.revision=c.revision
WHERE r.owner_id=principal AND r.state='PUBLISHED' AND a.starts<=now() AND (a.ends IS NULL OR a.ends>now())
$$;

ALTER TABLE memory_topic_member DROP COLUMN entities;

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
      AND (NOT coalesce(m.entities_reviewed,false) OR m.organized_at<now()-interval '30 days')
      AND (j.id IS NULL OR j.completed_at IS NOT NULL AND
          (NOT j.topic_only OR j.completed_at<now()-interval '30 days'))
    ORDER BY coalesce(m.entities_reviewed,false),coalesce(m.organized_at,r.created_at),r.item_id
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
