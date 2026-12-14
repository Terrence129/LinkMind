-- Legacy reviews could only record exposure. New reviews mark only cited premises as such.
ALTER TABLE memory_social_context_dependency ADD COLUMN premise boolean NOT NULL DEFAULT true;
ALTER TABLE memory_social_context_dependency ALTER COLUMN premise SET DEFAULT false;
CREATE INDEX memory_job_active_claim ON memory_job(claim_id) WHERE claim_id IS NOT NULL;
CREATE INDEX memory_event_feed_time ON memory_social_event(feed_id,occurred_at);
CREATE INDEX memory_confirmed_actor ON memory_social_actor(owner_id,person_id) WHERE person_id IS NOT NULL;

-- Discover other names only through a confirmed link and a still readable speaker or native mention.
CREATE FUNCTION memory_actor_aliases(principal text,person uuid) RETURNS text[] LANGUAGE sql STABLE STRICT AS $$
    SELECT array_agg(DISTINCT p.source_name ORDER BY p.source_name)
    FROM memory_social_actor a JOIN memory_social_presence p ON p.actor_id=a.id AND p.owner_id=a.owner_id
    WHERE a.owner_id=principal AND a.person_id=person
$$;

DO $$
DECLARE constraint_name text;
BEGIN
    SELECT conname INTO STRICT constraint_name FROM pg_constraint
    WHERE conrelid='memory_revision'::regclass AND contype='c' AND pg_get_constraintdef(oid) LIKE '%collaboration_basis%';
    EXECUTE format('ALTER TABLE memory_revision DROP CONSTRAINT %I',constraint_name);
END $$;
ALTER TABLE memory_revision ADD CONSTRAINT memory_collaboration_basis CHECK (
    (basis_source_id IS NULL)=(collaboration_basis IS NULL)
    AND (collaboration_basis IS NULL OR collaboration_basis IN ('direct','reported','observed','inferred')));

-- Preserve V34 revocation and identity checks even when examining the old reasoning after a correction.
CREATE FUNCTION memory_derivation_available(item uuid,rev integer,check_premises boolean) RETURNS boolean
LANGUAGE sql STABLE AS $$
    WITH RECURSIVE required(item_id,revision,premise) AS (
        SELECT item,rev,true
        UNION
        SELECT d.context_item,d.context_revision,p.premise AND d.premise FROM required p JOIN memory_social_context_dependency d
            ON d.item_id=p.item_id AND d.revision=p.revision
    )
    SELECT NOT EXISTS (
        SELECT FROM required q JOIN memory_context_passage p USING (item_id,revision)
        JOIN memory_item i ON i.id=q.item_id
        WHERE NOT memory_origin_passage_visible(i.owner_id,p.source_id,p.source_version,p.quote)
    ) AND NOT EXISTS (
        SELECT FROM required q JOIN memory_social_participant p USING(item_id,revision)
        LEFT JOIN memory_social_actor a ON a.id=p.actor_id
        WHERE p.actor_id IS NOT NULL AND p.mapping_version IS DISTINCT FROM a.mapping_version
    ) AND NOT EXISTS (
        SELECT FROM required q
        WHERE (q.item_id,q.revision)<>(item,rev) AND NOT EXISTS (
            SELECT FROM memory_item i JOIN memory_evidence e ON e.item_id=i.id
            WHERE i.id=q.item_id AND NOT i.forgotten AND e.revision=q.revision AND NOT e.confirmation
              AND (NOT check_premises OR NOT q.premise OR i.id=item
                   OR (i.current_revision=q.revision AND NOT EXISTS (
                       SELECT FROM memory_applicability a WHERE a.item_id=i.id))
                   OR EXISTS (
                  SELECT FROM memory_applicability a WHERE a.item_id=i.id AND a.revision=q.revision
                    AND a.starts<=now() AND (a.ends IS NULL OR a.ends>now())))
              AND memory_origin_passage_visible(i.owner_id,e.source_id,e.source_version,e.quote)
              AND NOT EXISTS (SELECT FROM memory_evidence c WHERE c.item_id=e.item_id AND c.revision=e.revision AND c.confirmation
                  AND NOT memory_origin_passage_visible(i.owner_id,c.source_id,c.source_version,c.quote))
        )
    )
$$;

CREATE OR REPLACE FUNCTION memory_social_identity_current(item uuid,rev integer) RETURNS boolean
LANGUAGE sql STABLE AS $$
    SELECT memory_derivation_available(item,rev,true)
$$;

-- Only a visible, first-hand statement establishes authority over a commitment.
CREATE OR REPLACE FUNCTION memory_social_actor_can_update(event uuid,item uuid,rev integer) RETURNS boolean
LANGUAGE sql STABLE AS $$
    SELECT EXISTS(SELECT FROM memory_social_context next
      JOIN memory_revision r ON r.item_id=item AND r.revision=rev AND r.collaboration_basis='direct'
      JOIN memory_social_context prev ON prev.source_id=r.basis_source_id AND prev.owner_id=next.owner_id
      WHERE next.source_id=event AND next.matter_id=prev.matter_id
        AND (next.actor_id=prev.actor_id OR next.person_id=prev.person_id)
        AND EXISTS (SELECT FROM memory_supported_revision s WHERE s.owner_id=next.owner_id
                   AND s.item_id=item AND s.revision=rev))
$$;
