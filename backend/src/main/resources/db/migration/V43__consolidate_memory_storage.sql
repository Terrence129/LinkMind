-- Keep item, revision, source and operation identities so existing citations and receipts survive.
DO $$
BEGIN
    IF EXISTS (SELECT FROM memory_social_item s
               LEFT JOIN memory_item i ON i.id=s.item_id AND i.owner_id=s.owner_id WHERE i.id IS NULL)
       OR EXISTS (SELECT FROM memory_social_basis b LEFT JOIN memory_revision r USING(item_id,revision)
                  WHERE r.item_id IS NULL)
       OR EXISTS (
           SELECT FROM memory_merge m
           LEFT JOIN memory_item source ON source.id=m.item_id AND source.owner_id=m.owner_id
           LEFT JOIN memory_item target ON target.id=m.target_item AND target.owner_id=m.owner_id
           LEFT JOIN memory_revision sr ON (sr.item_id,sr.revision)=(source.id,m.revision)
           LEFT JOIN memory_revision tr ON (tr.item_id,tr.revision)=(target.id,m.target_revision)
           WHERE sr.item_id IS NULL OR tr.item_id IS NULL
              OR NOT EXISTS (SELECT FROM memory_merge_target(m.owner_id,m.item_id,m.revision))
       ) THEN
        RAISE EXCEPTION 'Inconsistent memory item, revision or merge at the storage upgrade';
    END IF;
    IF EXISTS (SELECT FROM memory_publication_result p LEFT JOIN memory_dream_job j USING(turn_id)
               WHERE j.turn_id IS NULL)
       OR EXISTS (SELECT FROM memory_publication_result p JOIN memory_dream_job j USING(turn_id)
                  GROUP BY j.owner_id,p.operation_id HAVING count(*)>1) THEN
        RAISE EXCEPTION 'Memory analysis results must identify one owner and turn per operation';
    END IF;
END $$;

ALTER TABLE memory_item ADD COLUMN matter_id uuid;
UPDATE memory_item i SET matter_id=s.matter_id FROM memory_social_item s WHERE i.id=s.item_id;
CREATE INDEX memory_item_matter ON memory_item(owner_id,matter_id) WHERE matter_id IS NOT NULL;

ALTER TABLE memory_revision
    ADD COLUMN basis_source_id uuid,
    ADD COLUMN collaboration_basis text,
    ADD COLUMN merged_into_item uuid,
    ADD COLUMN merged_into_revision integer,
    ADD CHECK ((basis_source_id IS NULL)=(collaboration_basis IS NULL)
               AND (collaboration_basis IS NULL OR collaboration_basis IN ('direct','reported','inferred'))),
    ADD CHECK ((merged_into_item IS NULL)=(merged_into_revision IS NULL)
               AND (merged_into_item IS NULL OR (merged_into_item<>item_id AND merged_into_revision>0)));
UPDATE memory_revision r SET basis_source_id=b.source_id,collaboration_basis=b.basis
FROM memory_social_basis b WHERE (r.item_id,r.revision)=(b.item_id,b.revision);
UPDATE memory_revision r SET merged_into_item=m.target_item,merged_into_revision=m.target_revision
FROM memory_merge m WHERE (r.item_id,r.revision)=(m.item_id,m.revision);
CREATE INDEX memory_revision_basis ON memory_revision(basis_source_id) WHERE basis_source_id IS NOT NULL;

CREATE OR REPLACE FUNCTION memory_social_roles(item uuid,rev integer) RETURNS jsonb
LANGUAGE sql STABLE AS $$
    SELECT jsonb_build_object('basis',r.collaboration_basis,'participants',coalesce((
        SELECT jsonb_agg(jsonb_strip_nulls(jsonb_build_object('role',p.role,'mention',p.mention,
            'actorId',a.id,'personId',a.person_id,'confirmedName',a.person_name)) ORDER BY p.position)
        FROM memory_social_participant p LEFT JOIN memory_social_actor a
          ON a.id=p.actor_id AND a.mapping_version=p.mapping_version
        WHERE p.item_id=r.item_id AND p.revision=r.revision),'[]'::jsonb))
    FROM memory_revision r WHERE r.item_id=item AND r.revision=rev AND r.collaboration_basis IS NOT NULL
