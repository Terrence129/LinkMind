-- Evaluate each known origin against the current authorization view by its source key.
-- Keeping this probe parameterized avoids expanding every owner's text fragments before the anti-join.
CREATE FUNCTION memory_origin_passage_visible(principal text,source uuid,version text,passage text)
RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT EXISTS (SELECT FROM memory_fragment f
        WHERE f.owner_id=principal AND f.source_id=source AND f.source_version=version AND strpos(f.quote,passage)>0)
$$;

CREATE OR REPLACE FUNCTION memory_social_identity_current(item uuid,rev integer) RETURNS boolean
LANGUAGE sql STABLE AS $$
    WITH RECURSIVE required(item_id,revision) AS (
        SELECT item,rev
        UNION
        SELECT d.context_item,d.context_revision FROM required p JOIN memory_social_context_dependency d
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
              AND memory_origin_passage_visible(i.owner_id,e.source_id,e.source_version,e.quote)
              AND NOT EXISTS (SELECT FROM memory_evidence c WHERE c.item_id=e.item_id AND c.revision=e.revision AND c.confirmation
                  AND NOT memory_origin_passage_visible(i.owner_id,c.source_id,c.source_version,c.quote))
        )
    )
$$;
