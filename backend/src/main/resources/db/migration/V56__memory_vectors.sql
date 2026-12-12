-- Shared extension, schema-local data. A vector is neither a topic nor evidence.
CREATE EXTENSION IF NOT EXISTS vector WITH SCHEMA public;
CREATE TABLE memory_embedding (
    owner_id text NOT NULL, item_id uuid NOT NULL, revision integer NOT NULL,
    e5_small_v1 public.vector(384) NOT NULL, PRIMARY KEY(item_id,revision)
);
INSERT INTO memory_embedding
SELECT owner_id,item_id,revision,e5_small_v1::public.vector(384)
FROM memory_topic_member WHERE e5_small_v1 IS NOT NULL;
ALTER TABLE memory_topic_member DROP COLUMN e5_small_v1;
DROP FUNCTION memory_similarity(real[],real[]);
CREATE INDEX memory_embedding_owner ON memory_embedding(owner_id);


-- Scope settings to this call. Iteration lets selective owner/time filters fetch more
-- candidates. The caller still has to validate the original evidence and subject.
CREATE FUNCTION memory_nearest(principal text, q public.vector, since_time timestamptz, until_time timestamptz)
RETURNS TABLE(item_id uuid,revision integer,similarity double precision)
LANGUAGE sql STABLE STRICT SET hnsw.iterative_scan='strict_order' SET hnsw.ef_search=400
BEGIN ATOMIC
    SELECT e.item_id,e.revision,1-(e.e5_small_v1 OPERATOR(public.<=>) q)
    FROM memory_embedding e
    JOIN memory_item i ON i.id=e.item_id AND i.owner_id=e.owner_id
    JOIN memory_revision r USING(item_id,revision)
    JOIN memory_applicability a USING(item_id,revision)
    WHERE e.owner_id=principal AND NOT i.forgotten AND r.state='PUBLISHED'
      AND a.starts<until_time AND (a.ends IS NULL OR a.ends>since_time)
    ORDER BY e.e5_small_v1 OPERATOR(public.<=>) q LIMIT 48;
END;