$$;

CREATE OR REPLACE FUNCTION memory_social_actor_can_update(event uuid,item uuid,rev integer) RETURNS boolean
LANGUAGE sql STABLE AS $$
    SELECT EXISTS(SELECT FROM memory_social_context next
      JOIN memory_revision r ON r.item_id=item AND r.revision=rev
      JOIN memory_social_context prev ON prev.source_id=r.basis_source_id AND prev.owner_id=next.owner_id
      JOIN memory_social_actor a ON a.id=next.actor_id JOIN memory_social_actor old ON old.id=prev.actor_id
      WHERE next.source_id=event AND next.matter_id=prev.matter_id
        AND (a.id=old.id OR (a.person_id IS NOT NULL AND a.person_id=old.person_id)))
$$;

CREATE OR REPLACE FUNCTION memory_merge_target(principal text, original uuid, version integer)
RETURNS TABLE(item_id uuid, revision integer) LANGUAGE sql STABLE AS $$
    WITH RECURSIVE path(item_id,revision) AS (
        SELECT original,version
        UNION
        SELECT r.merged_into_item,r.merged_into_revision FROM path p
        JOIN memory_item i ON i.id=p.item_id AND i.owner_id=principal
        JOIN memory_revision r ON r.item_id=p.item_id AND r.revision=p.revision
        WHERE r.merged_into_item IS NOT NULL
    )
    SELECT p.item_id,p.revision FROM path p
    WHERE NOT EXISTS (SELECT FROM memory_revision r JOIN memory_item i ON i.id=r.item_id
                      WHERE i.owner_id=principal AND r.item_id=p.item_id AND r.revision=p.revision
                        AND r.merged_into_item IS NOT NULL)
$$;

CREATE OR REPLACE VIEW memory_organizable AS
SELECT r.owner_id,r.item_id,r.revision,r.statement,r.valid_from,r.valid_until,r.created_at,
       ARRAY(SELECT DISTINCT e.subject_scope FROM memory_evidence e
             WHERE e.item_id=r.item_id AND e.revision=r.revision ORDER BY e.subject_scope) AS scopes
FROM memory_supported_revision r JOIN memory_item i ON i.id=r.item_id
WHERE r.state='PUBLISHED' AND r.current_revision=r.revision AND r.revision=1 AND r.fields='{}'::jsonb
  AND i.matter_id IS NULL
  AND NOT EXISTS (SELECT FROM memory_grant g WHERE g.item_id=r.item_id)
  AND NOT EXISTS (SELECT FROM memory_context_passage p WHERE p.item_id=r.item_id)
  AND NOT EXISTS (SELECT FROM memory_social_context_dependency d WHERE d.item_id=r.item_id OR d.context_item=r.item_id)
  AND EXISTS (SELECT FROM memory_applicability a WHERE a.item_id=r.item_id AND a.revision=r.revision
                    AND a.starts=r.valid_from AND a.ends IS NOT DISTINCT FROM r.valid_until);

CREATE TABLE memory_source_exclusion (
    owner_id text NOT NULL,
    source_id uuid NOT NULL,
    scope text NOT NULL,
    source_version text,
    quote text,
    quote_hash text GENERATED ALWAYS AS (md5(quote)) STORED,
    operation_id uuid,
    revoked_at timestamptz,
    CHECK ((scope='SOURCE' AND source_version IS NULL AND quote IS NULL
           AND operation_id IS NOT NULL AND revoked_at IS NOT NULL)
       OR (scope='PASSAGE' AND source_version IS NOT NULL AND quote IS NOT NULL
           AND operation_id IS NULL AND revoked_at IS NULL))
);
CREATE UNIQUE INDEX memory_exclusion_source ON memory_source_exclusion(owner_id,source_id) WHERE scope='SOURCE';
CREATE UNIQUE INDEX memory_exclusion_passage ON memory_source_exclusion(owner_id,source_id,source_version,quote_hash) WHERE scope='PASSAGE';
INSERT INTO memory_source_exclusion(owner_id,source_id,scope,operation_id,revoked_at)
SELECT owner_id,source_id,'SOURCE',operation_id,revoked_at FROM memory_revoked_source;
INSERT INTO memory_source_exclusion(owner_id,source_id,scope,source_version,quote)
SELECT owner_id,source_id,'PASSAGE',source_version,quote FROM memory_forget_scope;

