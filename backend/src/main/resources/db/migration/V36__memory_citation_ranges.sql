-- Retrieval keeps its stable, previously issued ordinal locators. Citations address the original
-- source in zero-based Unicode code points, with an exclusive end (as in substring below).
DO $$ BEGIN
    EXECUTE 'CREATE VIEW memory_search_fragment AS ' || pg_get_viewdef('memory_fragment'::regclass,true);
END $$;

CREATE VIEW memory_reference_source AS
SELECT u.owner_id,u.source_id,u.turn_id,u.source_version,u.occurred_at,u.original FROM memory_user_source u
WHERE NOT EXISTS(SELECT FROM memory_revoked_source r WHERE r.owner_id=u.owner_id AND r.source_id=u.source_id)
UNION ALL
SELECT s.owner_id,s.source_id,s.turn_id,s.source_version,s.occurred_at,s.body FROM memory_social_context s
WHERE NOT EXISTS(SELECT FROM memory_revoked_source r WHERE r.owner_id=s.owner_id AND r.source_id IN(s.source_id,s.original_basis))
  AND (s.origin_id IS NULL OR EXISTS(SELECT FROM memory_social_context o WHERE o.owner_id=s.owner_id AND o.source_id=s.origin_id));

CREATE FUNCTION memory_range_visible(principal text,src uuid,ver text,original text,lo integer,hi integer)
RETURNS boolean LANGUAGE plpgsql STABLE AS $$
BEGIN
    IF lo<0 OR hi<=lo OR hi>char_length(original) THEN RETURN false; END IF;
    IF NOT EXISTS (SELECT FROM memory_forget_scope h WHERE h.owner_id=principal AND
        (h.source_id=src OR EXISTS (SELECT FROM memory_social_context s WHERE s.owner_id=principal
         AND s.source_id=src AND s.original_basis=h.source_id))) THEN RETURN true; END IF;
    -- Preserve the visibility of each legacy fragment, including repeated quotations and
    -- tombstones on an observed event's original source. Never bridge a hidden fragment.
    RETURN NOT EXISTS (
        WITH parts AS (SELECT m[1] AS part,ord FROM regexp_matches(original,
            E'[^。！？；.!?;\r\n]*[。！？；.!?;]|[^。！？；.!?;\r\n]+|[\r\n]+','g') WITH ORDINALITY t(m,ord)),
        bounds AS (SELECT part,sum(char_length(part)) OVER (ORDER BY ord) AS stop FROM parts)
        SELECT FROM bounds b WHERE stop>lo AND stop-char_length(part)<hi AND btrim(part,E' \t\n\r')<>''
        AND NOT EXISTS (SELECT FROM memory_search_fragment f WHERE f.owner_id=principal AND f.source_id=src
            AND f.source_version=ver AND f.quote=btrim(b.part)));
END $$;

CREATE FUNCTION memory_resolve_reference(principal text,src uuid,passage text,at_start integer DEFAULT NULL)
RETURNS TABLE(source_version text,start_offset integer,end_offset integer) LANGUAGE sql STABLE AS $$
    SELECT s.source_version,p.start_at,p.start_at+char_length(passage)
    FROM memory_reference_source s CROSS JOIN LATERAL (SELECT coalesce(at_start,strpos(s.original,passage)-1) AS start_at) p
    WHERE s.owner_id=principal AND s.source_id=src AND length(btrim(passage))>0 AND p.start_at>=0
      AND substring(s.original FROM p.start_at+1 FOR char_length(passage))=passage
      AND memory_range_visible(principal,src,s.source_version,s.original,p.start_at,p.start_at+char_length(passage))
$$;

CREATE TABLE memory_citation_range (
    owner_id text NOT NULL, source_id uuid NOT NULL, source_version text NOT NULL,
    start_offset integer NOT NULL, end_offset integer NOT NULL, crosses_fragments boolean NOT NULL DEFAULT false,
    PRIMARY KEY(owner_id,source_id,source_version,start_offset,end_offset),
    CHECK(start_offset>=0 AND end_offset>start_offset)
);

CREATE VIEW memory_visible_reference AS
SELECT s.owner_id,s.source_id,s.turn_id,s.source_version,s.occurred_at,r.crosses_fragments,r.start_offset,r.end_offset,
       substring(s.original FROM r.start_offset+1 FOR r.end_offset-r.start_offset) AS quote
FROM memory_citation_range r JOIN memory_reference_source s USING(owner_id,source_id,source_version)
WHERE memory_range_visible(s.owner_id,s.source_id,s.source_version,s.original,r.start_offset,r.end_offset);

