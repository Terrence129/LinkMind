CREATE OR REPLACE FUNCTION memory_private_links(principal text)
RETURNS TABLE(actor uuid,peer uuid,basis text,source_id uuid,corroboration uuid)
LANGUAGE sql STABLE AS $$
    WITH visible AS MATERIALIZED (
        SELECT e.*,s.occurred_at,a.application,a.speaker_key
        FROM memory_identity_evidence e
        JOIN memory_social_actor a ON a.id=e.actor AND a.owner_id=e.owner_id AND a.person_id IS NULL
        JOIN memory_reference_source s ON s.owner_id=e.owner_id AND s.source_id=e.source_id AND s.source_version=e.source_version
        WHERE e.owner_id=principal AND s.occurred_at>coalesce(a.dismissed_before,'-infinity')
          AND NOT EXISTS(SELECT FROM memory_source_exclusion x WHERE x.owner_id=principal AND x.source_id=e.source_id)
          AND NOT EXISTS (
              SELECT FROM memory_social_event old JOIN memory_social_event fresh ON fresh.feed_id=old.feed_id
              WHERE old.id=e.source_id AND old.channel_input->>'observation'='PROFILE'
                AND fresh.channel_input->>'observation'='PROFILE' AND fresh.occurred_at>old.occurred_at)
    ), evidence AS (
        SELECT * FROM visible v WHERE v.peer IS NULL OR NOT EXISTS (
            SELECT FROM visible later WHERE later.occurred_at>v.occurred_at
              AND (later.actor,later.peer) IN ((v.actor,v.peer),(v.peer,v.actor)))
    ), paired AS (
        SELECT a.actor,a.peer,'owner'::text AS basis,a.source_id,NULL::uuid AS corroboration
        FROM evidence a JOIN memory_social_actor b ON b.id=a.peer AND b.owner_id=principal AND b.person_id IS NULL
        WHERE a.same_person AND a.occurred_at>coalesce(b.dismissed_before,'-infinity')
        UNION ALL
        SELECT a.actor,b.actor,'reciprocal',a.source_id,b.source_id FROM evidence a JOIN evidence b
          ON a.application<>b.application AND a.other_key=b.speaker_key AND b.other_key=a.speaker_key
        WHERE a.actor<b.actor AND a.same_person AND b.same_person
    ), edges AS (
        SELECT * FROM paired
        UNION ALL SELECT peer,actor,basis,source_id,corroboration FROM paired
    ), unique_peers AS (
        SELECT actor FROM edges GROUP BY actor HAVING count(DISTINCT peer)=1
    )
    SELECT DISTINCT ON (l.actor) l.actor,l.peer,l.basis,l.source_id,l.corroboration
    FROM edges l JOIN unique_peers a ON a.actor=l.actor JOIN unique_peers b ON b.actor=l.peer
    WHERE EXISTS(SELECT FROM memory_social_presence v WHERE v.owner_id=principal AND v.actor_id=l.actor
                 AND NOT v.owner_speaker AND NOT v.assistant_speaker)
      AND EXISTS(SELECT FROM memory_social_presence v WHERE v.owner_id=principal AND v.actor_id=l.peer
                 AND NOT v.owner_speaker AND NOT v.assistant_speaker)
      AND NOT EXISTS(SELECT FROM evidence d WHERE NOT d.same_person
                     AND (d.actor,d.peer) IN ((l.actor,l.peer),(l.peer,l.actor)))
    ORDER BY l.actor,l.basis,l.source_id
$$;
