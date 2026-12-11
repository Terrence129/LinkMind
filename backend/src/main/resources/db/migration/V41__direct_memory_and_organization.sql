-- A prepared proposal from the earlier reviewer contract must be analysed again.
UPDATE memory_dream_job SET prepared_review=NULL, prepared_page=NULL, prepared_version=NULL
WHERE prepared_review IS NOT NULL;

ALTER TABLE memory_publication_result DROP CONSTRAINT memory_publication_result_outcome_check;
ALTER TABLE memory_publication_result ADD CHECK (outcome IN ('PUBLISHED','UPDATED','MERGED','PENDING','UNSAVED'));

CREATE TABLE memory_organization_job (
    item_id uuid NOT NULL,
    revision integer NOT NULL,
    turn_id uuid NOT NULL,
    owner_id text NOT NULL,
    available_at timestamptz NOT NULL DEFAULT now(),
    claim_id uuid,
    attempts integer NOT NULL DEFAULT 0,
    finished_at timestamptz,
    failure text,
    PRIMARY KEY(item_id,revision)
);
CREATE INDEX memory_organization_ready ON memory_organization_job(available_at) WHERE finished_at IS NULL;

CREATE TABLE memory_merge (
    owner_id text NOT NULL,
    item_id uuid NOT NULL,
    revision integer NOT NULL,
    target_item uuid NOT NULL,
    target_revision integer NOT NULL,
    PRIMARY KEY(item_id,revision),
    CHECK (item_id<>target_item)
);

CREATE FUNCTION memory_merge_target(principal text, original uuid, version integer)
RETURNS TABLE(item_id uuid, revision integer) LANGUAGE sql STABLE AS $$
    WITH RECURSIVE path(item_id,revision) AS (
        SELECT original,version
        UNION
        SELECT m.target_item,m.target_revision FROM path p
        JOIN memory_merge m ON m.owner_id=principal AND m.item_id=p.item_id AND m.revision=p.revision
    )
    SELECT p.item_id,p.revision FROM path p
    WHERE NOT EXISTS (SELECT FROM memory_merge m
                      WHERE m.owner_id=principal AND m.item_id=p.item_id AND m.revision=p.revision)
$$;

-- Only standalone private statements can be combined without changing grants or dependency semantics.
CREATE VIEW memory_organizable AS
SELECT r.owner_id,r.item_id,r.revision,r.statement,r.valid_from,r.valid_until,r.created_at,
       ARRAY(SELECT DISTINCT e.subject_scope FROM memory_evidence e
             WHERE e.item_id=r.item_id AND e.revision=r.revision ORDER BY e.subject_scope) AS scopes
FROM memory_supported_revision r
WHERE r.state='PUBLISHED' AND r.current_revision=r.revision AND r.revision=1 AND r.fields='{}'::jsonb
  AND NOT EXISTS (SELECT FROM memory_social_item s WHERE s.item_id=r.item_id)
  AND NOT EXISTS (SELECT FROM memory_grant g WHERE g.item_id=r.item_id)
  AND NOT EXISTS (SELECT FROM memory_context_passage p WHERE p.item_id=r.item_id)
  AND NOT EXISTS (SELECT FROM memory_social_context_dependency d WHERE d.item_id=r.item_id OR d.context_item=r.item_id)
  AND EXISTS (SELECT FROM memory_applicability a WHERE a.item_id=r.item_id AND a.revision=r.revision
                    AND a.starts=r.valid_from AND a.ends IS NOT DISTINCT FROM r.valid_until);