-- Use recorded ranges for evidence validation, without changing lexical ranking or fragment ordinals.
CREATE OR REPLACE VIEW memory_fragment AS SELECT * FROM memory_search_fragment
UNION ALL SELECT owner_id,source_id,turn_id,source_version,occurred_at,0::bigint,quote FROM memory_visible_reference WHERE crosses_fragments;

-- Reconstruct real positions only. Never turn a historical paraphrase into a new quotation.
INSERT INTO memory_citation_range(owner_id,source_id,source_version,start_offset,end_offset) SELECT DISTINCT i.owner_id,e.source_id,e.source_version,p.start_offset,p.end_offset
FROM memory_evidence e JOIN memory_item i ON i.id=e.item_id CROSS JOIN LATERAL
 memory_resolve_reference(i.owner_id,e.source_id,e.quote) p WHERE p.source_version=e.source_version
ON CONFLICT DO NOTHING;

-- Withdraw unreviewed legacy derivations from ordinary reads, applicability and grants.
-- Owner-confirmed revisions and statements identical to an entire supported quotation retain their state.
CREATE TEMP TABLE memory_legacy_pending ON COMMIT DROP AS
WITH RECURSIVE invalid AS (SELECT r.item_id,r.revision FROM memory_revision r
WHERE r.state='PUBLISHED' AND NOT EXISTS(SELECT FROM memory_evidence e WHERE e.item_id=r.item_id
 AND e.revision=r.revision AND (e.confirmation OR btrim(e.quote)=btrim(r.statement)))
UNION SELECT d.item_id,d.revision FROM invalid x JOIN memory_social_context_dependency d
 ON (d.context_item,d.context_revision)=(x.item_id,x.revision))
SELECT DISTINCT item_id,revision FROM invalid;
UPDATE memory_revision r SET state='PENDING' FROM memory_legacy_pending p WHERE (r.item_id,r.revision)=(p.item_id,p.revision);
DELETE FROM memory_applicability a USING memory_legacy_pending p WHERE (a.item_id,a.revision)=(p.item_id,p.revision);
UPDATE memory_revision r SET base_revision=0 FROM memory_item i WHERE r.item_id=i.id AND r.revision=i.current_revision
 AND EXISTS (SELECT FROM memory_legacy_pending p WHERE (p.item_id,p.revision)=(r.item_id,r.revision));
UPDATE memory_item i SET current_revision=0 FROM memory_legacy_pending p WHERE (i.id,i.current_revision)=(p.item_id,p.revision);
UPDATE memory_owner o SET version=version+1 WHERE EXISTS(SELECT FROM memory_item i JOIN memory_legacy_pending p ON p.item_id=i.id WHERE i.owner_id=o.owner_id);

CREATE FUNCTION memory_register_reference(principal text,src uuid,ver text,passage text)
RETURNS void LANGUAGE sql AS $$
 INSERT INTO memory_citation_range
 SELECT principal,src,ver,p.start_offset,p.end_offset,NOT EXISTS(SELECT FROM memory_search_fragment f
   WHERE f.owner_id=principal AND f.source_id=src AND f.source_version=ver AND strpos(f.quote,passage)>0)
 FROM memory_resolve_reference(principal,src,passage) p WHERE p.source_version=ver
 ON CONFLICT DO NOTHING
$$;

-- Preserve identifiers, versions and decimal numbers within a review excerpt. The original
-- character positions include intervening whitespace; source search continues to use its old units.
CREATE FUNCTION memory_review_ranges(body text)
RETURNS TABLE(quote text,start_offset integer,end_offset integer) LANGUAGE sql IMMUTABLE AS $$
 WITH chunks AS (SELECT m[1] AS piece,ord FROM regexp_matches(body,
 E'(?:[^。！？；.!?;\r\n]|\\.(?=[[:alnum:]]))+(?:[。！？；.!?;]|$)?|[。！？；.!?;]|[\r\n]+','g') WITH ORDINALITY AS t(m,ord)),
 positions AS (SELECT piece,(sum(length(piece)) OVER(ORDER BY ord)-length(piece))::integer AS pos FROM chunks)
 SELECT btrim(piece),pos+length(piece)-length(ltrim(piece)),pos+length(rtrim(piece)) FROM positions
 WHERE btrim(piece,E' \t\r\n')<>''
$$;

CREATE OR REPLACE FUNCTION memory_origin_passage_visible(principal text,source uuid,version text,passage text)
RETURNS boolean LANGUAGE sql STABLE AS $$
 SELECT EXISTS (SELECT FROM memory_resolve_reference(principal,source,passage) x WHERE x.source_version=version)
$$;
