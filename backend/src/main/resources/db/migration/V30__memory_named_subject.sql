ALTER TABLE memory_evidence DROP CONSTRAINT memory_subject_evidence;
ALTER TABLE memory_evidence ADD CONSTRAINT memory_subject_evidence CHECK (
    (subject_scope IS NULL AND subject_mention IS NULL) OR
    (subject_scope IS NOT NULL AND subject_scope IN ('owner','other') AND subject_mention IS NOT NULL
        AND length(subject_mention) BETWEEN 1 AND 200 AND strpos(quote,subject_mention)>0)
);

-- Scope is relevance metadata only. The caller first selects evidence within the authenticated reader's view.
CREATE FUNCTION memory_passage_matches_subject(principal text, src uuid, version text, passage text,
                                             sought text, named text)
RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT NOT EXISTS (
        SELECT FROM memory_evidence e JOIN memory_item i ON i.id=e.item_id AND i.owner_id=principal
        JOIN memory_revision r ON r.item_id=e.item_id AND r.revision=e.revision
        WHERE e.source_id=src AND e.source_version=version AND e.subject_scope IS NOT NULL
          AND NOT i.forgotten AND i.current_revision=e.revision AND NOT e.confirmation AND r.state='PUBLISHED'
          AND strpos(passage,e.quote)>0
          AND CASE WHEN named IS NULL THEN e.subject_scope<>sought
                   ELSE strpos(e.subject_mention,named)=0 AND strpos(named,e.subject_mention)=0 END
    )
$$;
