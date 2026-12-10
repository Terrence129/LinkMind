-- An attributed passage remains owned by its source owner. The subject only narrows retrieval.
ALTER TABLE memory_evidence ADD COLUMN subject_scope text,
    ADD COLUMN subject_mention text,
    ADD CONSTRAINT memory_subject_evidence CHECK (
        (subject_scope IS NULL AND subject_mention IS NULL) OR
        (subject_scope IN ('owner','other') AND subject_mention IS NOT NULL
            AND length(subject_mention) BETWEEN 1 AND 200 AND strpos(quote,subject_mention)>0)
    );

CREATE INDEX memory_subject_by_source ON memory_evidence(source_id,source_version,subject_scope)
    WHERE subject_scope IS NOT NULL;

CREATE FUNCTION memory_passage_matches_subject(principal text, src uuid, version text, passage text, sought text)
RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT NOT EXISTS (
        SELECT FROM memory_evidence e JOIN memory_item i ON i.id=e.item_id AND i.owner_id=principal
        JOIN memory_revision r ON r.item_id=e.item_id AND r.revision=e.revision
        WHERE e.source_id=src AND e.source_version=version AND e.subject_scope IS NOT NULL
          AND e.subject_scope<>sought AND NOT i.forgotten AND i.current_revision=e.revision
          AND NOT e.confirmation AND r.state='PUBLISHED' AND strpos(passage,e.quote)>0
    )
$$;
