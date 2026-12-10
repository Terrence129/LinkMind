-- An observed revision can derive a sentence from other revisions that were in the model request.
CREATE TABLE memory_social_context_dependency (
    item_id uuid NOT NULL, revision integer NOT NULL,
    context_item uuid NOT NULL, context_revision integer NOT NULL,
    PRIMARY KEY(item_id,revision,context_item,context_revision),
    CHECK ((item_id,revision)<>(context_item,context_revision))
);
CREATE INDEX memory_social_context_origin ON memory_social_context_dependency(context_item,context_revision);
INSERT INTO memory_social_context_dependency
SELECT r.item_id,r.revision,r.item_id,r.base_revision
FROM memory_revision r JOIN memory_social_basis b USING(item_id,revision)
JOIN memory_revision base ON base.item_id=r.item_id AND base.revision=r.base_revision;

CREATE OR REPLACE FUNCTION memory_social_identity_current(item uuid,rev integer) RETURNS boolean
LANGUAGE sql STABLE AS $$
    WITH RECURSIVE required(item_id,revision) AS (
        SELECT item,rev
        UNION
        SELECT d.context_item,d.context_revision FROM required p JOIN memory_social_context_dependency d
            ON d.item_id=p.item_id AND d.revision=p.revision
    )
    SELECT NOT EXISTS (
        SELECT FROM required q JOIN memory_social_participant p USING(item_id,revision)
        LEFT JOIN memory_social_actor a ON a.id=p.actor_id
        WHERE p.actor_id IS NOT NULL AND p.mapping_version IS DISTINCT FROM a.mapping_version
    ) AND NOT EXISTS (
        SELECT FROM required q
        WHERE (q.item_id,q.revision)<>(item,rev) AND NOT EXISTS (
            SELECT FROM memory_item i JOIN memory_evidence e ON e.item_id=i.id
            JOIN memory_fragment f ON f.owner_id=i.owner_id AND f.source_id=e.source_id AND f.source_version=e.source_version
                AND strpos(f.quote,e.quote)>0
            WHERE i.id=q.item_id AND NOT i.forgotten AND e.revision=q.revision AND NOT e.confirmation
              AND NOT EXISTS (SELECT FROM memory_evidence c WHERE c.item_id=e.item_id AND c.revision=e.revision AND c.confirmation
                  AND NOT EXISTS (SELECT FROM memory_fragment cf WHERE cf.owner_id=i.owner_id AND cf.source_id=c.source_id
                      AND cf.source_version=c.source_version AND strpos(cf.quote,c.quote)>0))
        )
    )
$$;