CREATE OR REPLACE VIEW memory_reference_source AS
SELECT u.owner_id,u.source_id,u.turn_id,u.source_version,u.occurred_at,u.original,u.source_id AS original_basis
FROM memory_user_source u
WHERE NOT EXISTS (SELECT FROM memory_source_exclusion x
                  WHERE x.scope='SOURCE' AND x.owner_id=u.owner_id AND x.source_id=u.source_id)
UNION ALL
SELECT s.owner_id,s.source_id,s.turn_id,s.source_version,s.occurred_at,s.body,s.original_basis
FROM memory_social_context s
WHERE NOT EXISTS (SELECT FROM memory_source_exclusion x
                  WHERE x.scope='SOURCE' AND x.owner_id=s.owner_id AND x.source_id IN(s.source_id,s.original_basis))
  AND (s.origin_id IS NULL OR EXISTS (SELECT FROM memory_social_context o
                                     WHERE o.owner_id=s.owner_id AND o.source_id=s.origin_id));

-- Keep legacy search ordinals and apply both exclusions using the authoritative source.
CREATE OR REPLACE VIEW memory_search_fragment AS
SELECT s.owner_id,s.source_id,s.turn_id,s.source_version,s.occurred_at,f.ordinal,btrim(f.passage) AS quote
FROM memory_reference_source s CROSS JOIN LATERAL
     regexp_split_to_table(s.original,E'(?<=[。！？；.!?;])|[\r\n]+') WITH ORDINALITY AS f(passage,ordinal)
WHERE btrim(f.passage)<>'' AND NOT EXISTS (
    SELECT FROM memory_source_exclusion h
    WHERE h.scope='PASSAGE' AND h.owner_id=s.owner_id AND h.source_id IN(s.source_id,s.original_basis)
      AND (h.source_version<>s.source_version OR strpos(f.passage,h.quote)>0 OR strpos(h.quote,f.passage)>0));

CREATE OR REPLACE FUNCTION memory_range_visible(principal text,src uuid,ver text,original text,lo integer,hi integer)
RETURNS boolean LANGUAGE plpgsql STABLE AS $$
BEGIN
    IF lo<0 OR hi<=lo OR hi>char_length(original) THEN RETURN false; END IF;
    IF NOT EXISTS (SELECT FROM memory_source_exclusion h WHERE h.scope='PASSAGE' AND h.owner_id=principal AND
        (h.source_id=src OR EXISTS (SELECT FROM memory_social_context s WHERE s.owner_id=principal
         AND s.source_id=src AND s.original_basis=h.source_id))) THEN RETURN true; END IF;
    RETURN NOT EXISTS (
        WITH parts AS (SELECT m[1] AS part,ord FROM regexp_matches(original,
            E'[^。！？；.!?;\r\n]*[。！？；.!?;]|[^。！？；.!?;\r\n]+|[\r\n]+','g') WITH ORDINALITY t(m,ord)),
        bounds AS (SELECT part,sum(char_length(part)) OVER (ORDER BY ord) AS stop FROM parts)
        SELECT FROM bounds b WHERE stop>lo AND stop-char_length(part)<hi AND btrim(part,E' \t\r\n')<>''
        AND NOT EXISTS (SELECT FROM memory_search_fragment f WHERE f.owner_id=principal AND f.source_id=src
            AND f.source_version=ver AND f.quote=btrim(b.part)));
END $$;

ALTER TABLE memory_dream_job RENAME TO memory_job;
ALTER TABLE memory_job RENAME COLUMN prepared_review TO prepared_analysis;
ALTER TABLE memory_job DROP CONSTRAINT memory_dream_job_pkey,
    ADD COLUMN kind text NOT NULL DEFAULT 'ANALYZE',
    ADD COLUMN id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    ADD COLUMN item_id uuid,
    ADD COLUMN item_revision integer,
    ADD CHECK (
        (kind='ANALYZE' AND item_id IS NULL AND item_revision IS NULL)
        OR (kind='ORGANIZE' AND item_id IS NOT NULL AND item_revision IS NOT NULL AND item_revision>0
            AND import_id IS NULL AND import_source IS NULL AND stopped_at IS NULL)
    );
CREATE UNIQUE INDEX memory_job_analysis_turn ON memory_job(turn_id) WHERE kind='ANALYZE';
CREATE UNIQUE INDEX memory_job_organization_revision ON memory_job(item_id,item_revision) WHERE kind='ORGANIZE';
DROP INDEX memory_dream_ready;
CREATE INDEX memory_job_ready ON memory_job(kind,owner_id,available_at,turn_id) WHERE completed_at IS NULL;
INSERT INTO memory_job(kind,owner_id,turn_id,item_id,item_revision,available_at,claim_id,attempt,completed_at,last_failure)
SELECT 'ORGANIZE',owner_id,turn_id,item_id,revision,available_at,claim_id,attempts,finished_at,failure
FROM memory_organization_job;

ALTER TABLE memory_receipt RENAME TO memory_operation;
ALTER TABLE memory_operation ALTER COLUMN fingerprint DROP NOT NULL, ALTER COLUMN result DROP NOT NULL,
    ADD COLUMN analysis_turn_id uuid,
    ADD COLUMN source_id uuid,
    ADD COLUMN outcome text,
    ADD COLUMN reason text,
    ADD COLUMN item_id uuid,
    ADD COLUMN revision integer,
    ADD CHECK ((fingerprint IS NULL)=(result IS NULL)),
    ADD CHECK ((analysis_turn_id IS NULL)=(outcome IS NULL)),
    ADD CHECK (fingerprint IS NOT NULL OR outcome IS NOT NULL),
    ADD CHECK (outcome IN ('PUBLISHED','UPDATED','MERGED','PENDING','UNSAVED'));
INSERT INTO memory_operation(owner_id,operation_id,analysis_turn_id,source_id,outcome,reason,item_id,revision)
SELECT j.owner_id,p.operation_id,p.turn_id,p.source_id,p.outcome,p.reason,p.item_id,p.revision
FROM memory_publication_result p JOIN memory_job j ON j.kind='ANALYZE' AND j.turn_id=p.turn_id
ON CONFLICT (owner_id,operation_id) DO UPDATE SET analysis_turn_id=excluded.analysis_turn_id,
    source_id=excluded.source_id,outcome=excluded.outcome,reason=excluded.reason,item_id=excluded.item_id,revision=excluded.revision;
CREATE INDEX memory_operation_analysis ON memory_operation(owner_id,analysis_turn_id) WHERE analysis_turn_id IS NOT NULL;

DROP VIEW memory_fragment_before_revocation;
DROP TABLE memory_social_item, memory_social_basis, memory_merge, memory_revoked_source, memory_forget_scope,
           memory_organization_job, memory_publication_result;

-- Read the receipt, trusted conversation context and owner version once. Old receipt
-- shapes still use their original visibility rules, including historical candidates.
CREATE OR REPLACE FUNCTION conversation_memory_operation_current(operation uuid) RETURNS boolean
LANGUAGE plpgsql STABLE AS $$
DECLARE
    op record;
    part jsonb;
    first_date timestamptz;
    last_date timestamptz;
BEGIN
    SELECT t.tool,t.receipt,t.state,t.turn_id,t.memory_version,t.memory_target_period,
           c.owner_id,c.entry,c.id AS conversation_id,o.version AS current_version
      INTO op
      FROM conversation_tool_call t JOIN conversation_turn ct ON ct.id=t.turn_id
      JOIN conversation c ON c.id=ct.conversation_id
      LEFT JOIN memory_owner o ON o.owner_id=c.owner_id
      WHERE t.operation_id=operation;
    IF NOT FOUND THEN RETURN false; END IF;
    IF op.tool IN ('memory_import_status','memory_import_stop')
       AND op.memory_version IS DISTINCT FROM coalesce(op.current_version,0) THEN RETURN false; END IF;
    IF op.state='FAILED' AND left(op.tool,7)='memory_' AND op.receipt->>'status'='INVALID'
       AND (op.receipt-'status'-'instruction')='{}'::jsonb THEN RETURN true; END IF;
    IF EXISTS (SELECT FROM jsonb_array_elements(
        jsonb_build_array(op.receipt) || coalesce(op.receipt->'revisions','[]') || coalesce(op.receipt->'grants','[]')
    ) entry WHERE (entry->>'expiresAt')::timestamptz<=now()) THEN RETURN false; END IF;
    IF op.entry='WORKER' AND op.tool IN ('memory_get','memory_search') AND EXISTS (
        SELECT FROM jsonb_array_elements(op.receipt->'revisions') shared WHERE NOT EXISTS (
            SELECT FROM delegated_work w JOIN memory_grant g ON g.audience_id=w.id
            JOIN memory_revision r ON r.item_id=g.item_id AND r.revision=(shared->>'revision')::integer
            WHERE w.worker_id=op.conversation_id AND g.owner_id=op.owner_id AND g.purpose='work'
              AND NOT g.revoked AND (g.expires_at IS NULL OR g.expires_at>now())
              AND g.item_id=(shared->>'itemId')::uuid AND r.fields->>g.field_name=shared->>'statement'
              AND (g.revision=r.revision OR g.continuous AND g.revision<=r.revision)
              AND EXISTS (SELECT FROM memory_fragment f WHERE f.owner_id=g.owner_id AND f.source_id=g.source_id AND f.source_version=g.source_version)
              AND NOT EXISTS (SELECT FROM memory_source_exclusion h WHERE h.scope='PASSAGE' AND h.owner_id=g.owner_id AND h.source_id=g.source_id)
        )) THEN RETURN false; END IF;
    IF op.receipt ? 'eligiblePassages' AND op.receipt ? 'sourceId' THEN
        RETURN NOT EXISTS (
            SELECT FROM jsonb_array_elements_text(op.receipt->'eligiblePassages') AS p(quote)
            WHERE NOT EXISTS (SELECT FROM memory_fragment f WHERE f.owner_id=op.owner_id
                AND f.turn_id=op.turn_id AND f.source_id=(op.receipt->>'sourceId')::uuid
                AND f.source_version=op.receipt->>'sourceVersion' AND f.quote=p.quote));
    END IF;
    IF op.tool='memory_support' AND op.receipt ? 'sourceVersion' THEN
        RETURN EXISTS (SELECT FROM memory_supported_revision r JOIN memory_evidence e
            ON e.item_id=r.item_id AND e.revision=r.revision
            WHERE r.owner_id=op.owner_id
              AND memory_origin_passage_visible(op.owner_id,e.source_id,e.source_version,e.quote) AND r.item_id=(op.receipt->>'itemId')::uuid
              AND r.revision=(op.receipt->>'revision')::integer AND r.current_revision=r.revision
              AND e.source_id=(op.receipt->>'sourceId')::uuid AND e.source_version=op.receipt->>'sourceVersion');
    END IF;
    IF op.tool IN ('memory_save','memory_revise','memory_confirm') AND op.receipt ? 'itemId' THEN
        RETURN EXISTS (SELECT FROM memory_supported_revision r WHERE r.owner_id=op.owner_id
            AND r.item_id=(op.receipt->>'itemId')::uuid AND r.revision=(op.receipt->>'revision')::integer
            AND ((r.state='PENDING' AND r.base_revision=r.current_revision)
                 OR (r.state='PUBLISHED' AND r.current_revision=r.revision)));
    END IF;
    IF op.tool NOT IN ('memory_search','memory_get') THEN
        RETURN op.memory_version IS NULL OR op.memory_version=coalesce(op.current_version,0);
    END IF;
    IF op.receipt ? 'dateChoices' AND op.memory_version IS DISTINCT FROM op.current_version THEN RETURN false; END IF;
    first_date := coalesce((op.memory_target_period->>'from')::timestamptz,now());
    last_date := coalesce((op.memory_target_period->>'until')::timestamptz,first_date+interval '1 second');
    IF op.memory_version IS NOT NULL THEN
        FOR part IN SELECT value FROM jsonb_array_elements(coalesce(op.receipt->'history','[]')) LOOP
            IF NOT memory_origin_passage_visible(op.owner_id,(part->>'sourceId')::uuid,
                part->>'sourceVersion',part->>'quote') THEN RETURN false; END IF;
        END LOOP;
        FOR part IN SELECT value FROM jsonb_array_elements(
                coalesce(op.receipt->'revisions','[]') || coalesce(op.receipt->'pendingReview','[]')) LOOP
            IF NOT EXISTS (SELECT FROM memory_supported_revision r
                WHERE r.owner_id=op.owner_id AND r.item_id=(part->>'itemId')::uuid AND r.revision=(part->>'revision')::integer
                  AND (NOT (part ? 'expectedRevision') OR r.current_revision=(part->>'expectedRevision')::integer)
                  AND ((part->>'state'='PENDING' AND r.state='PENDING' AND r.base_revision=r.current_revision
                        AND r.valid_from<last_date AND (r.valid_until IS NULL OR r.valid_until>first_date))
                      OR (coalesce(part->>'state','PUBLISHED')='PUBLISHED' AND r.state='PUBLISHED'
                          AND EXISTS (SELECT FROM memory_applicability a WHERE a.item_id=r.item_id AND a.revision=r.revision
                              AND a.starts<last_date AND (a.ends IS NULL OR a.ends>first_date)
                              AND a.starts=(part->>'validFrom')::timestamptz
                              AND a.ends IS NOT DISTINCT FROM (part->>'validUntil')::timestamptz)))
                  AND (NOT (part ? 'sourceId') OR EXISTS (
                        SELECT FROM memory_evidence e WHERE e.item_id=r.item_id AND e.revision=r.revision
                          AND e.source_id=(part->>'sourceId')::uuid
                          AND memory_origin_passage_visible(op.owner_id,e.source_id,e.source_version,part->>'quote')))
                  AND (op.entry<>'WORKER' OR EXISTS (
                          SELECT FROM delegated_work w JOIN conversation_available main ON main.id=w.main_id
                          JOIN memory_grant g ON g.audience_id=w.id AND g.owner_id=op.owner_id
                          WHERE w.worker_id=op.conversation_id AND w.state='ACTIVE' AND w.grant_version=main.fixture_tools_version
                            AND NOT g.revoked AND g.item_id=r.item_id AND (g.revision=r.revision OR (g.continuous AND g.revision<=r.revision))
                            AND r.fields->>g.field_name=part->>'statement'
                            AND EXISTS (SELECT FROM memory_fragment f WHERE f.source_id=g.source_id AND f.source_version=g.source_version)
                            AND NOT EXISTS (SELECT FROM memory_source_exclusion f WHERE f.scope='PASSAGE' AND f.owner_id=op.owner_id AND f.source_id=g.source_id))))
            THEN RETURN false; END IF;
        END LOOP;
    END IF;
    RETURN NOT EXISTS (
        SELECT FROM jsonb_array_elements(op.receipt->'history') h
        CROSS JOIN LATERAL jsonb_array_elements(h->'laterApplicableRevisions') p
        WHERE NOT EXISTS (
            SELECT FROM memory_supported_revision r
            JOIN memory_applicability a ON a.item_id=r.item_id AND a.revision=r.revision
            JOIN memory_evidence e ON e.item_id=r.item_id AND e.revision=r.revision
            JOIN memory_evidence original ON original.item_id=r.item_id AND original.revision=(p->>'historicalRevision')::integer
                AND original.source_id=(h->>'sourceId')::uuid AND original.source_version=h->>'sourceVersion'
                AND NOT original.confirmation AND strpos(h->>'quote',original.quote)>0
            WHERE r.owner_id=op.owner_id AND r.item_id=(p->>'itemId')::uuid AND r.revision=(p->>'revision')::integer
              AND r.state='PUBLISHED' AND r.statement=p->>'statement' AND a.starts=(p->>'validFrom')::timestamptz
              AND a.ends IS NOT DISTINCT FROM (p->>'validUntil')::timestamptz
              AND a.starts<last_date AND (a.ends IS NULL OR a.ends>first_date)
              AND e.source_id=(p->>'sourceId')::uuid AND e.quote=p->>'quote'
              AND memory_origin_passage_visible(op.owner_id,e.source_id,e.source_version,e.quote)
        ));
END $$;

DROP FUNCTION conversation_memory_before_import_current(uuid),
              conversation_memory_pre_temporal_current(uuid),
              conversation_memory_scoped_current(uuid),
              conversation_memory_before_expiry(uuid),
              conversation_memory_write_current(uuid),
              conversation_memory_read_current(uuid);
